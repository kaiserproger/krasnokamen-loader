package dev.krasnokamen.agent.javaagent;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;

/** Native actions whose signatures changed after the retained 26.1.2 client. */
final class MinecraftActionAccess {
    private static final Access ACCESS = resolve(LocalPlayer.class, InteractionHand.class,
        SwingAnimation.class, ItemStack.class);

    private MinecraftActionAccess() {
    }

    static void swing(LocalPlayer player, InteractionHand hand) {
        try {
            ACCESS.swing().invokeExact((Object) player, (Object) hand);
        } catch (Throwable failure) {
            throw new IllegalStateException("swinging native player hand", failure);
        }
    }

    /** Refresh vanilla's raycast, then use its complete left-click path (including spears). */
    static boolean attack(Minecraft minecraft) {
        // handleKeybinds gates startAttack outside startAttack itself.
        if (minecraft.player.isUsingItem()) return false;
        try {
            Attack.PICK.invokeExact(minecraft, 1.0F);
            return (boolean) Attack.START.invokeExact(minecraft);
        } catch (Throwable failure) {
            throw new IllegalStateException("dispatching native attack input", failure);
        }
    }

    private static final class Attack {
        static final MethodHandle PICK;
        static final MethodHandle START;

        static {
            try {
                var lookup = MethodHandles.privateLookupIn(Minecraft.class, MethodHandles.lookup());
                PICK = lookup.findVirtual(Minecraft.class, "pick", MethodType.methodType(void.class, float.class));
                START = lookup.findVirtual(Minecraft.class, "startAttack", MethodType.methodType(boolean.class));
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("unsupported native attack input API", failure);
            }
        }
    }

    static ItemEntity drop(LocalPlayer player, ItemStack stack, boolean randomly) {
        try {
            return (ItemEntity) (Object) ACCESS.drop().invokeExact((Object) player, (Object) stack, randomly);
        } catch (Throwable failure) {
            throw new IllegalStateException("dropping native player stack", failure);
        }
    }

    static Access resolve(Class<?> player, Class<?> hand, Class<?> animation, Class<?> stack) {
        try {
            var lookup = MethodHandles.publicLookup();
            MethodHandle swing;
            try {
                // LocalPlayer's override also sends the native arm-animation packet.
                swing = lookup.unreflect(player.getMethod("swing", hand));
            } catch (NoSuchMethodException modern) {
                swing = MethodHandles.insertArguments(
                    lookup.unreflect(player.getMethod("swing", hand, animation, boolean.class)),
                    2, animation.getField("DEFAULT").get(null), true);
            }
            MethodHandle drop;
            try {
                drop = lookup.unreflect(player.getMethod("drop", stack, boolean.class));
            } catch (NoSuchMethodException modern) {
                Method predictedDrop = null;
                for (Method method : player.getMethods()) {
                    Class<?>[] parameters = method.getParameterTypes();
                    if (method.getName().equals("drop") && parameters.length == 3
                        && parameters[0] == stack && parameters[1] == boolean.class
                        && parameters[2].isEnum()) {
                        predictedDrop = method;
                        break;
                    }
                }
                if (predictedDrop == null) throw new NoSuchMethodException("predicted player drop");
                Object predicted = predictedDrop.getParameterTypes()[2].getField("PREDICTED").get(null);
                drop = MethodHandles.insertArguments(lookup.unreflect(predictedDrop), 3, predicted);
            }
            return new Access(swing.asType(MethodType.methodType(void.class, Object.class, Object.class)),
                drop.asType(MethodType.methodType(Object.class, Object.class, Object.class, boolean.class)));
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("unsupported native player action API: " + player.getName(), failure);
        }
    }

    /** Packet accessors changed names between retained and canonical clients. */
    static final class PredictionSequence {
        private static final MethodHandle USE_ITEM_ON = resolve(ServerboundUseItemOnPacket.class);
        private static final MethodHandle USE_ITEM = resolve(ServerboundUseItemPacket.class);

        private PredictionSequence() {
        }

        static int of(ServerboundUseItemOnPacket packet) {
            return invoke(USE_ITEM_ON, packet);
        }

        static int of(ServerboundUseItemPacket packet) {
            return invoke(USE_ITEM, packet);
        }

        private static int invoke(MethodHandle accessor, Object packet) {
            try {
                return (int) accessor.invokeExact(packet);
            } catch (Throwable failure) {
                throw new IllegalStateException("reading native prediction sequence from " + packet.getClass().getName(),
                    failure);
            }
        }

        private static MethodHandle resolve(Class<?> packet) {
            try {
                var lookup = MethodHandles.publicLookup();
                var signature = MethodType.methodType(int.class);
                MethodHandle accessor;
                try {
                    accessor = lookup.findVirtual(packet, "sequence", signature);
                } catch (NoSuchMethodException modern) {
                    accessor = lookup.findVirtual(packet, "getSequence", signature);
                }
                return accessor.asType(MethodType.methodType(int.class, Object.class));
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException(
                    "unsupported native prediction sequence API on " + packet.getName()
                        + ": expected sequence()I or getSequence()I", failure);
            }
        }
    }

    record Access(MethodHandle swing, MethodHandle drop) {
    }
}
