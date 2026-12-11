package com.drivebridge.emulator;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.concurrent.Executor;

final class VideoPipeline implements AutoCloseable {
    private static final int MAX_FRAMES = 12;
    private static final int MAX_BYTES = 8 * 1024 * 1024;

    interface Decoder extends AutoCloseable {
        void videoMode(int width, int height);
        int video(byte[] payload, long timestamp) throws IOException;
        int drain();
        void discardReferences();
        boolean takeRecoveryRequest();
        @Override void close();
    }

    interface Listener {
        void firstFrame();
        void recovery();
        void failed(Exception error);
    }

    private record Mode(int width, int height) {}
    private record Frame(byte[] data, long timestamp) {}
    record Stats(long decoded, long dropped) {}

    private final Executor executor;
    private final Decoder decoder;
    private final Listener listener;
    private final ArrayDeque<Frame> frames = new ArrayDeque<>();
    private Mode mode;
    private boolean changeMode;
    private boolean drain;
    private boolean scheduled;
    private boolean reset;
    private boolean closed;
    private int queuedBytes;
    private long decoded;
    private long dropped;

    VideoPipeline(Executor executor, Decoder decoder, Listener listener) {
        this.executor = executor;
        this.decoder = decoder;
        this.listener = listener;
    }

    synchronized void mode(int width, int height) {
        if (closed) return;
        Mode next = new Mode(width, height);
        if (next.equals(mode)) return;
        discardQueue();
        mode = next;
        changeMode = true;
        schedule();
    }

    synchronized void offer(byte[] payload, long timestamp) {
        if (closed || payload.length == 0) return;
        if (payload.length > MAX_BYTES) {
            dropped++;
            reset = true;
            discardQueue();
            schedule();
            return;
        }
        if (frames.size() == MAX_FRAMES || queuedBytes + payload.length > MAX_BYTES) {
            discardQueue();
            reset = true;
        }
        frames.addLast(new Frame(payload, timestamp));
        queuedBytes += payload.length;
        schedule();
    }

    synchronized void drain() {
        if (closed) return;
        drain = true;
        schedule();
    }

    synchronized Stats stats() {
        return new Stats(decoded, dropped);
    }

    private void discardQueue() {
        dropped += frames.size();
        frames.clear();
        queuedBytes = 0;
    }

    private void schedule() {
        if (scheduled) return;
        scheduled = true;
        executor.execute(this::work);
    }

    private void work() {
        while (true) {
            Mode nextMode;
            boolean resetReferences;
            boolean poll;
            Frame next;
            synchronized (this) {
                if (closed || (!changeMode && !reset && !drain && frames.isEmpty())) {
                    scheduled = false;
                    return;
                }
                nextMode = changeMode ? mode : null;
                changeMode = false;
                resetReferences = reset;
                reset = false;
                poll = drain;
                drain = false;
                next = frames.pollFirst();
                if (next != null) queuedBytes -= next.data().length;
            }
            try {
                if (nextMode != null) decoder.videoMode(nextMode.width(), nextMode.height());
                if (resetReferences) decoder.discardReferences();
                int rendered = next != null ? decoder.video(next.data(), next.timestamp()) : 0;
                if (poll) rendered += decoder.drain();
                boolean decoderNeedsKeyframe = decoder.takeRecoveryRequest();
                if (decoderNeedsKeyframe) {
                    synchronized (this) { dropped++; }
                }
                if (rendered > 0 && recordFrames(rendered)) listener.firstFrame();
                if ((resetReferences || decoderNeedsKeyframe) && isOpen()) listener.recovery();
            } catch (IOException | RuntimeException error) {
                if (isOpen()) listener.failed(error);
                close();
                return;
            }
        }
    }

    private synchronized boolean recordFrames(int count) {
        if (closed) return false;
        boolean first = decoded == 0;
        decoded += count;
        return first;
    }

    private synchronized boolean isOpen() {
        return !closed;
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        discardQueue();
        executor.execute(decoder::close);
    }
}
