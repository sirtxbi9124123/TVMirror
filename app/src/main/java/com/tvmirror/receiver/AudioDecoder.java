package com.tvmirror.receiver;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;

import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Decodes AirPlay audio (AAC-ELD while mirroring, AAC-LC / PCM otherwise)
 * with MediaCodec and plays it through an AudioTrack.
 *
 * AirPlay audio compression types (ct): 1 = PCM, 2 = ALAC, 4 = AAC-LC, 8 = AAC-ELD.
 */
final class AudioDecoder {

    private static final String TAG = "AudioDecoder";
    private static final int SAMPLE_RATE = 44100;
    private static final int CHANNELS = 2;

    private static final byte[] CSD_AAC_ELD = {(byte) 0xF8, (byte) 0xE8, 0x50, 0x00};
    private static final byte[] CSD_AAC_LC = {0x12, 0x10};
    private static final byte[] CSD_ALAC = hex("00000024616c616300000000000001600010280a0e0200ff00000000000000000000ac44");

    private static final class Packet {
        final byte[] data;
        final long ntpNs;   // intended presentation time of the first sample (wall clock, from UxPlay)

        Packet(byte[] data, long ntpNs) {
            this.data = data;
            this.ntpNs = ntpNs;
        }
    }

    private final BlockingQueue<Packet> queue = new ArrayBlockingQueue<>(64);
    private final Object lock = new Object();

    private Thread thread;
    private volatile boolean running;
    private volatile int ct = 8;
    private volatile float volume = 1.0f;

    // decoder-thread state
    private MediaCodec codec;
    private int codecCt = -1;
    private AudioTrack track;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private byte[] pcm = new byte[8192];
    // A/V sync measurement
    private final java.util.ArrayDeque<Long> pendingNtp = new java.util.ArrayDeque<>();
    private final android.media.AudioTimestamp ts = new android.media.AudioTimestamp();
    private long framesWritten;
    private long lastMeasureNs;

    void setFormat(int ct, int spf) {
        Log.i(TAG, "audio format ct=" + ct + " spf=" + spf);
        this.ct = ct;
    }

    /** AirPlay volume in dB: 0 = max, -30 = min, -144 = mute. */
    void setVolumeDb(float db) {
        float v;
        if (db <= -144f) v = 0f;
        else v = (float) Math.pow(10.0, Math.max(-30f, Math.min(0f, db)) / 20.0);
        volume = v;
        AudioTrack t = track;
        if (t != null) {
            try {
                t.setVolume(v);
            } catch (IllegalStateException ignored) {
            }
        }
    }

    void submit(byte[] data, int ct, long ntpNs) {
        this.ct = ct;
        synchronized (lock) {
            if (!running) startThread();
        }
        Packet p = new Packet(data, ntpNs);
        if (!queue.offer(p)) {
            // too much backlog: drop it to keep latency low
            queue.clear();
            queue.offer(p);
        }
    }

