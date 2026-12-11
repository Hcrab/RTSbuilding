package com.rtsbuilding.rtsbuilding.server.service;

import com.rtsbuilding.rtsbuilding.RtsbuildingMod;
import com.rtsbuilding.rtsbuilding.compat.remote.RtsRemoteMenuCompat;
import com.rtsbuilding.rtsbuilding.network.storage.S2CRtsRemoteMenuHintPayload;
import com.rtsbuilding.rtsbuilding.server.camera.RtsCameraManager;
import com.rtsbuilding.rtsbuilding.server.network.RtsClientboundPackets;
import com.rtsbuilding.rtsbuilding.server.storage.session.RtsStorageSession;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchStartPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerLevelAccess;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerContainerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;

import java.lang.reflect.Field;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Predicate;

/**
 * 远程菜单管理服务——处理 RTS 模式下远程打开容器菜单的校验绕过和状态追踪。
 *
 * <p>RTS 相机模式下玩家与世界中的容器方块距离很远，
 * 原版的 {@code Container.stillValid()} 和 {@code ContainerLevelAccess.evaluate()}
 * 会因距离校验失败而关闭菜单。此服务通过反射替换这些校验组件，
 * 使远程菜单能够保持打开状态。
 *
 * <p><b>核心方法：</b>
 * <ul>
 *   <li>{@link #relaxOpenedMenuValidation(AbstractContainerMenu)} —
 *       通过反射扫描菜单的 {@link Container} 和 {@link ContainerLevelAccess} 字段，
 *       替换为始终有效的包装器（{@link AlwaysValidContainer}、{@link RelaxedContainerLevelAccess}）</li>
 *   <li>{@link #markRemoteMenuOpen(ServerPlayer, RtsStorageSession, AbstractContainerMenu, BlockPos)} —
 *       记录远程菜单的容器 ID 和位置，标记服务端远程菜单状态</li>
 *   <li>{@link #clearValidation(ServerPlayer, RtsStorageSession)} — 清除远程菜单状态</li>
 *   <li>{@link #closeTracked(ServerPlayer, RtsStorageSession)} — 关闭跟踪的远程菜单</li>
 *   <li>{@link #sendRemoteMenuOpenHint(ServerPlayer, BlockPos)} —
 *       发送远程菜单打开提示包，刷新客户端的方块状态和方块实体数据</li>
 * </ul>
 *
 * <p><b>内部包装器：</b>
 * <ul>
 *   <li>{@link AlwaysValidContainer} — {@code stillValid()} 始终返回 {@code true}</li>
 *   <li>{@link RelaxedContainerLevelAccess} — {@code evaluate()} 对 {@code Boolean} 结果强制返回 {@code true}</li>
 * </ul>
 *
 * <p><b>设计特点：</b>
 * <ul>
 *   <li>通过反射遍历菜单类及其所有父类的字段，兼容各种模组菜单</li>
 *   <li>ChestMenu 保留其原始 Container 身份（preserveContainerIdentity=true）</li>
 *   <li>反射访问不可访问或 final 字段时静默忽略，不破坏菜单功能</li>
 * </ul>
 */
@EventBusSubscriber(modid = RtsbuildingMod.MODID)
public final class RtsRemoteMenuService {
    private static final long DEFERRED_OPEN_MAX_AGE_TICKS = 20L;
    private static final RemoteMenuOpenExpectationTracker OPEN_EXPECTATIONS =
            new RemoteMenuOpenExpectationTracker();

    private RtsRemoteMenuService() {
    }

    public static void relaxOpenedMenuValidation(AbstractContainerMenu menu) {
        relaxOpenedMenuValidation(menu, player ->
                player != null && player.isAlive() && !player.isRemoved() && RtsCameraManager.isActive(player));
    }

