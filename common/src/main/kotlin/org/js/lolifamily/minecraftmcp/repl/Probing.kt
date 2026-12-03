package org.js.lolifamily.minecraftmcp.repl

/** [block]'s result, or null if it failed for any reason short of the JVM running out of something. */
internal inline fun <T> probing(block: () -> T): T? = try {
    block()
} catch (e: VirtualMachineError) {
    throw e
} catch (_: Throwable) {
    null
}