    void stop() {
        Thread t;
        synchronized (lock) {
            running = false;
            t = thread;
            thread = null;
        }
        if (t != null) {
            t.interrupt();
            try {
                t.join(2000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        queue.clear();
    }

    private void startThread() {
        running = true;
        queue.clear();
        thread = new Thread(this::loop, "AudioDecoder");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    private void loop() {
        try {
            createTrack();
            while (running) {
                Packet packet;
                try {
                    packet = queue.poll(20, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    break;
                }
                if (packet == null) continue;
                byte[] frame = packet.data;
                int c = ct;
                if (c == 1) {
                    writePcm(frame, 0, frame.length, packet.ntpNs);
                    continue;
                }
                if (codecCt != c) {
                    createCodec(c);
                    pendingNtp.clear();
                }
                if (codec != null) decode(frame, packet.ntpNs);
            }
        } catch (Exception e) {
            Log.e(TAG, "audio loop failed", e);
        } finally {
            releaseCodec();
            if (track != null) {
                try {
                    track.pause();
                    track.flush();
                    track.release();
                } catch (Exception ignored) {
                }
                track = null;
            }
        }
    }

    private void createTrack() {
        int min = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build())
                .setBufferSizeInBytes(Math.max(min * 2, 8192))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        track.setVolume(volume);
        track.play();
    }

    private void createCodec(int c) {
        releaseCodec();
        String mime;
        byte[] csd;
        switch (c) {
            case 8:
                mime = MediaFormat.MIMETYPE_AUDIO_AAC;
                csd = CSD_AAC_ELD;
                break;
            case 4:
                mime = MediaFormat.MIMETYPE_AUDIO_AAC;
                csd = CSD_AAC_LC;
                break;
            case 2:
                mime = "audio/alac";
                csd = CSD_ALAC;
                break;
            default:
                Log.w(TAG, "unsupported audio type ct=" + c);
                codecCt = c;
                return;
        }
        try {
            MediaFormat f = MediaFormat.createAudioFormat(mime, SAMPLE_RATE, CHANNELS);
            f.setByteBuffer("csd-0", ByteBuffer.wrap(csd));
            if (c == 8) f.setInteger(MediaFormat.KEY_AAC_PROFILE, 39); // AACObjectELD
            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(f, null, null, 0);
            codec.start();
            Log.i(TAG, "audio decoder started: " + codec.getName() + " ct=" + c);
        } catch (Exception e) {
            Log.e(TAG, "cannot create audio decoder for ct=" + c + " (" + mime + ")", e);
            if (codec != null) codec.release();
            codec = null;
        }
        codecCt = c;
    }

    private void decode(byte[] frame, long ntpNs) {
        try {
            int idx = codec.dequeueInputBuffer(10_000);
            if (idx >= 0) {
                ByteBuffer in = codec.getInputBuffer(idx);
                if (in != null && frame.length <= in.capacity()) {
                    in.clear();
                    in.put(frame);
                    codec.queueInputBuffer(idx, 0, frame.length, System.nanoTime() / 1000, 0);
                    if (pendingNtp.size() > 64) pendingNtp.clear();
                    pendingNtp.add(ntpNs);
                } else {
                    codec.queueInputBuffer(idx, 0, 0, 0, 0);
                }
            }
            while (true) {
                int out = codec.dequeueOutputBuffer(info, 0);
                if (out >= 0) {
                    ByteBuffer ob = codec.getOutputBuffer(out);
                    if (ob != null && info.size > 0) {
                        if (pcm.length < info.size) pcm = new byte[info.size];
                        ob.position(info.offset);
                        ob.get(pcm, 0, info.size);
                        Long ntp = pendingNtp.poll();
                        writePcm(pcm, 0, info.size, ntp == null ? 0 : ntp);
                    }
                    codec.releaseOutputBuffer(out, false);
                } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    Log.i(TAG, "audio output format: " + codec.getOutputFormat());
                } else {
                    break;
                }
            }
        } catch (IllegalStateException e) {
            Log.e(TAG, "audio decode error, recreating decoder", e);
            releaseCodec();
        }
    }

    private void writePcm(byte[] data, int off, int len, long ntpNs) {
        if (track == null) return;
        long startFrame = framesWritten;
        int n = track.write(data, off, len);
        if (n > 0) framesWritten += n / (2 * CHANNELS);
        measure(startFrame, ntpNs);
    }

    /** When will the first sample of this packet be heard, compared to when it should be? */
    private void measure(long startFrame, long ntpNs) {
        if (ntpNs <= 0) return;
        long now = System.nanoTime();
        if (now - lastMeasureNs < 200_000_000L) return;
        lastMeasureNs = now;
        try {
            if (!track.getTimestamp(ts)) return;
        } catch (Exception e) {
            return;
        }
        long heardMono = ts.nanoTime + (startFrame - ts.framePosition) * 1_000_000_000L / SAMPLE_RATE;
        long heardWall = heardMono + SyncStats.wallMinusMonoNs();
        SyncStats.audio(heardWall - ntpNs);
    }

    private void releaseCodec() {
        if (codec != null) {
            try {
                codec.stop();
            } catch (Exception ignored) {
            }
            try {
                codec.release();
            } catch (Exception ignored) {
            }
            codec = null;
        }
        codecCt = -1;
    }

    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return b;
    }
}
