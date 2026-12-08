package dev.krasnokamen.agent.javaagent;

import net.minecraft.resources.Identifier;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

public final class ClientStateEvents {
    private static final int MAX_ITEM_TAKEN_EVENTS = 64;
    private static final int MAX_PREDICTION_SUBMISSIONS = 256;
    private static final int MAX_SYSTEM_CHAT_RECEIPTS = 4096;
    private static final ArrayDeque<TrackedPrediction> PREDICTION_SUBMISSIONS = new ArrayDeque<>();
    private static final ArrayDeque<String> SYSTEM_CHAT_RECEIPTS = new ArrayDeque<>();
    private static final ThreadLocal<Boolean> PRE_TICK_ACTIONS = new ThreadLocal<>();
    private static long droppedPredictionSubmissions;
    private static long predictionSubmissionVersion;
    private static long clientLevelGeneration;
    private static int currentPredictionSequence;
    private static long droppedSystemChatReceipts;
    private static final Identifier SHIELD_BLOCK_SOUND = Identifier.parse("minecraft:item.shield.block");
    private static final ReentrantLock LOCK = new ReentrantLock();
    private static final Condition STATE_CHANGED = LOCK.newCondition();
    private static final Condition TICK_CHANGED = LOCK.newCondition();
    private static final Condition TICK_OR_STATE_CHANGED = LOCK.newCondition();
    private static final Condition HEALTH_CHANGED = LOCK.newCondition();
    private static final Condition SERVER_TIME_CHANGED = LOCK.newCondition();
    private static final Condition BLOCK_CHANGE_ACKED = LOCK.newCondition();
    private static final Condition CONTAINER_PACKET_APPLIED = LOCK.newCondition();
    private static final Map<ScenarioItemDropIdentity, Integer> ITEM_TAKEN_BY = new LinkedHashMap<>();
    private static long stateVersion;
    private static long tickVersion;
    private static long healthVersion;
    private static long shieldBlockVersion;
    private static long serverTimeVersion;
    private static long containerPacketVersion;
    private static long serverGameTime = Long.MIN_VALUE;
    private static Integer appliedBlockAckSequence;
    private static Long appliedBlockAckLevelGeneration;

    private static final class TrackedPrediction {
        private final long id;
        private final long levelGeneration;
        private final String action;
        private final int submittedSequence;
        private final boolean preTick;
        private Integer appliedAckSequence;

        private TrackedPrediction(long id, long levelGeneration, String action, int submittedSequence, boolean preTick) {
            this.id = id;
            this.levelGeneration = levelGeneration;
            this.action = action;
            this.submittedSequence = submittedSequence;
            this.preTick = preTick;
        }
    }

    public record PredictionSubmission(
        long id,
        long levelGeneration,
        String action,
        int submittedSequence,
        boolean preTick,
        Integer appliedAckSequence
    ) {
    }

    public record PredictionJournal(
        List<PredictionSubmission> submissions,
        long levelGeneration,
        Integer appliedAckSequence,
        Long appliedAckLevelGeneration,
        long droppedSubmissions
    ) {
    }

    private ClientStateEvents() {
    }

    public static long version() {
        LOCK.lock();
        try {
            return stateVersion;
        } finally {
            LOCK.unlock();
        }
    }

    public static long tickVersion() {
        LOCK.lock();
        try {
            return tickVersion;
        } finally {
            LOCK.unlock();
        }
    }

    public static long healthVersion() {
        LOCK.lock();
        try {
            return healthVersion;
        } finally {
            LOCK.unlock();
        }
    }

    public static long shieldBlockVersion() {
        LOCK.lock();
        try {
            return shieldBlockVersion;
        } finally {
            LOCK.unlock();
        }
    }

    public static long serverTimeVersion() {
        LOCK.lock();
        try {
            return serverTimeVersion;
        } finally {
            LOCK.unlock();
        }
    }

    public static long predictionSubmissionVersion() {
        LOCK.lock();
        try {
            return predictionSubmissionVersion;
        } finally {
            LOCK.unlock();
        }
    }

