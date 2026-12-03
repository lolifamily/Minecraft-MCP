package org.js.lolifamily.minecraftmcp.repl

import org.js.lolifamily.minecraftmcp.Constants
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.net.URLClassLoader

/**
 * Class lookup across the classloaders of a hybrid server (Silkard, Youer, ...), reached from
 * [MaskingClassLoader]'s snippet loader once nothing in the host has the name.
 *
 * Reflective throughout: common links only the JDK and Minecraft, while Bukkit either exists on the game loader at
 * runtime or does not exist at all. The reflective handles are resolved once; the plugin list never is — it is read
 * live per lookup, so enabling, disabling or reloading a plugin needs no invalidation.
 *
 * There are more loaders than plugins. Two shapes hang one off the side of a plugin loader, both CHILDREN of it, so
 * walking parents misses both: `libraryLoader` (the plugin's Maven `libraries:`, a field on the loader) and jar-in-jar
 * (a nested implementation jar extracted at startup, then fed downloaded dependencies at runtime — only the plugin
 * object holds it). [collectFieldLoaders] finds both by reading each field VALUE and asking which loader defined it.
 * Not the field TYPE: LuckPerms declares its bootstrap field as `LoaderBootstrap`, so a type-based search finds nothing.
 *
 * Only loaders the host cannot already reach belong here — this runs last, after masking, the game loader and its
 * parents have all missed. The scan subtracts that chain explicitly, because a plugin loader's `JavaPluginLoader` field
 * is defined by the server loader: left in, it drags the whole server classpath along behind it.
 */
internal object PluginBridge {

    /** Live view of the loaders behind the currently loaded plugins. */
    private fun interface Plugins {
        fun loaders(): List<ClassLoader>
    }

    /** The last [expand], keyed by the plugin loaders it was derived from. */
    private class Scan(val from: List<ClassLoader>, val all: List<ClassLoader>)

    private val plugins: Plugins? by lazy { detect() }

    @Volatile
    private var scan: Scan? = null

    /**
     * The class as one of those loaders DEFINES it, or `null` when none does — including the ordinary mod runtime, where
     * there are no plugins at all.
     *
     * `findResource` is the design: public on [URLClassLoader], searches that loader's own urls, does not delegate. It
     * buys three things at once.
     *  - It fits every shape here. Aiming at the plugin loaders' four-arg `loadClass(name, resolve, checkGlobal,
     *    checkLibraries)` would not: a jar-in-jar loader has no such method, and its plain `loadClass` delegates to the
     *    plugin loader, which answers for every OTHER plugin and makes Spigot log "not a depend or softdepend" against the
     *    wrong one. `findClass` is no way out either — inherited from `java.net.URLClassLoader`, so `setAccessible` throws
     *    `InaccessibleObjectException` without an `--add-opens`.
     *  - It makes `checkGlobal` moot instead of something to pass `false`: past the gate the name IS in this loader's
     *    urls, so `loadClass` hits locally before any global search.
     *  - ~0.5µs, so a miss — the common case — loads nothing.
     *
     * The identity check enforces what the gate promised. A plugin loader is parent-first, so a name the game loader also
     * has comes back as the game's copy — which the caller already tried and rejected.
     */
    fun load(name: String): Class<*>? {
        val p = plugins ?: return null
        val path = name.replace('.', '/') + ".class"
        for (loader in p.loaders()) {
            if (loader !is URLClassLoader) continue
            if (loader.findResource(path) == null) continue          // not this loader's to answer
            // A jar entry that cannot link here (missing transitive, bad bytecode) — try the next loader.
            val c = probing { loader.loadClass(name) } ?: continue
            if (c.classLoader === loader) return c
        }
        return null
    }

    /**
     * The same loaders [load] searches, for [PluginJarCollector]'s compile classpath. The two MUST agree: a name the
     * compiler resolves and the snippet loader then cannot find is a [NoClassDefFoundError], strictly worse than the
     * compile error it replaced.
     *
     * Loaders, not urls — a jar-in-jar loader keeps adding urls after startup, so a cached url list goes stale where a
     * cached loader does not.
     */
    fun loaders(): List<ClassLoader> = plugins?.loaders().orEmpty()

    /**
     * The class file behind [internalName], or `null` when no host loader holds it — asked in the order a snippet
     * resolves the class, so what this reads is what would load. `MC_LOADER` alone is not enough on a plugin host: it
     * is the server loader, the parent of everything plugin-side. Nor is `GAME_LOADER` a way past it: a Bukkit plugin
     * loader answers `getResource` from its own jar only, so it gives this mod's classes and neither of the others.
     */
    fun classFile(internalName: String): ByteArray? {
        val path = "$internalName.class"
        val stream = Constants.MC_LOADER.getResourceAsStream(path)
            ?: Constants.GAME_LOADER.getResourceAsStream(path)
            ?: loaders().firstNotNullOfOrNull { (it as? URLClassLoader)?.findResource(path) }
                ?.openConnection()?.apply { useCaches = false }?.getInputStream()
        return stream?.use { it.readAllBytes() }
    }

