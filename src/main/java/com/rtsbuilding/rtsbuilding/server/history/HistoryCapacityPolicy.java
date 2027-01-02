package com.rtsbuilding.rtsbuilding.server.history;

import com.rtsbuilding.rtsbuilding.common.RtsHistoryConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

/** 单次历史的统一容量门禁；目标附属记录共享总条目上限，任何超限都拒绝整条记录。 */
public final class HistoryCapacityPolicy {
    private HistoryCapacityPolicy() {
    }

    public static boolean accepts(List<HistoryBlockRecord> records) {
        return accepts(records, RtsHistoryConstants.MAX_HISTORY_RECORDS_PER_ENTRY,
                RtsHistoryConstants.MAX_COMPRESSED_NBT_BYTES_PER_ENTRY);
    }

    /** 可注入阈值的纯策略入口；生产调用统一使用无阈值重载，测试可用小阈值覆盖边界。 */
    public static boolean accepts(
            List<HistoryBlockRecord> records, int maxBlocks, int maxCompressedNbtBytes) {
        if (records == null || records.isEmpty()
                || records.size() > maxBlocks) {
            return false;
        }
        ListTag blockEntities = null;
        long rawEstimatedBytes = 64L;
        for (HistoryBlockRecord record : records) {
            if (record == null) return false;
            CompoundTag before = record.blockEntityData();
            if (before != null) {
                if (blockEntities == null) blockEntities = new ListTag();
                blockEntities.add(before);
                rawEstimatedBytes += before.sizeInBytes();
            }
            CompoundTag after = record.afterBlockEntityData();
            if (after != null) {
                if (blockEntities == null) blockEntities = new ListTag();
                blockEntities.add(after);
                rawEstimatedBytes += after.sizeInBytes();
            }
        }
        if (blockEntities == null || blockEntities.isEmpty()) return true;
        // 未压缩 NBT 体积已不超预算时无需在主线程同步执行 GZIP 压缩试写。
        if (rawEstimatedBytes <= maxCompressedNbtBytes) return true;
        CompoundTag root = new CompoundTag();
        root.put("blockEntities", blockEntities);
        try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            NbtIo.writeCompressed(root, output);
            return output.size() <= maxCompressedNbtBytes;
        } catch (IOException exception) {
            return false;
        }
    }
}