    public static PredictionJournal predictionJournal() {
        LOCK.lock();
        try {
            List<PredictionSubmission> submissions = new ArrayList<>(PREDICTION_SUBMISSIONS.size());
            for (TrackedPrediction prediction : PREDICTION_SUBMISSIONS) {
                submissions.add(new PredictionSubmission(
                    prediction.id,
                    prediction.levelGeneration,
                    prediction.action,
                    prediction.submittedSequence,
                    prediction.preTick,
                    prediction.appliedAckSequence
                ));
            }
            return new PredictionJournal(
                List.copyOf(submissions),
                clientLevelGeneration,
                appliedBlockAckSequence,
                appliedBlockAckLevelGeneration,
                droppedPredictionSubmissions
            );
        } finally {
            LOCK.unlock();
        }
    }

    public static PredictionSubmission latestPredictionSubmission(long observedVersion, String action) {
        LOCK.lock();
        try {
            var iterator = PREDICTION_SUBMISSIONS.descendingIterator();
            while (iterator.hasNext()) {
                TrackedPrediction prediction = iterator.next();
                if (prediction.id <= observedVersion) {
                    return null;
                }
                if (prediction.action.equals(action)) {
                    return new PredictionSubmission(
                        prediction.id,
                        prediction.levelGeneration,
                        prediction.action,
                        prediction.submittedSequence,
                        prediction.preTick,
                        prediction.appliedAckSequence
                    );
                }
            }
            return null;
        } finally {
            LOCK.unlock();
        }
    }

    public static long containerPacketVersion() {
        LOCK.lock();
        try {
            return containerPacketVersion;
        } finally {
            LOCK.unlock();
        }
    }

    public static long serverGameTime() {
        LOCK.lock();
        try {
            return serverGameTime;
        } finally {
            LOCK.unlock();
        }
    }

    /** Exact applied SystemChat packet receipts, independent of GUI history edits. */
    public static void publishSystemChat(String message) {
        java.util.Objects.requireNonNull(message);
        LOCK.lock();
        try {
            if (SYSTEM_CHAT_RECEIPTS.size() == MAX_SYSTEM_CHAT_RECEIPTS) {
                SYSTEM_CHAT_RECEIPTS.removeFirst();
                droppedSystemChatReceipts += 1;
            }
            SYSTEM_CHAT_RECEIPTS.addLast(message);
            stateVersion += 1;
            STATE_CHANGED.signalAll();
            TICK_OR_STATE_CHANGED.signalAll();
        } finally {
            LOCK.unlock();
        }
    }

    public static SystemChatSnapshot systemChatSnapshot() {
        LOCK.lock();
        try {
            return new SystemChatSnapshot(List.copyOf(SYSTEM_CHAT_RECEIPTS), droppedSystemChatReceipts);
        } finally {
            LOCK.unlock();
        }
    }

    public record SystemChatSnapshot(List<String> messages, long dropped) {
    }

    public static void publishState() {
        LOCK.lock();
        try {
            stateVersion += 1;
            STATE_CHANGED.signalAll();
            TICK_OR_STATE_CHANGED.signalAll();
        } finally {
            LOCK.unlock();
        }
    }

    public static void publishClientLevelBoundary() {
        LOCK.lock();
        try {
            clientLevelGeneration += 1;
            currentPredictionSequence = 0;
            PREDICTION_SUBMISSIONS.clear();
            appliedBlockAckSequence = null;
            appliedBlockAckLevelGeneration = null;
            stateVersion += 1;
            STATE_CHANGED.signalAll();
            TICK_OR_STATE_CHANGED.signalAll();
            BLOCK_CHANGE_ACKED.signalAll();
        } finally {
            LOCK.unlock();
        }
    }

    public static void beginPreTickActions() {
        PRE_TICK_ACTIONS.set(Boolean.TRUE);
    }

    public static void endPreTickActions() {
        PRE_TICK_ACTIONS.remove();
    }

