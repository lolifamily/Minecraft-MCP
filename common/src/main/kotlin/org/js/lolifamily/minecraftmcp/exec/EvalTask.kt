package org.js.lolifamily.minecraftmcp.exec

import org.js.lolifamily.minecraftmcp.Constants
import org.js.lolifamily.minecraftmcp.repl.EvalRender
import org.js.lolifamily.minecraftmcp.repl.ReplBridge
import org.js.lolifamily.minecraftmcp.repl.scope.McpScope
import org.js.lolifamily.minecraftmcp.security.AuthGate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger

/**
 * One eval scheduled on a lane. Compilation runs OFF the tick (pure computation) on the compiler thread
 * ([ReplBridge.COMPILER]); once compiled the task enters the lane and is EXECUTED ON THE TICK THREAD by the
 * pump — so the snippet runs with the real server/client/render thread identity (`ensureOnSameThread`
 * passes), not a surrogate thread.
 *
 * Cross-tick work is native Kotlin: a snippet whose value is an `iterator { ... yield() ... }` hands back an
 * [IterEval], and the pump advances that iterator one element per tick on the tick thread, so `yield()`
 * suspends the coroutine and resumes it on that same thread. `println` and whatever `yield` renders both
 * accumulate in `out`, which is returned when the iterator is exhausted.
 *
 * The result is an [Outcome] (text + isError), so every way an eval can end — clean finish, runtime
 * throw, compile failure, cancellation, reap — reports the right tools/call `isError` AND keeps whatever
 * was printed before it ended. Partial output is never dropped.
 *
 * Ending early is not cleaning up: a cross-tick body stopped mid-series still has its `finally` blocks ahead of it
 * ([needsUnwind]). The driver runs them through [unwind] — a tick lane after its live evals, a parallel worker
 * straight away.
 */
