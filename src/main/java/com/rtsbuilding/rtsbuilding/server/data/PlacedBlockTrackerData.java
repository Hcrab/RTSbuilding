package com.rtsbuilding.rtsbuilding.server.data;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.BambooSaplingBlock;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CactusBlock;
import net.minecraft.world.level.block.CocoaBlock;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.FungusBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.SaplingBlock;
import net.minecraft.world.level.block.StemBlock;
import net.minecraft.world.level.block.SugarCaneBlock;
import net.minecraft.world.level.block.AttachedStemBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.saveddata.SavedData;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;

/**
 * 服务端世界中的已放置方块凭据仓库（有界、零重哈希、自动净化压缩版）。
 *
 * <p>仅服务于 RTS 建造放置方块的瞬时精准回收与撤销代际校验：</p>
 * <ul>
 *   <li>严格有界（每维度上限 {@link #MAX_RETAINED_ENTRIES} 条），使用 {@link Long2ObjectLinkedOpenHashMap}
 *       在 O(1) 常数时间内淘汰最旧记录，彻底杜绝存档无限膨胀。</li>
 *   <li>自动过滤流体、火焰、农作物/树苗及不可破坏方块；读取超大旧存档（如数百万条记录）时，
 *       仅在原始数组上 O(N) 筛选最新有效记录并一次性精确预分配容量，避免全表 rehash 与海量对象分配，
 *       同时自动置脏以在下一次世界保存时移除冗余 {@code placed} shadow 数组并写回压缩后的紧凑存档。</li>
 * </ul>
 */
public final class PlacedBlockTrackerData extends SavedData {
    private static final String DATA_NAME = "rtsbuilding_placed_blocks";
    private static final String KEY_SCHEMA = "schema";
    private static final String KEY_PLACED_SHADOW = "placed";
    private static final String KEY_POSITIONS = "positions";
    private static final String KEY_BLOCK_PALETTE = "block_palette";
    private static final String KEY_BLOCK_INDICES = "block_indices";
    private static final String KEY_OWNER_PALETTE = "owner_palette";
    private static final String KEY_OWNER_INDICES = "owner_indices";
    private static final String KEY_GENERATIONS = "generations";
    private static final String KEY_KINDS = "kinds";
    private static final String KEY_NEXT_GENERATION = "next_generation";

    /** V2 的当前格式；schema 缺失时才进入 V1 placed shadow 兼容路径。 */
    public static final int SCHEMA_VERSION = 2;
    /** 每维度保留的最大有效凭据数（覆盖最大 200,000 蓝图并预留充裕建造窗口，且兼容旧版 <=1,000,000 限制）。 */
    public static final int MAX_RETAINED_ENTRIES = 262_144;
    /** 保留源码兼容常量。 */
    @Deprecated
    public static final int MAX_TRACKED_ENTRIES = MAX_RETAINED_ENTRIES;

    private static final int DEFAULT_INITIAL_CAPACITY = 256;
    private static final float MAP_LOAD_FACTOR = 0.75f;
    private static final int MAX_BLOCK_ID_LENGTH = 256;
    private static final ResourceLocation AIR_ID =
            ResourceLocation.fromNamespaceAndPath("minecraft", "air");

    private static final Set<String> KNOWN_UNTRACKABLE_IDS = Set.of(
            "minecraft:air",
            "minecraft:cave_air",
            "minecraft:void_air",
            "minecraft:water",
            "minecraft:lava",
            "minecraft:bubble_column",
            "minecraft:fire",
            "minecraft:soul_fire",
            "minecraft:bedrock",
            "minecraft:barrier",
            "minecraft:light",
            "minecraft:end_portal",
            "minecraft:end_portal_frame",
            "minecraft:end_gateway",
            "minecraft:nether_portal",
            "minecraft:command_block",
            "minecraft:chain_command_block",
            "minecraft:repeating_command_block",
            "minecraft:structure_block",
            "minecraft:jigsaw",
            "minecraft:wheat",
            "minecraft:carrots",
            "minecraft:potatoes",
            "minecraft:beetroots",
            "minecraft:nether_wart",
            "minecraft:melon_stem",
            "minecraft:pumpkin_stem",
            "minecraft:attached_melon_stem",
            "minecraft:attached_pumpkin_stem",
            "minecraft:cocoa",
            "minecraft:sugar_cane",
            "minecraft:bamboo_sapling"
    );