    public static void relaxOpenedMenuValidation(
            AbstractContainerMenu menu, Predicate<ServerPlayer> validityCheck) {
        if (menu == null || RtsRemoteMenuCompat.isRemoteMenuPersistenceDisabledForProbe()) {
            return;
        }
        boolean preserveContainerIdentity = menu instanceof ChestMenu;
        Class<?> type = menu.getClass();
        while (type != null && type != Object.class) {
            for (Field field : type.getDeclaredFields()) {
                try {
                    field.setAccessible(true);
                    Class<?> fieldType = field.getType();

                    if (ContainerLevelAccess.class.isAssignableFrom(fieldType)) {
                        Object current = field.get(menu);
                        if (current instanceof ContainerLevelAccess access
                                && !(access instanceof RelaxedContainerLevelAccess)) {
                            field.set(menu, new RelaxedContainerLevelAccess(access, validityCheck));
                        } else if (current == null) {
                            field.set(menu, ContainerLevelAccess.NULL);
                        }
                        continue;
                    }

                    if (fieldType == Container.class && !preserveContainerIdentity) {
                        Object current = field.get(menu);
                        if (current instanceof Container delegate && !(delegate instanceof AlwaysValidContainer)) {
                            field.set(menu, new AlwaysValidContainer(delegate, validityCheck));
                        }
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
                    // 第三方字段不可访问、不可替换或类链接失败时保留原值；统一服务端闸门仍会兜底。
                }
            }
            type = type.getSuperclass();
        }
    }

    public static void markRemoteMenuOpen(ServerPlayer player, RtsStorageSession session, AbstractContainerMenu menu, BlockPos pos) {
        if (menu == null) {
            return;
        }
        AbstractContainerMenu remoteMenu = RtsRemoteMenuCompat.wrapRemoteMenu(menu);
        if (player != null && player.containerMenu != remoteMenu) {
            player.containerMenu = remoteMenu;
        }
        BlockPos immutablePos = pos == null ? null : pos.immutable();
        if (session != null) {
            session.transfer.remoteMenuContainerId = remoteMenu.containerId;
            session.transfer.remoteMenuPos = immutablePos;
        }
        Predicate<ServerPlayer> validityCheck = createTargetValidityPredicate(player, immutablePos);
        relaxOpenedMenuValidation(remoteMenu, validityCheck);
        RtsRemoteMenuCompat.markServerRemoteMenuSession(player, remoteMenu, validityCheck);
    }

    private static Predicate<ServerPlayer> createTargetValidityPredicate(ServerPlayer opener, BlockPos targetPos) {
        if (opener == null) {
            return ignored -> false;
        }
        ResourceKey<Level> expectedDim = opener.serverLevel().dimension();
        if (targetPos == null) {
            return p -> p != null && p.isAlive() && !p.isRemoved()
                    && RtsCameraManager.isActive(p)
                    && p.serverLevel().dimension().equals(expectedDim);
        }
        ServerLevel openLevel = opener.serverLevel();
        Block expectedBlock = openLevel.hasChunkAt(targetPos)
                ? openLevel.getBlockState(targetPos).getBlock() : null;
        BlockEntity expectedBe = openLevel.hasChunkAt(targetPos)
                ? openLevel.getBlockEntity(targetPos) : null;
        return p -> {
            if (p == null || !p.isAlive() || p.isRemoved() || !RtsCameraManager.isActive(p)) {
                return false;
            }
            ServerLevel level = p.serverLevel();
            if (!level.dimension().equals(expectedDim)
                    || !level.hasChunkAt(targetPos)
                    || !RtsCameraManager.isWithinActionRange(p, targetPos)) {
                return false;
            }
            if (expectedBlock != null && !level.getBlockState(targetPos).is(expectedBlock)) {
                return false;
            }
            if (expectedBe != null && (expectedBe.isRemoved() || level.getBlockEntity(targetPos) != expectedBe)) {
                return false;
            }
            return true;
        };
    }

    public static void clearValidation(ServerPlayer player, RtsStorageSession session) {
        if (session != null) {
            session.transfer.remoteMenuContainerId = -1;
            session.transfer.remoteMenuPos = null;
        }
        RtsRemoteMenuCompat.clearServerRemoteMenu(player);
    }

    public static void closeTracked(ServerPlayer player, RtsStorageSession session) {
        if (player == null || session == null || session.transfer.remoteMenuContainerId < 0) return;
        int trackedContainerId = session.transfer.remoteMenuContainerId;
        session.transfer.remoteMenuContainerId = -1;
        session.transfer.remoteMenuPos = null;
        // 先撤销精确跟踪，再请求服务端主动关闭；否则公共关窗闸门会把这次明确的关闭也视作距离失效。
        RtsRemoteMenuCompat.clearServerRemoteMenu(player);
        if (player.containerMenu != null
                && player.containerMenu.containerId == trackedContainerId
                && !(player.containerMenu instanceof InventoryMenu)) {
            player.closeContainer();
        }
    }

    public static void sendRemoteMenuOpenHint(ServerPlayer player, BlockPos pos) {
        if (player == null || pos == null) {
            return;
        }
        OPEN_EXPECTATIONS.expect(player.getUUID(), pos, player.level().getGameTime());
        if (!(player.level() instanceof ServerLevel level) || !level.hasChunkAt(pos)) {
            RtsClientboundPackets.sendToPlayer(player, new S2CRtsRemoteMenuHintPayload(pos));
            return;
        }
        syncRemoteTargetChunk(player, level, pos);
        RtsClientboundPackets.sendToPlayer(player, new S2CRtsRemoteMenuHintPayload(pos));
        player.connection.send(new ClientboundBlockUpdatePacket(level, pos));
        BlockEntity blockEntity = level.getBlockEntity(pos);
        if (blockEntity != null) {
            player.connection.send(ClientboundBlockEntityDataPacket.create(blockEntity));
        }
    }

    /**
     * 某些第三方 Screen 在收到开窗包时会立刻从客户端世界读取并强转目标方块实体。
     * 单发 BlockUpdate/BlockEntityData 在远方区块尚未同步时会被客户端丢弃，因此开窗前先发送一个
     * 完整区块快照。失败时只退回旧的轻量同步路径，绝不能因为兼容桥炸掉正常远程交互。
     */
    private static void syncRemoteTargetChunk(ServerPlayer player, ServerLevel level, BlockPos pos) {
        try {
            // 已在玩家正常追踪视图中的区块拥有完整的客户端生命周期与第三方多方块注册状态。
            // 重发整块快照会替换客户端区块，并可能清空 Extreme Reactors 一类模组仅存于客户端的控制器关联。
            if (player.getChunkTrackingView().contains(pos.getX() >> 4, pos.getZ() >> 4)) {
                return;
            }
            LevelChunk chunk = level.getChunkAt(pos);
            player.connection.send(ClientboundChunkBatchStartPacket.INSTANCE);
            player.connection.send(new ClientboundLevelChunkWithLightPacket(
                    chunk, level.getLightEngine(), null, null));
            player.connection.send(new ClientboundChunkBatchFinishedPacket(1));
        } catch (RuntimeException exception) {
            RtsbuildingMod.LOGGER.warn(
                    "[RTS-GUI-SERVER] failed to sync remote target chunk at {}; falling back to block updates",
                    pos.toShortString(), exception);
        }
    }

    @SubscribeEvent
    public static void onContainerOpened(PlayerContainerEvent.Open event) {
        if (!(event.getEntity() instanceof ServerPlayer player) || !RtsCameraManager.isActive(player)) {
            return;
        }
        Optional<BlockPos> expectedTarget = OPEN_EXPECTATIONS.consume(
                player.getUUID(), player.level().getGameTime(), DEFERRED_OPEN_MAX_AGE_TICKS);
        if (expectedTarget.isEmpty()) {
            return;
        }
        AbstractContainerMenu menu = event.getContainer();
        RtsStorageSession session = ServiceRegistry.getInstance().session().getIfPresent(player);
        if (menu == null || menu instanceof InventoryMenu || session == null) {
            return;
        }
        markRemoteMenuOpen(player, session, menu, expectedTarget.get());
        RtsbuildingMod.LOGGER.info(
                "[RTS-GUI-SERVER] adopted-open player={} target={} containerId={} menu={}",
                player.getGameProfile().getName(),
                expectedTarget.get().toShortString(),
                menu.containerId,
                menu.getClass().getName());
    }

    @SubscribeEvent
    public static void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        OPEN_EXPECTATIONS.clear(event.getEntity().getUUID());
    }