    /**
     * Bukkit's own `PluginManager` covers both plugin families: on Paper the legacy `SimplePluginManager` forwards
     * `getPlugins()` to the Paper implementation, whose list holds legacy and Paper plugins alike. `null` when the game
     * loader has no Bukkit, i.e. not a hybrid server.
     */
    private fun detect(): Plugins? {
        fun method(cls: String, name: String): Method = Class.forName(cls, false, Constants.GAME_LOADER).getMethod(name)
        val (getPluginManager, getPlugins) = probing {
            method("org.bukkit.Bukkit", "getPluginManager") to method("org.bukkit.plugin.PluginManager", "getPlugins")
        } ?: return null
        Constants.LOG.info("[mcp-repl/plugins] hybrid server detected — snippets can reach plugin classes")
        val host = generateSequence(Constants.GAME_LOADER) { it.parent }.toSet()
        return Plugins {
            val found = try {
                getPlugins.invoke(getPluginManager.invoke(null)) as Array<*>
            } catch (_: ReflectiveOperationException) {
                // No server yet: Bukkit.getPluginManager() NPEs until one is set, and reflection hands that back wrapped.
                // Plugins load long after the mods do, so an eval can legitimately land before there are any.
                return@Plugins emptyList()
            }
            // Outside the try: nothing past here is "not up yet", and answering it the same way would hide every plugin's
            // classes over one that cannot be scanned — see fieldsOf.
            val owners = found.mapNotNull { it?.javaClass?.classLoader }.distinct().filter { it !in host }
            expand(found, owners, host)
        }
    }

    /**
     * The plugin loaders plus whatever hangs off their side, cached against the plugin loaders themselves. `getPlugins()`
     * is cheap enough per lookup — that is what keeps the list live and invalidation-free — but the field scan is not.
     * Keying on the plugin loader list keeps both: enabling, disabling or reloading a plugin changes that list, misses
     * the cache and rescans on its own.
     *
     * Plugin loaders first, so a plugin's own jar outranks a library or nested-jar copy of the same name. Order only
     * decides genuine duplicates — the gate in [load] makes every other lookup exclusive.
     */
    private fun expand(found: Array<*>, owners: List<ClassLoader>, host: Set<ClassLoader>): List<ClassLoader> {
        scan?.takeIf { it.from == owners }?.let { return it.all }

        val all = LinkedHashSet(owners)
        for (plugin in found.filterNotNull()) {
            collectFieldLoaders(plugin, Any::class.java, all)                         // jar-in-jar
            plugin.javaClass.classLoader?.let { collectFieldLoaders(it, ClassLoader::class.java, all) }   // libraryLoader
        }
        all.removeAll(host)
        val out = all.toList()
        scan = Scan(owners, out)
        if (out.size > owners.size) {
            Constants.LOG.info(
                "[mcp-repl/plugins] {} plugin loader(s) + {} alongside (jar-in-jar, plugin libraries)",
                owners.size, out.size - owners.size,
            )
        }
        return out
    }

    /**
     * Every loader one field deep from [o]: per field, the loader that defined its value — or the value itself, when it
     * already is a loader.
     *
     * One field deep is the whole search, not a depth limit on a graph walk. Both shapes put their loader in a field of
     * the object that exists to hold it, and going deeper needs cycle detection and array/collection traversal for the
     * same answer: measured live, depth 1 reaches 151 objects and depth 10 reaches 134k, both finding exactly the same
     * loaders.
     *
     * Fields, not getters — a field read has no side effects, and this walks another plugin's internals. [stopAt] keeps
     * it inside classes that can be opened: `ClassLoader::class.java` for a loader, since `setAccessible` on
     * `java.lang.ClassLoader`'s own fields throws.
     */
    private fun collectFieldLoaders(o: Any, stopAt: Class<*>, out: MutableSet<ClassLoader>) {
        val classes = generateSequence<Class<*>>(o.javaClass) { it.superclass }.takeWhile { it != stopAt && it != Any::class.java }
        for (f in classes.flatMap { fieldsOf(it).asSequence() }) {
            if (f.type.isPrimitive) continue
            val v = fieldValue(f, o) ?: continue
            (v as? ClassLoader ?: v.javaClass.classLoader)?.let { out.add(it) }
        }
    }

    /**
     * [k]'s declared fields, or none when they cannot be listed. Listing resolves every field's type through [k]'s loader,
     * so one type that does not load takes the whole table — a soft dependency left uninstalled, or anything not yet
     * loaded once a disabled plugin's loader is closed — while the plugin itself runs on. [probing], not a `LinkageError`
     * catch: that closed loader throws [IllegalStateException], and a hybrid's class transformers anything at all.
     * Skipping costs only a loader held in one of those fields; every other class, and every other plugin, is still read.
     */
    private fun fieldsOf(k: Class<*>): Array<Field> {
        probing { k.declaredFields }?.let { return it }
        Constants.LOG.warn(
            "[mcp-repl/plugins] {} has a field type that does not load here — skipped; a loader held in its fields stays out of reach",
            k.name,
        )
        return emptyArray()
    }

    /** [f]'s value on [o], or null when it is closed, broken or unset. */
    private fun fieldValue(f: Field, o: Any): Any? = probing {
        f.isAccessible = true
        f.get(if (Modifier.isStatic(f.modifiers)) null else o)
    }
}
