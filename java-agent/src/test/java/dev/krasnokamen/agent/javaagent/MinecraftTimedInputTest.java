package dev.krasnokamen.agent.javaagent;

import net.minecraft.SharedConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

final class MinecraftTimedInputTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void nativeKeyHoldEndsAtTheRequestedCompletedTickDespiteMcpBacklog() throws Exception {
        for (int ticks : new int[] {45, 1, 255}) {
            Minecraft minecraft = mock(Minecraft.class);
            minecraft.player = mock(LocalPlayer.class);
            minecraft.player.tickCount = 100;
            minecraft.level = mock(ClientLevel.class);
            minecraft.gameMode = mock(MultiPlayerGameMode.class);
            when(minecraft.getConnection()).thenReturn(mock(ClientPacketListener.class));
            when(minecraft.player.getHealth()).thenReturn(20.0F);
            Options options = mock(Options.class);
            KeyMapping use = mock(KeyMapping.class);
            var optionsField = Minecraft.class.getField("options");
            optionsField.setAccessible(true);
            optionsField.set(minecraft, options);
            var useField = Options.class.getField("keyUse");
            useField.setAccessible(true);
            useField.set(options, use);

            AtomicBoolean down = new AtomicBoolean();
            AtomicInteger pressedAt = new AtomicInteger(-1);
            AtomicInteger releasedAt = new AtomicInteger(-1);
            CountDownLatch registered = new CountDownLatch(1);
            CountDownLatch pressed = new CountDownLatch(1);
            CountDownLatch releaseMcpBacklog = new CountDownLatch(1);
            CompletableFuture<Void> response = new CompletableFuture<>();
            doAnswer(invocation -> {
                boolean value = invocation.getArgument(0);
                down.set(value);
                if (value) {
                    pressedAt.set(minecraft.player.tickCount);
                    pressed.countDown();
                } else {
                    releasedAt.set(minecraft.player.tickCount);
                }
                return null;
            }).when(use).setDown(anyBoolean());

            try (var nativeClient = mockStatic(Minecraft.class)) {
                nativeClient.when(Minecraft::getInstance).thenReturn(minecraft);
                Thread request = Thread.ofVirtual().start(() -> {
                    try (var actorClient = mockStatic(Minecraft.class);
                         var executors = mockConstruction(MinecraftClientExecutor.class, (executor, context) -> {
                             when(executor.callOnClientThread(any())).thenAnswer(invocation -> {
                                 // A busy MCP dispatcher must not extend an already pressed native key.
                                 if (down.get()) {
                                     assertTrue(releaseMcpBacklog.await(5, TimeUnit.SECONDS),
                                         "test did not release the MCP dispatcher");
                                 }
                                 Object value = ((Callable<?>) invocation.getArgument(0)).call();
                                 registered.countDown();
                                 return value;
                             });
                         })) {
                        actorClient.when(Minecraft::getInstance).thenReturn(minecraft);
                        new MinecraftClientFacade().pressInputs(List.of("use"), ticks);
                        response.complete(null);
                    } catch (Throwable error) {
                        response.completeExceptionally(error);
                    }
                });
                try {
                    assertTrue(registered.await(5, TimeUnit.SECONDS), "input request did not reach the client");
                    minecraft.player.tickCount += 1;
                    ClientStateEvents.publishTick();
                    assertTrue(pressed.await(5, TimeUnit.SECONDS), "native use mapping was never pressed");
                    assertTrue(down.get(), "native use mapping did not stay down");
                    int target = pressedAt.get() + ticks;
                    while (minecraft.player.tickCount < target) {
                        minecraft.player.tickCount += 1;
                        ClientStateEvents.publishTick();
                        if (minecraft.player.tickCount < target) {
                            assertTrue(down.get(), "native use mapping was released before its final tick");
                        }
                    }
                    assertFalse(down.get(), "native use mapping is still down after " + ticks + " completed ticks");
                    assertEquals(ticks, releasedAt.get() - pressedAt.get(), "native key-active tick span");
                    response.get(5, TimeUnit.SECONDS);
                    assertFalse(down.get(), "MCP completed before releasing the native use mapping");
                } finally {
                    releaseMcpBacklog.countDown();
                    if (!response.isDone()) {
                        request.interrupt();
                    }
                    request.join(5_000);
                    assertFalse(request.isAlive(), "input request did not terminate during cleanup");
                }
            }
        }
    }
}
