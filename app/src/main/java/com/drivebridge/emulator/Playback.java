package com.drivebridge.emulator;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

final class Playback implements AutoCloseable {
    private final Surface surface;
    private final Map<Integer, AudioTrack> audioTracks = new HashMap<>();
    private static final int AAC_LANE = 6;
    private MediaCodec decoder;
    private MediaCodec aacDecoder;
    private int aacRate;
    private int aacChannels;
    private long aacTime;
    private int width = 1280;
    private int height = 720;
    private byte[] sps;
    private byte[] pps;
    private long presentation;
    private boolean muted;
    private boolean closed;
    private boolean awaitingKeyframe = true;

    Playback(Surface surface) {
        this.surface = surface;
    }

    synchronized void videoMode(int width, int height) {
        if (closed || this.width == width && this.height == height) return;
        this.width = width;
        this.height = height;
        clearDecoder();
        sps = null;
        pps = null;
    }

    synchronized int video(byte[] data, long timestamp) throws IOException {
        if (closed || !surface.isValid()) return 0;
        boolean keyframe = false;
        boolean configChanged = false;
        int nal = startCode(data, 0);
        while (nal >= 0) {
            int header = nal + (data[nal + 2] == 1 ? 3 : 4);
            if (header >= data.length) break;
            int next = startCode(data, header + 1);
            int type = data[header] & 31;
            if (type == 7 || type == 8) {
                byte[] config = Arrays.copyOfRange(data, nal, next < 0 ? data.length : next);
                if (type == 7 && !Arrays.equals(sps, config)) {
                    sps = config;
                    configChanged = true;
                } else if (type == 8 && !Arrays.equals(pps, config)) {
                    pps = config;
                    configChanged = true;
                }
            }
            keyframe |= type == 5;
            nal = next;
        }
        if (configChanged && decoder != null) clearDecoder();
        if (awaitingKeyframe && !keyframe) return drain();
        if (decoder == null) {
            if (sps == null || pps == null) return 0;
            createDecoder();
        }
        int ready = drain();
        int index = decoder.dequeueInputBuffer(8000);
        if (index < 0) {
            awaitingKeyframe = true;
            return ready;
        }
        ByteBuffer input = decoder.getInputBuffer(index);
        if (input == null || input.capacity() < data.length) {
            decoder.queueInputBuffer(index, 0, 0, presentation, 0);
            awaitingKeyframe = true;
            return ready;
        }
        input.clear();
        input.put(data);
        long declared = timestamp * 1000;
        presentation = Math.max(presentation + 1, declared > 0 ? declared : SystemClock.elapsedRealtimeNanos() / 1000);
        decoder.queueInputBuffer(index, 0, data.length, presentation, keyframe ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
        awaitingKeyframe = false;
        return ready + drain();
    }

    synchronized int drain() {
        if (closed) return 0;
        drainAac();
        if (decoder == null) return 0;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int frames = 0;
        for (int i = 0; i < 16; i++) {
            int index = decoder.dequeueOutputBuffer(info, 0);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
            if (index < 0) break;
            decoder.releaseOutputBuffer(index, true);
            frames++;
        }
        return frames;
    }

    private void createDecoder() throws IOException {
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
        format.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024);
        MediaCodec candidate = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            candidate.configure(format, surface, null, 0);
            candidate.start();
            decoder = candidate;
        } catch (RuntimeException error) {
            candidate.release();
            throw error;
        }
    }

    private static int startCode(byte[] data, int from) {
        for (int i = from; i + 2 < data.length; i++) {
            if (data[i] == 0 && data[i + 1] == 0 &&
                    (data[i + 2] == 1 || (data[i + 2] == 0 && i + 3 < data.length && data[i + 3] == 1))) return i;
        }
        return -1;
    }

    synchronized void aac(byte[] packet, int rate, int channels) throws IOException {
        if (closed || packet.length < 8 || packet.length > 8191) return;
        if (aacDecoder == null || aacRate != rate || aacChannels != channels) {
            closeAac();
            int profile = ((packet[2] >>> 6) & 3) + 1;
            int frequency = (packet[2] >>> 2) & 15;
            int config = profile << 11 | frequency << 7 | channels << 3;
            MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels);
            format.setInteger(MediaFormat.KEY_IS_ADTS, 1);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192);
            format.setByteBuffer("csd-0", ByteBuffer.wrap(new byte[]{(byte) (config >> 8), (byte) config}));
            MediaCodec candidate = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            try {
                candidate.configure(format, null, null, 0);
                candidate.start();
            } catch (RuntimeException error) {
                candidate.release();
                throw error;
            }
            aacDecoder = candidate;
            aacRate = rate;
            aacChannels = channels;
            aacTime = 0;
            audioMode(AAC_LANE, rate, channels, 16);
        }
        drainAac();
        int index = aacDecoder.dequeueInputBuffer(0);
        if (index >= 0) {
            ByteBuffer input = aacDecoder.getInputBuffer(index);
            if (input != null && input.capacity() >= packet.length) {
                input.clear();
                input.put(packet);
                aacDecoder.queueInputBuffer(index, 0, packet.length, aacTime, 0);
                aacTime += 1024L * 1_000_000 / rate;
            } else {
                aacDecoder.queueInputBuffer(index, 0, 0, aacTime, 0);
            }
        }
        drainAac();
    }

    private void drainAac() {
        if (aacDecoder == null) return;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        for (int i = 0; i < 8; i++) {
            int index = aacDecoder.dequeueOutputBuffer(info, 0);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat actual = aacDecoder.getOutputFormat();
                int rate = actual.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                int channels = actual.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                audioMode(AAC_LANE, rate, channels, 16);
                continue;
            }
            if (index < 0) break;
            try {
                ByteBuffer output = aacDecoder.getOutputBuffer(index);
                if (output != null && info.size > 0 && info.size <= 32768) {
                    byte[] bytes = new byte[info.size];
                    output.position(info.offset);
                    output.get(bytes);
                    audio(AAC_LANE, bytes);
                }
            } finally {
                aacDecoder.releaseOutputBuffer(index, false);
            }
        }
    }

    private void closeAac() {
        if (aacDecoder != null) {
            aacDecoder.release();
            aacDecoder = null;
        }
        audioControl(AAC_LANE, "stop");
    }

    synchronized void audioMode(int stream, int rate, int channels, int bits) {
        if (closed) return;
        audioControl(stream, "stop");
        int mask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
        int encoding = bits == 8 ? AudioFormat.ENCODING_PCM_8BIT : AudioFormat.ENCODING_PCM_16BIT;
        int minimum = AudioTrack.getMinBufferSize(rate, mask, encoding);
        if (minimum <= 0) return;
        AudioTrack track = null;
        try {
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage((stream == 3 || stream == AAC_LANE) ? AudioAttributes.USAGE_MEDIA : AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                            .setContentType((stream == 3 || stream == AAC_LANE) ? AudioAttributes.CONTENT_TYPE_MUSIC : AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate).setEncoding(encoding).setChannelMask(mask).build())
                    .setBufferSizeInBytes(Math.max(minimum, rate * channels * (bits / 8) / 10)).build();
            track.setVolume(muted ? 0f : 1f);
            track.play();
            audioTracks.put(stream, track);
        } catch (IllegalArgumentException | IllegalStateException ignored) {
            if (track != null) track.release();
        }
    }

    synchronized void audio(int stream, byte[] data) {
        AudioTrack track = audioTracks.get(stream);
        if (track != null && track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
            track.write(data, 0, data.length, AudioTrack.WRITE_NON_BLOCKING);
        }
    }

    synchronized void audioControl(int stream, String action) {
        AudioTrack track = audioTracks.get(stream);
        if (track == null) return;
        if (action.equals("stop")) {
            audioTracks.remove(stream);
            track.release();
        } else if (action.equals("pause")) {
            track.pause();
            track.flush();
        } else if (action.equals("resume")) {
            track.play();
        }
    }

    synchronized void setMuted(boolean muted) {
        this.muted = muted;
        for (AudioTrack track : audioTracks.values()) track.setVolume(muted ? 0f : 1f);
    }

    private void clearDecoder() {
        awaitingKeyframe = true;
        if (decoder != null) {
            decoder.release();
            decoder = null;
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        clearDecoder();
        closeAac();
        for (AudioTrack track : audioTracks.values()) track.release();
        audioTracks.clear();
    }
}
