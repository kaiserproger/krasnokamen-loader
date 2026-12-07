package dev.krasnokamen.agent.javaagent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import dev.krasnokamen.agent.client.ClientFacade;
import dev.krasnokamen.agent.client.ClientScenarioReport;
import dev.krasnokamen.agent.client.ClientSnapshot;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.client.input.InputWithModifiers;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.model.HumanoidModel.ArmPose;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.ServerList;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.renderer.entity.state.ZombieRenderState;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

import java.lang.reflect.Method;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;

public final class MinecraftClientFacade implements ClientFacade {
    private static final long MAX_TICK_WAIT_NANOS = 30_000_000_000L;
    private static Field editBoxMaxLength;
    private static Field editBoxEditable;
    private static final InputWithModifiers BUTTON_INPUT = new InputWithModifiers() {
        @Override
        public int input() {
            return 257;
        }

        @Override
        public int modifiers() {
            return 0;
        }
    };

    @Override
    public ClientSnapshot snapshot() {
        Minecraft minecraft = Minecraft.getInstance();
        boolean inPlay = minecraft.player != null && minecraft.level != null;
        String dimension = minecraft.level == null
            ? ""
            : minecraft.level.dimension().identifier().toString();
        String screen = MinecraftGuiAccess.screen(minecraft) == null ? "none" : MinecraftGuiAccess.screen(minecraft).getClass().getName();
        return new ClientSnapshot(
            inPlay,
            dimension,
            minecraft.player == null ? 0.0 : minecraft.player.getX(),
            minecraft.player == null ? 0.0 : minecraft.player.getY(),
            minecraft.player == null ? 0.0 : minecraft.player.getZ(),
            minecraft.player == null ? -1 : minecraft.player.getInventory().getSelectedSlot(),
            screen,
            ""
        );
    }

    @Override
    public long stateVersion() {
        return ClientStateEvents.version();
    }

    @Override
    public boolean awaitStateChange(long observedVersion, java.time.Duration timeout)
        throws InterruptedException {
        return ClientStateEvents.awaitChange(observedVersion, timeout);
    }

    @Override
    public JsonObject observe() {
        return MinecraftClientObservation.observe(Minecraft.getInstance());
    }

    @Override
    public JsonObject submitInputBatch(JsonArray actions) {
        Minecraft minecraft = requireInPlay();
        if (minecraft.gameMode == null) {
            throw new IllegalStateException("game mode is unavailable");
        }
        // Validate the entire batch before sending any input.
        for (var element : actions) {
            if (!element.isJsonObject()) {
                throw new IllegalArgumentException("action must be an object");
            }
            JsonObject action = element.getAsJsonObject();
            String kind = action.get("kind").getAsString();
            if ("click_slot".equals(kind)) {
                int slot = action.get("slot").getAsInt();
                if (slot < 0 || slot >= minecraft.player.containerMenu.slots.size()) {
                    throw new IllegalArgumentException("container slot out of bounds");
                }
            } else if ("break_block".equals(kind)) {
                BlockPos pos = new BlockPos(action.get("x").getAsInt(), action.get("y").getAsInt(),
                    action.get("z").getAsInt());
                if (Direction.byName(action.get("face").getAsString()) == null) {
                    throw new IllegalArgumentException("invalid block face");
                }
                // Vanilla completes only an instant break from the start input; a slower
                // block would need held mining across ticks, which a batch cannot express.
                var state = minecraft.level.getBlockState(pos);
                if (state.isAir() || state.getDestroyProgress(minecraft.player, minecraft.level, pos) < 1.0F) {
                    throw new IllegalArgumentException("break_block requires a block this player breaks instantly");
                }
            } else {
                throw new IllegalArgumentException("unknown action kind: " + kind);
            }
        }
        long tick = ClientStateEvents.tickVersion();
        JsonArray sent = new JsonArray();
        for (var element : actions) {
            JsonObject action = element.getAsJsonObject();
            String kind = action.get("kind").getAsString();
            JsonObject receipt = new JsonObject();
            receipt.addProperty("order", sent.size());
            receipt.addProperty("kind", kind);
            receipt.addProperty("client_tick", tick);
            if ("click_slot".equals(kind)) {
                var menu = minecraft.player.containerMenu;
                // The click packet carries exactly these ids, read on this thread just before sending.
                receipt.addProperty("container_id", menu.containerId);
                receipt.addProperty("state_id", menu.getStateId());
                minecraft.gameMode.handleContainerInput(menu.containerId,
                    action.get("slot").getAsInt(), 0, ContainerInput.PICKUP, minecraft.player);
            } else {
                BlockPos pos = new BlockPos(action.get("x").getAsInt(), action.get("y").getAsInt(),
                    action.get("z").getAsInt());
                Direction face = Direction.byName(action.get("face").getAsString());
                // Vanilla's own start path: predicts the break and sends START_DESTROY_BLOCK only.
                if (!minecraft.gameMode.startDestroyBlock(pos, face)) {
                    throw new IllegalStateException("Minecraft rejected block break start");
                }
            }
            sent.add(receipt);
        }
        JsonObject result = new JsonObject();
        result.add("sent", sent);
        return result;
    }

    @Override
    public JsonObject readItemComponents(String source, int slot) {
        return MinecraftClientObservation.readItemComponents(requireInPlay(), source, slot);
    }

    @Override
    public JsonObject readBlock(int x, int y, int z) {
        return MinecraftClientObservation.readBlock(requireInPlay(), new BlockPos(x, y, z));
    }

    @Override
    public JsonObject waitForLoadedBlock(
        int x,
        int y,
        int z,
        java.time.Duration timeout
    ) throws Exception {
        MinecraftClientExecutor executor = new MinecraftClientExecutor();
        BlockPos position = new BlockPos(x, y, z);
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        while (true) {
            long observedVersion = ClientStateEvents.version();
            JsonObject block = executor.callOnClientThread(() -> {
                Minecraft minecraft = requireInPlay();
                if (!minecraft.level.isLoaded(position)) {
                    return null;
                }
                return MinecraftClientObservation.readBlock(minecraft, position);
            });
            if (block != null) {
                return block;
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L || !ClientStateEvents.awaitChange(
                observedVersion,
                java.time.Duration.ofNanos(remainingNanos)
            )) {
                throw new IllegalStateException(
                    "client chunk did not load at " + x + ", " + y + ", " + z
                );
            }
        }
    }

    @Override
    public JsonObject scanBlocks(
        int minX,
        int minY,
        int minZ,
        int maxX,
        int maxY,
        int maxZ,
        int maxBlocks
    ) {
        return MinecraftClientObservation.scanBlocks(
            requireInPlay(),
            minX,
            minY,
            minZ,
            maxX,
            maxY,
            maxZ,
            maxBlocks
        );
    }

    @Override
    public JsonObject listEntities(double radius, int limit) {
        return MinecraftClientObservation.listEntities(requireInPlay(), radius, limit);
    }

