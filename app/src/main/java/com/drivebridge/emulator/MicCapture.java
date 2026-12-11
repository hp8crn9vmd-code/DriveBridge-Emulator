package com.drivebridge.emulator;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;

final class MicCapture implements AutoCloseable {
    private static final int RATE = 16000;
    private static final int FRAME = 640;
    private final ArrayBlockingQueue<byte[]> frames = new ArrayBlockingQueue<>(8);
    private volatile boolean closed;
    private AudioRecord recorder;

    synchronized boolean start(Context context) {
        if (closed) return false;
        if (recorder != null) return true;
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false;
        int size = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (size <= 0) return false;
        AudioRecord audio;
        try {
            audio = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(size, FRAME * 4));
        } catch (RuntimeException denied) {
            return false;
        }
        try {
            audio.startRecording();
            if (audio.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                audio.release();
                return false;
            }
        } catch (RuntimeException failed) {
            audio.release();
            return false;
        }
        frames.clear();
        recorder = audio;
        new Thread(() -> record(audio), "DriveBridge microphone").start();
        return true;
    }

    private void record(AudioRecord audio) {
        byte[] buffer = new byte[FRAME];
        try {
            while (!closed) {
                synchronized (this) {
                    if (recorder != audio) break;
                }
                int size = audio.read(buffer, 0, buffer.length);
                if (size <= 0) break;
                byte[] packet = Arrays.copyOf(buffer, size & ~1);
                synchronized (this) {
                    if (recorder != audio || closed) break;
                    if (!frames.offer(packet)) {
                        frames.poll();
                        frames.offer(packet);
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // Audio may stop when the OS revokes the microphone or the session ends.
        } finally {
            synchronized (this) {
                if (recorder == audio) recorder = null;
            }
            audio.release();
        }
    }

    byte[] packet() {
        return frames.poll();
    }

    synchronized void stop() {
        AudioRecord previous = recorder;
        recorder = null;
        frames.clear();
        if (previous != null) {
            try {
                previous.stop();
            } catch (IllegalStateException ignored) {}
        }
    }

    @Override public synchronized void close() {
        closed = true;
        stop();
    }
}
