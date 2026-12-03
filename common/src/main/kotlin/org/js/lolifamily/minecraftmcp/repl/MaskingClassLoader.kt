package org.js.lolifamily.minecraftmcp.repl

import org.js.lolifamily.minecraftmcp.Constants
import org.js.lolifamily.minecraftmcp.Props
import java.net.URL
import java.net.URLClassLoader
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Classloader for the REPL's Kotlin scripting stack.
 *
 * It hosts the entire Kotlin scripting stack (kotlin-compiler-embeddable + scripting + stdlib + reflect +
 * script-runtime) plus the REPL impl's own Kotlin classes, on a self-managed URLClassLoader that lives OFF the
 * FML/securejarhandler module path. That is mandatory on NeoForge: putting kotlin-compiler-embeddable on the module
 * path makes securejarhandler throw "Invalid package name: 'native' is not a Java identifier" at boot (the compiler
 * ships a package `org.jetbrains.kotlin.native.interop`, and `native` is a Java keyword).
 *
 * The compiler (`org.jetbrains.kotlin.*`), the shaded intellij/etc. inside compiler-embeddable, and the REPL impl
 * classes under `...repl.impl.*` are ALWAYS child-first (masking-owned). The JDK, MC, and the mod's own non-impl
 * classes are ALWAYS parent-first so they keep a single shared identity with the game loader.
 *
 * ## The kotlin RUNTIME (`kotlin.*` stdlib/reflect) is version-regime dependent
 * A REPL snippet must exchange kotlin objects (lambdas = `Function0`, `Pair`, `Sequence`, …) with the game's mods,
 * which use the GAME loader's kotlin. If the masking loader defines its OWN copy of those classes, a snippet value is
 * a DIFFERENT class from the mod's parameter type → `LinkageError`. One shared kotlin identity is the only fully-safe
 * unification, and it needs the versions to line up — hence [Regime], overridable with
 * `mcp.kotlin.regime=auto|share|split`.
 *
 * ## A feature that would otherwise need a JVM agent
 * Because every masking-owned class is defined right here in [findClass], this loader is the single door those
 * classes' bytes come through — which makes `java.lang.instrument` unnecessary for anything scoped to them. So the
 * preload working-set capture works on a JVM launched WITHOUT `-Djdk.attach.allowAttachSelf` /
 * `-XX:+EnableDynamicAgentLoading`: [definedClassNames] answers "what did this loader define?" from its own
 * bookkeeping.
 *
 * The live-patch engine (`Patches.onEnter/onExit`) still needs the agent and still dies without those flags: it
 * retransforms already-loaded `net.minecraft.*` classes on the GAME loader and injects a jar into the bootstrap
 * loader — neither is something a classloader can do for itself.
 *
 * @param urls the masking classpath (our extracted kotlin stack + repl.impl + mod jar)
 * @param parent the game loader
 */
class MaskingClassLoader internal constructor(urls: Array<URL>, parent: ClassLoader) : URLClassLoader("mcp-masking", urls, parent) {

    /** Kotlin-identity regime, decided once from (our bundled kotlin C, the parent/game kotlin P). */
    enum class Regime {
        /** P present and P >= C: delegate the `kotlin.*` runtime (see [isKotlinRuntime]) to the parent — ONE kotlin
         *  identity shared with the game's mods, falling back to our own copy for anything the parent lacks. The
         *  compiler then also runs on the parent's (>= our) stdlib, which is the kotlin-GUARANTEED backward direction
         *  (code compiled against C runs on >= C). */
        SHARE_ALL,

        /** P < C: the compiler stays on our own C (masking child-first for `kotlin.*`), so it never runs on an older
         *  stdlib (which would be the un-guaranteed forward direction). Only the SNIPPET loader
         *  ([snippetParentLoader]) redirects `kotlin.*` to the parent's P, and snippets pin `-api-version` to P so they
         *  only use APIs P actually has. */
        SPLIT,
    }

    private val parentKotlin = kotlinVersionOf(parent)          // P packed (see kotlinVersionOf); -1 if the read failed

    /** C packed; -1 if our own urls have no kotlin. */
    val ownKotlin = probeKotlinVersion(urls)