    @Override
    public JsonObject readRecipeBook(int limit) {
        Minecraft minecraft = requireInPlay();
        var collections = minecraft.player.getRecipeBook().getCollections();
        TreeSet<Integer> displayIds = new TreeSet<>();
        for (var collection : collections) {
            for (var entry : collection.getRecipes()) {
                displayIds.add(entry.id().index());
            }
        }

        JsonArray listedIds = new JsonArray();
        int listed = 0;
        for (int displayId : displayIds) {
            if (listed == limit) {
                break;
            }
            listedIds.add(displayId);
            listed += 1;
        }
        int contiguousPrefix = 0;
        while (displayIds.contains(contiguousPrefix)) {
            contiguousPrefix += 1;
        }

        JsonObject result = new JsonObject();
        result.addProperty("collection_count", collections.size());
        result.addProperty("entry_count", displayIds.size());
        result.addProperty("listed_count", listed);
        result.addProperty("truncated", listed < displayIds.size());
        result.addProperty("contiguous_prefix_count", contiguousPrefix);
        result.addProperty("min_display_id", displayIds.isEmpty() ? -1 : displayIds.first());
        result.addProperty("max_display_id", displayIds.isEmpty() ? -1 : displayIds.last());
        result.add("display_ids", listedIds);
        return result;
    }

    @Override
    public JsonObject waitForVisibleEntity(
        String entityType,
        double radius,
        java.time.Duration timeout
    ) throws Exception {
        MinecraftClientExecutor executor = new MinecraftClientExecutor();
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        do {
            long observedVersion = ClientStateEvents.version();
            JsonObject entity = executor.callOnClientThread(
                () -> visibleEntityOnClientThread(entityType, radius)
            );
            if (entity != null) {
                entity.addProperty("matched", true);
                return entity;
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L || !ClientStateEvents.awaitChange(
                observedVersion,
                java.time.Duration.ofNanos(remainingNanos)
            )) {
                break;
            }
        } while (true);
        throw new IllegalStateException(
            "entity did not become visible type=" + entityType + " radius=" + radius
        );
    }

    @Override
    public JsonObject waitForEntityMotion(
        int entityId,
        UUID entityUuid,
        String entityType,
        double minimumHorizontalDistance,
        double minimumVerticalRise,
        Duration timeout
    ) throws Exception {
        MinecraftScenarioClient client = new MinecraftScenarioClient(new MinecraftClientExecutor());
        ScenarioEntityMotionObservation motion = client.waitForEntityMotion(
            entityId,
            entityUuid,
            entityType,
            minimumHorizontalDistance,
            minimumVerticalRise,
            timeout
        );
        if (motion == null) {
            throw new IllegalStateException(
                "entity identity left client-visible state before motion matched id=" + entityId
                    + " uuid=" + entityUuid + " type=" + entityType
            );
        }
        if (
            motion.horizontalDistance() < minimumHorizontalDistance
                || motion.verticalRise() < minimumVerticalRise
        ) {
            throw new TimeoutException(
                "entity motion did not match before timeout id=" + entityId
                    + " horizontal_distance=" + motion.horizontalDistance()
                    + " vertical_rise=" + motion.verticalRise()
            );
        }

        JsonObject result = entityIdentity(entityId, entityUuid, entityType);
        result.addProperty("matched", true);
        result.addProperty("end_x", motion.endX());
        result.addProperty("end_y", motion.endY());
        result.addProperty("end_z", motion.endZ());
        result.addProperty("horizontal_distance", motion.horizontalDistance());
        result.addProperty("vertical_rise", motion.verticalRise());
        result.addProperty("max_horizontal_speed", motion.maxHorizontalSpeed());
        result.addProperty("minimum_yaw_delta", motion.minimumYawDelta());
        return result;
    }

    @Override
    public JsonObject waitForEntityRemoved(
        int entityId,
        UUID entityUuid,
        String entityType,
        Duration timeout
    ) throws Exception {
        MinecraftScenarioClient client = new MinecraftScenarioClient(new MinecraftClientExecutor());
        if (!client.waitForEntityRemoved(entityId, entityUuid, entityType, timeout)) {
            throw new TimeoutException(
                "entity remained client-visible before timeout id=" + entityId
                    + " uuid=" + entityUuid + " type=" + entityType
            );
        }
        JsonObject result = entityIdentity(entityId, entityUuid, entityType);
        result.addProperty("removed", true);
        return result;
    }

    private static JsonObject entityIdentity(int entityId, UUID entityUuid, String entityType) {
        JsonObject result = new JsonObject();
        result.addProperty("entity_id", entityId);
        result.addProperty("entity_uuid", entityUuid.toString());
        result.addProperty("entity_type", entityType);
        return result;
    }

    @Override
    public JsonObject waitForHealthBelow(double health, java.time.Duration timeout) throws Exception {
        MinecraftScenarioClient client = new MinecraftScenarioClient(new MinecraftClientExecutor());
        float observedHealth = client.waitForPlayerHealthBelow(health, timeout);
        if (!MinecraftScenarioClient.healthBelow(observedHealth, health)) {
            throw new IllegalStateException(
                "player health did not fall below " + health + " latest=" + observedHealth
            );
        }
        JsonObject result = new JsonObject();
        result.addProperty("matched", true);
        result.addProperty("health", observedHealth);
        result.addProperty("below", health);
        return result;
    }

    @Override
    public JsonObject waitForInventoryCount(
        String itemId,
        int count,
        java.time.Duration timeout
    ) throws Exception {
        MinecraftScenarioClient client = new MinecraftScenarioClient(new MinecraftClientExecutor());
        if (!client.waitForInventoryCount(itemId, count, timeout)) {
            throw new IllegalStateException(
                "inventory count did not reach " + count + " for " + itemId
            );
        }
        JsonObject result = new JsonObject();
        result.addProperty("matched", true);
        result.addProperty("item_id", itemId);
        result.addProperty("count", count);
        return result;
    }

    @Override
    public JsonObject waitForContainerSlot(
        int slot,
        String itemId,
        int count,
        java.time.Duration timeout
    ) throws Exception {
        MinecraftScenarioClient client = new MinecraftScenarioClient(new MinecraftClientExecutor());
        if (!client.waitForContainerSlot(slot, itemId, count, timeout)) {
            throw new IllegalStateException(
                "container slot " + slot + " did not reach " + itemId + " x" + count
            );
        }
        JsonObject result = new JsonObject();
        result.addProperty("matched", true);
        result.addProperty("slot", slot);
        result.addProperty("item_id", itemId);
        result.addProperty("count", count);
        return result;
    }

    private static JsonObject visibleEntityOnClientThread(String entityType, double radius) {
        JsonObject visible = MinecraftClientObservation.listEntities(
            requireInPlay(),
            radius,
            Integer.MAX_VALUE
        );
        for (var element : visible.getAsJsonArray("entities")) {
            JsonObject entity = element.getAsJsonObject();
            if (entityType.equals(entity.get("entity_type").getAsString())) {
                return entity;
            }
        }
        return null;
    }

