package dev.krasnokamen.agent.javaagent;

import com.google.gson.JsonArray;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.renderer.entity.state.ZombieRenderState;
import net.minecraft.world.entity.monster.zombie.Zombie;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

/**
 * Client-thread render hooks service a pending screenshot without sampling
 * another frame.
 */
public final class VanillaFrameCapture {
    private static final AtomicReference<Request> PENDING = new AtomicReference<>();
    private static final IdentityHashMap<ZombieRenderState, Zombie> SHIELD_SUBJECTS = new IdentityHashMap<>();
    private static volatile boolean platformHooks;

    private record Request(CompletableFuture<?> completion, BiConsumer<Minecraft, JsonArray> readback,
            boolean releaseBeforeReadback) {
    }

    private record Frame(NativeImage image, JsonArray gait) {
    }

    private static Request extractingPlatformRequest;
    private static Request submittedPlatformRequest;
    private static Request extractedRequest;
    private static JsonArray extracted;

    private VanillaFrameCapture() {
    }

    public static void beginPlatformFrame() {
        platformHooks = true;
        Request request = PENDING.get();
        extractingPlatformRequest = request == submittedPlatformRequest ? null : request;
        if (request != submittedPlatformRequest) {
            submittedPlatformRequest = null;
        }
    }

    static boolean platformHooksAvailable() {
        return platformHooks;
    }

    public static void observeShieldPose(ZombieRenderState state, Zombie entity) {
        if (extractingPlatformRequest != null) {
            SHIELD_SUBJECTS.put(state, entity);
        }
    }

    static Zombie shieldSubject(Object renderState) {
        return SHIELD_SUBJECTS.get(renderState);
    }

    static CompletableFuture<JsonArray> request(Path directory, Path path) {
        CompletableFuture<JsonArray> completion = new CompletableFuture<>();
        Request request = reserve(completion,
                (minecraft, gait) -> Screenshot.grab(directory.toFile(), path.getFileName().toString(),
                        MinecraftGuiAccess.mainRenderTarget(minecraft), 1, message -> completion.complete(gait)),
                true);
        completion.whenComplete((ignored, error) -> PENDING.compareAndSet(request, null));
        return completion;
    }

    private static Request reserve(CompletableFuture<?> completion, BiConsumer<Minecraft, JsonArray> readback,
            boolean releaseBeforeReadback) {
        Request request = new Request(completion, readback, releaseBeforeReadback);
        if (!PENDING.compareAndSet(null, request)) {
            throw new IllegalStateException("screenshot already pending");
        }
        return request;
    }

    static final class PlatformRequest implements AutoCloseable {
        private final CompletableFuture<Frame> completion = new CompletableFuture<>();
        private final Request request = reserve(completion, this::readback, false);

        private void readback(Minecraft minecraft, JsonArray gait) {
            Screenshot.takeScreenshot(MinecraftGuiAccess.mainRenderTarget(minecraft), image -> {
                if (!completion.complete(new Frame(image, gait))) {
                    image.close();
                }
            });
        }

        Path write(Path path) throws IOException, InterruptedException {
            Frame frame = await(completion);
            Path witness = path.resolveSibling(path.getFileName() + ".gait.json");
            Files.deleteIfExists(witness);
            frame.image().writeToFile(path);
            Files.writeString(witness, frame.gait().toString());
            return path;
        }

        @Override
        public void close() {
            // Either claim the completed image or cancel before the callback transfers it.
            if (!completion.cancel(false)) {
                completion.thenAccept(frame -> frame.image().close());
            }
            PENDING.compareAndSet(request, null);
        }
    }

    static <T> T await(CompletableFuture<T> completion) throws InterruptedException {
        try {
            return completion.get(30, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            completion.cancel(false);
            Thread.currentThread().interrupt();
            throw error;
        } catch (ExecutionException error) {
            throw new IllegalStateException("screenshot capture failed", error.getCause());
        } catch (TimeoutException error) {
            completion.cancel(false);
            throw new IllegalStateException("screenshot did not finish within 30 seconds", error);
        }
    }

    public static void afterExtract(Minecraft minecraft) {
        extract(minecraft, PENDING.get());
    }

    public static void afterPlatformExtract(Minecraft minecraft) {
        Request request = extractingPlatformRequest;
        extractingPlatformRequest = null;
        extract(minecraft, request);
    }

    private static void extract(Minecraft minecraft, Request request) {
        extractedRequest = request;
        if (extractedRequest != null) {
            try {
                extracted = MinecraftClientFacade.renderedGait(minecraft);
            } catch (RuntimeException error) {
                extractedRequest.completion().completeExceptionally(error);
                extractedRequest = null;
                extracted = null;
            } finally {
                SHIELD_SUBJECTS.clear();
            }
        }
    }

    public static void afterRender(Minecraft minecraft) {
        Request request = extractedRequest;
        extractedRequest = null;
        if (request == null)
            return;
        JsonArray gait = extracted;
        extracted = null;
        if (request.releaseBeforeReadback()
                ? !PENDING.compareAndSet(request, null)
                : PENDING.get() != request)
            return;
        if (gait == null) {
            request.completion().completeExceptionally(new IllegalStateException("missing frame extraction"));
            return;
        }
        if (!request.releaseBeforeReadback()) {
            submittedPlatformRequest = request;
        }
        try {
            request.readback().accept(minecraft, gait);
        } catch (RuntimeException error) {
            request.completion().completeExceptionally(error);
        }
    }
}