internal class EvalTask(
    private val code: String,
    /** Hands the compiled task to its driver. Runs on the compiler thread, so it must not block: every compile still
     *  queued waits behind it. */
    private val onCompiled: (EvalTask) -> Unit,
    /** The lane epoch this task was submitted against; if its heartbeat stopped for good while it was still
     *  compiling, it's reaped unrun. */
    val epoch: Long,
    /** Which lane's guard this eval's bytecode is woven against (baked in at compile), or `null` for no guard at
     *  all — the off-tick [ParallelLane], which has no watchdog. */
    private val guardLane: GuardLane?,
) {

    /** This eval's token, baked into its woven guard so only THIS eval's code answers to a kill. 1-based, which
     *  is what leaves 0 free as [TimeoutGuard]'s "nobody". */
    val id = SEQ.incrementAndGet()
    val future = CompletableFuture<Outcome>()

    @Volatile
    private var handle: Any? = null // compiled script (opaque)

    @Volatile
    private var started = false // has the first (execute) step run?

    @Volatile
    private var iterEval: IterEval? = null // set if the snippet returned a cross-tick iterator

    /** This eval's println sink, taken once at the end. Owned here, not inside the REPL host, so that BOTH
     *  shapes — single-tick and cross-tick — can still report partial output on a kill, cancel or timeout. */
    private val out = Capture()

    @Volatile
    private var finalResult: Outcome? = null

    @Volatile
    private var dead = false

    /** Compile off the tick, then enqueue. The pump does the rest, on the tick thread. */
    fun start() {
        ReplBridge.COMPILER.execute {
            // Named per eval: what the compiler logs carries no eval id of its own, only the thread's name.
            Thread.currentThread().name = "mcp-compile-$id"
            // This task owns the future until onCompiled hands it to a driver.
            try {
                handle = ReplBridge.compile(code, guardLane, id, future::isDone) // OFF-TICK: instrument+remap
                onCompiled(this) // now eligible to be executed on the tick
            } catch (t: Throwable) {
                // Full chain, not "$t": a compiler internal error names only itself at the top ("Exception while
                // generating code for: <IR dump>") and carries the actual fault two causes down. toString() drops
                // every cause and every frame, so the one line that identifies the bug never reaches the caller.
                // Deferred, as in fail(): an abandoned compile ends here too, its future already answered, so this
                // render never runs; and a render that throws reaches the caller rather than stranding it.
                future.complete(Outcome(true) { "eval failed to start:\n" + EvalRender.stack(t) })
            }
        }
    }

    /**
     * Advance one step, ON the tick thread (the pump calls this). The first call executes the snippet; if
     * it returned an iterator, each later call drives one element (resuming the coroutine on this thread),
     * with output going to `out` via `println`. @return true when finished.
     */
    fun pumpStep(): Boolean {
        if (dead) return true
        if (!started) {
            started = true
            val r = ReplBridge.execute(handle, code, out) // runs on THIS (tick) thread
            if (r is IterEval) { // cross-tick: drive one element per tick
                iterEval = r
                return false
            }
            finalResult = r as Outcome // single-tick: Outcome (normal / throw / compile-fail)
            return true
        }
        // Non-null once `started`: the first step returns true (ending the pump) unless it set this.
        val ie = checkNotNull(iterEval) { "pumpStep resumed with no iterator" }
        val it = ie.iterator
        if (it.hasNext()) {
            it.next() // resume on this thread; output -> out via println
            return false
        }
        // Iterator exhausted — or ended by the guard after a step threw. Either way return the accumulated
        // output, marked isError iff a step threw (the guard already appended the stack to out).
        finalResult = Outcome(ie.errored) { out.take().trim().ifEmpty { "(no output)" } }
        return true
    }

    /** Normal end, called by the driver once [pumpStep] reports done. A no-op after a [kill], [cancel],
     *  [fail] or [reportTimeout]: those complete the future directly and leave [finalResult] null. */
    fun finish() {
        finalResult?.let { future.complete(it) }
    }

    /** Reap: this eval's lane will never step it again. Stop driving and complete with a "killed" result —
     *  isError rather than silence, which would leak the blocked request — keeping whatever it had printed.
     *  Stops the eval by the same three mechanisms as [cancel]. */
    fun kill(reason: String) {
        if (future.isDone) return
        dead = true
        future.complete(Outcome(true) { withOutput("killed: $reason") })
    }

    /**
     * Client-initiated cancellation (`notifications/cancelled`). Completes the future now, not next tick, with
     * whatever the eval had printed, tagged `(cancelled)` and marked isError. Idempotent; a no-op if the eval
     * already finished.
     *
     * Three mechanisms stop the eval, and [kill] uses the same three:
     *  - completing [future] — the compile polls it ([start]): one still waiting its turn never starts, and
     *    one under way stops before its next phase. Polled, not interrupted: `PlainEngine.compile` says why.
     *  - `dead = true` — observed at the next [pumpStep] entry. Enough for the heartbeat lanes and for a
     *    cross-tick iterator between elements.
     *  - an interrupt, sent by [ParallelLane] when [future] completes — its worker can be blocked inside a single
     *    long step (I/O, sleep, park) whose `pumpStep` boundary never arrives; interrupt unblocks it. Heartbeat
     *    lanes send none: their tick thread must never be interrupted. `dead` is set before the interrupt, so
     *    the woken worker sees a dead task and unwinds. Not a hard kill: a step that swallows the interrupt or
     *    spins without ever blocking can't be stopped — the JVM offers no safe forcible stop.
     *
     * None of them runs the body's cleanup: that is [unwind], the driver's to call on its own thread.
     */
    fun cancel() {
        if (future.isDone) return
        dead = true
        future.complete(Outcome(true) { withOutput("(cancelled)") })
    }

    /** [cancel] for a caller that will never read the outcome — a client that hung up — sealing the output unread
     *  ([Capture.dispose]): left open, a writer that outlived the eval grows it for good. Seals even when the eval
     *  had already finished, since nobody reads that outcome either. */
    fun dispose() {
        cancel()
        out.dispose()
    }

    /** Whether this step already ended in a reported error — on a tripped frame, that the scriptguard's throw
     *  survived and the normal completion path owns the report. */
    val errored: Boolean get() = iterEval?.errored ?: (finalResult?.isError == true)

    /** The step threw and no inner guard owned it — in practice [EvalRender.stack] itself failing, since every
     *  script throw is answered before this. Completing the future is the whole job; the alternative is a caller
     *  blocked on it forever. So NOTHING here may throw: the render is deferred onto that caller, which unlike
     *  a tick thread has somewhere to put a second failure. Here rather than in the driver because `out` is
     *  private, and no ending may drop it. */
    fun fail(t: Throwable) {
        if (future.isDone) return
        dead = true
        future.complete(Outcome(true) { EvalRender.combine(out.take(), "eval step failed:\n" + EvalRender.stack(t)) })
    }

    /**
     * The scriptguard threw into the step that just ran and nothing reported it, so something swallowed it: the
     * run carried on past an interruption and whatever it produced means nothing. End the eval with the
     * watchdog's report, keeping what it had printed. Not always a swallow, though — a blocking call
     * (`Thread.sleep`, a lock, IO) gives the guard no point to fire at, so the step can return intact; that
     * value is dropped all the same, on purpose — handing it back is the one answer that leaves the caller
     * no way to learn the tick stood frozen for the whole step.
     *
     * [stepNanos] is how long this step itself ran. The budget is shared by every eval stepped in the tick, so
     * a small value means another eval spent it and this one merely happened to be running when it ran out.
     *
     * Tick thread only: [EvalRender.stack] reads the watchdog's frames off a thread-matched side channel.
     */
    fun reportTimeout(stepNanos: Long) {
        if (future.isDone) return
        dead = true
        // No more specific than this: Patches records no installing eval.
        val report = "script interrupted ${stepNanos / 1_000_000}ms into this step; handlers it installed that ran " +
            "inside the step may also have been hit:\n" +
            EvalRender.stack(TimeoutGuard.timeout)
        future.complete(Outcome(true) { EvalRender.combine(out.take(), report) })
    }

    /** Ended early with an [McpScope] body still suspended at a `yield`, so its `finally` blocks have not run (other
     *  builders: [IterEval.scope]). Driver's thread only — the body's state is the driver's, unsynchronized. */
    val needsUnwind: Boolean get() = dead && iterEval?.scope?.suspended == true

    /** Run a [needsUnwind] body's `finally` blocks, once, on the driver's thread: the body runs on whatever thread
     *  resumes it, so never from [cancel], whose caller is the HTTP thread. Skipped once authorization is gone — a
     *  revoke ends the snippet's code, cleanup included. A cleanup that throws is only logged (by class name,
     *  its toString() being snippet code too): the caller already has its answer. */
    fun unwind() {
        if (!needsUnwind) return
        val scope = iterEval?.scope ?: return
        iterEval = null
        if (!AuthGate.allowed) return
        try {
            scope.unwind()
        } catch (t: Throwable) {
            Constants.LOG.warn("[exec] eval {} cleanup threw ({})", id, t.javaClass.name)
        }
    }

    /** Captured output so far + a terminal `tail` marker, so a reap or cancel returns the same shape the
     *  normal-finish and mid-drive-throw paths do. Exactly one of those paths ever runs: the loser's deferred
     *  text supplier is never invoked, because completing an already-done future is a no-op. */
    private fun withOutput(tail: String): String {
        val captured = out.take().trim()
        return if (captured.isEmpty()) tail else "$captured\n$tail"
    }

    companion object {
        private val SEQ = AtomicInteger()
    }
}