    private val regime = decideRegime(ownKotlin, parentKotlin)
    private val defined: MutableSet<String> = ConcurrentHashMap.newKeySet()  // see definedClassNames()
    private val snippetLoader: ClassLoader by lazy { SnippetLoader(this, parent, regime == Regime.SPLIT) }

    init {
        Constants.LOG.info("[mcp-mask] kotlin regime = {} (ours C={}, game P={})", regime, verString(ownKotlin), verString(parentKotlin))
    }

    fun regime(): Regime = regime

    /**
     * P as `"major.minor"` for the snippet compiler's `-api-version`/`-language-version` in SPLIT; `null` in SHARE_ALL,
     * where the two kotlins are one and no pin is needed.
     *
     * Floored at [V2_0], which the compiler will not go below. Pinning ABOVE P costs nothing: a snippet compiles against
     * the same kotlin jar it then runs on — the game's — so the compiler cannot offer an API the runtime lacks, whatever
     * the pin allows.
     */
    fun parentApiVersion(): String? {
        if (regime != Regime.SPLIT || parentKotlin < 0) return null
        if (parentKotlin < V2_0) return "2.0"
        return "${parentKotlin ushr 16}.${(parentKotlin ushr 8) and 0xFF}"
    }

    /** Parent loader for a compiled snippet: a single [SnippetLoader] over masking. ReplHost passes this as the eval
     *  `baseClassLoader`. */
    fun snippetParentLoader(): ClassLoader = snippetLoader

    // ---- loadClass ---------------------------------------------------------------------------

    override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(getClassLoadingLock(name)) {
        val c = findLoadedClass(name) ?: locate(name)
        if (resolve) resolveClass(c)
        c
    }

    private fun locate(name: String): Class<*> = when {
        mustDelegateToParent(name) -> parent.loadClass(name)
        regime == Regime.SHARE_ALL && isKotlinRuntime(name) -> parentFirst(name)
        else -> childFirst(name)
    }

    /** One kotlin identity with the mods; falls back to our own copy for anything the parent lacks — or can no longer
     *  answer for, its loader being closed (see [SnippetLoader.load]). */
    private fun parentFirst(name: String): Class<*> = try {
        parent.loadClass(name)
    } catch (_: ClassNotFoundException) {
        findClass(name)
    } catch (_: IllegalStateException) {
        findClass(name)
    }

    /** Our own urls first: the compiler and our own kotlin. */
    private fun childFirst(name: String): Class<*> = try {
        findClass(name)
    } catch (_: ClassNotFoundException) {
        parent.loadClass(name)
    }

    // ---- findClass: the single definition site ------------------------------------------------

    /**
     * Every masking-owned class is defined HERE (see the class doc for what that buys), which is also what makes every
     * successfully defined name recordable for [definedClassNames].
     */
    override fun findClass(name: String): Class<*> {
        val c = super.findClass(name)
        defined.add(name)                          // success only — a CNFE from above never reaches here
        return c
    }

    /**
     * Every binary name this loader has DEFINED (not merely delegated), for the preload working-set capture.
     * [findClass] is this loader's only definition site.
     *
     * Jar-entry classes only: names [loadClass] delegated to the parent are absent (those are the game loader's
     * classes), and JVM-synthesized lambda / hidden classes never come through findClass, so no `$$` / `/` name
     * filtering is needed.
     */
    fun definedClassNames(): Set<String> = defined.toSet()

    /**
     * Unconditionally child-first, unlike [ClassLoader.getResource]'s parent-first default — and unlike [loadClass],
     * which stays parent-first for whole namespaces. `KotlinJars` locates kotlin-stdlib / -script-runtime / -reflect via
     * `Class.getResource("<marker>.class")` (JvmStatic / ScriptTemplateWithArgs / KClasses), which routes through THIS
     * loader. Parent-first hands back Forge's copy of the marker, whose class lives under a securejarhandler `union:` URI
     * that `KotlinJars` cannot turn into a File → "Unable to find kotlin stdlib". Our urls hold only the kotlin stack +
     * repl.impl (+ the mod jar), so MC/JDK resources still fall through to the parent.
     *
     * getResources (plural) is left parent-first: it feeds service/plugin discovery that reads URL CONTENT (never File),
     * where a `union:` URL is harmless.
     */
    override fun getResource(name: String): URL? = findResource(name) ?: parent.getResource(name)