    @Override
    public JsonObject waitForVisibleItem(
        String itemId,
        int x,
        int y,
        int z,
        java.time.Duration timeout
    ) throws Exception {
        return waitForItemVisibility(itemId, x, y, z, timeout, true);
    }

    @Override
    public JsonObject waitForNoVisibleItem(
        String itemId,
        int x,
        int y,
        int z,
        java.time.Duration timeout
    ) throws Exception {
        return waitForItemVisibility(itemId, x, y, z, timeout, false);
    }

    @Override
    public void connect(String host, int port) {
        Minecraft minecraft = Minecraft.getInstance();
        String address = host + ":" + port;
        ClientPacketListener listener = minecraft.getConnection();
        boolean activeConnection = listener != null
            && (
                listener.getConnection().isConnected()
                    || listener.getConnection().isConnecting()
            );
        ServerData currentServer = minecraft.getCurrentServer();
        String currentAddress = currentServer == null ? null : currentServer.ip;
        switch (connectDecision(activeConnection, currentAddress, address)) {
            case KEEP_CURRENT -> {
                return;
            }
            case REJECT_DIFFERENT -> throw new IllegalStateException(
                "client is already connected to "
                    + (currentAddress == null ? "another server" : currentAddress)
                    + "; disconnect before connecting to " + address
            );
            case CONNECT -> {
            }
        }
        // A saved entry carries the per-server resource-pack policy (accept/reject and the pack
        // prompt answer); a fresh ServerData always starts from the global default.
        ServerList servers = new ServerList(minecraft);
        servers.load();
        ServerData savedServer = servers.get(address);
        ServerData serverData = savedServer != null
            ? savedServer
            : new ServerData("Krasnokamen", address, ServerData.Type.OTHER);
        // Vanilla sends handshake intent TRANSFER whenever this is non-null
        // (ConnectScreen: transferState != null). An ordinary join must send
        // LOGIN, so pass null exactly like the vanilla multiplayer screen does;
        // only a client following a Transfer packet carries state here.
        ConnectScreen.startConnecting(
            MinecraftGuiAccess.screen(minecraft),
            minecraft,
            ServerAddress.parseString(address),
            serverData,
            false,
            null
        );
    }

    static ConnectDecision connectDecision(
        boolean activeConnection,
        String currentAddress,
        String requestedAddress
    ) {
        if (!activeConnection) {
            return ConnectDecision.CONNECT;
        }
        if (
            currentAddress != null
                && currentAddress.equalsIgnoreCase(requestedAddress)
        ) {
            return ConnectDecision.KEEP_CURRENT;
        }
        return ConnectDecision.REJECT_DIFFERENT;
    }

    enum ConnectDecision {
        CONNECT,
        KEEP_CURRENT,
        REJECT_DIFFERENT
    }

    @Override
    public void selectHotbarSlot(int slot) {
        MinecraftScenarioClient.selectHotbarSlotOnClientThread(slot);
    }

    @Override
    public JsonObject selectHotbarItem(String itemId, int count, java.time.Duration timeout)
        throws Exception {
        MinecraftScenarioClient client = new MinecraftScenarioClient(new MinecraftClientExecutor());
        ScenarioHeldItem selected = client.selectHotbarItem(itemId, count, timeout);
        if (!selected.matches(itemId, count)) {
            throw new IllegalStateException(
                "item was not selected expected=" + itemId + " x" + count
                    + " actual=" + selected.itemId() + " x" + selected.count()
            );
        }
        JsonObject result = new JsonObject();
        result.addProperty("selected", true);
        result.addProperty("item_id", selected.itemId());
        result.addProperty("count", selected.count());
        return result;
    }

    @Override
    public JsonObject navigateToBlock(int x, int y, int z, java.time.Duration timeout) throws Exception {
        MinecraftClientExecutor executor = new MinecraftClientExecutor();
        NavigationTarget target = executor.callOnClientThread(
            () -> navigationTargetOnClientThread(x, y, z)
        );
        BlockNavigation.Result navigation = BlockNavigation.run(
            target.route(),
            timeout,
            new BlockNavigation.Runtime() {
                @Override
                public long nanoTime() {
                    return System.nanoTime();
                }

                @Override
                public long tickVersion() {
                    return ClientStateEvents.tickVersion();
                }

                @Override
                public BlockNavigation.Observation observe() throws Exception {
                    return executor.callOnClientThread(
                        () -> navigationObservationOnClientThread(target)
                    );
                }

                @Override
                public void apply(BlockNavigation.Inputs inputs) throws Exception {
                    executor.callOnClientThread(() -> {
                        applyNavigationInputsOnClientThread(inputs);
                        return null;
                    });
                }

                @Override
                public boolean awaitTickChange(long observedVersion, java.time.Duration remaining)
                    throws InterruptedException {
                    return ClientStateEvents.awaitTickChange(observedVersion, remaining);
                }

                @Override
                public void clearInputs() throws Exception {
                    executor.callOnClientThread(() -> {
                        clearNavigationInputsOnClientThread();
                        return null;
                    });
                }
            }
        );
        BlockNavigation.Observation observation = navigation.observation();
        switch (navigation.terminal()) {
            case ARRIVED -> {
                JsonObject result = new JsonObject();
                result.addProperty("arrived", true);
                result.addProperty("x", target.position().getX());
                result.addProperty("y", target.position().getY());
                result.addProperty("z", target.position().getZ());
                result.addProperty("player_x", observation.playerX());
                result.addProperty("player_y", observation.playerY());
                result.addProperty("player_z", observation.playerZ());
                return result;
            }
            case TARGET_UNLOADED -> throw new IllegalStateException(
                "target chunk became unloaded during navigation: "
                    + target.position().getX() + ", " + target.position().getY() + ", "
                    + target.position().getZ()
            );
            case UNREACHABLE -> throw new IllegalStateException(
                "target is unreachable from the current loaded client position: "
                    + target.position().getX() + ", "
                    + target.position().getY() + ", "
                    + target.position().getZ()
            );
            case INVALID_OBSERVATION -> throw new IllegalStateException(
                "client produced an invalid navigation observation"
            );
            case TIMED_OUT -> throw new TimeoutException(
                "navigation timed out before arrival at "
                    + target.position().getX() + ", "
                    + target.position().getY() + ", "
                    + target.position().getZ()
            );
        }
        throw new IllegalStateException("unknown navigation result: " + navigation.terminal());
    }

    @Override
    public JsonObject approachEntity(int entityId, java.time.Duration timeout) throws Exception {
        MinecraftClientExecutor executor = new MinecraftClientExecutor();
        ScenarioEntityObservation entity = executor.callOnClientThread(
            () -> entityObservationOnClientThread(entityId)
        );
        return approachEntity(new MinecraftScenarioClient(executor), entity, timeout);
    }

