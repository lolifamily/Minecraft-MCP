package org.js.lolifamily.minecraftmcp.mcp

import net.minecraft.commands.CommandSource
import net.minecraft.commands.CommandSourceStack
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.rcon.RconConsoleSource
import org.js.lolifamily.minecraftmcp.compat.CommandsCompat
import org.js.lolifamily.minecraftmcp.repl.Mappings
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

/**
 * Runs a Minecraft command on the server thread and captures its chat feedback, for the `run_command`
 * MCP tool. Vanilla mechanism throughout: a custom [CommandSource] collects the feedback the command would
 * normally print, attached to a server-level (OP) [CommandSourceStack], executed via
 * `Commands#performPrefixedCommand`.
 *
 * [CommandSource.acceptsSuccess] and `acceptsFailure` must both return `true`: `sendSuccess`/`sendFailure`
 * check them first and silently drop the message otherwise, so feedback would never reach the sink method
 * (`sendSystemMessage`, or `sendMessage` on 1.18.2). Returning true also bypasses the `sendCommandFeedback`
 * gamerule (our source decides, not the world).
 *
 * Every other [CommandSource] method goes to a real [RconConsoleSource] behind ours. A hybrid server is why: it adds
 * a method asking the source for its Bukkit sender, and a plugin command checks permissions on that sender and prints
 * to it. The RCON source's sender is an op, as the console is, and keeps what it is sent in the RCON buffer, which
 * [run] returns exactly as it stands.
 */
object CommandRunner {

    /** Prefix on every line THIS class inserts, as `ClientCommandRunner` does for the client path, so a reader
     *  (the LLM) can tell our notes from real command feedback, which is never prefixed. */
    private const val NOTE = "[mcp]"

    private const val NOT_FOUND = "$NOTE Commands#performPrefixedCommand not found on this runtime (unsupported Minecraft version?)"

    /** How long a batch a plugin took keeps collecting after it ran: a plugin may answer from its own thread
     *  (LuckPerms does). `PaperCommandRunner`'s window, for the same reason. */
    private const val CAPTURE_WINDOW_MS = 500L

    /** What a hybrid's added method returns: a call asking for one means a plugin took the command. */
    private const val BUKKIT_SENDER = "org.bukkit.command.CommandSender"

    /**
     * Schedule [command] on the server thread (commands touch game state and Brigadier asserts the server
     * thread) and block until its captured output arrives. Never throws — returns an explanatory string on
     * any failure.
     *
     * [command] may be multiple lines — executed in order like a `.mcfunction`: blank lines and `#` comments are
     * skipped, a failing line does NOT stop the rest. Single line -> just its feedback; multiple -> each line
     * echoed as `> cmd` above its output.
     *
     * @param serverObj the live `MinecraftServer` (from the server lane's handle)
     */
    fun run(serverObj: Any?, command: String): String {
        if (serverObj !is MinecraftServer) {
            return "$NOTE no live server (server lane not ready)"
        }
        // Asked here, next to execute(), not left to McpServer's lane gate: it guards the window between the
        // two. `stopped` is set BEFORE stopServer(), and past it execute() no longer queues — it runs the task
        // INLINE on the caller, i.e. this HTTP thread would parse and mutate the world while the server thread
        // is saving it. isRunning() is false from halt() onward, so it covers that whole window.
        if (!serverObj.isRunning) {
            return "$NOTE server is stopping"
        }
        val cmds = command.split("\r?\n".toRegex())
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        if (cmds.isEmpty()) return "$NOTE no command given"

        val f = CompletableFuture<List<Line>?>()
        try {
            serverObj.execute {
                try {
                    f.complete(capture(serverObj, cmds))
                } catch (t: Throwable) {
                    f.completeExceptionally(t)
                }
            }
        } catch (t: Throwable) {
            return "$NOTE failed to schedule on the server thread: $t"
        }
        // Untimed. The run loop can only exit after waitUntilNextTick(), which drains the queue on entry, so a
        // task queued while running is always run; past `stopped` execute() ran it inline above, before we got
        // here. `f` is local and never canceled, so get() raises no CancellationException.
        return try {
            val lines = f.get() ?: return NOT_FOUND
            // Here, not on the server thread: the wait costs the game nothing, and a plugin may need that thread.
            if (lines.any { it.console.reachedPlugins }) Thread.sleep(CAPTURE_WINDOW_MS)
            render(lines)
        } catch (e: ExecutionException) {
            "$NOTE threw on the server thread: ${e.cause ?: e}"
        } catch (_: InterruptedException) {
            // Unreachable — nothing interrupts an mcp-http thread (see McpServer's pool). Kept so [run]'s
            // never-throws contract holds literally.
            "$NOTE interrupted"
        }
    }

