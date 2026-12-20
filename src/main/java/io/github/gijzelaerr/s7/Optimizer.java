package io.github.gijzelaerr.s7;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The multi-variable read optimizer (python-snap7's {@code snap7.optimizer}, experimental): sort the items, merge
 * neighbours into blocks, split oversized blocks at item boundaries and pack blocks into PDU-sized packets.
 */
public final class Optimizer {
    private Optimizer() {}

    /** At most this many address specifications go in one request. */
    public static final int MAX_ITEMS_PER_PDU = 20;

    /** One requested byte range; {@code index} is its position in the caller's list. */
    public record ReadItem(int area, int dbNumber, int byteOffset, int bitOffset, int byteLength, int index) {}

    /** A merged contiguous range read with one address specification. */
    public static final class ReadBlock {
        public final int area;
        public final int dbNumber;
        public int startOffset;
        public int byteLength;
        public final List<ReadItem> items;
        public byte[] buffer = new byte[0];

        public ReadBlock(int area, int dbNumber, int startOffset, int byteLength, List<ReadItem> items) {
            this.area = area;
            this.dbNumber = dbNumber;
            this.startOffset = startOffset;
            this.byteLength = byteLength;
            this.items = items;
        }

        ReadBlock copy() {
            ReadBlock b = new ReadBlock(area, dbNumber, startOffset, byteLength, new ArrayList<>(items));
            b.buffer = buffer.clone();
            return b;
        }
    }

    /** The blocks that go in one request. */
    public static final class ReadPacket {
        public final List<ReadBlock> blocks = new ArrayList<>();

        ReadPacket copy() {
            ReadPacket p = new ReadPacket();
            for (ReadBlock b : blocks) {
                p.blocks.add(b.copy());
            }
            return p;
        }
    }

    private static boolean mergeable(int area) {
        return area == 0x81 || area == 0x82 || area == 0x83 || area == 0x84;
    }

    /** Sorted by area, DB, offset, bit, then longest first (a stable sort). */
    public static List<ReadItem> sortItems(List<ReadItem> items) {
        List<ReadItem> sorted = new ArrayList<>(items);
        sorted.sort(Comparator.comparingInt(ReadItem::area).thenComparingInt(ReadItem::dbNumber)
                .thenComparingInt(ReadItem::byteOffset).thenComparingInt(ReadItem::bitOffset)
                .thenComparing(Comparator.comparingInt(ReadItem::byteLength).reversed()));
        return sorted;
    }

    /** Merges sorted items whose gap is at most {@code maxGap} while the block stays within {@code maxBlockSize}. */
    public static List<ReadBlock> mergeItems(List<ReadItem> sorted, int maxGap, int maxBlockSize) {
        List<ReadBlock> blocks = new ArrayList<>();
        if (sorted.isEmpty()) {
            return blocks;
        }
        ReadItem first = sorted.get(0);
        ReadBlock block = new ReadBlock(first.area(), first.dbNumber(), first.byteOffset(), first.byteLength(),
                new ArrayList<>(List.of(first)));
        for (ReadItem item : sorted.subList(1, sorted.size())) {
            long blockEnd = (long) block.startOffset + block.byteLength;
            long itemEnd = (long) item.byteOffset() + item.byteLength();
            boolean sameRegion = item.area() == block.area && item.dbNumber() == block.dbNumber;
            long gap = item.byteOffset() - blockEnd;
            long newLength = Math.max(blockEnd, itemEnd) - block.startOffset;
            if (sameRegion && mergeable(block.area) && gap <= maxGap && newLength <= maxBlockSize) {
                block.byteLength = (int) newLength;
                block.items.add(item);
            } else {
                blocks.add(block);
                block = new ReadBlock(item.area(), item.dbNumber(), item.byteOffset(), item.byteLength(),
                        new ArrayList<>(List.of(item)));
            }
        }
        blocks.add(block);
        return blocks;
    }

    private static int ceilEven(int n) {
        return n + Math.floorMod(n, 2);
    }

    static List<ReadBlock> splitBlock(ReadBlock block, int maxBlockSize) {
        List<ReadBlock> out = new ArrayList<>();
        if (block.byteLength <= maxBlockSize) {
            out.add(block);
            return out;
        }
        List<ReadItem> current = new ArrayList<>();
        int start = block.items.get(0).byteOffset();
        int end = start;
        for (ReadItem item : block.items) {
            int itemEnd = item.byteOffset() + item.byteLength();
            int newEnd = Math.max(end, itemEnd);
            int newLength = newEnd - start;
            if (!current.isEmpty() && newLength > maxBlockSize) {
                out.add(new ReadBlock(block.area, block.dbNumber, start, end - start, current));
                current = new ArrayList<>(List.of(item));
                start = item.byteOffset();
                end = itemEnd;
            } else {
                current.add(item);
                end = newEnd;
            }
        }
        if (!current.isEmpty()) {
            out.add(new ReadBlock(block.area, block.dbNumber, start, end - start, current));
        }
        return out;
    }

    /** Packs blocks into packets within the request and reply budgets of {@code pduSize} and {@code maxItems}. */
    public static List<ReadPacket> packetize(List<ReadBlock> blocks, int pduSize, int maxItems) {
        if (maxItems < 1) {
            throw new IllegalArgumentException("max_items must be at least 1, got " + maxItems);
        }
        int maxSingle = pduSize - 12 - 2 - 4;
        List<ReadBlock> all = new ArrayList<>();
        for (ReadBlock block : blocks) {
            all.addAll(splitBlock(block, maxSingle));
        }
        List<ReadPacket> packets = new ArrayList<>();
        if (all.isEmpty()) {
            return packets;
        }
        ReadPacket current = new ReadPacket();
        int requestUsed = 14;
        int replyUsed = 14;
        for (ReadBlock block : all) {
            int requestCost = 12;
            int replyCost = 4 + ceilEven(block.byteLength);
            boolean fitsRequest = requestUsed + requestCost <= pduSize;
            boolean fitsReply = replyUsed + replyCost <= pduSize;
            boolean fitsCount = current.blocks.size() < maxItems;
            if (!current.blocks.isEmpty() && (!fitsRequest || !fitsReply || !fitsCount)) {
                packets.add(current);
                current = new ReadPacket();
                requestUsed = 14;
                replyUsed = 14;
            }
            current.blocks.add(block);
            requestUsed += requestCost;
            replyUsed += replyCost;
        }
        if (!current.blocks.isEmpty()) {
            packets.add(current);
        }
        return packets;
    }

    /** The whole plan: sort, merge, split and packetize. */
    public static List<ReadPacket> plan(List<ReadItem> items, int maxGap, int maxBlockSize, int pduSize,
            int maxItems) {
        return packetize(mergeItems(sortItems(items), maxGap, maxBlockSize), pduSize, maxItems);
    }

    /** The bytes of each original item, by index, from the block buffers. */
    public static List<byte[]> extractResults(List<ReadPacket> packets, int originalCount) {
        List<byte[]> results = new ArrayList<>();
        for (int i = 0; i < originalCount; i++) {
            results.add(new byte[0]);
        }
        for (ReadPacket packet : packets) {
            for (ReadBlock block : packet.blocks) {
                for (ReadItem item : block.items) {
                    int local = item.byteOffset() - block.startOffset;
                    int from = Math.max(0, Math.min(local, block.buffer.length));
                    int to = Math.max(from, Math.min(local + item.byteLength(), block.buffer.length));
                    byte[] data = new byte[to - from];
                    System.arraycopy(block.buffer, from, data, 0, data.length);
                    results.set(item.index(), data);
                }
            }
        }
        return results;
    }

    static List<ReadPacket> deepCopy(List<ReadPacket> packets) {
        List<ReadPacket> out = new ArrayList<>();
        for (ReadPacket p : packets) {
            out.add(p.copy());
        }
        return out;
    }
}
