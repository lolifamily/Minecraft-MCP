package org.js.lolifamily.minecraftmcp.repl

import org.js.lolifamily.minecraftmcp.Constants
import org.js.lolifamily.minecraftmcp.Props
import org.js.lolifamily.minecraftmcp.exec.Capture
import org.js.lolifamily.minecraftmcp.exec.GuardLane
import org.js.lolifamily.minecraftmcp.exec.Outcome
import org.js.lolifamily.minecraftmcp.platform.Services
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.function.BooleanSupplier

/**
 * Game-loader side of the REPL. Builds the [MaskingClassLoader], crosses into the masking world with a single
 * reflective bootstrap of `...repl.impl.MaskingBridgeImpl` — reached type-safely thereafter through the shared
 * [MaskingBridge] interface — and caches the result so every [compile] / [execute] after the first is a warm
 * call. The same bridge also fronts the remap-cache builder ([assembleMappings], [buildSymbols]), so ALL
 * masking-only calls share this one hop.
 *
 * Why reflection: `MaskingBridgeImpl` and its backends (`ReplHost`, `RemapCacheBuilder`) link the Kotlin
 * scripting / remapper APIs, which live only on the masking loader's urls (see [MaskingClassLoader] for why they
 * cannot sit on the game's module path). The game loader therefore cannot link them by name, and this one
 * bootstrap hop is the whole cost of that isolation.
 *
 * Only types the masking loader delegates to the parent may cross the boundary: `java.*`, [Any], and the mod's
 * own classes outside `repl.impl` — which is also why [MaskingBridge] itself must stay in `...repl`; see
 * [MaskingClassLoader]. Never a `kotlin.*` type, function types included: under SPLIT the two sides run
 * different kotlins.
 */
object ReplBridge {

    private val LOCK = Any()

    // The masking-side backends (ReplHost + RemapCacheBuilder), via the one bootstrap in ensureMasking().
    // Published last, so being set is also what says masking + host are visible together.
    @Volatile
    private lateinit var host: MaskingBridge

    @Volatile
    private var classpath: List<File>? = null

    private var masking: MaskingClassLoader? = null // built once by maskingLoader()

    /** The thread [COMPILER] last made: what [compile] holds its callers to. */
    @Volatile
    private var compilerThread: Thread? = null

    /**
     * The one thread the compiler runs on. Its FIR caches are single-threaded and nothing locks them: every caller is
     * a task here, run in submission order — warmup first ([startBackgroundWarmup]), then each eval's compile.
     * One thread for the life of the process, too: every thread that looks a class up through the compiler leaves an
     * entry, for good, in a cache nothing ever disposes (`KotlinBinaryClassCache`).
     *
     * Nothing the warmup waits on may be queued here: it heads the queue, so it would be waiting on itself. An
     * [Executor], not an `ExecutorService`: `shutdownNow()` interrupts, and `PlainEngine.compile` says why that thread
     * must never be interrupted.
     */
    val COMPILER: Executor = Executors.newSingleThreadExecutor { r ->
        val t = Thread(r, "mcp-compile")
        t.isDaemon = true
        t.priority = Thread.NORM_PRIORITY   // set, not inherited: its creator may be a worker that died mid-warmup
        t.contextClassLoader = Constants.GAME_LOADER
        compilerThread = t
        t
    }

    // ---- Eager background warmup (see CommonClass.init + startBackgroundWarmup) -------------------------------
    // The whole first-warm is moved OFF the first execute_code and onto background threads at init, so the first
    // eval is already warm. Two independent init tasks run in parallel (they don't contend — remap is I/O/subprocess,
    // preload is CPU): a remap thread (fetch mojmap symbol jars) and a preload thread (load the compiler working
    // set). A gate — COMPILER's first task — waits for BOTH (warmupLatch), then builds the compiler + runs one dummy
    // eval. NONE of this runs on the game init thread — init() only queues and spawns, never blocks game startup.
    // The four ①②③④ timestamps feed one startup-breakdown log at the end of startBackgroundWarmup; warmDone
    // (read by McpServer) and warmupLatch are what control flow actually gates on.