    private static final class AlwaysValidContainer implements Container {
        private final Container delegate;
        private final Predicate<ServerPlayer> validityCheck;

        private AlwaysValidContainer(Container delegate, Predicate<ServerPlayer> validityCheck) {
            this.delegate = delegate;
            this.validityCheck = validityCheck;
        }

        @Override
        public int getContainerSize() {
            return this.delegate.getContainerSize();
        }

        @Override
        public boolean isEmpty() {
            return this.delegate.isEmpty();
        }

        @Override
        public ItemStack getItem(int slot) {
            return this.delegate.getItem(slot);
        }

        @Override
        public ItemStack removeItem(int slot, int amount) {
            return this.delegate.removeItem(slot, amount);
        }

        @Override
        public ItemStack removeItemNoUpdate(int slot) {
            return this.delegate.removeItemNoUpdate(slot);
        }

        @Override
        public void setItem(int slot, ItemStack stack) {
            this.delegate.setItem(slot, stack);
        }

        @Override
        public int getMaxStackSize() {
            return this.delegate.getMaxStackSize();
        }

        @Override
        public void setChanged() {
            this.delegate.setChanged();
        }

        @Override
        public boolean stillValid(net.minecraft.world.entity.player.Player player) {
            if (player instanceof ServerPlayer serverPlayer && validityCheck != null) {
                return validityCheck.test(serverPlayer) || this.delegate.stillValid(player);
            }
            return player != null && player.isAlive() && !player.isRemoved();
        }

