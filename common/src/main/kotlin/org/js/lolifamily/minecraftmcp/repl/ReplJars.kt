package org.js.lolifamily.minecraftmcp.repl

import net.minecraft.world.level.block.Blocks
import org.js.lolifamily.minecraftmcp.AtomicFiles
import org.js.lolifamily.minecraftmcp.Constants
import org.js.lolifamily.minecraftmcp.Props
import org.js.lolifamily.minecraftmcp.patch.Instrumentations
import org.js.lolifamily.minecraftmcp.platform.Services
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URISyntaxException
import java.net.URL
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarFile

/**
 * The jars the REPL runs on: the urls of the [MaskingClassLoader], and the classpath snippets compile against. Both
 * are worked out on the game loader, ahead of the masking world [ReplBridge] builds from them.
 */
internal object ReplJars {

    /**
     * Masking-loader urls: the Kotlin scripting stack (never on the module path) + the source of the `repl.impl`
     * classes, so `ReplHost` resolves child-first.
     *
     * Dev takes both from jvm args (`mcp.kotlin.libs` staging dir, `mcp.repl.classes` classes dir); production
     * extracts the `mcp-kotlin/` jars out of our own mod jar and adds that mod jar itself.
     */
    fun maskingUrls(): Array<URL> {
        val urls = ArrayList<URL>()

        val libs = Props.str("mcp.kotlin.libs")
        if (libs != null) {
            // dev: the scripting stack was staged to a dir by copyMcpKotlin and pointed at via flag.
            val dir = File(libs)
            val jars = dir.listFiles { f -> f.name.endsWith(".jar") }.orEmpty()
            // listFiles is unordered by contract, and child-first loading settles a class two jars both
            // carry by URL order alone. Same canonical order as the production path's sort.
            jars.sortedBy { it.name }.mapTo(urls) { it.toURI().toURL() }
            Constants.LOG.info("[mcp-repl] kotlin libs: {} jars from {} (dev flag)", jars.size, dir)
        } else {
            // production
            val embedded = extractEmbedded("mcp-kotlin/")
            urls.addAll(embedded)
            Constants.LOG.info("[mcp-repl] kotlin libs: {} jars extracted from mod jar (production)", embedded.size)
        }

        val classes = Props.str("mcp.repl.classes")
        if (classes != null) {
            urls.add(File(classes).toURI().toURL()) // dir URI ends with '/', treated as a dir root
            Constants.LOG.info("[mcp-repl] repl classes dir: {} (dev flag)", classes)
        } else {
            // production: ReplHost lives in the mod jar itself; add it so the masking loader
            // resolves repl.impl.* child-first from there. Resolve the CodeSource to a real jar file first
            // (see JarLocator) — a URLClassLoader cannot read what NeoForge/Forge hand back.
            // NOT selfJar(): a URLClassLoader is equally happy with a classes DIR, which is what this
            // resolves to in dev with no mcp.repl.classes — there it stands in for the flag.
            val own = JarLocator.toJarFile(modJarLocation())
            if (own != null) {
                urls.add(own.toURI().toURL())
                Constants.LOG.info("[mcp-repl] repl classes from own location: {}", own)
            } else {
                Constants.LOG.warn("[mcp-repl] cannot locate mod jar for repl classes")
            }
        }

        return urls.toTypedArray()
    }

