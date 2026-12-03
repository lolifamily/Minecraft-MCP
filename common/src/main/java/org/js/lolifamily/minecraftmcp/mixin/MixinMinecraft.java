package org.js.lolifamily.minecraftmcp.mixin;

import net.minecraft.client.Minecraft;
import org.js.lolifamily.minecraftmcp.exec.Lanes;
import org.js.lolifamily.minecraftmcp.mcp.ClientCommandRunner;
import org.js.lolifamily.minecraftmcp.mcp.ScreenshotRunner;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Client + render lane heartbeats, as a mixin. A client mixin, so it is never applied on a dedicated server.
 *
 * <p>Each also runs the one client-thread hop whose contract it matches: {@code run_command target=client} in a
 * live game tick, {@code take_screenshot} in any rendered frame.
 *
 * <p>{@code priority = 1_000_000_000}: pump at {@code RETURN} (postfix) after other mods' RETURN injectors,
 * best-effort; see {@link MixinMinecraftServer} for the rationale and why not {@code Integer.MAX_VALUE}.
 */
@Mixin(value = Minecraft.class, priority = 1_000_000_000)
class MixinMinecraft {

    /**
     * Client logical tick (~20/s).
     *
     * <p>No {@code require = 0}: a missing target should fail the loader on a client.
     */
    @Inject(method = "tick()V", at = @At("RETURN"))
    private void mcpClientHeartbeat(CallbackInfo ci) {
        Lanes.CLIENT.pump(this);
        ClientCommandRunner.drain();   // only ever a live tick: world loads and disconnect teardowns render without one
    }

    /**
     * Render frame (framerate). {@code runTick(boolean)} is PRIVATE — Mixin injects it at the bytecode level
     * regardless of access. Required like the client tick: headless clients stub LWJGL, not the game loop, so
     * the method is there to hit on every runtime we support.
     */
    @Inject(method = "runTick(Z)V", at = @At("RETURN"))
    private void mcpRenderHeartbeat(boolean renderLevel, CallbackInfo ci) {
        Lanes.RENDER.pump(this);
        ScreenshotRunner.drain();   // ungated: every runTick is a frame vanilla's own screenshot key is handled in
    }
}
