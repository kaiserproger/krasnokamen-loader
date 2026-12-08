package dev.krasnokamen.agent.javaagent;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;

import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static dev.krasnokamen.agent.javaagent.ScenarioClientState.requireInPlay;

/**
 * Key state changes and timed holds; mutable hold state belongs to the client
 * thread.
 */
final class MinecraftKeyInputs {
    private static Hold active;

    private MinecraftKeyInputs() {
    }

    static void pressInputs(List<String> inputs, int ticks) throws Exception {
        if (ticks <= 0 || ticks > 255) {
            throw new IllegalArgumentException("ticks must be 1..255");
        }
        MinecraftClientExecutor executor = new MinecraftClientExecutor();
        Hold hold = new Hold(inputs, ticks);
        try {
            executor.callOnClientThread(() -> {
                validateInputs(inputs);
                Minecraft minecraft = requireInPlay();
                if (active != null) {
                    throw new IllegalStateException("press_inputs " + inputs + ": another timed hold is active");
                }
                hold.minecraft = minecraft;
                hold.player = minecraft.player;
                hold.level = minecraft.level;
                hold.connection = minecraft.getConnection();
                active = hold;
                return null;
            });
            hold.finished.get(30, TimeUnit.SECONDS);
        } catch (Exception error) {
            if (error instanceof ExecutionException && error.getCause() instanceof Exception cause) {
                error = cause;
            }
            hold.cancellation = error;
            boolean interrupted = Thread.interrupted() || error instanceof InterruptedException;
            try {
                executor.callOnClientThread(() -> {
                    if (active == hold) {
                        hold.finish(hold.cancellation);
                    }
                    return null;
                });
            } catch (Exception cleanupError) {
                error.addSuppressed(cleanupError);
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            if (error instanceof TimeoutException) {
                throw new IllegalStateException(
                        "press_inputs " + inputs + ": client did not advance " + ticks + " ticks within 30 seconds",
                        error);
            }
            throw error;
        }
    }

    static void afterTick() {
        Hold hold = active;
        if (hold == null) {
            return;
        }
        try {
            if (hold.cancellation != null) {
                hold.finish(hold.cancellation);
                return;
            }
            Minecraft minecraft = requireInPlay();
            if (minecraft.player != hold.player || minecraft.level != hold.level
                    || minecraft.getConnection() != hold.connection) {
                throw new IllegalStateException("player, world or connection changed during the timed hold");
            }
            if (minecraft.player.getHealth() <= 0.0F) {
                throw new IllegalStateException("input interrupted because the player died");
            }
            if (!hold.started) {
                hold.startTick = minecraft.player.tickCount;
                hold.started = true;
                for (String input : hold.inputs) {
                    setInput(minecraft, input, true);
                }
            } else if (Integer.toUnsignedLong(minecraft.player.tickCount - hold.startTick) >= hold.ticks) {
                hold.finish(null);
            }
        } catch (Exception error) {
            hold.finish(
                    new IllegalStateException("press_inputs " + hold.inputs + " failed: " + error.getMessage(), error));
        }
    }

    private static final class Hold {
        private final List<String> inputs;
        private final int ticks;
        private final CompletableFuture<Void> finished = new CompletableFuture<>();
        private Minecraft minecraft;
        private LocalPlayer player;
        private ClientLevel level;
        private ClientPacketListener connection;
        private volatile Exception cancellation;
        private int startTick;
        private boolean started;

        private Hold(List<String> inputs, int ticks) {
            this.inputs = inputs;
            this.ticks = ticks;
        }

        private void finish(Exception failure) {
            active = null;
            if (started) {
                for (String input : inputs) {
                    try {
                        setInput(minecraft, input, false);
                    } catch (Exception error) {
                        if (failure == null) {
                            failure = new IllegalStateException(
                                    "press_inputs " + inputs + ": could not release " + input, error);
                        } else {
                            failure.addSuppressed(error);
                        }
                    }
                }
            }
            if (failure == null) {
                finished.complete(null);
            } else {
                finished.completeExceptionally(failure);
            }
        }
    }

    static void validateInputs(List<String> inputs) {
        for (String input : inputs) {
            if (input.startsWith("key.keyboard.")) {
                InputConstants.Key key = InputConstants.getKey(input);
                if (!MinecraftGuiAccess.isKeyboardType(key.getType().name()) || key.getValue() < 0
                        || !key.getName().equals(input)) {
                    throw new IllegalArgumentException("unsupported keyboard key: " + input);
                }
            } else {
                switch (input) {
                    case "forward", "back", "left", "right", "jump", "sneak",
                            "sprint", "attack", "use", "swap_offhand" ->
                        {
                        }
                    default -> throw new IllegalArgumentException("unsupported input key: " + input);
                }
            }
        }
    }

    static void setInput(Minecraft minecraft, String input, boolean down)
            throws ReflectiveOperationException {
        if (input.startsWith("key.keyboard.")) {
            InputConstants.Key key = InputConstants.getKey(input);
            if (!MinecraftGuiAccess.isKeyboardType(key.getType().name()) || key.getValue() < 0) {
                throw new IllegalArgumentException("unsupported keyboard key: " + input);
            }
            Method callback = KeyboardHandler.class.getDeclaredMethod(
                    "keyPress", long.class, int.class, KeyEvent.class);
            callback.setAccessible(true);
            callback.invoke(
                    minecraft.keyboardHandler,
                    minecraft.getWindow().handle(),
                    down ? InputConstants.PRESS : InputConstants.RELEASE,
                    new KeyEvent(key.getValue(), 0, 0));
            return;
        }
        switch (input) {
            case "forward" -> minecraft.options.keyUp.setDown(down);
            case "back" -> minecraft.options.keyDown.setDown(down);
            case "left" -> minecraft.options.keyLeft.setDown(down);
            case "right" -> minecraft.options.keyRight.setDown(down);
            case "jump" -> minecraft.options.keyJump.setDown(down);
            case "sneak" -> minecraft.options.keyShift.setDown(down);
            case "sprint" -> minecraft.options.keySprint.setDown(down);
            case "attack" -> minecraft.options.keyAttack.setDown(down);
            case "use" -> minecraft.options.keyUse.setDown(down);
            case "swap_offhand" -> {
                KeyMapping mapping = minecraft.options.keySwapOffhand;
                KeyMapping.set(mapping.getDefaultKey(), down);
                if (down) {
                    KeyMapping.click(mapping.getDefaultKey());
                }
            }
            default -> throw new IllegalArgumentException("unsupported input key: " + input);
        }
    }
}
