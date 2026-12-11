package com.drivebridge.emulator;

import java.util.ArrayDeque;
import java.util.Arrays;

final class PcmQueue {
    interface Writer {
        int write(byte[] data, int offset, int length);
    }

    private record Chunk(byte[] data, int end) {}
    private final ArrayDeque<Chunk> chunks = new ArrayDeque<>();
    private final int capacity;
    private final int frameBytes;
    private int offset;
    private int bytes;

    PcmQueue(int capacity, int frameBytes) {
        this.capacity = Math.max(frameBytes, capacity / frameBytes * frameBytes);
        this.frameBytes = frameBytes;
    }

    void add(byte[] payload) {
        int end = payload.length / frameBytes * frameBytes;
        if (end == 0) return;
        if (end > capacity) {
            clear();
            payload = Arrays.copyOfRange(payload, end - capacity, end);
            end = capacity;
        }
        while (bytes + end > capacity) {
            bytes -= chunks.removeFirst().end() - offset;
            offset = 0;
        }
        chunks.addLast(new Chunk(payload, end));
        bytes += end;
    }

    void drain(Writer writer) {
        while (!chunks.isEmpty()) {
            Chunk chunk = chunks.peekFirst();
            int left = chunk.end() - offset;
            int result = writer.write(chunk.data(), offset, left);
            if (result <= 0) return;
            int count = Math.min(left, result);
            bytes -= count;
            offset += count;
            if (offset == chunk.end()) {
                chunks.removeFirst();
                offset = 0;
            }
        }
    }

    void clear() {
        chunks.clear();
        offset = 0;
        bytes = 0;
    }
}
