package com.drivebridge.emulator;

import org.junit.Test;

import java.io.ByteArrayOutputStream;

import static org.junit.Assert.assertArrayEquals;

public class PcmQueueTest {
    @Test public void partialAudioWriteKeepsTheTailAndTheNextPacketInOrder() {
        PcmQueue queue = new PcmQueue(16, 2);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        queue.add(new byte[]{1, 2, 3, 4});
        queue.drain((data, offset, length) -> {
            if (offset > 0) return 0;
            output.write(data, offset, 2);
            return 2;
        });
        queue.add(new byte[]{5, 6});
        queue.drain((data, offset, length) -> {
            output.write(data, offset, length);
            return length;
        });
        assertArrayEquals(new byte[]{1, 2, 3, 4, 5, 6}, output.toByteArray());
    }

    @Test public void overloadDiscardsWholeOldFramesAndKeepsTheLatestSamples() {
        PcmQueue queue = new PcmQueue(4, 2);
        queue.add(new byte[]{1, 2});
        queue.add(new byte[]{3, 4, 5, 6, 7, 8, 9});
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        queue.drain((data, offset, length) -> {
            output.write(data, offset, length);
            return length;
        });
        assertArrayEquals(new byte[]{5, 6, 7, 8}, output.toByteArray());
    }
}