    static JsonObject approachEntity(
        ScenarioClient client, ScenarioEntityObservation entity, java.time.Duration timeout
    ) throws Exception {
        boolean inReach = client.approachEntity(entity, timeout);
        JsonObject result = new JsonObject();
        result.addProperty("entity_id", entity.entityId());
        result.addProperty("entity_uuid", entity.entityUuid().toString());
        result.addProperty("entity_type", entity.entityType());
        result.addProperty("in_reach", inReach);
        JsonArray telemetry = new JsonArray();
        for (ScenarioCombatRecord record : client.drainCombatTelemetry()) {
            telemetry.add(record.line());
        }
        result.add("combat_telemetry", telemetry);
        return result;
    }

    @Override
    public JsonObject interactEntity(
        int entityId,
        UUID entityUuid,
        String entityType,
        String hand
    ) throws Exception {
        return interactEntity(
            new MinecraftScenarioClient(new MinecraftClientExecutor()),
            new ScenarioEntityInteraction(
                new ScenarioEntityIdentity(entityId, entityUuid, entityType),
                hand
            )
        );
    }

    static JsonObject interactEntity(ScenarioClient client, ScenarioEntityInteraction interaction)
        throws Exception {
        ScenarioEntityInteractionResult observed = client.interactEntity(interaction);
        JsonObject result = new JsonObject();
        result.addProperty("entity_id", interaction.identity().entityId());
        result.addProperty("entity_uuid", interaction.identity().entityUuid().toString());
        result.addProperty("entity_type", interaction.identity().entityType());
        result.addProperty("hand", interaction.hand());
        result.addProperty("dispatched", true);
        result.addProperty("result", observed.result());
        result.addProperty("consumes_action", observed.consumesAction());
        result.addProperty("hit_x", observed.hitX());
        result.addProperty("hit_y", observed.hitY());
        result.addProperty("hit_z", observed.hitZ());
        return result;
    }

    @Override
    public JsonObject attackEntityOnce(
        int entityId,
        UUID entityUuid,
        String entityType,
        Duration timeout
    )
        throws Exception {
        MinecraftClientExecutor executor = new MinecraftClientExecutor();
        EntityAttackDispatch dispatched = executor.callOnClientThread(() -> {
            Minecraft minecraft = requireInPlay();
            var entity = minecraft.level.getEntity(entityId);
            if (entity == null) {
                throw new IllegalStateException("entity is not client-visible: " + entityId);
            }
            String actualType = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
            if (!entity.getUUID().equals(entityUuid) || !actualType.equals(entityType)) {
                throw new IllegalStateException("entity identity changed before attack: " + entityId);
            }
            minecraft.player.lookAt(EntityAnchorArgument.Anchor.EYES, entity.getBoundingBox().getCenter());
            float healthBefore = entity instanceof LivingEntity living ? living.getHealth() : -1.0F;
            float attackStrengthBefore = minecraft.player.getAttackStrengthScale(0.0F);
            minecraft.getConnection().send(
                new ServerboundMovePlayerPacket.Rot(
                    minecraft.player.getYRot(),
                    minecraft.player.getXRot(),
                    minecraft.player.onGround(),
                    minecraft.player.horizontalCollision
                )
            );
            MinecraftActionAccess.attack(minecraft);
            return new EntityAttackDispatch(
                minecraft.level,
                healthBefore,
                attackStrengthBefore
            );
        });

        ScenarioEntityWaits.EntityAttackConfirmation confirmation =
            new MinecraftScenarioClient(executor).waitForEntityAttackConfirmation(
                new ScenarioEntityIdentity(entityId, entityUuid, entityType),
                dispatched.level(),
                dispatched.healthBefore(),
                timeout
            );
        if (!confirmation.confirmed()) {
            throw new TimeoutException(
                "attack was not confirmed by entity damage or removal id=" + entityId
            );
        }

        JsonObject result = entityIdentity(entityId, entityUuid, entityType);
        result.addProperty("dispatched", true);
        result.addProperty("confirmed", true);
        result.addProperty("removed", confirmation.removed());
        if (dispatched.healthBefore() >= 0.0F) {
            result.addProperty("health_before", dispatched.healthBefore());
        }
        if (Float.isFinite(confirmation.healthAfter())) {
            result.addProperty("health_after", confirmation.healthAfter());
        }
        result.addProperty("attack_strength_before", dispatched.attackStrengthBefore());
        return result;
    }

    private record EntityAttackDispatch(
        Object level,
        float healthBefore,
        float attackStrengthBefore
    ) {
    }

    @Override
    public JsonObject attackEntityUntilDropCollected(
        int entityId,
        String expectedDropItemId,
        int expectedDropCount,
        java.time.Duration timeout
    ) throws Exception {
        MinecraftClientExecutor executor = new MinecraftClientExecutor();
        ScenarioEntityObservation entity = executor.callOnClientThread(
            () -> entityObservationOnClientThread(entityId)
        );
        MinecraftScenarioClient client = new MinecraftScenarioClient(executor);
        ScenarioBreakResult attack = client.attackEntityUntilDropCollected(
            entity,
            expectedDropItemId,
            expectedDropCount,
            timeout
        );
        JsonObject result = new JsonObject();
        result.addProperty("entity_id", entityId);
        result.addProperty("entity_uuid", entity.entityUuid().toString());
        result.addProperty("entity_type", entity.entityType());
        result.addProperty("expected_drop_item_id", expectedDropItemId);
        result.addProperty("expected_drop_count", expectedDropCount);
        result.addProperty("attack_started", attack.started());
        result.addProperty("entity_removed", attack.becameAir());
        result.addProperty("saw_drop", attack.sawDrop());
        result.addProperty("pickup_restored", attack.pickupRestored());
        result.addProperty("selected_item_id", attack.selectedItem().itemId());
        result.addProperty("selected_item_count", attack.selectedItem().count());
        return result;
    }

    private static ScenarioEntityObservation entityObservationOnClientThread(int entityId) {
        Minecraft minecraft = requireInPlay();
        var entity = minecraft.level.getEntity(entityId);
        if (entity == null) {
            throw new IllegalStateException("entity is not client-visible: " + entityId);
        }
        double distanceSquared = minecraft.player.position().distanceToSqr(entity.position());
        return new ScenarioEntityObservation(
            BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString(),
            entityId,
            entity.getUUID(),
            entity.getX(),
            entity.getY(),
            entity.getZ(),
            distanceSquared,
            null
        );
    }

    private static NavigationTarget navigationTargetOnClientThread(int x, int y, int z) {
        Minecraft minecraft = requireInPlay();
        int minY = minecraft.level.dimensionType().minY();
        int maxY = minY + minecraft.level.dimensionType().height();
        if (y < minY || y >= maxY) {
            throw new IllegalArgumentException("target y is outside the client world height: " + y);
        }
        BlockPos position = new BlockPos(x, y, z);
        if (!minecraft.level.hasChunk(position.getX() >> 4, position.getZ() >> 4)) {
            throw new IllegalStateException(
                "target chunk is not client-loaded: " + x + ", " + y + ", " + z
            );
        }
        if (!BlockNavigation.withinBounds(
            minecraft.player.getX(),
            minecraft.player.getY(),
            minecraft.player.getZ(),
            x,
            y,
            z
        )) {
            throw new IllegalArgumentException(
                "target exceeds bounded navigation range of "
                    + BlockNavigation.MAX_HORIZONTAL_DISTANCE + " horizontal blocks and "
                    + BlockNavigation.MAX_VERTICAL_DISTANCE + " vertical blocks"
            );
        }
        return new NavigationTarget(
            position,
            new BlockNavigation.Route(
                minecraft.player.getX(),
                minecraft.player.getY(),
                minecraft.player.getZ(),
                x,
                y,
                z
            )
        );
    }

