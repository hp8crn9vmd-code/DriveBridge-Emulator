package com.drivebridge.emulator;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

import static org.junit.Assert.assertEquals;

public class VideoPipelineTest {
    private static final class ManualExecutor implements Executor {
        private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();

        @Override public void execute(Runnable command) {
            tasks.addLast(command);
        }

        void run() {
            while (!tasks.isEmpty()) tasks.removeFirst().run();
        }
    }

    private static final class Target implements VideoPipeline.Decoder, VideoPipeline.Listener {
        private final List<String> events = new ArrayList<>();
        private boolean fail;
        private boolean nextDrainRenders;

        @Override public void videoMode(int width, int height) {
            events.add(width + "x" + height);
        }

        @Override public int video(byte[] payload, long timestamp) throws IOException {
            if (fail) throw new IOException("decoder error");
            events.add("frame " + timestamp);
            return payload[0] == 1 ? 1 : 0;
        }

        @Override public int drain() {
            if (!nextDrainRenders) return 0;
            nextDrainRenders = false;
            return 1;
        }

        @Override public void discardReferences() { events.add("refresh references"); }
        @Override public boolean takeRecoveryRequest() { return false; }
        @Override public void close() { events.add("closed"); }
        @Override public void firstFrame() { events.add("first"); }
        @Override public void recovery() { events.add("recover"); }
        @Override public void failed(Exception error) { events.add(error.getMessage()); }
    }

    @Test public void aNegotiatedModeAndInputDoNotCountAsADecodedPicture() {
        ManualExecutor worker = new ManualExecutor();
        Target decoder = new Target();
        VideoPipeline pipe = new VideoPipeline(worker, decoder, decoder);
        pipe.mode(800, 480);
        pipe.offer(new byte[]{0}, 0);
        worker.run();
        assertEquals(List.of("800x480", "frame 0"), decoder.events);
        decoder.nextDrainRenders = true;
        pipe.drain();
        worker.run();
        pipe.offer(new byte[]{1}, 1);
        worker.run();
        assertEquals(List.of("800x480", "frame 0", "first", "frame 1"), decoder.events);
        assertEquals(2, pipe.stats().decoded());
    }

    @Test public void backlogIsBoundedAndRecoveryDropsOldReferences() {
        ManualExecutor worker = new ManualExecutor();
        Target decoder = new Target();
        VideoPipeline pipe = new VideoPipeline(worker, decoder, decoder);
        for (int i = 0; i < 13; i++) pipe.offer(new byte[]{1}, i);
        assertEquals(1, worker.tasks.size());
        worker.run();
        assertEquals(List.of("refresh references", "frame 12", "first", "recover"), decoder.events);
        assertEquals(new VideoPipeline.Stats(1, 12), pipe.stats());
    }

    @Test public void closeRetiresOldDecoderBeforeNextUsesSharedSurface() {
        ManualExecutor worker = new ManualExecutor();
        Target old = new Target();
        VideoPipeline previous = new VideoPipeline(worker, old, old);
        previous.offer(new byte[]{1}, 1);
        previous.close();
        previous.offer(new byte[]{1}, 2);

        Target next = new Target();
        VideoPipeline replacement = new VideoPipeline(worker, next, next);
        replacement.mode(1280, 720);
        replacement.offer(new byte[]{1}, 3);
        worker.tasks.removeFirst().run();
        worker.tasks.removeFirst().run();
        assertEquals(List.of("closed"), old.events);
        assertEquals(List.of(), next.events);
        worker.run();
        assertEquals(List.of("1280x720", "frame 3", "first"), next.events);
    }

    @Test public void decodingErrorClosesAndPreventsPendingWork() {
        ManualExecutor worker = new ManualExecutor();
        Target decoder = new Target();
        decoder.fail = true;
        VideoPipeline pipe = new VideoPipeline(worker, decoder, decoder);
        pipe.offer(new byte[]{1}, 1);
        pipe.offer(new byte[]{1}, 2);
        worker.run();
        assertEquals(List.of("decoder error", "closed"), decoder.events);
        assertEquals(1, pipe.stats().dropped());
    }
}