        @Override
        public void startOpen(net.minecraft.world.entity.player.Player player) {
            this.delegate.startOpen(player);
        }

        @Override
        public void stopOpen(net.minecraft.world.entity.player.Player player) {
            this.delegate.stopOpen(player);
        }

        @Override
        public boolean canPlaceItem(int slot, ItemStack stack) {
            return this.delegate.canPlaceItem(slot, stack);
        }

        @Override
        public void clearContent() {
            this.delegate.clearContent();
        }
    }

    private static final class RelaxedContainerLevelAccess implements ContainerLevelAccess {
        private final ContainerLevelAccess delegate;
        private final Predicate<ServerPlayer> validityCheck;

        private RelaxedContainerLevelAccess(
                ContainerLevelAccess delegate, Predicate<ServerPlayer> validityCheck) {
            this.delegate = delegate == null ? ContainerLevelAccess.NULL : delegate;
            this.validityCheck = validityCheck;
        }

        @Override
        public <T> Optional<T> evaluate(BiFunction<Level, BlockPos, T> evaluator) {
            Optional<T> result = this.delegate.evaluate(evaluator);
            if (result.isPresent() && result.get() instanceof Boolean boolValue && !boolValue) {
                boolean allowed = this.delegate.evaluate((level, pos) -> {
                    if (!(level instanceof ServerLevel serverLevel)) return true;
                    if (!serverLevel.hasChunkAt(pos)) return false;
                    return !serverLevel.getBlockState(pos).isAir();
                }).orElse(Boolean.FALSE);
                if (allowed) {
                    @SuppressWarnings("unchecked")
                    T forcedTrue = (T) Boolean.TRUE;
                    return Optional.of(forcedTrue);
                }
            }
            return result;
        }

        @Override
        public void execute(BiConsumer<Level, BlockPos> consumer) {
            this.delegate.execute(consumer);
        }
    }
}
