package com.rtsbuilding.rtsbuilding.server.tracking;

import com.rtsbuilding.rtsbuilding.RtsbuildingMod;
import com.rtsbuilding.rtsbuilding.compat.sophisticatedbackpacks.RtsBackpackCompat;
import com.rtsbuilding.rtsbuilding.server.camera.RtsCameraManager;
import com.rtsbuilding.rtsbuilding.server.data.PlacedBlockTrackerData;
import com.rtsbuilding.rtsbuilding.server.service.RtsProgressRefresher;
import com.rtsbuilding.rtsbuilding.server.service.ServiceRegistry;
import com.rtsbuilding.rtsbuilding.server.service.mining.RtsMiningDropCapture;
import com.rtsbuilding.rtsbuilding.server.service.resolver.RtsLinkedStorageBlockEventHandler;
import com.rtsbuilding.rtsbuilding.server.storage.session.RtsStorageSession;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.ExplosionEvent;

import java.util.List;

/**
 * 方块放置/破坏/爆炸追踪事件处理器。
 *
 * <p>严格排除 {@link FakePlayer}（自动化机器/种植站/部署器/采石场），仅在真实玩家处于
 * RTS 建造模式下时写入 {@link PlacedBlockTrackerData}；非 RTS 放置、假人覆盖与爆炸均只清理旧凭据而不新增记录。</p>
 */
@EventBusSubscriber(modid = RtsbuildingMod.MODID)
public final class RtsBlockTrackingEvents {
    /** 手动放置门/床等双格多部件方块的上限；超出视为树苗催熟等自然生成结构，只清理旧凭据不作为建造凭据记录。 */
    private static final int MAX_MANUAL_MULTI_PLACE_SNAPSHOTS = 4;

    private RtsBlockTrackingEvents() {
    }

    @SubscribeEvent
    public static void onEntityPlace(BlockEvent.EntityPlaceEvent event) {
        if (event.isCanceled()) {
            return;
        }
        if (!(event.getLevel() instanceof ServerLevel serverLevel)) {
            return;
        }
        if (!(event.getEntity() instanceof ServerPlayer player)) {
            PlacedBlockTrackerData.clearIfLoaded(serverLevel, event.getPos());
            return;
        }
        if (player instanceof FakePlayer) {
            PlacedBlockTrackerData.clearIfLoaded(serverLevel, event.getPos());
            return;
        }
        BlockPos pos = event.getPos();
        BlockState actualState = serverLevel.getBlockState(pos);
        PlacedBlockTrackerData tracker = PlacedBlockTrackerData.get(serverLevel);
        if (RtsCameraManager.isActive(player)) {
            tracker.markPlaced(pos, player.getUUID(), actualState);
        } else {
            tracker.clear(pos);
        }
        if (RtsBackpackCompat.isAvailable() && actualState.hasBlockEntity()) {
            BlockPos immutablePos = pos.immutable();
            serverLevel.getServer().execute(
                    () -> RtsLinkedStorageBlockEventHandler.onLinkedStorageBlockPlaced(serverLevel, immutablePos));
        }
        RtsStorageSession session = ServiceRegistry.getInstance().session().getIfPresent(player);
        if (session != null) {
            RtsProgressRefresher.refreshWorkflowProgress(player, session);
        }
    }

    @SubscribeEvent
    public static void onEntityMultiPlace(BlockEvent.EntityMultiPlaceEvent event) {
        if (event.isCanceled()) {
            return;
        }
        if (!(event.getLevel() instanceof ServerLevel serverLevel)) {
            return;
        }
        List<BlockSnapshot> snapshots = event.getReplacedBlockSnapshots();
        if (!(event.getEntity() instanceof ServerPlayer player) || player instanceof FakePlayer) {
            for (BlockSnapshot snapshot : snapshots) {
                PlacedBlockTrackerData.clearIfLoaded(serverLevel, snapshot.getPos());
            }
            return;
        }
        boolean trackRtsPlacement = RtsCameraManager.isActive(player)
                && snapshots.size() <= MAX_MANUAL_MULTI_PLACE_SNAPSHOTS;
        PlacedBlockTrackerData tracker = PlacedBlockTrackerData.get(serverLevel);
        boolean checkBackpacks = RtsBackpackCompat.isAvailable();
        for (BlockSnapshot snapshot : snapshots) {
            BlockPos snapPos = snapshot.getPos();
            BlockState actualState = serverLevel.getBlockState(snapPos);
            if (trackRtsPlacement) {
                tracker.markPlaced(snapPos, player.getUUID(), actualState);
            } else {
                tracker.clear(snapPos);
            }
            if (checkBackpacks && actualState.hasBlockEntity()) {
                BlockPos immutablePos = snapPos.immutable();
                serverLevel.getServer().execute(
                        () -> RtsLinkedStorageBlockEventHandler.onLinkedStorageBlockPlaced(serverLevel, immutablePos));
            }
        }
        RtsStorageSession session = ServiceRegistry.getInstance().session().getIfPresent(player);
        if (session != null) {
            RtsProgressRefresher.refreshWorkflowProgress(player, session);
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onBreak(BlockEvent.BreakEvent event) {
        if (event.isCanceled()) {
            return;
        }
        if (!(event.getPlayer() instanceof ServerPlayer player)) {
            return;
        }
        if (!(event.getLevel() instanceof ServerLevel serverLevel)) {
            return;
        }
        BlockPos pos = event.getPos();
        if (player instanceof FakePlayer) {
            PlacedBlockTrackerData.clearIfLoaded(serverLevel, pos);
            RtsLinkedStorageBlockEventHandler.onLinkedStorageBlockBroken(serverLevel, pos);
            return;
        }
        if (RtsMiningDropCapture.isInstantRecoveryTarget(player, serverLevel, pos)) {
            return;
        }
        PlacedBlockTrackerData.get(serverLevel).clear(pos);
        RtsLinkedStorageBlockEventHandler.onLinkedStorageBlockBroken(serverLevel, pos);
        RtsStorageSession session = ServiceRegistry.getInstance().session().getIfPresent(player);
        if (session != null) {
            RtsProgressRefresher.refreshWorkflowProgress(player, session);
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onExplosionDetonate(ExplosionEvent.Detonate event) {
        if (!(event.getLevel() instanceof ServerLevel serverLevel)) {
            return;
        }
        for (BlockPos pos : event.getAffectedBlocks()) {
            PlacedBlockTrackerData.clearIfLoaded(serverLevel, pos);
            RtsLinkedStorageBlockEventHandler.onLinkedStorageBlockBroken(serverLevel, pos);
        }
    }
}