    /** ①: `CommonClass.init` trigger — the baseline the other three timestamps are relative to. */
    @Volatile
    var initStartNanos = 0L

    /** ②: remap symbols ready (`~= initStartNanos` on a mojmap runtime, where no remap is needed). */
    @Volatile
    var remapDoneNanos = 0L
        private set

    /** ③: compiler working set preloaded (`~= initStartNanos` on a training launch). */
    @Volatile
    var preloadDoneNanos = 0L
        private set

    /** ④: compiler built + one dummy snippet compiled and run — the first eval is now warm. */
    @Volatile
    var warmDoneNanos = 0L
        private set

    /** True once warmup finishes; `McpServer` gates `execute_code` on this (set even on failure). */
    @Volatile
    var warmDone = false
        private set

    /** Counted down by the remap thread and the preload thread; the gate awaits both before building. Neither may
     *  run on [COMPILER]: the gate awaiting them heads its queue. */
    val warmupLatch = CountDownLatch(2)

    /** Gates [buildClasspath] on a host that has plugins — not on their jars, which are all loaded before any is
     *  enabled, but on the urls a plugin attaches to its own loader inside `onEnable`, which [PluginJarCollector]
     *  reads live. Opened by `MixinDedicatedServer` at `initServer`'s RETURN, by paper's `ServerLoadEvent`
     *  listener, or here at warmup start where no plugins are expected ([pluginsExpected]). Untimed: no constant
     *  tells a slow startup from a signal that will never come, so `mcp.plugins.gate=false` is the way past one
     *  that never does.
     *
     *  `@JvmField` for that mixin, which reads it from Java. */
    @JvmField
    val pluginsLatch = CountDownLatch(1)

    /**
     * Compile [code] to an opaque handle, on [COMPILER] and nowhere else — pure computation, no game state. The
     * handle is a masking-loaded type the game loader only ever passes back to [execute].
     *
     * @param code the snippet source to compile
     * @param guardLane the target lane's scriptguard, woven into the snippet as a per-tick timeout check, or `null`
     *   for the off-tick parallel lane (no watchdog)
     * @param evalId the kill id that fires THIS eval's woven check
     * @param abandoned true once nothing will read the result — the eval was cancelled or reaped. A compile still
     *   queued then never starts, and one under way stops at its next phase; both throw
     *   [java.util.concurrent.CancellationException]
     * @return an opaque compiled-script handle for [execute]
     * @throws IllegalStateException off [COMPILER]: that thread is all that keeps two compiles out of the compiler's
     *   caches at once, and a race there corrupts them without a sound
     * @throws Exception if masking-loader init or compilation fails
     */
    fun compile(code: String, guardLane: GuardLane?, evalId: Int, abandoned: BooleanSupplier): Any {
        val caller = Thread.currentThread()
        check(caller === compilerThread) { "compile on ${caller.name}, off the compiler thread" }
        // Lazy fallback: a direct compile arriving before the eager background warmup finished ensures both halves
        // itself. In the normal (eager) path both are already done, so these are no-ops.
        ensureMasking()
        return host.compile(code, buildClasspath(), guardLane, evalId, abandoned)
    }

    /**
     * Run a handle from [compile] and return an `exec.Outcome` (result text + isError) or, if the snippet's value was
     * a stdlib `iterator { ... yield() ... }`, an `exec.IterEval` for the lane to drive one step per tick.
     *
     * @param handle a handle from [compile]
     * @param code the original source, so compile diagnostics can echo the offending line
     * @param out the sink the snippet's `println` writes to; the caller owns it, so a kill, cancel or timeout can
     *   still report what was printed before the eval ended
     * @return an `exec.Outcome`, or an `exec.IterEval` for a cross-tick iterator snippet
     */
    fun execute(handle: Any?, code: String, out: Capture): Any = try {
        host.execute(handle, code, out)
    } catch (t: Throwable) {
        // `t` whole, not its cause: `host` is reached through its interface — reflection only built it, in ensureMasking —
        // so nothing wraps what it throws, and a cause is only the next link of the real failure. The logger prints the chain.
        Constants.LOG.error("[mcp-repl] execute bridge error", t)
        val report = "REPL bridge error: $t"
        // Take `out` like every ReplHost error path does; deferred, so the copy stays off the tick thread.
        Outcome(true) { EvalRender.combine(out.take(), report) }
    }

