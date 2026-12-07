package dev.krasnokamen.agent.javaagent;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;

final class VanillaFrameCaptureTest {
    @TempDir
    Path directory;

    @Test
    void screenshotKeepsExtractedGaitWhenRenderStateIsClearedBeforeIoCompletion() throws Exception {
        Path path = directory.resolve("screenshots/frame.png");
        JsonArray captured = JsonParser.parseString(
                "[{\"entity_type\":\"minecraft:spider\",\"walk_position\":1.5,\"walk_speed\":0.4}]").getAsJsonArray();
        AtomicReference<JsonArray> liveState = new AtomicReference<>(captured);
        String previous = System.getProperty("krasnokamen.client.vanillaEvents");
        System.setProperty("krasnokamen.client.vanillaEvents", "true");
        try (var minecraft = mockStatic(Minecraft.class);
                var gui = mockStatic(MinecraftGuiAccess.class);
                var facade = mockStatic(MinecraftClientFacade.class, CALLS_REAL_METHODS);
                var capture = mockStatic(VanillaFrameCapture.class, invocation -> {
                    Object result = invocation.callRealMethod();
                    if (invocation.getMethod().getName().equals("request")) {
                        // Drive the real hooks before the command waits for asynchronous IO.
                        VanillaFrameCapture.afterExtract(null);
                        VanillaFrameCapture.afterRender(null);
                    }
                    return result;
                });
                var screenshot = mockStatic(Screenshot.class);
                var executors = mockConstruction(MinecraftClientExecutor.class,
                        (executor, context) -> doAnswer(call -> ((Callable<?>) call.getArgument(0)).call())
                                .when(executor).callOnClientThread(any()))) {
            facade.when(() -> MinecraftClientFacade.renderedGait(null)).thenAnswer(call -> liveState.get());
            screenshot.when(() -> Screenshot.grab(any(), anyString(), any(), anyInt(), any()))
                    .thenAnswer(call -> {
                        Files.write(path, new byte[] { 1 });
                        // Vanilla clears/reuses render state before the asynchronous PNG writer
                        // completes.
                        liveState.set(new JsonArray());
                        Consumer<Component> complete = call.getArgument(4);
                        complete.accept(null);
                        return null;
                    });
            assertEquals(path, new MinecraftClientFacade().screenshot(path));
            assertEquals(captured, JsonParser.parseString(Files.readString(
                    path.resolveSibling("frame.png.gait.json"))));
        } finally {
            if (previous == null)
                System.clearProperty("krasnokamen.client.vanillaEvents");
            else
                System.setProperty("krasnokamen.client.vanillaEvents", previous);
        }
    }

    @Test
    void cancelledPlatformReadbackCannotOverwriteTheNextCapture() throws Exception {
        Path path = directory.resolve("frame.png");
        Path witness = directory.resolve("frame.png.gait.json");
        var callback = new AtomicReference<Consumer<NativeImage>>();
        var staleImage = mock(NativeImage.class);
        var newImage = mock(NativeImage.class);
        doAnswer(call -> Files.writeString(path, "new frame")).when(newImage).writeToFile(path);
        JsonArray gait = JsonParser.parseString("[{\"entity_uuid\":\"guard\"}]").getAsJsonArray();
        try (var gui = mockStatic(MinecraftGuiAccess.class);
                var facade = mockStatic(MinecraftClientFacade.class);
                var screenshot = mockStatic(Screenshot.class)) {
            facade.when(() -> MinecraftClientFacade.renderedGait(null)).thenReturn(gait);
            screenshot.when(() -> Screenshot.takeScreenshot(any(), any())).thenAnswer(call -> {
                callback.set(call.getArgument(1));
                return null;
            });
            try (var cancelled = new VanillaFrameCapture.PlatformRequest()) {
                renderPlatformFrame();
            }
            var late = callback.get();
            try (var current = new VanillaFrameCapture.PlatformRequest()) {
                renderPlatformFrame();
                var currentReadback = callback.get();
                renderPlatformFrame();
                assertSame(currentReadback, callback.get());
                currentReadback.accept(newImage);
                assertThrows(IllegalStateException.class, VanillaFrameCapture.PlatformRequest::new);
                current.write(path);
                late.accept(staleImage);
                assertEquals("new frame", Files.readString(path));
                assertEquals(gait, JsonParser.parseString(Files.readString(witness)));
            }
            verify(staleImage).close();
            verify(newImage).close();
        }
    }

    @Test
    void failedPlatformPngWriteCannotLeaveAnOldWitnessForThePath() throws Exception {
        Path path = directory.resolve("frame.png");
        Path witness = directory.resolve("frame.png.gait.json");
        Files.writeString(path, "old frame");
        Files.writeString(witness, "[{\"entity_uuid\":\"old guard\"}]");
        var image = mock(NativeImage.class);
        doThrow(new IOException("PNG write refused")).when(image).writeToFile(path);
        try (var gui = mockStatic(MinecraftGuiAccess.class);
                var facade = mockStatic(MinecraftClientFacade.class);
                var screenshot = mockStatic(Screenshot.class);
                var current = new VanillaFrameCapture.PlatformRequest()) {
            facade.when(() -> MinecraftClientFacade.renderedGait(null)).thenReturn(new JsonArray());
            screenshot.when(() -> Screenshot.takeScreenshot(any(), any())).thenAnswer(call -> {
                call.<Consumer<NativeImage>>getArgument(1).accept(image);
                return null;
            });
            renderPlatformFrame();
            assertThrows(IOException.class, () -> current.write(path));
            assertEquals("old frame", Files.readString(path));
            assertFalse(Files.exists(witness));
        }
        verify(image).close();
    }

    private static void renderPlatformFrame() {
        VanillaFrameCapture.beginPlatformFrame();
        VanillaFrameCapture.afterPlatformExtract(null);
        VanillaFrameCapture.afterRender(null);
    }
}
