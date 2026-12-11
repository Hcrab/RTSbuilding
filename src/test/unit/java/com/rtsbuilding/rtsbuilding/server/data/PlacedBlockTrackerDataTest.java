package com.rtsbuilding.rtsbuilding.server.data;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlacedBlockTrackerDataTest {
    private static final ResourceLocation DIRT = ResourceLocation.fromNamespaceAndPath("minecraft", "dirt");
    private static final ResourceLocation STONE = ResourceLocation.fromNamespaceAndPath("minecraft", "stone");

    @Test
    void v2CredentialMatchesOwnerAndBlockIdOnly() {
        PlacedBlockTrackerData data = new PlacedBlockTrackerData();
        BlockPos pos = new BlockPos(4, 64, 8);
        UUID owner = UUID.randomUUID();

        PlacedBlockTrackerData.CredentialSnapshot first = data.markPlaced(pos, owner, DIRT);
        PlacedBlockTrackerData.CredentialSnapshot duplicate = data.markPlaced(pos, owner, DIRT);
        assertEquals(first, duplicate, "重复放置通知不得更换稳定 generation");

        assertEquals(PlacedBlockTrackerData.RecoveryStatus.MATCH,
                data.checkRecovery(pos, owner, DIRT, false).status());
        assertEquals(PlacedBlockTrackerData.RecoveryStatus.OWNER_MISMATCH,
                data.checkRecovery(pos, UUID.randomUUID(), DIRT, false).status());
        assertTrue(data.isPlaced(pos), "owner 不匹配只能阻断瞬时回收，不能消费凭据");
        assertEquals(PlacedBlockTrackerData.RecoveryStatus.BLOCK_ID_MISMATCH,
                data.checkRecovery(pos, owner, STONE, false).status());
        assertFalse(data.isPlaced(pos), "不同注册 ID 必须清除陈旧凭据");
    }

    @Test
    void replacingSameBlockIdAfterClearAllocatesNewGeneration() {
        PlacedBlockTrackerData data = new PlacedBlockTrackerData();
        BlockPos pos = new BlockPos(6, 64, 6);
        UUID owner = UUID.randomUUID();

        PlacedBlockTrackerData.CredentialSnapshot first = data.markPlaced(pos, owner, STONE);
        data.clear(pos);
        PlacedBlockTrackerData.CredentialSnapshot replacement = data.markPlaced(pos, owner, STONE);

        assertTrue(first != null && replacement != null);
        assertTrue(replacement.generation() != first.generation(),
                "同一 owner/同一方块 ID 在清除后重新放置必须进入新 generation");
        assertEquals(PlacedBlockTrackerData.RecoveryStatus.MATCH,
                data.checkRecovery(pos, owner, STONE, false).status());
    }

    @Test
    void legacyCredentialBindsCurrentBlockWithoutOwnerClaim() {
        PlacedBlockTrackerData data = new PlacedBlockTrackerData();
        BlockPos pos = new BlockPos(1, 70, 2);
        data.markLegacy(pos);

        PlacedBlockTrackerData.RecoveryCheck check =
                data.checkRecovery(pos, UUID.randomUUID(), DIRT, false);
        assertEquals(PlacedBlockTrackerData.RecoveryStatus.LEGACY_MATCH, check.status());
        assertNull(check.credential().owner());
        assertEquals(DIRT, check.credential().blockId());
        assertEquals(PlacedBlockTrackerData.CredentialKind.LEGACY, check.credential().kind());
    }

    @Test
    void credentialSnapshotCodecKeepsLegacyAndV2Shape() {
        PlacedBlockTrackerData.CredentialSnapshot original =
                new PlacedBlockTrackerData.CredentialSnapshot(
                        UUID.randomUUID(), STONE, 42L, PlacedBlockTrackerData.CredentialKind.V2);
        CompoundTag encoded = PlacedBlockTrackerData.encodeSnapshot(original);
        assertEquals(original, PlacedBlockTrackerData.decodeSnapshot(encoded));

        PlacedBlockTrackerData.CredentialSnapshot legacy =
                PlacedBlockTrackerData.CredentialSnapshot.legacy(null, 7L);
        assertEquals(legacy, PlacedBlockTrackerData.decodeSnapshot(
                PlacedBlockTrackerData.encodeSnapshot(legacy)));
        assertThrows(IllegalArgumentException.class,
                () -> PlacedBlockTrackerData.decodeSnapshot(new CompoundTag()));
    }

    @Test
    void v1ShadowLoadsAsLegacyAndV2RoundTripsWithoutReinterpretingShadow() {
        BlockPos legacyPos = new BlockPos(2, 65, 3);
        CompoundTag v1 = new CompoundTag();
        v1.putLongArray("placed", new long[]{legacyPos.asLong()});
        PlacedBlockTrackerData legacyData = PlacedBlockTrackerData.load(v1, null);
        assertEquals(PlacedBlockTrackerData.RecoveryStatus.LEGACY_MATCH,
                legacyData.checkRecovery(legacyPos, UUID.randomUUID(), DIRT, false).status());

        PlacedBlockTrackerData v2Data = new PlacedBlockTrackerData();
        BlockPos v2Pos = new BlockPos(9, 65, 3);
        UUID owner = UUID.randomUUID();
        v2Data.markPlaced(v2Pos, owner, STONE);
        PlacedBlockTrackerData.CredentialSnapshot original = v2Data.captureSnapshot(v2Pos);
        CompoundTag saved = v2Data.save(new CompoundTag(), null);
        PlacedBlockTrackerData loaded = PlacedBlockTrackerData.load(saved, null);
        assertEquals(original, loaded.captureSnapshot(v2Pos),
                "V2 round-trip 必须保留 owner、block ID 和 generation");
        assertEquals(PlacedBlockTrackerData.RecoveryStatus.MATCH,
                loaded.checkRecovery(v2Pos, owner, STONE, false).status());
        assertEquals(PlacedBlockTrackerData.RecoveryStatus.NOT_TRACKED,
                loaded.checkRecovery(legacyPos, owner, DIRT, false).status(),
                "V2 loader 不得把 shadow 坐标重复解释成 legacy");
    }

    @Test
    void corruptV2ArrayLengthsFailClosed() {
        CompoundTag corrupt = new CompoundTag();
        corrupt.putInt("schema", PlacedBlockTrackerData.SCHEMA_VERSION);
        corrupt.putLongArray("positions", new long[]{BlockPos.ZERO.asLong()});
        corrupt.put("block_palette", new ListTag());
        corrupt.putIntArray("block_indices", new int[0]);
        corrupt.putLongArray("owner_palette", new long[0]);
        corrupt.putIntArray("owner_indices", new int[0]);
        corrupt.putLongArray("generations", new long[0]);
        corrupt.putByteArray("kinds", new byte[0]);
        PlacedBlockTrackerData loaded = PlacedBlockTrackerData.load(corrupt, null);
        assertFalse(loaded.isPlaced(BlockPos.ZERO));
    }

    @Test
    void palettesLargerThanPositionCountFailClosed() {
        PlacedBlockTrackerData data = new PlacedBlockTrackerData();
        data.markPlaced(BlockPos.ZERO, UUID.randomUUID(), STONE);
        CompoundTag saved = data.save(new CompoundTag(), null);

        CompoundTag tooManyBlocks = saved.copy();
        ListTag blocks = tooManyBlocks.getList("block_palette", Tag.TAG_STRING);
        blocks.add(StringTag.valueOf(DIRT.toString()));
        assertFalse(PlacedBlockTrackerData.load(tooManyBlocks, null).isPlaced(BlockPos.ZERO));

        CompoundTag tooManyOwners = saved.copy();
        long[] owners = saved.getLongArray("owner_palette");
        tooManyOwners.putLongArray("owner_palette", new long[]{owners[0], owners[1], 0L, 1L});
        assertFalse(PlacedBlockTrackerData.load(tooManyOwners, null).isPlaced(BlockPos.ZERO));
    }

    @Test
    void mismatchedShadowPositionsFailClosedInsteadOfDowngradingV2() {
        PlacedBlockTrackerData data = new PlacedBlockTrackerData();
        BlockPos tracked = new BlockPos(3, 64, 5);
        data.markPlaced(tracked, UUID.randomUUID(), STONE);
        CompoundTag saved = data.save(new CompoundTag(), null);
        assertFalse(saved.contains("placed"), "紧凑 V2 保存不再重复写入冗余 placed shadow 数组");
        saved.putLongArray("placed", new long[]{BlockPos.ZERO.asLong()});

        PlacedBlockTrackerData loaded = PlacedBlockTrackerData.load(saved, null);

        assertFalse(loaded.isPlaced(tracked), "损坏 shadow 不得触发部分加载或 legacy 降级");
        assertFalse(loaded.isPlaced(BlockPos.ZERO), "损坏 shadow 坐标不得被重新解释为 legacy");
    }

    @Test
    void untrackableBlocksAreRejectedOnMarkAndPurgedOnV2Load() {
        PlacedBlockTrackerData data = new PlacedBlockTrackerData();
        UUID owner = UUID.randomUUID();
        BlockPos waterPos = new BlockPos(10, 64, 10);
        BlockPos cropPos = new BlockPos(11, 64, 10);
        BlockPos bedrockPos = new BlockPos(12, 64, 10);
        BlockPos stonePos = new BlockPos(13, 64, 10);

        assertNull(data.markPlaced(waterPos, owner,
                ResourceLocation.fromNamespaceAndPath("minecraft", "water")));
        assertNull(data.markPlaced(cropPos, owner,
                ResourceLocation.fromNamespaceAndPath("minecraft", "wheat")));
        assertNull(data.markPlaced(bedrockPos, owner,
                ResourceLocation.fromNamespaceAndPath("minecraft", "bedrock")));
        assertFalse(data.isPlaced(waterPos));
        assertFalse(data.isPlaced(cropPos));
        assertFalse(data.isPlaced(bedrockPos));

        // 构造旧存档中包含水与作物的 V2 tag，验证加载时自动净化并置脏。
        CompoundTag legacyBloated = new CompoundTag();
        legacyBloated.putInt("schema", PlacedBlockTrackerData.SCHEMA_VERSION);
        legacyBloated.putLongArray("positions", new long[]{
                waterPos.asLong(), cropPos.asLong(), stonePos.asLong()
        });
        ListTag blockPalette = new ListTag();
        blockPalette.add(net.minecraft.nbt.StringTag.valueOf("minecraft:water"));
        blockPalette.add(net.minecraft.nbt.StringTag.valueOf("minecraft:wheat"));
        blockPalette.add(net.minecraft.nbt.StringTag.valueOf("minecraft:stone"));
        legacyBloated.put("block_palette", blockPalette);
        legacyBloated.putIntArray("block_indices", new int[]{0, 1, 2});
        legacyBloated.putLongArray("owner_palette", new long[]{
                owner.getMostSignificantBits(), owner.getLeastSignificantBits()
        });
        legacyBloated.putIntArray("owner_indices", new int[]{0, 0, 0});
        legacyBloated.putLongArray("generations", new long[]{1L, 2L, 3L});
        byte v2Kind = (byte) PlacedBlockTrackerData.CredentialKind.V2.ordinal();
        legacyBloated.putByteArray("kinds", new byte[]{v2Kind, v2Kind, v2Kind});
        legacyBloated.putLong("next_generation", 4L);

        PlacedBlockTrackerData migrated = PlacedBlockTrackerData.load(legacyBloated, null);
        assertEquals(1, migrated.size());
        assertFalse(migrated.isPlaced(waterPos));
        assertFalse(migrated.isPlaced(cropPos));
        assertTrue(migrated.isPlaced(stonePos));
        assertTrue(migrated.isDirty(), "清理历史垃圾条目后必须标记 dirty 以在下次存档瘦身");
    }

    @Test
    void boundedCapacityEvictsOldestAndCompactsOversizedV2OnLoad() {
        PlacedBlockTrackerData data = new PlacedBlockTrackerData();
        UUID owner = UUID.randomUUID();
        int cap = PlacedBlockTrackerData.MAX_RETAINED_ENTRIES;
        int extra = 4_096;
        int total = cap + extra;

        for (int i = 0; i < total; i++) {
            data.markPlaced(new BlockPos(i & 1023, 64, i >>> 10), owner, STONE);
        }
        assertEquals(cap, data.size(), "内存凭据数必须严格收敛在 MAX_RETAINED_ENTRIES");
        assertFalse(data.isPlaced(new BlockPos(0, 64, 0)), "最旧凭据应当被 FIFO 淘汰");
        assertTrue(data.isPlaced(new BlockPos(extra & 1023, 64, extra >>> 10)), "窗口起点必须保留");
        assertTrue(data.isPlaced(new BlockPos((total - 1) & 1023, 64, (total - 1) >>> 10)), "最新凭据必须保留");

        // 构造超过上限的磁盘 V2 数据（乱序 generation），验证 O(N) quickselect 精确保留最新 cap 条。
        long[] positions = new long[total];
        int[] blockIndices = new int[total];
        int[] ownerIndices = new int[total];
        long[] generations = new long[total];
        byte[] kinds = new byte[total];
        byte v2Kind = (byte) PlacedBlockTrackerData.CredentialKind.V2.ordinal();
        for (int i = 0; i < total; i++) {
            positions[i] = new BlockPos(i & 1023, 70, i >>> 10).asLong();
            blockIndices[i] = 0;
            ownerIndices[i] = 0;
            // 反转顺序写入磁盘，验证按 generation 而非物理下标截断
            generations[i] = (long) (total - i);
            kinds[i] = v2Kind;
        }
        CompoundTag oversized = new CompoundTag();
        oversized.putInt("schema", PlacedBlockTrackerData.SCHEMA_VERSION);
        oversized.putLongArray("positions", positions);
        ListTag blockPalette = new ListTag();
        blockPalette.add(net.minecraft.nbt.StringTag.valueOf("minecraft:stone"));
        oversized.put("block_palette", blockPalette);
        oversized.putIntArray("block_indices", blockIndices);
        oversized.putLongArray("owner_palette", new long[]{
                owner.getMostSignificantBits(), owner.getLeastSignificantBits()
        });
        oversized.putIntArray("owner_indices", ownerIndices);
        oversized.putLongArray("generations", generations);
        oversized.putByteArray("kinds", kinds);
        oversized.putLong("next_generation", total + 1L);

        PlacedBlockTrackerData compacted = PlacedBlockTrackerData.load(oversized, null);
        assertEquals(cap, compacted.size());
        assertTrue(compacted.isDirty());
        // i = 0 对应 generation = total（最新），必须保留；i = total - 1 对应 generation = 1（最旧），必须淘汰。
        assertTrue(compacted.isPlaced(new BlockPos(0, 70, 0)));
        assertTrue(compacted.isPlaced(new BlockPos((cap - 1) & 1023, 70, (cap - 1) >>> 10)));
        assertFalse(compacted.isPlaced(new BlockPos(cap & 1023, 70, cap >>> 10)));
        assertFalse(compacted.isPlaced(new BlockPos((total - 1) & 1023, 70, (total - 1) >>> 10)));
    }
}