    /** Build the masking loader + instantiate the MaskingBridge. Remap-independent, so the preload thread can run
     *  it while the remap download is still going. Idempotent. */
    private fun ensureMasking() {
        if (::host.isInitialized) return
        synchronized(LOCK) {
            if (::host.isInitialized) return
            val impl = maskingLoader().loadClass("org.js.lolifamily.minecraftmcp.repl.impl.MaskingBridgeImpl")
            host = impl.getDeclaredConstructor().newInstance() as MaskingBridge
        }
    }

    /** The masking loader, built once and kept across a failed [ensureMasking], its one caller, which holds [LOCK]. */
    private fun maskingLoader(): MaskingClassLoader = masking ?: run {
        // GAME_LOADER, not MC_LOADER: on a plugin host the latter is the SERVER loader, the plugin loader's
        // PARENT, which cannot see our classes — and mustDelegateToParent sends them all there. Ours
        // resolves both; Constants itself links Blocks from it, so MC is never out of reach.
        val gl = Constants.GAME_LOADER
        val urls = ReplJars.maskingUrls()
        Constants.LOG.info("[mcp-repl] building masking loader over {} urls, parent={}", urls.size, gl)
        MaskingClassLoader(urls, gl).also { masking = it }
    }

    /** The compile classpath, assembled once. Remap-DEPENDENT: see [ReplJars.compileClasspath]. */
    private fun buildClasspath(): List<File> {
        classpath?.let { return it }
        pluginsLatch.await()                 // already open unless this host loads plugins after us
        return synchronized(LOCK) {
            classpath ?: ReplJars.compileClasspath().also { classpath = it }   // published last: visible atomically
        }
    }

    /** Whether plugin jars can reach the compile classpath: a Bukkit layer, on a dedicated server. A client loads its
     *  plugins long after the classpath snapshot. */
    internal fun pluginsExpected(): Boolean = bukkitPresent() && Services.PLATFORM.isDedicatedServer

    /** Whether the runtime carries a Bukkit layer at all. A false negative only costs the plugin wait; a false
     *  positive waits for a level load, which every server does. */
    private fun bukkitPresent(): Boolean = probing { Class.forName("org.bukkit.Bukkit", false, Constants.GAME_LOADER) } != null

    /** Called by the remap init (CommonClass) the moment mojmap symbols are ready — or immediately on a mojmap
     *  runtime where no remap is needed. Releases the warmup gate's remap half. */
    fun remapReady() {
        remapDoneNanos = System.nanoTime()
        warmupLatch.countDown()
    }

    /** Start the warmup described above: the preload thread, and the gate that awaits both halves as [COMPILER]'s
     *  first task. Called once from CommonClass.init. Both run below-normal priority to yield to the game's own startup
     *  work; the gate hands the compiler thread back at normal priority, which is what evals compile at. */
    fun startBackgroundWarmup() {
        // Decided once, here. A host expected to have plugins waits for its signal — see pluginsLatch for what the
        // wait is for, which is NOT whether the plugin jars are enumerable yet. Anywhere else the latch opens right
        // here, and on a client it has to: every opener is a dedicated-server signal.
        //
        // The escape hatch, for a server that never finishes loading: the snapshot then lands wherever warmup
        // happens to reach it, so the overlay's env shard may differ between launches and rebuild. Asked for,
        // so not ours to stabilize. Kept out of pluginsExpected: it says whether to wait, not whether there are plugins.
        if (!pluginsExpected() || !Props.bool("mcp.plugins.gate", true)) {
            pluginsLatch.countDown()
        }

        Thread({
            try {
                ensureMasking()
                host.preload()
            } catch (t: Throwable) {
                Constants.LOG.warn("[mcp-repl/warm] preload failed (degraded)", t)
            } finally {
                preloadDoneNanos = System.nanoTime()
                warmupLatch.countDown()
            }
        }, "mcp-preload").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 2
            contextClassLoader = Constants.GAME_LOADER
        }.start()

