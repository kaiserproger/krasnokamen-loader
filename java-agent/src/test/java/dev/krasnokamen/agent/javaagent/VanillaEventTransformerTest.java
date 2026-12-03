package dev.krasnokamen.agent.javaagent;

import com.google.gson.JsonObject;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import static org.junit.jupiter.api.Assertions.*;

final class VanillaEventTransformerTest {
    private Map<String, Integer> hooks(String name) throws Exception {
        try (InputStream input = getClass().getClassLoader().getResourceAsStream(name + ".class")) {
            assertNotNull(input, name);
            byte[] output = new VanillaEventTransformer().transform(null, name, null, null, input.readAllBytes());
            assertNotNull(output, name);
            Map<String, Integer> calls = new HashMap<>();
            new ClassReader(output).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String method, String descriptor,
                                                 String signature, String[] exceptions) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(int opcode, String owner, String target,
                                                    String descriptor, boolean isInterface) {
                            if (owner.endsWith("/ClientStateEvents") || owner.endsWith("/VanillaPacketHooks")
                                || owner.endsWith("/MinecraftScenarioClient")) {
                                calls.merge(method + ":" + target, 1, Integer::sum);
                            }
                        }
                    };
                }
            }, 0);
            return calls;
        }
    }

    @Test
    void actualRuntimeHasNativeLifecycleAndPacketCompletionHooks() throws Exception {
        Map<String, Integer> minecraft = hooks("net/minecraft/client/Minecraft");
        Map<String, Integer> gui = hooks("net/minecraft/client/gui/Gui");
        assertTrue(minecraft.getOrDefault("setScreen:publishState", 0) + gui.getOrDefault("setScreen:publishState", 0) > 0);
        assertTrue(minecraft.getOrDefault("setOverlay:publishState", 0) + gui.getOrDefault("setOverlay:publishState", 0) > 0);
        assertTrue(minecraft.getOrDefault("tick:publishTick", 0) > 0);
        assertTrue(minecraft.getOrDefault("tick:runPreTickActions", 0) > 0);
        assertEquals(0, gui.getOrDefault("tick:publishTick", 0));
        assertTrue(minecraft.getOrDefault("setLevel:publishClientLevelBoundary", 0) > 0);
        assertTrue(minecraft.getOrDefault("clearClientLevel:publishClientLevelBoundary", 0) > 0);
        assertEquals(1, minecraft.getOrDefault("disconnect:publishClientLevelBoundary", 0));
        assertEquals(0, minecraft.getOrDefault("disconnectWithProgressScreen:publishClientLevelBoundary", 0));
        assertTrue(hooks("net/minecraft/network/PacketProcessor$ListenerAndPacket")
            .getOrDefault("handle:publishState", 0) > 0);
        Map<String, Integer> packets = hooks("net/minecraft/client/multiplayer/ClientPacketListener");
        assertTrue(packets.getOrDefault("handleTakeItemEntity:beforePacket", 0) > 0);
        assertTrue(packets.getOrDefault("handleTakeItemEntity:afterPacket", 0) > 0);
        assertTrue(packets.getOrDefault("handleSystemChat:afterPacket", 0) > 0);
        assertTrue(packets.getOrDefault("handleContainerContent:afterPacket", 0) > 0);
        assertTrue(packets.getOrDefault("handleBlockChangedAck:afterPacket", 0) > 0);
        assertTrue(hooks("net/minecraft/client/multiplayer/ClientCommonPacketListenerImpl")
            .getOrDefault("send:beforeSend", 0) > 0);
    }

    @Test
    void directPremainRunsAutomationBeforeTheRealVanillaTickBody() throws Exception {
        String name = "net/minecraft/client/Minecraft";
        try (InputStream input = getClass().getClassLoader().getResourceAsStream(name + ".class")) {
            assertNotNull(input, name);
            byte[] output = new VanillaEventTransformer().transform(null, name, null, null, input.readAllBytes());
            assertNotNull(output, name);
            List<String> calls = new ArrayList<>();
            new ClassReader(output).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String method, String descriptor,
                                                 String signature, String[] exceptions) {
                    if (!method.equals("tick") || !descriptor.equals("()V")) {
                        return null;
                    }
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(int opcode, String owner, String target,
                                                    String descriptor, boolean isInterface) {
                            calls.add(owner + "." + target);
                        }
                    };
                }
            }, 0);
            assertEquals(
                "dev/krasnokamen/agent/javaagent/MinecraftScenarioClient.runPreTickActions",
                calls.getFirst()
            );
            assertEquals("dev/krasnokamen/agent/javaagent/ClientStateEvents.publishTick", calls.getLast());
        }
    }

    @Test
    void transformedNativeCallbacksPublishActualStateAndTickEvents() throws Exception {
        Object gui = transformedInstance("net/minecraft/client/gui/Gui", "setScreen", "(Ljava/lang/Object;)V");
        long state = ClientStateEvents.version();
        gui.getClass().getMethod("setScreen", Object.class).invoke(gui, new Object[] {null});
        assertEquals(state + 1, ClientStateEvents.version());
        Object minecraft = transformedInstance("net/minecraft/client/Minecraft", "tick", "()V");
        long tick = ClientStateEvents.tickVersion();
        minecraft.getClass().getMethod("tick").invoke(minecraft);
        assertEquals(tick + 1, ClientStateEvents.tickVersion());
    }

    @Test
    void transformedServerDisconnectAndWrapperClearOldLevelExactlyOnce() throws Exception {
        ClientStateEvents.publishPredictionSubmission("USE_ITEM_ON", 900);
        ClientStateEvents.publishBlockChangeAck(900);
        long oldGeneration = ClientStateEvents.predictionJournal().levelGeneration();
        assertEquals(900, ClientStateEvents.predictionJournal().appliedAckSequence());

        Object minecraft = transformedDisconnectInstance();
        Class<?> screen = Class.forName(
            "net.minecraft.client.gui.screens.Screen", false, getClass().getClassLoader()
        );
        minecraft.getClass().getMethod("disconnect", screen, boolean.class)
            .invoke(minecraft, new Object[] {null, false});

        var disconnected = ClientStateEvents.predictionJournal();
        assertEquals(oldGeneration + 1, disconnected.levelGeneration());
        assertTrue(disconnected.submissions().isEmpty());
        assertEquals(null, disconnected.appliedAckSequence());
        assertEquals(null, disconnected.appliedAckLevelGeneration());
        JsonObject disconnectedObservation = new JsonObject();
        MinecraftClientObservation.addPredictionJournal(disconnectedObservation);
        assertEquals(0, disconnectedObservation.getAsJsonArray("prediction_journal").size());
        assertFalse(disconnectedObservation.has("block_ack_sequence"));

        long newCursor = ClientStateEvents.predictionSubmissionVersion();
        ClientStateEvents.publishPredictionSubmission("USE_ITEM_ON", 1);
        var newPrediction = ClientStateEvents.latestPredictionSubmission(newCursor, "USE_ITEM_ON");
        assertEquals(oldGeneration + 1, newPrediction.levelGeneration());
        assertEquals(null, newPrediction.appliedAckSequence());
        assertFalse(ClientStateEvents.awaitPredictionAcknowledgement(newPrediction.id(), Duration.ZERO));

        ClientStateEvents.publishBlockChangeAck(900);
        assertEquals(null, ClientStateEvents.predictionJournal().appliedAckSequence());
        assertFalse(ClientStateEvents.awaitPredictionAcknowledgement(newPrediction.id(), Duration.ZERO));
        ClientStateEvents.publishBlockChangeAck(1);
        assertTrue(ClientStateEvents.awaitPredictionAcknowledgement(newPrediction.id(), Duration.ZERO));
        assertEquals(1, ClientStateEvents.predictionJournal().appliedAckSequence());
        assertEquals(oldGeneration + 1, ClientStateEvents.predictionJournal().appliedAckLevelGeneration());

        ClientStateEvents.publishPredictionSubmission("USE_ITEM_ON", 700);
        ClientStateEvents.publishBlockChangeAck(700);
        long wrapperGeneration = ClientStateEvents.predictionJournal().levelGeneration();
        minecraft.getClass().getMethod("disconnectWithProgressScreen").invoke(minecraft);
        var wrapperDisconnected = ClientStateEvents.predictionJournal();
        assertEquals(wrapperGeneration + 1, wrapperDisconnected.levelGeneration());
        assertTrue(wrapperDisconnected.submissions().isEmpty());
        assertEquals(null, wrapperDisconnected.appliedAckSequence());
    }

    @Test
    void canonicalPremainFlagDoesNotDisableTheOnlyTickBridge() throws Exception {
        String previous = System.getProperty("krasnokamen.client.vanillaEvents");
        try {
            System.setProperty("krasnokamen.client.vanillaEvents", "true");
            assertTrue(hooks("net/minecraft/client/Minecraft").getOrDefault("tick:publishTick", 0) > 0);
        } finally {
            if (previous == null) System.clearProperty("krasnokamen.client.vanillaEvents");
            else System.setProperty("krasnokamen.client.vanillaEvents", previous);
        }
    }

    @Test
    void ignoresUnrelatedClasses() {
        assertNull(new VanillaEventTransformer().transform(null, "example/Other", null, null, new byte[0]));
    }

    private static Object transformedDisconnectInstance() throws Exception {
        String name = "net/minecraft/client/Minecraft";
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        visitConstructor(writer);

        MethodVisitor noArg = writer.visitMethod(
            Opcodes.ACC_PUBLIC, "disconnectWithProgressScreen", "()V", null, null
        );
        noArg.visitCode();
        noArg.visitVarInsn(Opcodes.ALOAD, 0);
        noArg.visitInsn(Opcodes.ICONST_1);
        noArg.visitMethodInsn(
            Opcodes.INVOKEVIRTUAL, name, "disconnectWithProgressScreen", "(Z)V", false
        );
        noArg.visitInsn(Opcodes.RETURN);
        noArg.visitMaxs(0, 0);
        noArg.visitEnd();

        MethodVisitor progress = writer.visitMethod(
            Opcodes.ACC_PUBLIC, "disconnectWithProgressScreen", "(Z)V", null, null
        );
        progress.visitCode();
        progress.visitVarInsn(Opcodes.ALOAD, 0);
        progress.visitInsn(Opcodes.ACONST_NULL);
        progress.visitInsn(Opcodes.ICONST_0);
        progress.visitVarInsn(Opcodes.ILOAD, 1);
        progress.visitMethodInsn(
            Opcodes.INVOKEVIRTUAL, name, "disconnect",
            "(Lnet/minecraft/client/gui/screens/Screen;ZZ)V", false
        );
        progress.visitInsn(Opcodes.RETURN);
        progress.visitMaxs(0, 0);
        progress.visitEnd();

        MethodVisitor serverPath = writer.visitMethod(
            Opcodes.ACC_PUBLIC, "disconnect", "(Lnet/minecraft/client/gui/screens/Screen;Z)V", null, null
        );
        serverPath.visitCode();
        serverPath.visitVarInsn(Opcodes.ALOAD, 0);
        serverPath.visitVarInsn(Opcodes.ALOAD, 1);
        serverPath.visitVarInsn(Opcodes.ILOAD, 2);
        serverPath.visitInsn(Opcodes.ICONST_1);
        serverPath.visitMethodInsn(
            Opcodes.INVOKEVIRTUAL, name, "disconnect",
            "(Lnet/minecraft/client/gui/screens/Screen;ZZ)V", false
        );
        serverPath.visitInsn(Opcodes.RETURN);
        serverPath.visitMaxs(0, 0);
        serverPath.visitEnd();

        MethodVisitor teardown = writer.visitMethod(
            Opcodes.ACC_PUBLIC, "disconnect", "(Lnet/minecraft/client/gui/screens/Screen;ZZ)V", null, null
        );
        teardown.visitCode();
        teardown.visitInsn(Opcodes.RETURN);
        teardown.visitMaxs(0, 0);
        teardown.visitEnd();

        writer.visitEnd();
        return instantiateTransformed(name, writer);
    }

    private static Object transformedInstance(String name, String method, String descriptor) throws Exception {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        visitConstructor(writer);
        MethodVisitor callback = writer.visitMethod(Opcodes.ACC_PUBLIC, method, descriptor, null, null);
        callback.visitCode();
        callback.visitInsn(Opcodes.RETURN);
        callback.visitMaxs(0, 0);
        callback.visitEnd();
        writer.visitEnd();
        return instantiateTransformed(name, writer);
    }

    private static void visitConstructor(ClassWriter writer) {
        MethodVisitor constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
    }

    private static Object instantiateTransformed(String name, ClassWriter writer) throws Exception {
        byte[] transformed = new VanillaEventTransformer().transform(null, name, null, null, writer.toByteArray());
        assertNotNull(transformed);
        class NativeCallbackLoader extends ClassLoader {
            NativeCallbackLoader() {
                super(VanillaEventTransformerTest.class.getClassLoader());
            }

            Class<?> define() {
                return defineClass(name.replace('/', '.'), transformed, 0, transformed.length);
            }
        }
        return new NativeCallbackLoader().define().getConstructor().newInstance();
    }
}