    private static BlockNavigation.Observation navigationObservationOnClientThread(
        NavigationTarget target
    ) {
        Minecraft minecraft = requireInPlay();
        BlockPos targetPosition = target.position();
        if (!minecraft.level.hasChunk(targetPosition.getX() >> 4, targetPosition.getZ() >> 4)) {
            return new BlockNavigation.Observation(
                minecraft.player.getX(),
                minecraft.player.getY(),
                minecraft.player.getZ(),
                minecraft.player.onGround(),
                minecraft.level.noCollision(minecraft.player, minecraft.player.getBoundingBox()),
                false,
                minecraft.player.horizontalCollision,
                null
            );
        }
        if (MinecraftGuiAccess.screen(minecraft) != null) {
            minecraft.player.closeContainer();
            MinecraftGuiAccess.setScreen(minecraft, null);
        }
        boolean collisionFree = minecraft.level.noCollision(
            minecraft.player,
            minecraft.player.getBoundingBox()
        );
        Vec3 center = Vec3.atLowerCornerWithOffset(targetPosition, 0.5, 0.5, 0.5);
        minecraft.player.lookAt(EntityAnchorArgument.Anchor.EYES, center);
        MovementClearance clearance = MovementDetour.clearance(minecraft, center);
        return new BlockNavigation.Observation(
            minecraft.player.getX(),
            minecraft.player.getY(),
            minecraft.player.getZ(),
            minecraft.player.onGround(),
            collisionFree,
            true,
            minecraft.player.horizontalCollision,
            clearance
        );
    }

    private static void applyNavigationInputsOnClientThread(BlockNavigation.Inputs inputs) {
        Minecraft minecraft = requireInPlay();
        minecraft.options.keySprint.setDown(inputs.sprint());
        minecraft.options.keyUp.setDown(inputs.forward());
        minecraft.options.keyJump.setDown(inputs.jump());
        minecraft.options.keyLeft.setDown(inputs.left());
        minecraft.options.keyRight.setDown(inputs.right());
    }