        COMPILER.execute {
            val self = Thread.currentThread()
            self.priority = Thread.NORM_PRIORITY - 2
            try {
                warmupLatch.await()
                val cp = buildClasspath()
                host.buildCompiler(cp)
                host.warm()                                     // runs on a training launch too
                // Captures the true working set for next time; a no-op unless this launch trained.
                host.recordWorkingSet(File(Services.PLATFORM.cacheDir.toFile(), "preload-classlist.txt").absolutePath)
            } catch (t: Throwable) {
                Constants.LOG.warn("[mcp-repl/warm] compiler warmup failed (first eval will lazy-rebuild)", t)
            } finally {
                self.priority = Thread.NORM_PRIORITY
                warmDoneNanos = System.nanoTime()
                warmDone = true
                // The one read of the ①②③④ timestamps: log the startup breakdown. remap and preload ran in
                // parallel, so the gate opened at max(②,③) and the serial build phase is ④ − that.
                val gateOpen = maxOf(remapDoneNanos, preloadDoneNanos)
                Constants.LOG.info(
                    "[mcp-repl/warm] warmup done in {}ms (remap {}ms, preload {}ms, compiler build {}ms)",
                    (warmDoneNanos - initStartNanos) / 1_000_000,
                    (remapDoneNanos - initStartNanos) / 1_000_000,
                    (preloadDoneNanos - initStartNanos) / 1_000_000,
                    (warmDoneNanos - gateOpen) / 1_000_000,
                )
            }
        }
    }

    /**
     * Cross into the masking loader (mapping-io + tiny-remapper live only there) to assemble the remap mappings:
     * the half of the bundle that depends on the MC version alone. Called by [RemapCache] on a non-mojmap runtime
     * with no `mcp.remap.*` flags, when no mappings are cached for this version yet.
     *
     * @param clientTxt path to the Mojang client mappings (`client.txt`)
     * @param secondSource the runtime names [clientTxt] cannot supply — told apart by extension. MCPConfig's
     *   `joined.tsrg` (obf → srg, forge), spigot BuildData's `bukkit-<ver>-cl.csrg`, or the fabric intermediary
     *   MAPPINGS jar (`net.fabricmc:intermediary:<ver>:v2`), read for its `mappings/mappings.tiny`. Never a Minecraft
     *   jar: that one is [buildSymbols]'s.
     * @param outMappings output path for the assembled mappings: `.tsrg` on forge, `.tiny` otherwise
     * @throws Exception if masking-loader init or assembly fails
     */
    fun assembleMappings(clientTxt: String, secondSource: String, outMappings: String) {
        ensureMasking()
        host.assembleMappings(clientTxt, secondSource, outMappings)
    }

    /**
     * Reverse-remap the runtime jar through cached mappings into a mojmap symbol jar: the half of the bundle the
     * loader's binpatches are baked into, and the only half a loader change rebuilds — locally, without the network.
     *
     * @param mcUri CodeSource URI of the runtime Minecraft jar — the LOADER's view of it, so on FML a `union:` URI
     *   whose overlaid binpatches are part of what gets reverse-remapped
     * @param mappings the mappings [assembleMappings] wrote; its extension picks the provider
     * @param outSymbolsDir output directory for the generated mojmap symbol jar and its `deps.txt`
     * @throws Exception if masking-loader init or the remap fails
     */
    fun buildSymbols(mcUri: String, mappings: String, outSymbolsDir: String) {
        ensureMasking()
        host.buildSymbols(mcUri, mappings, outSymbolsDir)
    }
}
