package dev.krasnokamen.loader.minecraft.mixin;

import dev.krasnokamen.agent.javaagent.VanillaFrameCapture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Pair each requested modded screenshot with its own frame's render inputs. */
@Mixin(GameRenderer.class)
abstract class AgentFrameCaptureMixin {
    @Inject(method = "extract", at = @At("HEAD"))
    private void krasnokamen$beginFrame(CallbackInfo callback) {
        VanillaFrameCapture.beginPlatformFrame();
    }

    @Inject(method = "extract", at = @At("RETURN"))
    private void krasnokamen$extractFrame(CallbackInfo callback) {
        VanillaFrameCapture.afterPlatformExtract(Minecraft.getInstance());
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void krasnokamen$captureFrame(CallbackInfo callback) {
        VanillaFrameCapture.afterRender(Minecraft.getInstance());
    }
}
