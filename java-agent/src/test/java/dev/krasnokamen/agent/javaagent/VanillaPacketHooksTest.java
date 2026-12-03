package dev.krasnokamen.agent.javaagent;

import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

final class VanillaPacketHooksTest {
    @Test
    void realPacketsKeepExactUseAndMiningTokensUntilTheirAppliedAck() throws Exception {
        var initial = ClientStateEvents.predictionJournal();
        int firstNew = initial.submissions().size();
        Integer previousAck = initial.appliedAckSequence();
        BlockPos pos = new BlockPos(3, 64, -7);
        BlockHitResult hit = new BlockHitResult(new Vec3(3.5, 65.0, -6.5), Direction.UP, pos, false);

        VanillaPacketHooks.beforeSend(new ServerboundSetCarriedItemPacket(2));
        VanillaPacketHooks.beforeSend(new ServerboundPlayerActionPacket(
            ServerboundPlayerActionPacket.Action.RELEASE_USE_ITEM, pos, Direction.UP, 999
        ));
        assertEquals(firstNew, ClientStateEvents.predictionJournal().submissions().size());
        assertEquals(previousAck, ClientStateEvents.predictionJournal().appliedAckSequence());

        VanillaPacketHooks.beforeSend(new ServerboundUseItemPacket(InteractionHand.MAIN_HAND, 699, 0.0f, 0.0f));
        VanillaPacketHooks.beforeSend(new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND, hit, 700));
        VanillaPacketHooks.beforeSend(new ServerboundPlayerActionPacket(
            ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, pos, Direction.UP, 701
        ));
        VanillaPacketHooks.beforeSend(new ServerboundPlayerActionPacket(
            ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK, pos, Direction.UP
        ));
        VanillaPacketHooks.beforeSend(new ServerboundPlayerActionPacket(
            ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK, pos, Direction.UP, 702
        ));
        VanillaPacketHooks.beforeSend(new ServerboundUseItemPacket(
            InteractionHand.OFF_HAND, 0x12345678, 0.0f, 0.0f
        ));
        VanillaPacketHooks.beforeSend(new ServerboundUseItemOnPacket(InteractionHand.OFF_HAND, hit, 0x23456789));

        var pendingJournal = ClientStateEvents.predictionJournal();
        assertSubmission(submission(pendingJournal, "USE_ITEM", 699), "USE_ITEM", 699, null);
        assertSubmission(submission(pendingJournal, "USE_ITEM_ON", 700), "USE_ITEM_ON", 700, null);
        assertSubmission(submission(pendingJournal, "START_DESTROY_BLOCK", 701), "START_DESTROY_BLOCK", 701, null);
        assertSubmission(submission(pendingJournal, "ABORT_DESTROY_BLOCK", 0), "ABORT_DESTROY_BLOCK", 0, null);
        assertSubmission(submission(pendingJournal, "STOP_DESTROY_BLOCK", 702), "STOP_DESTROY_BLOCK", 702, null);
        assertSubmission(submission(pendingJournal, "USE_ITEM", 0x12345678), "USE_ITEM", 0x12345678, null);
        assertSubmission(submission(pendingJournal, "USE_ITEM_ON", 0x23456789), "USE_ITEM_ON", 0x23456789, null);
        assertEquals(previousAck, pendingJournal.appliedAckSequence());
        var scenarioClient = new MinecraftScenarioClient(null);
        assertFalse(scenarioClient.waitForUseAcknowledgement(new ScenarioUseResult("PASS"), Duration.ZERO));
        assertFalse(scenarioClient.waitForUseAcknowledgement(
            new ScenarioUseResult("SUCCESS", submission(pendingJournal, "USE_ITEM_ON", 700)),
            Duration.ZERO
        ));

        JsonObject pendingObservation = new JsonObject();
        MinecraftClientObservation.addPredictionJournal(pendingObservation);
        JsonObject pendingUse = observationSubmission(pendingObservation, "USE_ITEM_ON", 700);
        assertEquals(700, pendingUse.get("submitted_sequence").getAsInt());
        assertFalse(pendingUse.has("applied_ack_sequence"));
        assertNotEquals(700, pendingObservation.has("block_ack_sequence")
            ? pendingObservation.get("block_ack_sequence").getAsInt() : -1);

        VanillaPacketHooks.afterPacket(new ClientboundBlockChangedAckPacket(701));