    public static void publishTick() {
        MinecraftKeyInputs.afterTick();
        LOCK.lock();
        try {
            tickVersion += 1;
            TICK_CHANGED.signalAll();
            TICK_OR_STATE_CHANGED.signalAll();
        } finally {
            LOCK.unlock();
        }
    }

    public static void publishHealth() {
        LOCK.lock();
        try {
            healthVersion += 1;
            HEALTH_CHANGED.signalAll();
        } finally {
            LOCK.unlock();
        }
    }

    public static void publishEntitySound(int entityId, int playerEntityId, Identifier sound) {
        if (entityId != playerEntityId || !SHIELD_BLOCK_SOUND.equals(sound)) {
            return;
        }
        LOCK.lock();
        try {
            shieldBlockVersion += 1;
            stateVersion += 1;
            STATE_CHANGED.signalAll();
            TICK_OR_STATE_CHANGED.signalAll();
        } finally {
            LOCK.unlock();
        }
    }

    public static void publishServerTime(long gameTime) {
        LOCK.lock();
        try {
            serverGameTime = gameTime;
            serverTimeVersion += 1;
            SERVER_TIME_CHANGED.signalAll();
        } finally {
            LOCK.unlock();
        }
    }

    public static void publishPredictionSubmission(String action, int submittedSequence) {
        java.util.Objects.requireNonNull(action);
        LOCK.lock();
        try {
            if (PREDICTION_SUBMISSIONS.size() == MAX_PREDICTION_SUBMISSIONS) {
                PREDICTION_SUBMISSIONS.removeFirst();
                droppedPredictionSubmissions += 1;
            }
            PREDICTION_SUBMISSIONS.addLast(new TrackedPrediction(
                ++predictionSubmissionVersion,
                clientLevelGeneration,
                action,
                submittedSequence,
                PRE_TICK_ACTIONS.get() == Boolean.TRUE
            ));
            currentPredictionSequence = Math.max(currentPredictionSequence, submittedSequence);
        } finally {
            LOCK.unlock();
        }
    }

    public static void publishBlockChangeAck(int sequence) {
        LOCK.lock();
        try {
            if (sequence > currentPredictionSequence) {
                return;
            }
            appliedBlockAckSequence = sequence;
            appliedBlockAckLevelGeneration = clientLevelGeneration;
            for (TrackedPrediction prediction : PREDICTION_SUBMISSIONS) {
                if (prediction.levelGeneration == clientLevelGeneration
                    && prediction.appliedAckSequence == null
                    && prediction.submittedSequence <= sequence) {
                    prediction.appliedAckSequence = sequence;
                }
            }
            BLOCK_CHANGE_ACKED.signalAll();
        } finally {
            LOCK.unlock();
        }
    }

    public static void publishContainerPacket() {
        LOCK.lock();
        try {
            containerPacketVersion += 1;
            CONTAINER_PACKET_APPLIED.signalAll();
        } finally {
            LOCK.unlock();
        }
    }

    public static void publishItemTaken(ScenarioItemDropIdentity identity, int playerEntityId) {
        LOCK.lock();
        try {
            ITEM_TAKEN_BY.put(identity, playerEntityId);
            while (ITEM_TAKEN_BY.size() > MAX_ITEM_TAKEN_EVENTS) {
                ITEM_TAKEN_BY.remove(ITEM_TAKEN_BY.keySet().iterator().next());
            }
            stateVersion += 1;
            STATE_CHANGED.signalAll();
            TICK_OR_STATE_CHANGED.signalAll();
        } finally {
            LOCK.unlock();
        }
    }

    public static void clearItemTakenEvents() {
        LOCK.lock();
        try {
            ITEM_TAKEN_BY.clear();
        } finally {
            LOCK.unlock();
        }
    }

    public static boolean consumeItemTakenBy(ScenarioItemDropIdentity identity, int playerEntityId) {
        LOCK.lock();
        try {
            Integer collectorEntityId = ITEM_TAKEN_BY.get(identity);
            if (collectorEntityId == null || collectorEntityId != playerEntityId) {
                return false;
            }
            ITEM_TAKEN_BY.remove(identity);
            return true;
        } finally {
            LOCK.unlock();
        }
    }