    /**
     * Runs ON the server thread. All lines run in this single task, so they share one tick snapshot. A line that
     * throws costs only itself, noted in its own output, as in `PaperCommandRunner`. Null where this runtime has no
     * method to run commands with.
     */
    private fun capture(server: MinecraftServer, cmds: List<String>): List<Line>? {
        // Reflection reports RUNTIME names (intermediary on Fabric, SRG on Forge) and string literals aren't
        // remapped, so translate each via the loaded Mappings (identity on a mojmap runtime). Without this none of
        // our branches match and every call goes on to the RCON source, which keeps the feedback but also echoes it
        // to the ops online. Feedback name differs: sendMessage (1.18.2) vs sendSystemMessage (1.19+). Keyed by
        // name with no descriptor, which needs the namespace to be injective: intermediary and SRG are. Spigot obf
        // is not, and never arrives — Paper overrides runCommands, and a hybrid remaps to its loader's.
        val map = Mappings.current()
        fun rt(mojmap: String): String = map?.mapMethod("net.minecraft.commands.CommandSource", mojmap) ?: mojmap
        val nFeedback = setOf(rt("sendSystemMessage"), rt("sendMessage"))
        val nAccepts = setOf(rt("acceptsSuccess"), rt("acceptsFailure"))
        val nInform = rt("shouldInformAdmins")

        val out = ArrayList<Line>()
        for (cmd in cmds) {
            val fb = ArrayList<Component>()
            val console = Console(server)
            // createCommandSourceStack() = server console source (permission level 4); withSource swaps only
            // the message sink, keeping that level. performPrefixedCommand tolerates a leading '/' and the
            // feedback messages are the output. Renamed and return-type-changed mid-range, so route through
            // CommandsCompat.
            val sink = feedbackSource(nFeedback, nAccepts, nInform, fb, console)
            val source: CommandSourceStack = server.createCommandSourceStack().withSource(sink)
            val failure = try {
                if (!CommandsCompat.performPrefixedCommand(server.commands, source, cmd)) return null
                null
            } catch (t: Throwable) {
                "$NOTE threw: $t"
            }
            // flatten to plain text (drop styling) for the LLM
            out += Line(cmd, fb.map { it.string }, console, failure)
        }
        return out
    }

    /** Each line's output: what our source collected, then the RCON buffer exactly as it stands, then the line's
     *  failure. Called once the window has passed, so a plugin's late answer is in. */
    private fun render(lines: List<Line>): String = lines.joinToString("\n") { l ->
        val out = (l.feedback + listOfNotNull(l.console.collected().ifEmpty { null }, l.failure))
            .joinToString("\n")
            .ifEmpty { "$NOTE no output" }
        if (lines.size > 1) "> ${l.cmd}\n$out" else out
    }

    /** A [CommandSource] proxy that appends every feedback Component to [sink]; the three name sets decide
     *  which reflected method is which on this runtime. Whatever else it is asked goes to [console]. */
    private fun feedbackSource(
        feedback: Set<String>,
        accepts: Set<String>,
        inform: String,
        sink: MutableList<Component>,
        console: Console,
    ): CommandSource = java.lang.reflect.Proxy.newProxyInstance(
        CommandSource::class.java.classLoader, arrayOf(CommandSource::class.java),
    ) { proxy, m, args ->
        when {
            // Object's hashCode/equals/toString reach the handler exactly like interface methods (see
            // Proxy's Javadoc), and the name sets below never name them — so they would fall through to the
            // console, which would answer for itself. Identity semantics: this sink IS its identity.
            m.declaringClass === Any::class.java -> when (m.name) {
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                else -> "mcp-feedback-source" // toString
            }
            m.name in feedback -> { (args?.getOrNull(0) as? Component)?.let(sink::add); null }
            m.name in accepts -> true   // must be true (see class doc)
            m.name == inform -> false
            else -> console.answer(m, args) // a hybrid's Bukkit sender, any newer CommandSource method, ...
        }
    } as CommandSource

    /** One command line's outcome. [console] may still be collecting a plugin's answer until [render] reads it. */
    private class Line(val cmd: String, val feedback: List<String>, val console: Console, val failure: String?)

    /**
     * The console behind our source: the server's remote console, which on a hybrid hands plugins a Bukkit sender
     * that keeps what they print. Built on first use — on a plain server a command rarely asks it anything. Its
     * fields are written on the server thread and read after [run]'s `get()`, which orders the two.
     */
    private class Console(private val server: MinecraftServer) {

        /** Set once something asked for a Bukkit sender: a plugin took the command, and may still be answering. */
        var reachedPlugins = false
            private set

        private var rcon: RconConsoleSource? = null

        @Suppress("SpreadOperator") // at most two arguments
        fun answer(m: Method, args: Array<out Any?>?): Any? {
            if (m.returnType.name == BUKKIT_SENDER) reachedPlugins = true
            val target = rcon ?: RconConsoleSource(server).also { rcon = it }
            return try {
                m.invoke(target, *args.orEmpty())
            } catch (e: InvocationTargetException) {
                throw e.cause ?: e // the console's own throwable, as if it had been called directly
            }
        }

        /** What reached the RCON buffer — a plugin's output, on a hybrid. */
        fun collected(): String = rcon?.commandResponse.orEmpty()
    }
}
