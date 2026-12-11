package com.rtsbuilding.rtsbuilding.server.data;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.*;
import net.minecraft.resources.ResourceLocation;
import java.nio.file.*;
import java.util.UUID;

/** Standalone regression, run with the same mapped Minecraft classes as production. */
public final class TrackerSaveRegression {
    private static final ResourceLocation STONE = ResourceLocation.parse("minecraft:stone");
    private static final UUID OWNER = new UUID(42, 73);
    private static BlockPos pos(int i) { return new BlockPos(i % 2048, 64, i / 2048); }
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    public static void main(String[] args) throws Exception {
        if (args.length > 1 && args[1].equals("baseline")) {
            PlacedBlockTrackerData data = new PlacedBlockTrackerData();
            for (int i=0; i<1_000_001; i++) data.markPlaced(pos(i), OWNER, STONE);
            try { data.save(new CompoundTag(), null); throw new AssertionError("Expected original save failure"); }
            catch (IllegalStateException expected) {
                check(expected.getMessage().contains("entries"), "Unexpected failure");
                System.out.println("PASS: original >1,000,000 save crash reproduced");
            }
            return;
        }
        roundTripAndBoundedEviction(1_000_001, Path.of(args[0], "million.dat"));
        legacy();
        palettes();
        corrupt();
        for (int i=1; i<args.length; i++) realFixture(Path.of(args[i]));
        System.out.println("PASS: all tracker regression scenarios");
    }
    private static void roundTripAndBoundedEviction(int count, Path file) throws Exception {
        var data = new PlacedBlockTrackerData();
        for (int i=0; i<count; i++) data.markPlaced(pos(i), OWNER, STONE);
        int expectedRetained = Math.min(count, PlacedBlockTrackerData.MAX_RETAINED_ENTRIES);
        int evictedPrefix = count - expectedRetained;
        check(data.size() == expectedRetained, "Expected bounded size " + expectedRetained + " got " + data.size());
        // Exercise history restoration and legacy credentials within the retained window.
        data.markLegacy(pos(count-1));
        int sampleIdx = evictedPrefix + 12;
        var snapshot = data.captureSnapshot(pos(sampleIdx));
        data.clear(pos(sampleIdx)); data.restoreSnapshot(pos(sampleIdx), snapshot);
        CompoundTag saved = data.save(new CompoundTag(), null);
        check(!saved.contains("placed"), "V2 save should omit duplicate placed shadow");
        check(saved.getLongArray("positions").length == expectedRetained, "Save count mismatch");
        NbtIo.writeCompressed(saved, file);
        var loaded = PlacedBlockTrackerData.load(NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap()), null);
        for (int i=evictedPrefix; i<count; i++) {
            check(data.captureSnapshot(pos(i)).equals(loaded.captureSnapshot(pos(i))), "Changed credential " + i);
        }
        check(loaded.checkRecovery(pos(evictedPrefix), OWNER, STONE, false).canRecover(), "Owner lost recovery");
        check(!loaded.checkRecovery(pos(evictedPrefix), new UUID(0,0), STONE, false).canRecover(), "Wrong owner granted recovery");
        check(loaded.markPlaced(pos(count), OWNER, STONE).generation()>snapshot.generation(), "Generation regressed");
        Files.delete(file);
        System.out.println("PASS: " + count + " insertions bounded cleanly to " + expectedRetained + " newest credentials; compressed save/reload preserved all retained snapshots");
    }
    private static void legacy() {
        long[] positions = new long[1_000_001];
        for (int i=0;i<positions.length;i++) positions[i]=pos(i).asLong();
        CompoundTag tag = new CompoundTag();tag.putLongArray("placed",positions);
        var data = PlacedBlockTrackerData.load(tag,null);
        int expected = PlacedBlockTrackerData.MAX_RETAINED_ENTRIES;
        check(data.save(new CompoundTag(),null).getLongArray("positions").length==expected,"Legacy records not bounded to MAX_RETAINED_ENTRIES");
        check(data.captureSnapshot(pos(positions.length-1)).owner()==null,"Legacy owner fabricated");
        System.out.println("PASS: >1,000,000 legacy records compacted cleanly to " + expected + " newest entries");
    }
    private static void palettes() {
        var data = new PlacedBlockTrackerData();
        for(int i=0;i<65_537;i++) data.markPlaced(pos(i),new UUID(0,i),ResourceLocation.fromNamespaceAndPath("test","block_"+i));
        var loaded=PlacedBlockTrackerData.load(data.save(new CompoundTag(),null),null);
        for(int i=0;i<65_537;i++) check(data.captureSnapshot(pos(i)).equals(loaded.captureSnapshot(pos(i))),"Palette truncated");
        System.out.println("PASS: 65,537 owner and block palette entries retained");
    }
    private static void corrupt() {
        var data=new PlacedBlockTrackerData();data.markPlaced(BlockPos.ZERO,OWNER,STONE);
        CompoundTag tag=data.save(new CompoundTag(),null);tag.putIntArray("block_indices",new int[0]);
        check(!PlacedBlockTrackerData.load(tag,null).isPlaced(BlockPos.ZERO),"Invalid lengths accepted");
        tag=data.save(new CompoundTag(),null);tag.putIntArray("owner_indices",new int[]{100});
        check(!PlacedBlockTrackerData.load(tag,null).isPlaced(BlockPos.ZERO),"Invalid index accepted");
        tag=data.save(new CompoundTag(),null);tag.putLongArray("placed",new long[]{123});
        check(!PlacedBlockTrackerData.load(tag,null).isPlaced(BlockPos.ZERO),"Invalid shadow accepted");
        System.out.println("PASS: malformed lengths, indices and shadow still rejected");
    }
    private static void realFixture(Path file) throws Exception {
        long t0 = System.nanoTime();
        CompoundTag root=NbtIo.readCompressed(file,NbtAccounter.unlimitedHeap());
        CompoundTag original=root.getCompound("data");
        long t1 = System.nanoTime();
        var data=PlacedBlockTrackerData.load(original,null);
        long t2 = System.nanoTime();
        long[] origPositions=original.contains("schema")?original.getLongArray("positions"):original.getLongArray("placed");
        CompoundTag saved=data.save(new CompoundTag(),null);
        long t3 = System.nanoTime();
        long[] savedPositions = saved.getLongArray("positions");
        check(savedPositions.length == data.size() && savedPositions.length <= PlacedBlockTrackerData.MAX_RETAINED_ENTRIES,
                "Compacted count out of range: " + savedPositions.length);
        var loaded=PlacedBlockTrackerData.load(saved,null);
        for(long p:savedPositions) check(data.captureSnapshot(BlockPos.of(p)).equals(loaded.captureSnapshot(BlockPos.of(p))),"Real fixture changed");
        System.out.printf("PASS: fixture %s (%d -> %d records) decompress=%.1fms loadV2=%.1fms save=%.1fms%n",
                file.getFileName(), origPositions.length, savedPositions.length,
                (t1 - t0) / 1e6, (t2 - t1) / 1e6, (t3 - t2) / 1e6);
    }
}