    private static final Map<ServerLevel, PlacedBlockTrackerData> LOADED_BY_LEVEL =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final Factory<PlacedBlockTrackerData> FACTORY = new Factory<>(
            PlacedBlockTrackerData::new,
            PlacedBlockTrackerData::load);

    private final Long2ObjectLinkedOpenHashMap<CredentialSnapshot> credentials;
    private long nextGeneration;

    PlacedBlockTrackerData() {
        this(DEFAULT_INITIAL_CAPACITY);
    }

    private PlacedBlockTrackerData(int expectedEntries) {
        this.credentials = new Long2ObjectLinkedOpenHashMap<>(
                Math.max(16, Math.min(MAX_RETAINED_ENTRIES, expectedEntries)), MAP_LOAD_FACTOR);
        this.nextGeneration = 1L;
    }

    /** 获取指定维度的凭据仓库；SavedData 本身按维度隔离。 */
    public static PlacedBlockTrackerData get(ServerLevel level) {
        PlacedBlockTrackerData data = level.getDataStorage().computeIfAbsent(FACTORY, DATA_NAME);
        LOADED_BY_LEVEL.put(level, data);
        return data;
    }

    /**
     * 仅在该维度凭据仓库已加载到内存时清理坐标，绝不因为假人或路过破坏而在开服阶段触发大型磁盘懒加载。
     */
    public static void clearIfLoaded(@Nullable ServerLevel level, @Nullable BlockPos pos) {
        if (level == null || pos == null) return;
        PlacedBlockTrackerData loaded = LOADED_BY_LEVEL.get(level);
        if (loaded != null) {
            loaded.clear(pos);
        }
    }

    public static void clearLoadedLevelCache() {
        LOADED_BY_LEVEL.clear();
    }

    public int size() {
        return credentials.size();
    }

    /** 判定世界方块状态是否具备瞬时精准回收追踪价值。 */
    public static boolean isTrackableBlockState(@Nullable BlockState state) {
        if (state == null || state.isAir()) return false;
        Block block = state.getBlock();
        if (block instanceof LiquidBlock
                || block instanceof BaseFireBlock
                || block instanceof CropBlock
                || block instanceof StemBlock
                || block instanceof AttachedStemBlock
                || block instanceof SaplingBlock
                || block instanceof CocoaBlock
                || block instanceof NetherWartBlock
                || block instanceof SugarCaneBlock
                || block instanceof CactusBlock
                || block instanceof BambooSaplingBlock
                || block instanceof FungusBlock) {
            return false;
        }
        try {
            if (state.getDestroySpeed(EmptyBlockGetter.INSTANCE, BlockPos.ZERO) < 0.0F) {
                return false;
            }
        } catch (RuntimeException ignored) {
            // 部分第三方方块在 getDestroySpeed 中依赖真实 BlockGetter，保守放行。
        }
        return true;
    }

    private static volatile boolean registryBootstrappedCache;

