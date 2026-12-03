package org.js.lolifamily.minecraftmcp.platform

import net.neoforged.fml.ModList
import net.neoforged.fml.loading.FMLPaths
import org.js.lolifamily.minecraftmcp.Constants
import org.js.lolifamily.minecraftmcp.platform.services.IPlatformHelper
import org.js.lolifamily.minecraftmcp.platform.services.ModCode
import org.js.lolifamily.minecraftmcp.platform.services.ModId
import org.js.lolifamily.minecraftmcp.repl.RemapBundle
import java.lang.reflect.Modifier
import java.nio.file.FileSystems
import java.nio.file.Path
import kotlin.jvm.optionals.getOrNull

class NeoForgePlatformHelper : IPlatformHelper {

    /** Literal brand: FML publishes none this early. Version off the loader's own mod container rather than
     *  `FMLLoader.versionInfo()` — the same singleton [modVersion] uses, so no second reflective shape. */
    override val platformId: String
        get() = "NeoForge/" + ModList.get().getModContainerById("neoforge")
            .map { it.modInfo.version.toString() }
            .orElse("unknown")

    override fun isModLoaded(modId: String): Boolean = ModList.get().isLoaded(modId)

    override val isDedicatedServer: Boolean
        // Resolved reflectively across FML shapes — see fmlDist(). A genuinely unresolvable Dist is broken
        // packaging → propagate (never silently mis-gate auth).
        get() {
            val dist = fmlDist()
            return dist.javaClass.getMethod("isDedicatedServer").invoke(dist) as Boolean
        }

    // Not reflective, unlike fmlDist() below: FMLPaths kept its static shape across the 26.1 FML rework, so
    // both calls span the whole supported range.
    override val gameDir: Path
        get() = FMLPaths.GAMEDIR.get()

    override val configPath: Path
        get() = FMLPaths.CONFIGDIR.get().resolve("${Constants.MOD_ID}.json")

    /**
     * FMLLoader's no-arg [name], called on what owns it — the class through 21.1, the FMLLoader.getCurrent() instance
     * from 26.1, where FMLEnvironment's static getDist() is that very call — or null where FMLLoader has no such method.
     * Told apart by the method's own modifier rather than by trying a shape and catching: that could not tell a shape
     * that does not apply from a real failure in one that does, and answered the second with the next guess.
     */
    private fun fmlLoader(name: String): Any? {
        val fml = Class.forName("net.neoforged.fml.loading.FMLLoader")
        val m = fml.methods.firstOrNull { it.name == name && it.parameterCount == 0 } ?: return null
        return m.invoke(if (Modifier.isStatic(m.modifiers)) null else fml.getMethod("getCurrent").invoke(null))
    }

    /** Physical side [net.neoforged.api.distmarker.Dist], wherever FMLLoader keeps it — see [fmlLoader]. */
    private fun fmlDist(): Any = fmlLoader("getDist") ?: error("neoforge: FMLLoader has no getDist()")

    // Unguarded: ModJarCollector, the one caller, logs a failure with its cause, then carries on without this list.
    // Caught here instead, the only trace left would be a smaller mod count.
    override fun modCodePaths(): List<ModCode> {
        // getModFiles()/getFile()/getFilePath() are all native (ModList stays a singleton across the whole
        // NeoForge range). Only getContents() is reflective — it does not exist before 26.1.
        //   26.1 (FML 11): getContents().getContentRoots() — real on-disk roots (JiJ is extracted to a disk cache,
        //                  so nested mods resolve too). getSecureJar() was removed here.
        //   <=21.1:        getFilePath() — the real jar, EXCEPT for a jar-in-jar mod (FML 4.x shares Forge's
        //                  JarInJarDependencyLocator verbatim), where it is the `jij:` single-file root and
        //                  toFile() returns File(""). getSecureJar().getRootPath() is that jar's union view:
        //                  a walkable class tree, which ModJarCollector repacks.
        // Skip the runtime MC mod: it would shadow the mojmap symbol jar.
        val dropMc = RemapBundle.current() != null
        return ModList.get().modFiles
            .filterNot { mfi -> dropMc && mfi.mods.any { it.modId == "minecraft" } }
            .flatMap { mfi ->
                val modFile = mfi.file
                val viaContents = runCatching {
                    val c = modFile.javaClass.getMethod("getContents").invoke(modFile)
                    @Suppress("UNCHECKED_CAST")
                    (c.javaClass.getMethod("getContentRoots").invoke(c) as Collection<Path>).toList()
                }.getOrNull()
                // Empty counts as absent: a mod that contributes no content root would otherwise vanish from
                // the compile cp.
                val paths = viaContents?.takeIf { it.isNotEmpty() }
                    ?: listOfNotNull(
                        modFile.filePath.takeIf { it.fileSystem == FileSystems.getDefault() }
                            ?: secureJarRoot(modFile),
                    )
                val ids = mfi.mods.map { ModId(it.modId, it.version.toString()) }
                paths.map { ModCode(it, ids) }
            }
    }

    /** `getSecureJar().getRootPath()`, reflectively — FML 11 (26.1+) dropped getSecureJar(). */
    private fun secureJarRoot(modFile: Any): Path? = runCatching {
        val sj = modFile.javaClass.getMethod("getSecureJar").apply { isAccessible = true }.invoke(modFile)
        sj.javaClass.getMethod("getRootPath").apply { isAccessible = true }.invoke(sj) as Path
    }.getOrNull()

    // Defaulted, unlike fmlDist(): McpJson.instructions() reads this on every initialize, so a throw here fails the
    // handshake. RemapCache, the one caller that needs a real answer, never runs on a mojmap runtime.
    override val minecraftVersion: String
        get() = runCatching {
            // versionInfo() through 21.1, getVersionInfo() from 26.1: renamed when it moved onto the instance.
            val vi = fmlLoader("versionInfo") ?: fmlLoader("getVersionInfo") ?: return@runCatching "unknown"
            vi.javaClass.getMethod("mcVersion").invoke(vi) as String
        }.getOrDefault("unknown")

    // Native: ModList stays a singleton with an instance getModContainerById() across the whole NeoForge range
    // (same singleton isModLoaded() uses above). IModInfo.getVersion() is a maven ArtifactVersion; its toString()
    // is the version string. getOrNull(), not orElse("unknown"): IntelliJ's bundled JDK annotations mark orElse()'s
    // return @Nullable, and Kotlin drops the `!null -> !null` contract beside it — an IDE-only type mismatch.
    override val modVersion: String
        get() = ModList.get().getModContainerById(Constants.MOD_ID)
            .map { it.modInfo.version.toString() }
            .getOrNull() ?: "unknown"
}