        var acknowledgedJournal = ClientStateEvents.predictionJournal();
        assertEquals(701, acknowledgedJournal.appliedAckSequence());
        assertSubmission(submission(acknowledgedJournal, "USE_ITEM", 699), "USE_ITEM", 699, 701);
        assertSubmission(submission(acknowledgedJournal, "USE_ITEM_ON", 700), "USE_ITEM_ON", 700, 701);
        assertSubmission(
            submission(acknowledgedJournal, "START_DESTROY_BLOCK", 701), "START_DESTROY_BLOCK", 701, 701
        );
        assertSubmission(submission(acknowledgedJournal, "ABORT_DESTROY_BLOCK", 0), "ABORT_DESTROY_BLOCK", 0, 701);
        assertSubmission(submission(acknowledgedJournal, "STOP_DESTROY_BLOCK", 702), "STOP_DESTROY_BLOCK", 702, null);
        assertTrue(scenarioClient.waitForUseAcknowledgement(
            new ScenarioUseResult("SUCCESS", submission(acknowledgedJournal, "USE_ITEM_ON", 700)),
            Duration.ZERO
        ));

        JsonObject observation = new JsonObject();
        MinecraftClientObservation.addPredictionJournal(observation);
        assertEquals(701, observation.get("block_ack_sequence").getAsInt());
        JsonObject use = observationSubmission(observation, "USE_ITEM_ON", 700);
        assertEquals("USE_ITEM_ON", use.get("action").getAsString());
        assertEquals(
            submission(acknowledgedJournal, "USE_ITEM_ON", 700).id(),
            use.get("submission_id").getAsLong()
        );
        assertEquals(700, use.get("submitted_sequence").getAsInt());
        assertEquals(701, use.get("applied_ack_sequence").getAsInt());
        JsonObject stop = observationSubmission(observation, "STOP_DESTROY_BLOCK", 702);
        assertEquals(702, stop.get("submitted_sequence").getAsInt());
        assertFalse(stop.has("applied_ack_sequence"));
    }

    @Test
    void preTickMarkerIsPresentOnlyDuringActualPreTickActions() {
        long beforePreTick = ClientStateEvents.predictionSubmissionVersion();
        ClientStateEvents.beginPreTickActions();
        try {
            ClientStateEvents.publishPredictionSubmission("START_DESTROY_BLOCK", 2_100_000);
        } finally {
            ClientStateEvents.endPreTickActions();
        }
        var during = ClientStateEvents.latestPredictionSubmission(beforePreTick, "START_DESTROY_BLOCK");
        assertTrue(during.preTick());

        long afterPreTick = ClientStateEvents.predictionSubmissionVersion();
        ClientStateEvents.publishPredictionSubmission("USE_ITEM_ON", 2_100_001);
        var after = ClientStateEvents.latestPredictionSubmission(afterPreTick, "USE_ITEM_ON");
        assertFalse(after.preTick());
    }

    @Test
    void predictionJournalIsBoundedAndReportsEveryEvictedSubmission() {
        var initial = ClientStateEvents.predictionJournal();
        int retained = initial.submissions().size();
        int additions = 300;

        for (int sequence = 2_000_000; sequence < 2_000_000 + additions; sequence++) {
            ClientStateEvents.publishPredictionSubmission("BOUND_TEST", sequence);
        }

        var journal = ClientStateEvents.predictionJournal();
        assertEquals(256, journal.submissions().size());
        assertEquals(
            initial.droppedSubmissions() + retained + additions - 256,
            journal.droppedSubmissions()
        );
        assertEquals(2_000_299, journal.submissions().getLast().submittedSequence());
    }

    private static ClientStateEvents.PredictionSubmission submission(
        ClientStateEvents.PredictionJournal journal,
        String action,
        int submittedSequence
    ) {
        return journal.submissions().stream()
            .filter(submission -> submission.action().equals(action) && submission.submittedSequence() == submittedSequence)
            .reduce((first, last) -> last)
            .orElseThrow(() -> new AssertionError("missing " + action + " token " + submittedSequence));
    }

    private static JsonObject observationSubmission(JsonObject observation, String action, int submittedSequence) {
        for (var element : observation.getAsJsonArray("prediction_journal")) {
            JsonObject submission = element.getAsJsonObject();
            if (submission.get("action").getAsString().equals(action)
                && submission.get("submitted_sequence").getAsInt() == submittedSequence) {
                return submission;
            }
        }
        throw new AssertionError("missing observed " + action + " token " + submittedSequence);
    }

    private static void assertSubmission(
        ClientStateEvents.PredictionSubmission submission,
        String action,
        int submittedSequence,
        Integer appliedAckSequence
    ) {
        assertEquals(action, submission.action());
        assertEquals(submittedSequence, submission.submittedSequence());
        assertEquals(appliedAckSequence, submission.appliedAckSequence());
    }
}