    /** Assemble the compile classpath (game cp + all mods + JiJ libs + mojmap remap symbols + MC API deps).
     *  Remap-DEPENDENT: reads [RemapBundle], which the remap thread publishes — so this must run AFTER
     *  the remap symbols are ready (the warmup gate enforces it). */
    fun compileClasspath(): List<File> {
        val anchor: Class<*> = Blocks::class.java
        // A re-add never moves an existing entry, so insertion order IS classpath priority: first wins.
        val cp = ClasspathCollector.collect(anchor)
        // Add the backing jars of every loaded mod (fabric-api + all mods, incl. jar-in-jar) so scripts can
        // import mod APIs at compile time. Closes the Fabric gap (mods live on Knot, off java.class.path and
        // off any module layer) and jar-in-jar on every loader; ClasspathCollector already covers top-level
        // mods on NeoForge/Forge.
        cp.addAll(ModJarCollector.collect())
        // Plugins and their declared libraries on a plugin-bearing host; empty on a plain mod runtime.
        cp.addAll(PluginJarCollector.collect())
        // Extract our own mod jar's jar-in-jar libraries (fabric `include` -> META-INF/jars/, neoforge/forge
        // `jarJar` -> META-INF/jarjar/) into the compile cp. byte-buddy and friends ride the game loader at
        // runtime but sit off every enumeration path — not mods, not under .minecraft/libraries — so without
        // this a script's `import net.bytebuddy.*` won't compile. No dev guard: only a jar can carry nested
        // jars, so extractEmbedded returns empty from a classes dir (see selfJar) — and dev's enumeration
        // already sees these as plain deps. Kept out of `cp` because they are prepended below.
        val ours = LinkedHashSet<File>()
        for (jijPrefix in arrayOf("META-INF/jarjar/", "META-INF/jars/")) {
            // No filename filter — ReplHost.buildCompiler dedups by the set of types each jar defines,
            // so a duplicate stdlib collapses there.
            for (u in extractEmbedded(jijPrefix)) ours.add(File(u.toURI()))
        }
        // Expected 0 in dev (no jar to extract from). A 0 in PRODUCTION is the symptom to chase if a
        // script's `import net.bytebuddy.*` stops compiling.
        Constants.LOG.info("[mcp-repl] jar-in-jar libs added to compile cp: {}", ours.size)
        // The patch bridge, by path: appendToBootstrapClassLoaderSearch publishes no CodeSource, no module
        // and no url list, so nothing above can enumerate it. Compile-cp only — the bootstrap copy stays the
        // one runtime identity, which loadDependencies(false) in ReplHost is what guarantees.
        Instrumentations.bridgeJar?.let { cp.add(it) }
        // On a non-mojmap runtime the enumerated MC jar is intermediary, so the Kotlin compiler can't resolve
        // mojmap script imports (BuiltInRegistries etc.) against it. Prepend the bundled mojmap symbol jars.
        // Non-null implies a non-mojmap runtime — RemapCache.provision publishes nothing on mojmap.
        val bundle = RemapBundle.current()
        // The one place classpath priority is decided. Downstream may DROP an entry; it must never move one.
        val front = LinkedHashSet<File>()
        // FIRST, not last. An SRG runtime keeps MOJMAP CLASS NAMES and obfuscates only members, so its
        // MC jar declares the same FQNs as mc-symbols.jar. The classpath is first-wins: appended, the
        // runtime jar would answer for every mojmap class and every member read resolve to an obf name.
        if (bundle != null) front.add(bundle.symbolsJar.toFile())
        // Then the code being edited, ahead of any copy that could shadow it: a built jar of the same mod, a
        // repack of its union.
        ModJarCollector.devClasses()?.let { front.add(it) }
        // Then ours: fabric-language-kotlin ships an srg-remapped kotlin-stdlib, and the compiler can only
        // link the kotlin it RUNS on.
        front.addAll(ours)
        front.addAll(cp)
        if (bundle != null) {
            // The mojmap symbol jar's signatures reference MC's API deps (e.g. Registry extends
            // com.mojang.serialization.Keyable), which the production fabric bundler hides from the
            // enumeration above, so the compiler can't resolve those supertypes. RemapCacheBuilder harvested
            // exactly the types those signatures reference into <symbolsDir>/deps.txt; probe each on the game
            // loader to recover its backing jar (version-agnostic, no download — the runtime already links
            // them). The list is a superset of what a dedicated server needs (the symbol jar is client-
            // mappings-derived): client-only names simply fail to resolve here and are skipped by addRuntimeDep.
            appendApiDepJars(front, anchor.classLoader, bundle)
        }

        Constants.LOG.info("[mcp-repl] REPL classpath ready ({} files)", front.size)
        return ArrayList(front)
    }

    /**
     * Probe each type listed in the bundle's `deps.txt` on the game loader and add its backing jar to [cp],
     * recovering the MC API-dep jars (e.g. mojang serialization) the production bundler hides from enumeration. A
     * missing or unreadable deps.txt is non-fatal (logged) — a partial cache, or simply a hand-supplied bundle, which
     * is not required to carry one; client-only names just don't resolve.
     */
    private fun appendApiDepJars(cp: MutableSet<File>, gl: ClassLoader, bundle: RemapBundle) {
        val depsFile = bundle.deps.toFile()
        if (!depsFile.isFile) {
            Constants.LOG.warn("[mcp-remap] no {} — MC API-dep jars may be missing from the compile cp", depsFile)
            return
        }
        val before = cp.size
        try {
            for (probe in Files.readAllLines(depsFile.toPath())) {
                val p = probe.trim()
                if (p.isNotEmpty()) addRuntimeDep(cp, gl, p)
            }
        } catch (e: IOException) {
            Constants.LOG.warn("[mcp-remap] failed reading {}; MC API-dep jars may be missing from cp", depsFile, e)
        }
        Constants.LOG.info("[mcp-remap] deps.txt probes added {} MC API-dep jar(s) to compile cp", cp.size - before)
    }

