package org.js.lolifamily.minecraftmcp.platform

import net.minecraftforge.fml.loading.FMLLoader
import net.minecraftforge.fml.loading.FMLPaths
import net.minecraftforge.forgespi.language.IModFileInfo
import org.js.lolifamily.minecraftmcp.Constants
import org.js.lolifamily.minecraftmcp.platform.services.IPlatformHelper
import org.js.lolifamily.minecraftmcp.platform.services.ModCode
import org.js.lolifamily.minecraftmcp.platform.services.ModId
import org.js.lolifamily.minecraftmcp.repl.RemapBundle
import java.lang.reflect.Modifier
import java.nio.file.FileSystems
import java.nio.file.Path

class ForgePlatformHelper : IPlatformHelper {

    /** Literal brand: FML publishes none this early. */
    override val platformId: String
        get() = "Forge/" + FMLLoader.versionInfo().forgeVersion()

    override fun isModLoaded(modId: String): Boolean = modList("isLoaded", modId) as Boolean

    /**
     * ModList's [name], called on what owns it: forge 64.x (26.1+) turned ModList into an all-static utility and dropped
     * the get() singleton, <=1.21 is ModList.get().<name>. Told apart by the method's own modifier rather than by trying
     * the static shape and catching: that could not tell the wrong shape from a real failure in the right one, and on
     * 64.x answered the second with get()'s NoSuchMethodException.
     */
    @Suppress("SpreadOperator") // at most one argument
    private fun modList(name: String, vararg args: String): Any? {
        val ml = Class.forName("net.minecraftforge.fml.ModList")
        val m = ml.getMethod(name, *Array(args.size) { String::class.java })
        return m.invoke(if (Modifier.isStatic(m.modifiers)) null else ml.getMethod("get").invoke(null), *args)
    }

    override val isDedicatedServer: Boolean
        get() = FMLLoader.getDist().isDedicatedServer

    // Not reflective, unlike the ModList calls below: FMLPaths kept its static shape across the 26.1 rework
    // (verified against the fmlloader sources at tag 26.1.2), so both calls span the whole supported range.
    override val gameDir: Path
        get() = FMLPaths.GAMEDIR.get()

    override val configPath: Path
        get() = FMLPaths.CONFIGDIR.get().resolve("${Constants.MOD_ID}.json")

    // Unguarded: ModJarCollector, the one caller, logs a failure with its cause, then carries on without this list.
    // Caught here instead, the only trace left would be a smaller mod count.
    override fun modCodePaths(): List<ModCode> {
        // getModFiles() is static on 64.x, instance on <=1.21, so that one call is reflective. The
        // getFile()->getFilePath() tail is compile-visible (forgespi) and unchanged across the whole range.
        val modFiles = modList("getModFiles") as List<*>
        // Skip the runtime MC mod: its srg members would shadow the mojmap symbol jar.
        val dropMc = RemapBundle.current() != null
        return modFiles.mapNotNull { mfi ->
            (mfi as? IModFileInfo)?.let { info ->
                if (dropMc && info.mods.any { it.modId == "minecraft" }) return@mapNotNull null
                // filePath is the real jar for a mods-folder mod, but a jar-in-jar mod's is the `jij:` root:
                // a SINGLE-FILE view of the nested jar, and its toFile() returns File("") (exists() == true,
                // being the cwd). getSecureJar().getRootPath() is that same jar's union view — a walkable
                // class tree, which ModJarCollector repacks.
                val path = runCatching { info.file.filePath }.getOrNull()
                    ?.takeIf { it.fileSystem == FileSystems.getDefault() }
                    ?: secureJarRoot(info.file) ?: return@mapNotNull null
                ModCode(path, info.mods.map { ModId(it.modId, it.version.toString()) })
            }
        }
    }

    /** `getSecureJar().getRootPath()`, reflectively — forge 64.x (26.1+) dropped getSecureJar(). */
    private fun secureJarRoot(modFile: Any): Path? = runCatching {
        val sj = modFile.javaClass.getMethod("getSecureJar").apply { isAccessible = true }.invoke(modFile)
        sj.javaClass.getMethod("getRootPath").apply { isAccessible = true }.invoke(sj) as Path
    }.getOrNull()

    override val minecraftVersion: String
        get() = FMLLoader.versionInfo().mcVersion()

    // Same ModList static-vs-singleton split as isModLoaded. The ModContainer->IModInfo->ArtifactVersion tail is
    // invoked reflectively too; its toString() is the version string.
    override val modVersion: String
        get() = runCatching {
            val opt = modList("getModContainerById", Constants.MOD_ID) as java.util.Optional<*>
            val container = opt.orElse(null) ?: return@runCatching "unknown"
            val info = container.javaClass.getMethod("getModInfo").invoke(container)
            info.javaClass.getMethod("getVersion").invoke(info).toString()
        }.getOrDefault("unknown")
}