    private static boolean isMinecraftRegistryBootstrapped() {
        if (registryBootstrappedCache) return true;
        try {
            java.lang.reflect.Field field = net.minecraft.server.Bootstrap.class.getDeclaredField("isBootstrapped");
            field.setAccessible(true);
            if (field.getBoolean(null)) {
                registryBootstrappedCache = true;
                return true;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
        }
        return false;
    }

    /** 判定方块注册 ID 是否可追踪；兼容未初始化注册表的纯单元测试环境（绝不提前触发 BuiltInRegistries.<clinit>）。 */
    public static boolean isTrackableBlockId(@Nullable ResourceLocation blockId) {
        if (blockId == null || AIR_ID.equals(blockId)) return false;
        if (KNOWN_UNTRACKABLE_IDS.contains(blockId.toString())) return false;
        if (!isMinecraftRegistryBootstrapped()) return true;
        try {
            if (BuiltInRegistries.BLOCK.containsKey(blockId)) {
                Block block = BuiltInRegistries.BLOCK.get(blockId);
                if (block == Blocks.AIR) return false;
                return isTrackableBlockState(block.defaultBlockState());
            }
        } catch (RuntimeException | LinkageError ignored) {
            // 纯 JVM 单元测试未完整初始化注册表时仅依据静态黑名单过滤。
        }
        return true;
    }

    /**
     * 在实际方块已经落地后写入一条新的 V2 凭据。
     */
    public @Nullable CredentialSnapshot markPlaced(BlockPos pos, UUID owner, BlockState actualState) {
        if (!isTrackableBlockState(actualState)) {
            clear(pos);
            return null;
        }
        ResourceLocation blockId = BuiltInRegistries.BLOCK.getKey(actualState.getBlock());
        return markPlaced(pos, owner, blockId);
    }

    /** 在调用方已经解析出实际注册 ID 时写入 V2 凭据。 */
    public @Nullable CredentialSnapshot markPlaced(
            BlockPos pos, UUID owner, @Nullable ResourceLocation blockId) {
        if (pos == null) return null;
        if (!isTrackableBlockId(blockId)) {
            clear(pos);
            return null;
        }
        if (owner == null) {
            return null;
        }
        long packed = pos.asLong();
        CredentialSnapshot previous = credentials.get(packed);
        if (previous != null
                && previous.kind() == CredentialKind.V2
                && owner.equals(previous.owner())
                && blockId.equals(previous.blockId())) {
            return previous;
        }
        CredentialSnapshot snapshot = new CredentialSnapshot(
                owner, blockId, allocateGeneration(), CredentialKind.V2);
        credentials.putAndMoveToLast(packed, snapshot);
        evictOldestIfNeeded();
        setDirty();
        return snapshot;
    }

    /**
     * 仅用于 V1 兼容测试/迁移工具的显式 legacy 写入；生产放置入口不得调用它。
     */
    public void markLegacy(BlockPos pos) {
        if (pos == null) return;
        long packed = pos.asLong();
        CredentialSnapshot previous = credentials.get(packed);
        if (previous == null || previous.kind() != CredentialKind.LEGACY) {
            credentials.putAndMoveToLast(packed, CredentialSnapshot.legacy(null, allocateGeneration()));
            evictOldestIfNeeded();
            setDirty();
        }
    }

    /** 清除坐标凭据；普通破坏和回收成功都使用同一入口。 */
    public void clear(@Nullable BlockPos pos) {
        if (pos != null && credentials.remove(pos.asLong()) != null) {
            setDirty();
        }
    }

    /** 捕获不可变凭据快照；不存在时返回 null。 */
    public @Nullable CredentialSnapshot captureSnapshot(@Nullable BlockPos pos) {
        return pos == null ? null : credentials.get(pos.asLong());
    }

    /**
     * 恢复历史事务携带的凭据快照。null 表示操作成功后该坐标应没有凭据；不会把当前
     * 操作者的 UUID 写入快照。
     */
    public void restoreSnapshot(@Nullable BlockPos pos, @Nullable CredentialSnapshot snapshot) {
        if (pos == null) return;
        if (snapshot == null || (snapshot.blockId() != null && !isTrackableBlockId(snapshot.blockId()))) {
            clear(pos);
            return;
        }
        long packed = pos.asLong();
        CredentialSnapshot previous = credentials.putAndMoveToLast(packed, snapshot);
        reserveAfter(snapshot.generation());
        evictOldestIfNeeded();
        if (!snapshot.equals(previous)) {
            setDirty();
        }
    }

    /** 兼容旧调用点的只读查询；新回收逻辑应使用结构化 checkRecovery。 */
    public boolean isPlaced(BlockPos pos) {
        return pos != null && credentials.containsKey(pos.asLong());
    }

    /**
     * 按当前已加载世界状态判定一次回收资格，并在需要时惰性迁移 legacy。
     */
    public RecoveryCheck checkRecovery(ServerLevel level, BlockPos pos, @Nullable UUID actor) {
        if (level == null || pos == null || !level.isLoaded(pos)) {
            return new RecoveryCheck(RecoveryStatus.NOT_LOADED, captureSnapshot(pos));
        }
        BlockState state = level.getBlockState(pos);
        if (state.isAir()) {
            clear(pos);
            return new RecoveryCheck(RecoveryStatus.AIR, null);
        }
        if (!isTrackableBlockState(state)) {
            clear(pos);
            return new RecoveryCheck(RecoveryStatus.BLOCK_ID_MISMATCH, null);
        }
        ResourceLocation blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        return checkRecovery(pos, actor, blockId, false);
    }

    /**
     * 纯数据版本的回收资格判定，便于契约/unit 测试复用同一匹配规则。
     */
    public RecoveryCheck checkRecovery(
            BlockPos pos, @Nullable UUID actor, @Nullable ResourceLocation actualBlockId,
            boolean actualIsAir) {
        CredentialSnapshot stored = captureSnapshot(pos);
        if (stored == null) return new RecoveryCheck(RecoveryStatus.NOT_TRACKED, null);
        if (actualIsAir || actualBlockId == null) {
            clear(pos);
            return new RecoveryCheck(RecoveryStatus.AIR, null);
        }
        if (!isTrackableBlockId(actualBlockId)) {
            clear(pos);
            return new RecoveryCheck(RecoveryStatus.BLOCK_ID_MISMATCH, stored);
        }
        if (stored.blockId() == null) {
            CredentialSnapshot migrated = stored.asLegacyForBlock(actualBlockId);
            credentials.put(pos.asLong(), migrated);
            reserveAfter(migrated.generation());
            setDirty();
            stored = migrated;
        } else if (!actualBlockId.equals(stored.blockId())) {
            clear(pos);
            return new RecoveryCheck(RecoveryStatus.BLOCK_ID_MISMATCH, stored);
        }
        if (stored.kind() == CredentialKind.LEGACY) {
            return new RecoveryCheck(RecoveryStatus.LEGACY_MATCH, stored);
        }
        if (actor == null || !actor.equals(stored.owner())) {
            return new RecoveryCheck(RecoveryStatus.OWNER_MISMATCH, stored);
        }
        return new RecoveryCheck(RecoveryStatus.MATCH, stored);
    }

    /** 将历史/测试快照编码为小型可选 CompoundTag；缺失该字段表示旧历史。 */
    public static CompoundTag encodeSnapshot(@Nullable CredentialSnapshot snapshot) {
        CompoundTag tag = new CompoundTag();
        if (snapshot == null) return tag;
        tag.putString("block", snapshot.blockId() == null ? "" : snapshot.blockId().toString());
        tag.putLong("generation", snapshot.generation());
        tag.putByte("kind", (byte) snapshot.kind().ordinal());
        if (snapshot.owner() != null) tag.putUUID("owner", snapshot.owner());
        return tag;
    }

    /** 解码历史快照；旧字段缺失时由调用方传 null，不会伪造当前操作者 owner。 */
    public static @Nullable CredentialSnapshot decodeSnapshot(@Nullable CompoundTag tag) {
        if (tag == null) return null;
        if (tag.isEmpty()) throw new IllegalArgumentException("placed credential snapshot 为空");
        if (!tag.contains("block", Tag.TAG_STRING)
                || !tag.contains("generation", Tag.TAG_LONG)
                || !tag.contains("kind", Tag.TAG_BYTE)) {
            throw new IllegalArgumentException("placed credential snapshot 不完整");
        }
        String blockText = tag.getString("block");
        if (blockText.length() > MAX_BLOCK_ID_LENGTH) {
            throw new IllegalArgumentException("placed credential block ID 过长");
        }
        ResourceLocation blockId = blockText.isEmpty() ? null : ResourceLocation.tryParse(blockText);
        if (!blockText.isEmpty() && (blockId == null || !blockId.toString().equals(blockText))) {
            throw new IllegalArgumentException("placed credential block ID 无效");
        }
        int kindIndex = tag.getByte("kind");
        if (kindIndex < 0 || kindIndex >= CredentialKind.values().length) {
            throw new IllegalArgumentException("placed credential kind 无效");
        }
        UUID owner = tag.hasUUID("owner") ? tag.getUUID("owner") : null;
        return new CredentialSnapshot(
                owner, blockId, tag.getLong("generation"), CredentialKind.values()[kindIndex]);
    }

    @Override
    public @NotNull CompoundTag save(
            CompoundTag tag, HolderLookup.@NotNull Provider registries) {
        int count = credentials.size();
        Object2IntOpenHashMap<ResourceLocation> blockIndices = new Object2IntOpenHashMap<>(Math.min(count, 256));
        blockIndices.defaultReturnValue(-1);
        List<String> blockPalette = new ArrayList<>(Math.min(count, 256));

        Object2IntOpenHashMap<UUID> ownerIndices = new Object2IntOpenHashMap<>(Math.min(count, 32));
        ownerIndices.defaultReturnValue(-1);
        List<UUID> ownerPalette = new ArrayList<>(Math.min(count, 32));

        long[] positions = new long[count];
        int[] encodedBlocks = new int[count];
        int[] encodedOwners = new int[count];
        long[] generations = new long[count];
        byte[] kinds = new byte[count];

        int entryIndex = 0;
        ObjectIterator<Long2ObjectMap.Entry<CredentialSnapshot>> iterator =
                credentials.long2ObjectEntrySet().fastIterator();
        while (iterator.hasNext()) {
            Long2ObjectMap.Entry<CredentialSnapshot> entry = iterator.next();
            CredentialSnapshot snapshot = entry.getValue();
            positions[entryIndex] = entry.getLongKey();
            generations[entryIndex] = snapshot.generation();
            kinds[entryIndex] = (byte) snapshot.kind().ordinal();

            ResourceLocation blockId = snapshot.blockId();
            if (blockId == null) {
                encodedBlocks[entryIndex] = -1;
            } else {
                int idx = blockIndices.getInt(blockId);
                if (idx < 0) {
                    idx = blockPalette.size();
                    blockPalette.add(blockId.toString());
                    blockIndices.put(blockId, idx);
                }
                encodedBlocks[entryIndex] = idx;
            }

            UUID owner = snapshot.owner();
            if (owner == null) {
                encodedOwners[entryIndex] = -1;
            } else {
                int idx = ownerIndices.getInt(owner);
                if (idx < 0) {
                    idx = ownerPalette.size();
                    ownerPalette.add(owner);
                    ownerIndices.put(owner, idx);
                }
                encodedOwners[entryIndex] = idx;
            }
            entryIndex++;
        }

        tag.putInt(KEY_SCHEMA, SCHEMA_VERSION);
        // 不再写入冗余的 KEY_PLACED_SHADOW (positions.clone())，直接节省 25% 体积与一次大数组拷贝；
        // V2 读取端本来就将 shadow 视为可选字段。
        tag.putLongArray(KEY_POSITIONS, positions);
        ListTag blocks = new ListTag();
        for (int i = 0; i < blockPalette.size(); i++) {
            blocks.add(StringTag.valueOf(blockPalette.get(i)));
        }
        tag.put(KEY_BLOCK_PALETTE, blocks);
        tag.putIntArray(KEY_BLOCK_INDICES, encodedBlocks);
        long[] owners = new long[Math.toIntExact(2L * ownerPalette.size())];
        for (int i = 0; i < ownerPalette.size(); i++) {
            UUID owner = ownerPalette.get(i);
            owners[i * 2] = owner.getMostSignificantBits();
            owners[i * 2 + 1] = owner.getLeastSignificantBits();
        }
        tag.putLongArray(KEY_OWNER_PALETTE, owners);
        tag.putIntArray(KEY_OWNER_INDICES, encodedOwners);
        tag.putLongArray(KEY_GENERATIONS, generations);
        tag.putByteArray(KEY_KINDS, kinds);
        tag.putLong(KEY_NEXT_GENERATION, nextGeneration);
        return tag;
    }

    static PlacedBlockTrackerData load(
            CompoundTag tag, HolderLookup.Provider registries) {
        try {
            if (tag == null) return new PlacedBlockTrackerData();
            if (tag.contains(KEY_SCHEMA, Tag.TAG_INT)) {
                if (tag.getInt(KEY_SCHEMA) != SCHEMA_VERSION) return new PlacedBlockTrackerData();
                return loadV2(tag);
            }
            return loadLegacy(tag);
        } catch (RuntimeException invalidData) {
            // 损坏的 tracker 不能降级为 shadow legacy，否则会重新授予错误位置回收资格。
            return new PlacedBlockTrackerData();
        }
    }

    private static PlacedBlockTrackerData loadLegacy(CompoundTag tag) {
        if (!tag.contains(KEY_PLACED_SHADOW, Tag.TAG_LONG_ARRAY)) {
            return new PlacedBlockTrackerData();
        }
        long[] positions = tag.getLongArray(KEY_PLACED_SHADOW);
        int total = positions.length;
        int start = Math.max(0, total - MAX_RETAINED_ENTRIES);
        int retain = total - start;
        PlacedBlockTrackerData data = new PlacedBlockTrackerData(retain);
        // 若不截断，直接用 credentials 判重；若截断旧 V1 数据，只保留末尾最新窗口并判重。
        for (int i = start; i < total; i++) {
            long packed = positions[i];
            if (data.credentials.put(packed, CredentialSnapshot.legacy(null, i + 1L)) != null) {
                throw new IllegalArgumentException("legacy tracker 坐标重复");
            }
        }
        data.nextGeneration = total + 1L;
        if (total > retain || total > 0) {
            // 迁移为紧凑无 shadow 的 V2 存档。
            data.setDirty();
        }
        return data;
    }

    private static PlacedBlockTrackerData loadV2(CompoundTag tag) {
        require(tag, KEY_POSITIONS, Tag.TAG_LONG_ARRAY);
        require(tag, KEY_BLOCK_PALETTE, Tag.TAG_LIST);
        require(tag, KEY_BLOCK_INDICES, Tag.TAG_INT_ARRAY);
        require(tag, KEY_OWNER_PALETTE, Tag.TAG_LONG_ARRAY);
        require(tag, KEY_OWNER_INDICES, Tag.TAG_INT_ARRAY);
        require(tag, KEY_GENERATIONS, Tag.TAG_LONG_ARRAY);
        require(tag, KEY_KINDS, Tag.TAG_BYTE_ARRAY);

        long[] positions = tag.getLongArray(KEY_POSITIONS);
        int count = positions.length;
        int[] blocks = tag.getIntArray(KEY_BLOCK_INDICES);
        int[] owners = tag.getIntArray(KEY_OWNER_INDICES);
        long[] generations = tag.getLongArray(KEY_GENERATIONS);
        byte[] kinds = tag.getByteArray(KEY_KINDS);
        if (blocks.length != count
                || owners.length != count
                || generations.length != count
                || kinds.length != count) {
            throw new IllegalArgumentException("placed tracker V2 数组长度不一致");
        }
        boolean hasLegacyShadow = tag.contains(KEY_PLACED_SHADOW, Tag.TAG_LONG_ARRAY);
        if (hasLegacyShadow && !Arrays.equals(tag.getLongArray(KEY_PLACED_SHADOW), positions)) {
            throw new IllegalArgumentException("placed tracker shadow 不匹配");
        }

        ListTag encodedBlockList = (ListTag) tag.get(KEY_BLOCK_PALETTE);
        if (encodedBlockList == null || encodedBlockList.size() > count) {
            throw new IllegalArgumentException("placed tracker block palette 越界");
        }
        ResourceLocation[] blockPalette = readBlockPalette(encodedBlockList);
        int blockPaletteSize = blockPalette.length;
        boolean[] trackablePalette = new boolean[blockPaletteSize];
        for (int i = 0; i < blockPaletteSize; i++) {
            trackablePalette[i] = isTrackableBlockId(blockPalette[i]);
        }

        long[] ownerPaletteRaw = tag.getLongArray(KEY_OWNER_PALETTE);
        int ownerCount = ownerPaletteRaw.length / 2;
        if ((ownerPaletteRaw.length & 1) != 0 || ownerCount > count) {
            throw new IllegalArgumentException("placed tracker owner palette 越界");
        }
        // 按 palette 一次性驻留 UUID，避免数百万条记录重复分配几百万个相同 UUID 对象。
        UUID[] ownerPalette = new UUID[ownerCount];
        for (int i = 0; i < ownerCount; i++) {
            ownerPalette[i] = new UUID(ownerPaletteRaw[i * 2], ownerPaletteRaw[i * 2 + 1]);
        }

        CredentialKind[] kindValues = CredentialKind.values();
        int kindCount = kindValues.length;
        long maxGeneration = 0L;
        int eligibleCount = 0;

        // Pass 1：纯原始数组结构校验 + 统计有效可追踪条目数（零堆对象分配）。
        for (int i = 0; i < count; i++) {
            int blockIndex = blocks[i];
            int ownerIndex = owners[i];
            int kindIndex = kinds[i];
            long generation = generations[i];
            if (generation <= 0L || kindIndex < 0 || kindIndex >= kindCount
                    || blockIndex < -1 || blockIndex >= blockPaletteSize
                    || ownerIndex < -1 || ownerIndex >= ownerCount) {
                throw new IllegalArgumentException("placed tracker credential 索引无效");
            }
            CredentialKind kind = kindValues[kindIndex];
            if (kind == CredentialKind.V2 && (ownerIndex < 0 || blockIndex < 0)) {
                throw new IllegalArgumentException("V2 credential 缺少 owner 或 block ID");
            }
            if (kind == CredentialKind.LEGACY && ownerIndex >= 0) {
                throw new IllegalArgumentException("legacy credential 不得包含 owner");
            }
            if (generation > maxGeneration) {
                maxGeneration = generation;
            }
            if (blockIndex < 0 || trackablePalette[blockIndex]) {
                eligibleCount++;
            }
        }

        long cutoffGeneration = Long.MIN_VALUE;
        int cutoffTieQuota = Integer.MAX_VALUE;
        if (eligibleCount > MAX_RETAINED_ENTRIES) {
            long[] eligibleGenerations = new long[eligibleCount];
            int w = 0;
            for (int i = 0; i < count; i++) {
                int blockIndex = blocks[i];
                if (blockIndex < 0 || trackablePalette[blockIndex]) {
                    eligibleGenerations[w++] = generations[i];
                }
            }
            int kthIndex = eligibleCount - MAX_RETAINED_ENTRIES;
            cutoffGeneration = quickSelect(eligibleGenerations, kthIndex);
            int strictlyGreater = 0;
            for (int i = 0; i < eligibleCount; i++) {
                if (eligibleGenerations[i] > cutoffGeneration) {
                    strictlyGreater++;
                }
            }
            cutoffTieQuota = Math.max(0, MAX_RETAINED_ENTRIES - strictlyGreater);
        }

        int targetRetain = Math.min(eligibleCount, MAX_RETAINED_ENTRIES);
        PlacedBlockTrackerData data = new PlacedBlockTrackerData(targetRetain);

        if (eligibleCount == count && count <= MAX_RETAINED_ENTRIES) {
            // 常规紧凑路径：无须额外 LongOpenHashSet，直接按精确预分配容量一次性写入并校验重复坐标。
            for (int i = 0; i < count; i++) {
                int blockIndex = blocks[i];
                int ownerIndex = owners[i];
                CredentialSnapshot snapshot = new CredentialSnapshot(
                        ownerIndex < 0 ? null : ownerPalette[ownerIndex],
                        blockIndex < 0 ? null : blockPalette[blockIndex],
                        generations[i],
                        kindValues[kinds[i]]);
                if (data.credentials.put(positions[i], snapshot) != null) {
                    throw new IllegalArgumentException("placed tracker 坐标重复");
                }
            }
        } else {
            // 净化/截断路径：对于小存档仍做全量重复坐标校验，对于超大膨胀存档仅驻留最新窗口并置脏压缩。
            if (count <= MAX_RETAINED_ENTRIES) {
                // 小规模含不可追踪方块时，仍严格拒绝损坏重复坐标。
                long[] sortedCheck = positions.clone();
                Arrays.sort(sortedCheck);
                for (int i = 1; i < sortedCheck.length; i++) {
                    if (sortedCheck[i] == sortedCheck[i - 1]) {
                        throw new IllegalArgumentException("placed tracker 坐标重复");
                    }
                }
            }
            int tieRemaining = cutoffTieQuota;
            for (int i = 0; i < count; i++) {
                int blockIndex = blocks[i];
                if (blockIndex >= 0 && !trackablePalette[blockIndex]) {
                    continue;
                }
                long generation = generations[i];
                if (generation < cutoffGeneration) {
                    continue;
                }
                if (generation == cutoffGeneration) {
                    if (tieRemaining <= 0) continue;
                    tieRemaining--;
                }
                int ownerIndex = owners[i];
                CredentialSnapshot snapshot = new CredentialSnapshot(
                        ownerIndex < 0 ? null : ownerPalette[ownerIndex],
                        blockIndex < 0 ? null : blockPalette[blockIndex],
                        generation,
                        kindValues[kinds[i]]);
                if (data.credentials.put(positions[i], snapshot) != null) {
                    throw new IllegalArgumentException("placed tracker 坐标重复");
                }
            }
        }

        long persistedNext = tag.contains(KEY_NEXT_GENERATION, Tag.TAG_LONG)
                ? tag.getLong(KEY_NEXT_GENERATION) : 0L;
        data.nextGeneration = persistedNext > maxGeneration ? persistedNext : incrementGeneration(maxGeneration);

        if (hasLegacyShadow || data.credentials.size() < count) {
            // 自动标记脏数据，使下次世界保存落盘为净化并去除冗余 shadow 数组后的紧凑文件。
            data.setDirty();
        }
        return data;
    }

    /** 平均 O(N) 原地选择第 k 小元素（迭代三路切分，处理大量连续/相同代际无退化）。 */
    private static long quickSelect(long[] arr, int k) {
        int left = 0;
        int right = arr.length - 1;
        while (left < right) {
            int mid = (left + right) >>> 1;
            // 三数取中抑制有序数组退化
            if (arr[mid] < arr[left]) swap(arr, left, mid);
            if (arr[right] < arr[left]) swap(arr, left, right);
            if (arr[right] < arr[mid]) swap(arr, mid, right);
            long pivot = arr[mid];

            int lt = left;
            int i = left;
            int gt = right;
            while (i <= gt) {
                long v = arr[i];
                if (v < pivot) {
                    swap(arr, lt++, i++);
                } else if (v > pivot) {
                    swap(arr, i, gt--);
                } else {
                    i++;
                }
            }
            if (k < lt) {
                right = lt - 1;
            } else if (k > gt) {
                left = gt + 1;
            } else {
                return pivot;
            }
        }
        return arr[left];
    }

    private static void swap(long[] arr, int a, int b) {
        long tmp = arr[a];
        arr[a] = arr[b];
        arr[b] = tmp;
    }

    private static ResourceLocation[] readBlockPalette(ListTag encoded) {
        if (!encoded.isEmpty() && encoded.getElementType() != Tag.TAG_STRING) {
            throw new IllegalArgumentException("placed tracker block palette 类型无效");
        }
        ResourceLocation[] palette = new ResourceLocation[encoded.size()];
        for (int i = 0; i < encoded.size(); i++) {
            String id = encoded.getString(i);
            if (id.isEmpty() || id.length() > MAX_BLOCK_ID_LENGTH) {
                throw new IllegalArgumentException("placed tracker block palette 值无效");
            }
            ResourceLocation parsed = ResourceLocation.tryParse(id);
            if (parsed == null || !parsed.toString().equals(id)) {
                throw new IllegalArgumentException("placed tracker block palette ID 无效");
            }
            palette[i] = parsed;
        }
        return palette;
    }

    private static void require(CompoundTag tag, String key, int type) {
        if (!tag.contains(key, type)) throw new IllegalArgumentException("placed tracker 缺少 " + key);
    }

    private void evictOldestIfNeeded() {
        while (credentials.size() > MAX_RETAINED_ENTRIES) {
            credentials.removeFirst();
        }
    }

    private long allocateGeneration() {
        long allocated = nextGeneration;
        if (allocated <= 0L || allocated == Long.MAX_VALUE) {
            throw new IllegalStateException("placed tracker generation 已耗尽");
        }
        nextGeneration++;
        return allocated;
    }

    private void reserveAfter(long generation) {
        if (generation >= nextGeneration) nextGeneration = incrementGeneration(generation);
    }

    private static long incrementGeneration(long generation) {
        if (generation >= Long.MAX_VALUE - 1L) return Long.MAX_VALUE;
        return Math.max(1L, generation + 1L);
    }

    public enum CredentialKind {
        V2,
        LEGACY
    }

    /** 不可变凭据快照；LEGACY 明确允许 owner 为空，V2 不允许。 */
    public record CredentialSnapshot(
            @Nullable UUID owner,
            @Nullable ResourceLocation blockId,
            long generation,
            CredentialKind kind) {
        public CredentialSnapshot {
            Objects.requireNonNull(kind, "kind");
            if (generation <= 0L) throw new IllegalArgumentException("generation 必须为正数");
            if (kind == CredentialKind.V2 && (owner == null || blockId == null)) {
                throw new IllegalArgumentException("V2 credential 必须包含 owner 与 block ID");
            }
            if (kind == CredentialKind.LEGACY && owner != null) {
                throw new IllegalArgumentException("LEGACY credential owner 必须为空");
            }
        }

        public static CredentialSnapshot legacy(@Nullable ResourceLocation blockId, long generation) {
            return new CredentialSnapshot(null, blockId, generation, CredentialKind.LEGACY);
        }

        private CredentialSnapshot asLegacyForBlock(ResourceLocation actualBlockId) {
            return new CredentialSnapshot(null, actualBlockId, generation, CredentialKind.LEGACY);
        }
    }

    public enum RecoveryStatus {
        NOT_TRACKED,
        MATCH,
        LEGACY_MATCH,
        OWNER_MISMATCH,
        BLOCK_ID_MISMATCH,
        AIR,
        NOT_LOADED
    }

    /** 结构化回收匹配结果，调用方可区分清陈旧记录与保留 owner 不匹配记录。 */
    public record RecoveryCheck(
            RecoveryStatus status,
            @Nullable CredentialSnapshot credential) {
        public boolean canRecover() {
            return status == RecoveryStatus.MATCH || status == RecoveryStatus.LEGACY_MATCH;
        }
    }
}