    /** Add the jar backing [className] (via its CodeSource on the game loader) to the compile classpath, if it
     *  resolves to a real file not already present. Used to recover MC's API-dependency jars on a production runtime
     *  whose classpath enumeration is incomplete. Silently skips anything absent. */
    private fun addRuntimeDep(cp: MutableSet<File>, gl: ClassLoader, className: String) {
        // Absent here — a client-only name on a server, or one FML's dist cleaner refuses — or jar-less, as a JDK type is.
        val location = probing { Class.forName(className, false, gl).protectionDomain.codeSource?.location } ?: return
        // No File behind the location. On FML that is a union: — a module, whose jar ClasspathCollector's layer walk
        // already put on the classpath.
        val f = try {
            File(location.toURI())
        } catch (_: IllegalArgumentException) {
            return
        } catch (_: URISyntaxException) {
            return
        }
        if (f.isFile && cp.add(f)) {
            Constants.LOG.info("[mcp-remap] added runtime API dep {} -> {}", className, f.name)
        }
    }

    /** Our own mod jar, via this class's CodeSource — the anchor for production self-extraction. */
    private fun modJarLocation(): URL? = ReplJars::class.java.protectionDomain.codeSource?.location

    /** Our own mod jar, or null when we run from a classes dir (dev): [JarLocator.toJarFile] resolves that location
     *  to the DIRECTORY, hence the isFile check. */
    private fun selfJar(): File? = JarLocator.toJarFile(modJarLocation())?.takeIf { it.isFile }

    /**
     * Production fallback: extract the nested jars under [prefix] (e.g. `mcp-kotlin/`) from our own mod jar into a
     * stable cache dir, revalidated by a CRC stamp so a rebuild re-extracts only what actually changed. Returns their
     * file URLs (for the masking loader), or an empty list in dev — there is no jar to extract from, and the
     * flags/enumeration already cover those paths.
     */
    private fun extractEmbedded(prefix: String): List<URL> {
        val modJar = selfJar()
        if (modJar == null) {
            // Running from a classes dir (dev): nothing is embedded, so nothing to extract. Not an error —
            // the caller's own "extracted N jars" log is where a broken production launch shows up as 0.
            Constants.LOG.debug("[mcp-repl] not running from a jar; no embedded {} to extract", prefix)
            return emptyList()
        }
        // Cache under the mod's cache dir alongside the overlay + remap caches, not java.io.tmpdir (the OS purges
        // tmp, forcing needless re-extract). Stable path, so the compile-cp identity holds across launches.
        // Validity is a per-dir stamp of "name|size|crc" per nested jar, read from the mod jar's central directory
        // (no decompression): a changed jar invalidates even at identical name+size, a byte-identical rebuild does not.
        val cacheDir = File(Services.PLATFORM.cacheDir.toFile(), "embedded/$prefix")
        Files.createDirectories(cacheDir.toPath())
        val stampFile = File(cacheDir, ".stamp")
        return JarFile(modJar).use { jf ->
            val nested = jf.entries().asSequence()
                .filter { it.name.startsWith(prefix) && it.name.endsWith(".jar") }
                .sortedBy { it.name }   // canonical order → deterministic stamp
                .map { it to File(cacheDir, it.name.substring(prefix.length)) }
                .toList()
            val expected = nested.joinToString("") { (e, _) -> "${e.name}|${e.size}|${e.crc}\n" }
            // Fresh iff the stamp matches AND every extracted file still exists — a manual delete would
            // otherwise leave a stale stamp behind.
            val fresh = stampFile.isFile && expected == Files.readString(stampFile.toPath()) && nested.all { (_, dest) -> dest.isFile }
            if (!fresh) {
                // Dropped before any jar moves, so an extraction that dies midway leaves no stamp to vouch for the mix.
                Files.deleteIfExists(stampFile.toPath())
                for ((e, dest) in nested) unpack(jf, e, dest)
                Files.writeString(stampFile.toPath(), expected)
                AtomicFiles.fsync(stampFile.toPath())
            }
            Constants.LOG.info("[mcp-repl] {} {} jars from {} -> {}", if (fresh) "reused" else "extracted", nested.size, prefix, cacheDir)
            nested.map { (_, dest) -> dest.toURI().toURL() }
        }
    }

    /** One nested jar out to [dest]. No mkdirs: nothing nests under a prefix, so [dest]'s parent already exists. */
    private fun unpack(jf: JarFile, entry: JarEntry, dest: File) {
        // Buffer the destination: transferTo()'s 8KB default would issue one write() syscall per chunk
        // across the whole extraction. (The read side stays 8KB — those are in-memory inflater reads.)
        AtomicFiles.publishing(dest.toPath()) { tmp ->
            jf.getInputStream(entry).use { input ->
                BufferedOutputStream(FileOutputStream(tmp.toFile()), 1 shl 16).use { output -> input.transferTo(output) }
            }
        }
    }
}
