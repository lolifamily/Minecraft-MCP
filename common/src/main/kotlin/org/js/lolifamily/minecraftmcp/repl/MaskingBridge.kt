package org.js.lolifamily.minecraftmcp.repl

import org.js.lolifamily.minecraftmcp.exec.Capture
import org.js.lolifamily.minecraftmcp.exec.GuardLane
import java.io.File
import java.util.function.BooleanSupplier

/**
 * Type-safe gateway across the game-loader ↔ masking-loader boundary. Aggregates every operation that can ONLY run
 * on the masking loader — the Kotlin REPL host (`repl.impl.ReplHost`) and the remap-cache builder
 * (`repl.impl.RemapCacheBuilder`) — behind one interface, so the game loader never has to reflect a masking-only
 * class per call. Every method below forwards to one of those two backends; see [ReplBridge] for the boundary rules,
 * which is what keeps every type here `java.*` or the mod's own, and how the single implementation instance is
 * obtained.
 *
 * The [compile] handle stays [Any] because its real type (`kotlin.script...ResultWithDiagnostics`) exists only on the
 * masking loader; [execute] returns `exec.Outcome` or `exec.IterEval`, which share no common supertype, so it is
 * [Any] too.
 */
interface MaskingBridge {

    // ---- REPL host — repl.impl.ReplHost ---------------------------------------------------------

    /** Load the compiler working set, or settle on a training launch where there is none to load. */
    fun preload()

    /** Compile and run one dummy snippet, warming the whole eval path. */
    fun warm()

    /**
     * On a training launch, write the classes the masking loader has defined so far to [path], plus a stamp of the
     * kotlin version they were recorded under; [preload] reads it back next launch. A no-op on any other launch.
     */
    fun recordWorkingSet(path: String)

    /**
     * Compile a snippet to an opaque handle. The handle is a masking-only type, so it is only ever passed back to
     * [execute].
     *
     * @param code the snippet source
     * @param cpFiles the compile classpath (game cp + mods + JiJ libs + mojmap symbols)
     * @param guardLane the target lane's scriptguard to instrument the snippet against, or `null` for the off-tick
     *   lane (no watchdog, no guard instrumentation)
     * @param evalId the kill id that fires THIS eval's woven check
     * @param abandoned true once nothing will read the result; the compile then stops at its next checkpoint,
     *   throwing [java.util.concurrent.CancellationException]
     * @return an opaque compiled-script handle for [execute]
     */
    fun compile(code: String, cpFiles: List<File>, guardLane: GuardLane?, evalId: Int, abandoned: BooleanSupplier): Any

    /**
     * Run a compiled handle.
     *
     * @param handle a handle from [compile]
     * @param code the original source, so compile diagnostics can echo the offending line
     * @param out the sink the snippet's `println` writes to; the caller owns it, so a kill, cancel or timeout can
     *   still report what was printed before the eval ended
     * @return an `exec.Outcome`, or an `exec.IterEval` when the snippet yields a cross-tick iterator
     */
    fun execute(handle: Any?, code: String, out: Capture): Any

    /**
     * Build the Kotlin compiler state (overlay + `createState`).
     *
     * @param cpFiles the compile classpath to build the compiler against
     */
    fun buildCompiler(cpFiles: List<File>)

    // ---- Remap cache builder — repl.impl.RemapCacheBuilder --------------------------------------

    /**
     * Assemble the remap mappings, the MC-version half of the bundle.
     * See [ReplBridge.assembleMappings] for the argument contract.
     */
    fun assembleMappings(clientTxt: String, secondSource: String, outMappings: String)

    /**
     * Reverse-remap [runtimeMcUri] through cached mappings into a mojmap symbol jar, the loader half.
     * See [ReplBridge.buildSymbols] for the argument contract.
     */
    fun buildSymbols(runtimeMcUri: String, mappings: String, outSymbolsDir: String)
}