    public static boolean awaitChange(long observedVersion, Duration timeout)
        throws InterruptedException {
        long remainingNanos = timeout.toNanos();
        LOCK.lockInterruptibly();
        try {
            while (stateVersion == observedVersion && remainingNanos > 0L) {
                remainingNanos = STATE_CHANGED.awaitNanos(remainingNanos);
            }
            return stateVersion != observedVersion;
        } finally {
            LOCK.unlock();
        }
    }

    public static boolean awaitTickChange(long observedVersion, Duration timeout)
        throws InterruptedException {
        long remainingNanos = timeout.toNanos();
        LOCK.lockInterruptibly();
        try {
            while (tickVersion == observedVersion && remainingNanos > 0L) {
                remainingNanos = TICK_CHANGED.awaitNanos(remainingNanos);
            }
            return tickVersion != observedVersion;
        } finally {
            LOCK.unlock();
        }
    }

    public static boolean awaitTickOrStateChange(
        long observedTickVersion,
        long observedStateVersion,
        Duration timeout
    ) throws InterruptedException {
        long remainingNanos = timeout.toNanos();
        LOCK.lockInterruptibly();
        try {
            while (tickVersion == observedTickVersion
                && stateVersion == observedStateVersion
                && remainingNanos > 0L) {
                remainingNanos = TICK_OR_STATE_CHANGED.awaitNanos(remainingNanos);
            }
            return tickVersion != observedTickVersion || stateVersion != observedStateVersion;
        } finally {
            LOCK.unlock();
        }
    }

    public static boolean awaitHealthChange(long observedVersion, Duration timeout)
        throws InterruptedException {
        long remainingNanos = timeout.toNanos();
        LOCK.lockInterruptibly();
        try {
            while (healthVersion == observedVersion && remainingNanos > 0L) {
                remainingNanos = HEALTH_CHANGED.awaitNanos(remainingNanos);
            }
            return healthVersion != observedVersion;
        } finally {
            LOCK.unlock();
        }
    }

    public static boolean awaitServerTimeChange(long observedVersion, Duration timeout)
        throws InterruptedException {
        long remainingNanos = timeout.toNanos();
        LOCK.lockInterruptibly();
        try {
            while (serverTimeVersion == observedVersion && remainingNanos > 0L) {
                remainingNanos = SERVER_TIME_CHANGED.awaitNanos(remainingNanos);
            }
            return serverTimeVersion != observedVersion;
        } finally {
            LOCK.unlock();
        }
    }

    public static boolean awaitPredictionAcknowledgement(long submissionId, Duration timeout)
        throws InterruptedException {
        long remainingNanos = timeout.toNanos();
        LOCK.lockInterruptibly();
        try {
            while (remainingNanos > 0L) {
                TrackedPrediction prediction = predictionById(submissionId);
                if (prediction == null) {
                    return false;
                }
                if (prediction.appliedAckSequence != null) {
                    return true;
                }
                remainingNanos = BLOCK_CHANGE_ACKED.awaitNanos(remainingNanos);
            }
            TrackedPrediction prediction = predictionById(submissionId);
            return prediction != null && prediction.appliedAckSequence != null;
        } finally {
            LOCK.unlock();
        }
    }

    private static TrackedPrediction predictionById(long submissionId) {
        for (TrackedPrediction prediction : PREDICTION_SUBMISSIONS) {
            if (prediction.id == submissionId) {
                return prediction;
            }
        }
        return null;
    }

    public static boolean awaitContainerPacket(long observedVersion, Duration timeout)
        throws InterruptedException {
        long remainingNanos = timeout.toNanos();
        LOCK.lockInterruptibly();
        try {
            while (containerPacketVersion == observedVersion && remainingNanos > 0L) {
                remainingNanos = CONTAINER_PACKET_APPLIED.awaitNanos(remainingNanos);
            }
            return containerPacketVersion != observedVersion;
        } finally {
            LOCK.unlock();
        }
    }
}