    // ---- the snippet loader ------------------------------------------------------------------

    /**
     * The whole snippet chain in ONE hop: game-identity names to the game loader, the rest to masking, and only a miss
     * in both retries a hybrid server's plugins ([PluginBridge]). One loader, not one per concern: every snippet class
     * load walks this, and each level costs a lock + `findLoadedClass`.
     *
     * Plugins stay last (so MC/mods/`org.bukkit.*` keep the server's identity, not a shaded copy) and out of
     * [MaskingClassLoader.loadClass], whose compiler lookups miss by design.
     */
    private class SnippetLoader(masking: MaskingClassLoader, private val game: ClassLoader, private val redirectKotlin: Boolean) :
        ClassLoader("mcp-snippet", masking) {

        override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(getClassLoadingLock(name)) {
            val c = findLoadedClass(name) ?: load(name)
            if (resolve) resolveClass(c)
            c
        }

        /**
         * Two shapes mean "not mine": the ordinary [ClassNotFoundException], and a CLOSED loader — Bukkit closes a plugin's
         * the moment its `onDisable` returns, and Paper's then report the shut jar from `findClass` as an
         * [IllegalStateException], which nothing downstream catches (not its own `libraryLoader` fallback either). Catching
         * it is what still reaches [PluginBridge] past a disabled plugin — OURS included, after an unsupported `/reload`; a
         * name only that loader could define still fails, now with the zip error as cause.
         */
        fun load(name: String): Class<*> {
            if (gameIdentity(name)) gameClass(name)?.let { return it }
            return try {
                parent.loadClass(name)          // masking: compiler, scripting, repl.impl, mod, MC, JDK
            } catch (e: ClassNotFoundException) {
                pluginClass(name, e)
            } catch (e: IllegalStateException) {
                pluginClass(name, e)
            }
        }

        /** The game's copy of [name], or null: game lacks it (no ASM on plain Bukkit, a kotlin class the mods don't ship),
         *  or its loader is closed — use ours. */
        private fun gameClass(name: String): Class<*>? = try {
            game.loadClass(name)
        } catch (_: ClassNotFoundException) {
            null
        } catch (_: IllegalStateException) {
            null
        }

        private fun pluginClass(name: String, notInHost: Exception): Class<*> =
            PluginBridge.load(name) ?: throw ClassNotFoundException(name, notInHost)

        /**
         * Names that must be the GAME's copy, or a snippet value is a different class at the seam → `LinkageError`. ASM
         * always (snippets hand `ClassNode` to Mixin); masking keeps its own newest copy, since `ScriptWeave` reads
         * bytecode emitted at the running JDK — past some loaders' ASM. Kotlin only in SPLIT; SHARE_ALL already settled it
         * ([Regime]).
         *
         * kotlinx.* is not stdlib, so [isKotlinRuntime] misses it — and widening that would also hit
         * [MaskingClassLoader.loadClass], where the compiler's intellij core needs OURS. Whole namespace, since ours
         * arrive as unasked compiler transitives; `_COROUTINE` is coroutines-core's own package and splits with it.
         */
        private fun gameIdentity(n: String): Boolean = GAME_FIRST.any { n.startsWith(it) } || (redirectKotlin && isKotlinRuntime(n))

        companion object {
            private val GAME_FIRST = arrayOf("org.objectweb.asm.", "kotlinx.", "_COROUTINE.")

            init {
                registerAsParallelCapable()
            }
        }
    }