    private static void clearNavigationInputsOnClientThread() {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.options == null) {
            return;
        }
        minecraft.options.keyUp.setDown(false);
        minecraft.options.keySprint.setDown(false);
        minecraft.options.keyJump.setDown(false);
        minecraft.options.keyLeft.setDown(false);
        minecraft.options.keyRight.setDown(false);
    }

    @Override
    public void lookAtBlock(int x, int y, int z, String face) {
        MinecraftScenarioClient.lookAtBlockOnClientThread(
            new ScenarioBlockTarget(x, y, z, face, "manual-command", blockIdAt(x, y, z))
        );
    }

    @Override
    public JsonObject useItemOn(int x, int y, int z, String face, String hand) {
        ScenarioUseResult result = MinecraftScenarioClient.useItemOnClientThread(
            new ScenarioBlockTarget(x, y, z, face, "manual-command", blockIdAt(x, y, z)),
            hand
        );
        JsonObject response = new JsonObject();
        response.addProperty("dispatched", true);
        response.addProperty("hand", hand);
        response.addProperty("result", result.result());
        return response;
    }

    @Override
    public JsonObject breakBlock(
        int x,
        int y,
        int z,
        String face,
        String expectedDropItemId,
        int expectedDropCount,
        Duration timeout
    ) throws Exception {
        MinecraftClientExecutor executor = new MinecraftClientExecutor();
        String blockId = executor.callOnClientThread(() -> blockIdAt(x, y, z));
        ScenarioBreakResult result = breakAndCollectDrop(
            new MinecraftScenarioClient(executor),
            new ScenarioBlockTarget(x, y, z, face, "mcp", blockId),
            expectedDropItemId,
            expectedDropCount,
            timeout
        );
        JsonObject response = new JsonObject();
        response.addProperty("started", result.started());
        response.addProperty("became_air", result.becameAir());
        response.addProperty("saw_drop", result.sawDrop());
        response.addProperty("pickup_confirmed", result.pickupRestored());
        response.addProperty("selected_item_id", result.selectedItem().itemId());
        response.addProperty("selected_item_count", result.selectedItem().count());
        response.addProperty("pickup_detail", result.pickupDetail());
        return response;
    }

    static ScenarioBreakResult breakAndCollectDrop(
        ScenarioClient client,
        ScenarioBlockTarget target,
        String expectedDropItemId,
        int expectedDropCount,
        Duration timeout
    ) throws Exception {
        if (expectedDropCount == 0) {
            return client.breakBlock(target, expectedDropItemId, 0, timeout);
        }
        int initialInventoryCount = client.inventoryCount(expectedDropItemId);
        ScenarioBreakResult broken = client.breakBlockUntilDropVisible(
            target,
            expectedDropItemId,
            timeout
        );
        if (!broken.started() || !broken.becameAir() || !broken.sawDrop()) {
            return broken;
        }
        ScenarioBreakResult pickup = client.collectVisibleItemDropFromInitialCount(
            target,
            expectedDropItemId,
            initialInventoryCount,
            expectedDropCount,
            timeout
        );
        return new ScenarioBreakResult(
            broken.started(),
            broken.becameAir(),
            broken.sawDrop(),
            pickup.pickupRestored(),
            pickup.selectedItem(),
            pickup.pickupDetail()
        );
    }

    @Override
    public void moveForward(int ticks) throws Exception {
        moveWithKey(ticks, true);
    }

    @Override
    public void moveBackward(int ticks) throws Exception {
        moveWithKey(ticks, false);
    }

    @Override
    public void pressInputs(List<String> inputs, int ticks) throws Exception {
        MinecraftClientExecutor executor = new MinecraftClientExecutor();
        executor.callOnClientThread(() -> {
            validateInputs(inputs);
            return null;
        });
        try {
            executor.callOnClientThread(() -> {
                Minecraft minecraft = requireInPlay();
                for (String input : inputs) {
                    setInput(minecraft, input, true);
                }
                return null;
            });
            waitTicks(ticks);
        } finally {
            executor.callOnClientThread(() -> {
                Minecraft minecraft = Minecraft.getInstance();
                for (String input : inputs) {
                    setInput(minecraft, input, false);
                }
                return null;
            });
        }
    }

    private void moveWithKey(int ticks, boolean forward) throws Exception {
        if (ticks <= 0 || ticks > 255) {
            throw new IllegalArgumentException("ticks must be 1..255");
        }
        MinecraftClientExecutor executor = new MinecraftClientExecutor();
        executor.callOnClientThread(() -> {
            Minecraft minecraft = requireInPlay();
            if (forward) {
                minecraft.options.keySprint.setDown(true);
                minecraft.options.keyUp.setDown(true);
            } else {
                minecraft.options.keyDown.setDown(true);
            }
            return null;
        });
        try {
            waitTicks(ticks);
        } finally {
            executor.callOnClientThread(() -> {
                Minecraft minecraft = Minecraft.getInstance();
                if (forward) {
                    minecraft.options.keyUp.setDown(false);
                    minecraft.options.keySprint.setDown(false);
                } else {
                    minecraft.options.keyDown.setDown(false);
                }
                return null;
            });
        }
    }

    @Override
    public void waitTicks(int ticks) throws Exception {
        if (ticks <= 0 || ticks > 255) {
            throw new IllegalArgumentException("ticks must be 1..255");
        }
        MinecraftClientExecutor executor = new MinecraftClientExecutor();
        int startTick = executor.callOnClientThread(() -> requireInPlay().player.tickCount);
        long deadlineNanos = System.nanoTime() + MAX_TICK_WAIT_NANOS;
        while (true) {
            long observedVersion = ClientStateEvents.tickVersion();
            long observedStateVersion = ClientStateEvents.version();
            int currentTick = executor.callOnClientThread(() -> {
                Minecraft minecraft = requireInPlay();
                if (minecraft.player.getHealth() <= 0.0F) {
                    throw new IllegalStateException("input interrupted because the player died");
                }
                return minecraft.player.tickCount;
            });
            if (Integer.toUnsignedLong(currentTick - startTick) >= ticks) {
                return;
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L
                || !ClientStateEvents.awaitTickOrStateChange(
                    observedVersion,
                    observedStateVersion,
                    java.time.Duration.ofNanos(remainingNanos)
                )) {
                throw new IllegalStateException(
                    "client did not advance " + ticks + " ticks within 30 seconds"
                );
            }
        }
    }

    @Override
    public void moveByCentimeters(int dxCm, int dzCm) {
        Minecraft minecraft = requireInPlay();
        double x = minecraft.player.getX() + dxCm / 100.0;
        double y = minecraft.player.getY();
        double z = minecraft.player.getZ() + dzCm / 100.0;
        minecraft.player.setPos(x, y, z);
        minecraft.getConnection().send(
            new ServerboundMovePlayerPacket.Pos(
                x,
                y,
                z,
                minecraft.player.onGround(),
                minecraft.player.horizontalCollision
            )
        );
    }

    @Override
    public void look(int yawDeg, int pitchDeg) {
        Minecraft minecraft = requireInPlay();
        minecraft.player.setYRot(yawDeg);
        minecraft.player.setXRot(pitchDeg);
        minecraft.getConnection().send(
            new ServerboundMovePlayerPacket.Rot(
                yawDeg,
                pitchDeg,
                minecraft.player.onGround(),
                minecraft.player.horizontalCollision
            )
        );
    }

    @Override
    public void closeCurrentScreen() {
        Minecraft minecraft = requireInPlay();
        ScenarioContainerActions.closeCurrentScreenOnClientThread(minecraft);
    }

    @Override
    public void requestLoaderView(String viewKey) {
        requireInPlay();
        KrasnokamenClientAgent.requestLoaderView(viewKey);
    }

    @Override
    public void clickConfirmationButton(String expectedTitle, String buttonLabel) {
        Minecraft minecraft = Minecraft.getInstance();
        if (!(MinecraftGuiAccess.screen(minecraft) instanceof ConfirmScreen screen)) {
            throw new IllegalStateException("current screen is not a confirmation screen");
        }
        String actualTitle = screen.getTitle().getString();
        if (!actualTitle.equals(expectedTitle)) {
            throw new IllegalStateException(
                "confirmation title mismatch: " + actualTitle
            );
        }
        pressExactButton(screen, buttonLabel, "confirmation");
    }

    @Override
    public void clickScreenButton(
        String expectedScreenClass,
        String expectedTitle,
        String buttonLabel
    ) {
        Minecraft minecraft = requireInPlay();
        pressExactButton(requireExactScreen(minecraft, expectedScreenClass, expectedTitle), buttonLabel, "screen");
    }

    @Override
    public void setScreenInput(
        String expectedScreenClass,
        String expectedTitle,
        String inputLabel,
        String value
    ) {
        Minecraft minecraft = requireInPlay();
        Screen screen = requireExactScreen(minecraft, expectedScreenClass, expectedTitle);
        EditBox matched = null;
        for (var child : screen.children()) {
            if (child instanceof EditBox input && input.getMessage().getString().equals(inputLabel)) {
                if (matched != null) {
                    throw new IllegalStateException("screen input label is ambiguous");
                }
                matched = input;
            }
        }
        if (matched == null) {
            throw new IllegalStateException("screen input label was not found");
        }
        if (!matched.active || !matched.visible) {
            throw new IllegalStateException("screen input is not enabled and visible");
        }
        if (value.length() > editableInputLimit(matched)) {
            throw new IllegalArgumentException("value exceeds the native input maximum length");
        }
        screen.setFocused(matched);
        matched.setValue(value);
        if (MinecraftGuiAccess.screen(minecraft) != screen || !screen.children().contains(matched)) {
            throw new IllegalStateException("screen input became stale during the edit");
        }
        if (!matched.getValue().equals(value)) {
            throw new IllegalStateException("native input rejected or truncated the requested value");
        }
    }

    private static int editableInputLimit(EditBox input) {
        try {
            if (editBoxMaxLength == null) {
                Field maximum = EditBox.class.getDeclaredField("maxLength");
                Field editable = EditBox.class.getDeclaredField("isEditable");
                maximum.setAccessible(true);
                editable.setAccessible(true);
                editBoxMaxLength = maximum;
                editBoxEditable = editable;
            }
            if (!editBoxEditable.getBoolean(input)) {
                throw new IllegalStateException("screen input is not editable");
            }
            return editBoxMaxLength.getInt(input);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("native EditBox input bounds are unavailable", error);
        }
    }

    private static Screen requireExactScreen(
        Minecraft minecraft,
        String expectedScreenClass,
        String expectedTitle
    ) {
        Screen screen = MinecraftGuiAccess.screen(minecraft);
        if (screen == null) {
            throw new IllegalStateException("no client screen is open");
        }
        String actualScreenClass = screen.getClass().getName();
        if (!actualScreenClass.equals(expectedScreenClass)) {
            throw new IllegalStateException("screen class mismatch: " + actualScreenClass);
        }
        String actualTitle = screen.getTitle().getString();
        if (!actualTitle.equals(expectedTitle)) {
            throw new IllegalStateException("screen title mismatch: " + actualTitle);
        }
        return screen;
    }

    private static void pressExactButton(
        Screen screen,
        String buttonLabel,
        String screenKind
    ) {
        List<Button> matches = screen.children().stream()
            .filter(Button.class::isInstance)
            .map(Button.class::cast)
            .filter(button -> button.getMessage().getString().equals(buttonLabel))
            .toList();
        if (matches.size() != 1) {
            throw new IllegalStateException(
                screenKind + " button match count: " + matches.size()
            );
        }
        Button button = matches.getFirst();
        if (!button.active || !button.visible) {
            throw new IllegalStateException(screenKind + " button is not enabled");
        }
        button.onPress(BUTTON_INPUT);
    }

    @Override
    public void openInventory() {
        Minecraft minecraft = requireInPlay();
        MinecraftGuiAccess.setScreen(minecraft, new InventoryScreen(minecraft.player));
    }

    @Override
    public void respawn(Duration timeout) throws Exception {
        respawn(new MinecraftScenarioClient(new MinecraftClientExecutor()), timeout);
    }

    @Override
    public void respawnWithInputs(List<String> inputs, int ticks, Duration timeout) throws Exception {
        MinecraftClientExecutor executor = new MinecraftClientExecutor();
        executor.callOnClientThread(() -> {
            validateInputs(inputs);
            return null;
        });
        try {
            executor.callOnClientThread(() -> {
                Minecraft minecraft = requireInPlay();
                for (String input : inputs) {
                    setInput(minecraft, input, true);
                }
                return null;
            });
            respawn(new MinecraftScenarioClient(executor), timeout);
            waitTicks(ticks);
        } finally {
            executor.callOnClientThread(() -> {
                Minecraft minecraft = Minecraft.getInstance();
                for (String input : inputs) {
                    setInput(minecraft, input, false);
                }
                return null;
            });
        }
    }

    static void respawn(ScenarioClient client, Duration timeout) throws Exception {
        boolean respawned = client.performRespawn(timeout);
        if (!respawned) {
            throw new TimeoutException("client respawn was not confirmed");
        }
    }

    @Override
    public JsonObject quickMoveContainerSlot(int slot, java.time.Duration timeout) throws Exception {
        boolean confirmed = new MinecraftScenarioClient(new MinecraftClientExecutor())
            .quickMoveContainerSlot(slot, timeout);
        if (!confirmed) {
            throw new TimeoutException("server did not confirm quick move for container slot " + slot);
        }
        JsonObject result = new JsonObject();
        result.addProperty("confirmed", true);
        result.addProperty("slot", slot);
        return result;
    }

    @Override
    public JsonObject clickContainerSlot(int slot, String button, java.time.Duration timeout) throws Exception {
        boolean confirmed = new MinecraftScenarioClient(new MinecraftClientExecutor())
            .clickContainerSlot(slot, button, timeout);
        if (!confirmed) {
            throw new TimeoutException("server did not confirm " + button + " click for container slot " + slot);
        }
        JsonObject result = new JsonObject();
        result.addProperty("confirmed", true);
        result.addProperty("slot", slot);
        result.addProperty("button", button);
        return result;
    }

    @Override
    public JsonObject clickContainerButton(int buttonId, java.time.Duration timeout) throws Exception {
        boolean confirmed = new MinecraftScenarioClient(new MinecraftClientExecutor())
            .clickContainerButton(buttonId, timeout);
        if (!confirmed) {
            throw new TimeoutException("server did not confirm container button " + buttonId);
        }
        JsonObject result = new JsonObject();
        result.addProperty("confirmed", true);
        result.addProperty("button_id", buttonId);
        return result;
    }

    @Override
    public void sendChat(String message, boolean command) {
        Minecraft minecraft = requireInPlay();
        if (command) {
            String normalized = message.startsWith("/") ? message.substring(1) : message;
            if (normalized.isBlank()) {
                throw new IllegalArgumentException("command must not be blank");
            }
            minecraft.getConnection().sendCommand(normalized);
        } else {
            minecraft.getConnection().sendChat(message);
        }
    }

    @Override
    public JsonObject dropSelectedItem(String itemId, int count, java.time.Duration timeout)
        throws Exception {
        MinecraftScenarioClient client = new MinecraftScenarioClient(new MinecraftClientExecutor());
        int before = client.inventoryCount(itemId);
        ScenarioBlockTarget target = client.dropSelectedItem(itemId, count, timeout);
        int after = client.inventoryCount(itemId);
        int expectedAfter = Math.max(0, before - count);
        if (after > expectedAfter) {
            throw new IllegalStateException(
                "selected item debit was not confirmed expected_at_most="
                    + expectedAfter
                    + " actual="
                    + after
            );
        }
        if (!client.waitForVisibleItemDrop(itemId, target, timeout)) {
            throw new IllegalStateException("dropped item entity did not become visible: " + itemId);
        }

        JsonObject result = new JsonObject();
        result.addProperty("status", "confirmed");
        result.addProperty("item_id", itemId);
        result.addProperty("count", count);
        result.addProperty("inventory_before", before);
        result.addProperty("inventory_after", after);
        result.addProperty("visible", true);
        result.addProperty("x", target.x());
        result.addProperty("y", target.y());
        result.addProperty("z", target.z());
        return result;
    }

    private static JsonObject waitForItemVisibility(
        String itemId,
        int x,
        int y,
        int z,
        java.time.Duration timeout,
        boolean visible
    ) throws Exception {
        MinecraftScenarioClient client = new MinecraftScenarioClient(new MinecraftClientExecutor());
        ScenarioBlockTarget target = new ScenarioBlockTarget(x, y, z, "up", "mcp-item-wait", itemId);
        boolean matched = visible
            ? client.waitForVisibleItemDrop(itemId, target, timeout)
            : client.waitForNoVisibleItemDrop(itemId, target, timeout);
        if (!matched) {
            throw new IllegalStateException(
                "item visibility did not become " + visible + " near " + x + "," + y + "," + z
            );
        }
        JsonObject result = new JsonObject();
        result.addProperty("matched", true);
        result.addProperty("item_id", itemId);
        result.addProperty("visible", visible);
        result.addProperty("x", x);
        result.addProperty("y", y);
        result.addProperty("z", z);
        return result;
    }

    @Override
    public Path screenshot(Path path) throws Exception {
        Path directory = screenshotBaseDirectory(path);
        Files.createDirectories(directory.resolve("screenshots"));
        boolean vanillaFrame = Boolean.getBoolean("krasnokamen.client.vanillaEvents");
        if (!vanillaFrame && VanillaFrameCapture.platformHooksAvailable()) {
            try (var capture = new VanillaFrameCapture.PlatformRequest()) {
                return capture.write(path);
            }
        }
        CompletableFuture<JsonArray> completion = vanillaFrame
                ? VanillaFrameCapture.request(directory, path)
                : new CompletableFuture<>();
        if (!vanillaFrame) {
            new MinecraftClientExecutor().callOnClientThread(() -> {
                Minecraft minecraft = Minecraft.getInstance();
                Screenshot.grab(
                        directory.toFile(),
                        path.getFileName().toString(),
                        MinecraftGuiAccess.mainRenderTarget(minecraft),
                        1,
                        message -> completion.complete(new JsonArray()));
                return null;
            });
        }
        JsonArray gait = VanillaFrameCapture.await(completion);
        if (!Files.isRegularFile(path)) {
            throw new IllegalStateException("screenshot was not written: " + path);
        }
        if (vanillaFrame) {
            Files.writeString(path.resolveSibling(path.getFileName() + ".gait.json"), gait.toString());
        }
        return path;
    }

    static JsonArray renderedGait(Minecraft minecraft) {
        JsonArray result = new JsonArray();
        var renderState = (net.minecraft.client.renderer.state.GameRenderState) MinecraftGuiAccess.renderState(minecraft);
        for (var state : renderState.levelRenderState.entityRenderStates) {
            if (state instanceof net.minecraft.client.renderer.entity.state.LivingEntityRenderState living) {
                JsonObject item = new JsonObject();
                item.addProperty("entity_type", BuiltInRegistries.ENTITY_TYPE.getKey(living.entityType).toString());
                item.addProperty("x", living.x);
                item.addProperty("y", living.y);
                item.addProperty("z", living.z);
                item.addProperty("walk_position", living.walkAnimationPos);
                item.addProperty("walk_speed", living.walkAnimationSpeed);
                if (living instanceof ZombieRenderState zombie) {
                    var subject = VanillaFrameCapture.shieldSubject(zombie);
                    if (subject != null) {
                        Vec3 center = new Vec3(zombie.x, zombie.y + zombie.boundingBoxHeight / 2, zombie.z);
                        Vec3 projected = minecraft.gameRenderer.projectPointToScreen(center);
                        item.addProperty("entity_uuid", subject.getUUID().toString());
                        item.addProperty("alive", subject.isAlive() && zombie.deathTime == 0);
                        item.addProperty("raised_shield",
                            zombie.leftArmPose == ArmPose.BLOCK || zombie.rightArmPose == ArmPose.BLOCK);
                        item.addProperty("screen_x", projected.x);
                        item.addProperty("screen_y", projected.y);
                        item.addProperty("screen_z", projected.z);
                        item.addProperty("clear_view", MinecraftGuiAccess.screen(minecraft) == null
                            && MinecraftGuiAccess.overlay(minecraft) == null
                            && minecraft.level.clip(new ClipContext(renderState.levelRenderState.cameraRenderState.pos,
                                center, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, CollisionContext.empty()))
                                .getType() == HitResult.Type.MISS);
                    }
                }
                result.add(item);
            }
        }
        return result;
    }

    static Path screenshotBaseDirectory(Path path) {
        Path directory = path.getParent();
        if (directory == null) {
            throw new IllegalArgumentException("screenshot path must be inside a screenshots directory");
        }
        Path directoryName = directory.getFileName();
        if (directoryName == null || !"screenshots".equals(directoryName.toString())) {
            throw new IllegalArgumentException("screenshot path must be inside a screenshots directory");
        }
        Path baseDirectory = directory.getParent();
        return baseDirectory == null ? Path.of(".") : baseDirectory;
    }

    @Override
    public ClientScenarioReport runScenario(String id, Path screenshotsDir) {
        if (DistantHorizonsScenario.supports(id)) {
            return new DistantHorizonsScenario().run(id, screenshotsDir);
        }
        ScenarioClient client = new MinecraftScenarioClient(new MinecraftClientExecutor());
        if (VanillaUiSmokeScenario.supports(id)) {
            return new VanillaUiSmokeScenario(new MinecraftClientExecutor(), client, this, screenshotsDir).run(id);
        }
        if (PlayableBuildingPlacementScenario.supports(id)) {
            return new PlayableBuildingPlacementScenario().run(id, screenshotsDir, client);
        }
        if (PlayableRealClientLoopScenario.supports(id)) {
            return new PlayableRealClientLoopScenario().run(id, screenshotsDir, client);
        }
        if (M94BlocksFluidsFarmingDropsScenario.ID.equals(id)) {
            return new M94BlocksFluidsFarmingDropsScenario().run(id, screenshotsDir, client);
        }
        if (M94SolidBlockScenario.ID.equals(id)) {
            return new M94SolidBlockScenario().run(id, screenshotsDir, client);
        }
        if (M94WaterBucketScenario.ID.equals(id)) {
            return new M94WaterBucketScenario().run(id, screenshotsDir, client);
        }
        if (M94SignsBedsCampfiresScenario.ID.equals(id)) {
            return new M94SignsBedsCampfiresScenario().run(id, screenshotsDir, client);
        }
        if (M94EntitiesCombatDeathRespawnScenario.ID.equals(id)) {
            return new M94EntitiesCombatDeathRespawnScenario().run(id, screenshotsDir, client);
        }
        if (M94SaveRestartVisibilityScenario.supports(id)) {
            return new M94SaveRestartVisibilityScenario().run(id, screenshotsDir, client);
        }
        if (M94M40M41RouteScenario.supports(id)) {
            return new M94M40M41RouteScenario().run(id, screenshotsDir, client);
        }
        if (M94SignScenario.ID.equals(id)) {
            return new M94SignScenario().run(id, screenshotsDir, client);
        }
        if (M94InventoryCraftingScenario.supports(id)) {
            return new M94InventoryCraftingScenario().run(id, screenshotsDir, client);
        }
        if (M94EnchantingScenario.ID.equals(id)) {
            return new M94EnchantingScenario().run(id, screenshotsDir, client);
        }
        return new M94RejectedBlockScenario().run(id, screenshotsDir, client);
    }

    @Override
    public void disconnect() {
        ClientStateEvents.clearItemTakenEvents();
        Minecraft minecraft = Minecraft.getInstance();
        ClientPacketListener listener = minecraft.getConnection();
        DisconnectSequence.run(
            () -> closeNetworkConnection(listener),
            minecraft::disconnectWithProgressScreen
        );
    }

    private static void closeNetworkConnection(ClientPacketListener listener) {
        if (listener == null) {
            return;
        }
        Connection connection = listener.getConnection();
        if (connection != null) {
            try {
                Class<?> componentType = Class.forName("net.minecraft.network.chat.Component");
                Object reason = componentType
                    .getMethod("literal", String.class)
                    .invoke(null, "Krasnokamen real-client agent disconnect");
                Method disconnect = Connection.class.getMethod("disconnect", componentType);
                disconnect.invoke(connection, reason);
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("failed to close client network connection", error);
            }
        }
    }

    private static String blockIdAt(int x, int y, int z) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null) {
            return "minecraft:air";
        }
        return BuiltInRegistries.BLOCK
            .getKey(minecraft.level.getBlockState(new BlockPos(x, y, z)).getBlock())
            .toString();
    }

    private static void validateInputs(List<String> inputs) {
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
                            "sprint", "attack", "use", "swap_offhand" -> { }
                    default -> throw new IllegalArgumentException("unsupported input key: " + input);
                }
            }
        }
    }

    private static void setInput(Minecraft minecraft, String input, boolean down)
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

    private record NavigationTarget(BlockPos position, BlockNavigation.Route route) {
    }

    private static Minecraft requireInPlay() {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.player == null || minecraft.level == null || minecraft.gameMode == null) {
            throw new IllegalStateException("client is not in play");
        }
        return minecraft;
    }
}
