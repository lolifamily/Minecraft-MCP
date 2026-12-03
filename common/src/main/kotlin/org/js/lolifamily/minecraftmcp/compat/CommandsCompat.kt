package org.js.lolifamily.minecraftmcp.compat

import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import org.js.lolifamily.minecraftmcp.Constants
import org.js.lolifamily.minecraftmcp.repl.Mappings
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * Cross-version seam for `Commands#performPrefixedCommand(CommandSourceStack, String)`.
 *
 * Renamed at 1.19 (`performCommand(CommandSourceStack, String)` -> `performPrefixedCommand(...)`) and its
 * return went `int` -> `void` at the 1.20.2 command-execution rewrite — both INSIDE the 1.18.2 node's
 * declared `[1.18.2, 1.20.5)`, so no single compiled call site spans it. Bind reflectively, discard the
 * return.
 *
 * Matched by parameter types, not name: name strings aren't reobf'd (so `"performPrefixedCommand"` stays
 * mojmap and misses on Fabric intermediary / Forge Mixed-SRG), while the parameter `Class` references are.
 * 1.18.2's pre-rename `performCommand` carries the identical signature, so one match spans the rename too. The
 * return type is excluded from the match — it is exactly what differs across the range.
 *
 * On vanilla the parameter types pick out one method. A hybrid server adds CraftBukkit's `dispatchServerCommand`
 * beside it, with the same ones, and that one drops `op`, `ban`, `stop` and the rest of a fixed list without running
 * them. So where more than one matches, the vanilla name decides, through [Mappings].
 */
object CommandsCompat {

    /** The vanilla names: 1.19+, then 1.18.2's. From 1.19 `performCommand` takes a `ParseResults`, which the
     *  parameter match already rules out. */
    private val NAMES = listOf("performPrefixedCommand", "performCommand")

    /** Every `Commands` method taking `(CommandSourceStack, String)`. Empty if this runtime has none, or if
     *  resolution failed to link. */
    private val candidates: List<Method> by lazy {
        try {
            val css = CommandSourceStack::class.java
            Commands::class.java.methods.filter {
                it.parameterCount == 2 &&
                    it.parameterTypes[0] == css &&
                    it.parameterTypes[1] == String::class.java
            }
        } catch (e: LinkageError) {
            Constants.LOG.warn("[compat] resolving Commands#performPrefixedCommand failed", e)
            emptyList()
        }
    }

    /** The candidate with the vanilla name, or null — logged. Read only once names resolve: before that every
     *  runtime name misses, and the lazy would keep the miss. */
    private val byName: Method? by lazy {
        val names = NAMES.flatMap { Mappings.current()?.mapMethodAll("net.minecraft.commands.Commands", it) ?: listOf(it) }
        candidates.singleOrNull { it.name in names }.also { found ->
            if (found == null) {
                Constants.LOG.warn(
                    "[compat] Commands methods {} all take (CommandSourceStack, String) and none is named {}",
                    candidates.map { it.name }, names,
                )
            }
        }
    }

    /** The one candidate; where a hybrid added more, the vanilla one — null until names resolve. */
    private fun method(): Method? = candidates.singleOrNull()
        ?: if (candidates.isEmpty() || !Mappings.namesResolvable()) null else byName

    /**
     * Invoke `performPrefixedCommand(source, command)` on [commands], discarding its version-dependent
     * return value. [command] is passed through as-is (the vanilla method tolerates a leading `/` either way).
     *
     * @return `true` if the vanilla method was found and invoked; `false` if it could not be located on this
     *         runtime (an unsupported Minecraft version, or a failure [candidates] or [byName] logged).
     */
    fun performPrefixedCommand(commands: Commands, source: CommandSourceStack, command: String): Boolean {
        val m = method() ?: return false
        try {
            m.invoke(commands, source, command) // Integer (<=1.20.1) or null (void)
        } catch (e: InvocationTargetException) {
            throw e.cause ?: e // surface the command's real throwable, like a direct invokevirtual would
        }
        return true
    }
}