    companion object {
        /** Packed 2.0.0 — the 2.4.x compiler's `-api-version` floor. */
        private const val V2_0 = 2 shl 16

        /** Everything that needs a single shared identity with the game/JDK; the last entry is all other mod classes. */
        private val PARENT_FIRST = arrayOf("java.", "jdk.", "sun.", "javax.", "net.minecraft.", "org.js.lolifamily.minecraftmcp.")

        init {
            registerAsParallelCapable()
        }

        // ---- regime decision ---------------------------------------------------------------------

        private fun decideRegime(ours: Int, parent: Int): Regime {
            when (val forced = Props.str("mcp.kotlin.regime")?.lowercase(Locale.ROOT)) {   // auto|share|split
                "share" -> return Regime.SHARE_ALL
                "split" -> return Regime.SPLIT
                null, "auto" -> {}
                // "auto" is the documented spelling of the default; anything else is a typo, not a choice.
                else -> Constants.LOG.warn("[mcp-mask] unknown mcp.kotlin.regime={}; using auto", forced)
            }

            if (ours < 0) return Regime.SHARE_ALL                       // C unknown: assume a matched pack, share
            // P == -1 only means the read failed — this mod's own classes are kotlin and load on that very loader,
            // so a game loader without kotlin cannot reach here. It falls to SPLIT, which is the safe answer.
            return if (parent >= ours) Regime.SHARE_ALL else Regime.SPLIT
        }

        /** The REPL impl (script host + template) MUST come from our urls so it links the scripting API we own; everything
         *  else that needs a single shared identity with the game/JDK goes to the parent. */
        private fun mustDelegateToParent(n: String): Boolean =
            !n.startsWith("org.js.lolifamily.minecraftmcp.repl.impl.") && PARENT_FIRST.any { n.startsWith(it) }

        /**
         * The kotlin RUNTIME namespace that SHARE_ALL delegates to the parent and SPLIT redirects to the game: the stdlib +
         * reflect, NOT the compiler (`org.jetbrains.kotlin.*`, always masking-owned). Excludes the scripting API
         * (`kotlin.script.*`) and kotlin-metadata-jvm (`kotlin.metadata.*`) — the game ships neither, so delegating or
         * redirecting them would hit a loader that lacks them. They stay masking-owned via the normal child-first path.
         */
        private fun isKotlinRuntime(n: String): Boolean =
            n.startsWith("kotlin.") && !n.startsWith("kotlin.script.") && !n.startsWith("kotlin.metadata.")

        // ---- kotlin version reading --------------------------------------------------------------

        /**
         * `KotlinVersion.CURRENT` as seen through [cl], packed into one int (`major<<16 | minor<<8 | patch`); `-1` if that
         * loader has no kotlin — reflective, since it is another loader's copy being asked. Used for the game's version
         * via the parent.
         *
         * Packed to an int because P and C are read through DIFFERENT loaders: `KotlinVersion` implements [Comparable], but
         * across loaders they are different classes, so `compareTo` between them is a [ClassCastException].
         *
         * The byte-wide shifts are kotlin's own packing — `KotlinVersion.MAX_COMPONENT_VALUE` is 255, so no component can
         * overflow its byte, and the packed values compare in exactly version order.
         */
        private fun kotlinVersionOf(cl: ClassLoader): Int = probing {
            val kv = Class.forName("kotlin.KotlinVersion", true, cl)
            val cur = kv.getField("CURRENT").get(null)
            fun component(getter: String) = kv.getMethod(getter).invoke(cur) as Int
            (component("getMajor") shl 16) or (component("getMinor") shl 8) or component("getPatch")
        } ?: -1

        /** C: our bundled kotlin version, packed as in [kotlinVersionOf]. Read through a throwaway `parent=null` loader over
         *  our own urls — reading it through masking would be circular, since whether masking serves our kotlin or the
         *  parent's IS the regime being decided. [kotlinVersionOf] answers its own failures; the close is the one thing
         *  left that can fail here, and a throwaway loader that will not close must not void the version it just read. */
        private fun probeKotlinVersion(urls: Array<URL>): Int {
            val probe = URLClassLoader(urls, null)
            return try { kotlinVersionOf(probe) } finally { runCatching { probe.close() } }
        }

        /** Packed -> `"major.minor.patch"` for logging; `null` for an absent version. */
        private fun verString(v: Int): String? = if (v < 0) null else "${v ushr 16}.${(v ushr 8) and 0xFF}.${v and 0xFF}"
    }
}
