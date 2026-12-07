package com.tvmirror.receiver;

import android.graphics.ImageFormat;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Decodes the AirPlay mirror stream (H.264 or H.265, Annex-B with in-band
 * parameter sets) with the hardware MediaCodec decoder straight onto a Surface.
 *
 * While no screen is visible (for example while the app is being opened for an incoming
 * connection) the decoder renders into an invisible surface and switches over once the screen
 * is there. AirPlay sends keyframes rarely, so starting the decoder only then would leave the
 * picture black.
 */
final class VideoDecoder {

    interface SizeListener {
        void onVideoSize(int width, int height);
    }

    private static final String TAG = "VideoDecoder";
    private static final byte[] START_CODE = {0, 0, 0, 1};

    private final SizeListener sizeListener;
    private final BlockingQueue<Frame> queue = new ArrayBlockingQueue<>(120);

    private static final class Frame {
        final byte[] data;
        final long arrivalUs;
        final long ntpNs;   // intended presentation time (wall clock, from UxPlay)

        Frame(byte[] data, long ntpNs) {
            this.data = data;
            this.arrivalUs = System.nanoTime() / 1000;
            this.ntpNs = ntpNs;
        }
    }

    // A/V sync measurement: presentationTimeUs (= arrival) -> intended presentation time
    private final java.util.HashMap<Long, Long> ntpByPts = new java.util.HashMap<>();
    private final Object lock = new Object();

    private Surface surface;
    private boolean surfaceDirty;
    private CountDownLatch switchDone;
    private Thread thread;
    private volatile boolean running;

    private volatile int width = 1920;
    private volatile int height = 1080;
    private volatile boolean h265;

    // decoder-thread state
    private MediaCodec codec;
    private byte[] currentParams;
    private Surface target;               // where the codec currently renders
    private ImageReader dummyReader;
    private HandlerThread dummyThread;
    private boolean waitingForKeyframe = true;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    // latency statistics (time from receiving a frame to handing it to the display)
    private long statSum, statMax, statCount, statStart;

    VideoDecoder(SizeListener sizeListener) {
        this.sizeListener = sizeListener;
    }

    /**
     * Sets the visible surface, or null when it goes away. Blocks until the decoder no longer
     * renders into the previous surface.
     */
    void setSurface(Surface s) {
        CountDownLatch done;
        synchronized (lock) {
            surface = s;
            if (!running) return;
            surfaceDirty = true;
            done = switchDone = new CountDownLatch(1);
        }
        boolean switched = false;
        try {
            switched = done.await(1500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!switched && s == null) {
            Log.w(TAG, "decoder did not release the surface in time, stopping it");
            stop();
        }
    }

    void setFormat(boolean h265, int width, int height) {
        this.h265 = h265;
        if (width > 0 && height > 0) {
            this.width = width;
            this.height = height;
        }
    }

    void submit(byte[] frame, boolean isH265, long ntpNs) {
        h265 = isH265;
        synchronized (lock) {
            if (!running) startThread();
        }
        if (!queue.offer(new Frame(frame, ntpNs))) {
            Log.w(TAG, "decoder queue full, dropping frame");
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
        thread = new Thread(this::loop, "VideoDecoder");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    private void loop() {
        try {
            while (running) {
                Frame frame;
                try {
                    frame = queue.poll(5, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    break;
                }
                applySurface();
                if (frame != null) {
                    handleFrame(frame);
                }
                drainOutput();
            }
        } catch (Exception e) {
            Log.e(TAG, "decoder loop failed", e);
        } finally {
            releaseCodec();
            releaseDummy();
            CountDownLatch done;
            synchronized (lock) {
                surfaceDirty = false;
                done = switchDone;
            }
            if (done != null) done.countDown();
        }
    }

    /** Decoder thread: moves the output to the current surface (or the invisible one). */
    private void applySurface() {
        Surface s;
        CountDownLatch done;
        synchronized (lock) {
            if (!surfaceDirty) return;
            surfaceDirty = false;
            s = surface;
            done = switchDone;
        }
        try {
            if (codec != null) {
                Surface t = outputSurface(s);
                if (t != target) {
                    try {
                        codec.setOutputSurface(t);
                        target = t;
                        Log.i(TAG, t == s ? "output moved to the screen" : "output moved off screen");
                    } catch (Exception e) {
                        // some decoders cannot switch: start a new one on the new surface. Until the
                        // next keyframe the picture may show artifacts.
                        Log.w(TAG, "setOutputSurface failed, recreating the decoder", e);
                        byte[] params = currentParams;
                        boolean isH265 = h265;
                        releaseCodec();
                        if (params != null) {
                            createCodec(params, isH265);
                            waitingForKeyframe = codec == null;
                        }
                    }
                }
            }
        } finally {
            if (done != null) done.countDown();
        }
    }

    private Surface outputSurface(Surface s) {
        if (s != null && s.isValid()) return s;
        if (dummyReader == null) {
            dummyThread = new HandlerThread("VideoDummySurface");
            dummyThread.start();
            dummyReader = ImageReader.newInstance(1920, 1080, ImageFormat.PRIVATE, 3);
            dummyReader.setOnImageAvailableListener(r -> {
                try {
                    Image img = r.acquireLatestImage();
                    if (img != null) img.close();
                } catch (Exception ignored) {
                }
            }, new Handler(dummyThread.getLooper()));
        }
        return dummyReader.getSurface();
    }

    private void releaseDummy() {
        if (dummyReader != null) {
            dummyReader.close();
            dummyReader = null;
        }
        if (dummyThread != null) {
            dummyThread.quitSafely();
            dummyThread = null;
        }
    }

    private void handleFrame(Frame f) {
        byte[] frame = f.data;
        boolean isH265 = h265;
        byte[] params = extractParams(frame, isH265);
        if (params != null && (codec == null || !Arrays.equals(params, currentParams))) {
            createCodec(params, isH265);
            waitingForKeyframe = false;
        }
        if (codec == null || waitingForKeyframe) {
            return; // need SPS/PPS before decoding
        }
        // Never drop frames here: a lost P-frame corrupts the picture until the next keyframe,
        // and AirPlay sends keyframes rarely. The queue in front of us absorbs the wait.
        long deadline = System.nanoTime() + 2_000_000_000L;
        while (running && System.nanoTime() < deadline) {
            int idx;
            try {
                idx = codec.dequeueInputBuffer(10_000);
            } catch (IllegalStateException e) {
                Log.e(TAG, "dequeueInputBuffer failed", e);
                releaseCodec();
                return;
            }
            if (idx >= 0) {
                ByteBuffer buf = codec.getInputBuffer(idx);
                if (buf == null) return;
                buf.clear();
                if (frame.length > buf.capacity()) {
                    Log.w(TAG, "frame larger than input buffer: " + frame.length);
                    codec.queueInputBuffer(idx, 0, 0, System.nanoTime() / 1000, 0);
                    return;
                }
                buf.put(frame);
                codec.queueInputBuffer(idx, 0, frame.length, f.arrivalUs, 0);
                if (f.ntpNs > 0) {
                    if (ntpByPts.size() > 300) ntpByPts.clear();
                    ntpByPts.put(f.arrivalUs, f.ntpNs);
                }
                return;
            }
            drainOutput();
            applySurface();
            if (codec == null) return;
        }
        Log.w(TAG, "no input buffer available, frame dropped");
    }

    private void drainOutput() {
        if (codec == null) return;
        while (true) {
            int idx;
            try {
                idx = codec.dequeueOutputBuffer(info, 0);
            } catch (IllegalStateException e) {
                return;
            }
            if (idx >= 0) {
                codec.releaseOutputBuffer(idx, true);
                Long ntp = ntpByPts.remove(info.presentationTimeUs);
                if (ntp != null) SyncStats.video(SyncStats.wallNowNs() - ntp);
                recordLatency(System.nanoTime() / 1000 - info.presentationTimeUs);
            } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                reportOutputSize(codec.getOutputFormat());
            } else {
                return;
            }
        }
    }

    private void recordLatency(long us) {
        if (us < 0 || us > 10_000_000) return;
        long now = System.nanoTime();
        if (statStart == 0) statStart = now;
        statSum += us;
        statCount++;
        if (us > statMax) statMax = us;
        if (now - statStart >= 10_000_000_000L) {
            Log.i(TAG, String.format(java.util.Locale.ROOT,
                    "stats: %.1f fps, decode latency avg %d ms, max %d ms, queue %d",
                    statCount * 1e9 / (now - statStart), statSum / statCount / 1000, statMax / 1000,
                    queue.size()));
            statSum = statMax = statCount = 0;
            statStart = now;
        }
    }

    private void reportOutputSize(MediaFormat f) {
        int w = f.getInteger(MediaFormat.KEY_WIDTH);
        int h = f.getInteger(MediaFormat.KEY_HEIGHT);
        if (f.containsKey("crop-left") && f.containsKey("crop-right")) {
            w = f.getInteger("crop-right") - f.getInteger("crop-left") + 1;
        }
        if (f.containsKey("crop-top") && f.containsKey("crop-bottom")) {
            h = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1;
        }
        Log.i(TAG, "output format: " + w + "x" + h);
        if (w > 0 && h > 0) sizeListener.onVideoSize(w, h);
    }

    private void createCodec(byte[] params, boolean isH265) {
        releaseCodec();
        Surface s;
        synchronized (lock) {
            s = surface;
        }
        s = outputSurface(s);

        String mime = isH265 ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        int w = Math.max(width, 16), h = Math.max(height, 16);
        try {
            codec = MediaCodec.createDecoderByType(mime);
        } catch (Exception e) {
            Log.e(TAG, "no decoder for " + mime, e);
            codec = null;
            return;
        }
        MediaFormat format = buildFormat(mime, w, h, params, isH265, true);
        try {
            codec.configure(format, s, null, 0);
        } catch (Exception e) {
            Log.w(TAG, "configure with extras failed, retrying with basic format", e);
            try {
                codec.reset();
                codec.configure(buildFormat(mime, w, h, params, isH265, false), s, null, 0);
            } catch (Exception e2) {
                Log.e(TAG, "configure failed", e2);
                codec.release();
                codec = null;
                return;
            }
        }
        codec.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT);
        codec.start();
        currentParams = params;
        target = s;
        Log.i(TAG, "decoder started: " + codec.getName() + " " + mime + " " + w + "x" + h);
    }

    private static MediaFormat buildFormat(String mime, int w, int h, byte[] params, boolean isH265,
                                           boolean extras) {
        MediaFormat format = MediaFormat.createVideoFormat(mime, w, h);
        if (isH265) {
            format.setByteBuffer("csd-0", ByteBuffer.wrap(params));
        } else {
            byte[][] sp = splitAvcParams(params);
            format.setByteBuffer("csd-0", ByteBuffer.wrap(sp[0]));
            if (sp[1] != null) format.setByteBuffer("csd-1", ByteBuffer.wrap(sp[1]));
        }
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(2 * 1024 * 1024, w * h));
        if (extras) {
            // allow resolution changes (rotation) without reconfiguring, and low latency
            format.setInteger(MediaFormat.KEY_MAX_WIDTH, Math.max(w, 1920));
            format.setInteger(MediaFormat.KEY_MAX_HEIGHT, Math.max(h, 1920));
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            }
        }
        return format;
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
        currentParams = null;
        target = null;
        waitingForKeyframe = true;
    }

    // ------------------------------------------------------------ NAL parsing

    /** Returns all parameter-set NAL units (with start codes) of the frame, or null. */
    static byte[] extractParams(byte[] data, boolean isH265) {
        ByteArrayOutputStream out = null;
        int i = 0;
        int n = data.length;
        int start = nextStart(data, 0);
        while (start >= 0 && start < n) {
            int nalStart = start;
            int next = nextStart(data, nalStart);
            int nalEnd = next < 0 ? n : startCodeBegin(data, next);
            if (nalStart < n) {
                int b = data[nalStart] & 0xff;
                boolean isParam = isH265
                        ? (((b >> 1) & 0x3f) >= 32 && ((b >> 1) & 0x3f) <= 34)
                        : ((b & 0x1f) == 7 || (b & 0x1f) == 8);
                if (isParam) {
                    if (out == null) out = new ByteArrayOutputStream();
                    out.write(START_CODE, 0, 4);
                    out.write(data, nalStart, nalEnd - nalStart);
                }
            }
            if (++i > 64) break;
            start = next;
        }
        return out == null ? null : out.toByteArray();
    }

    /** Splits "00000001 SPS 00000001 PPS" into {SPS, PPS} (each with start code). */
    private static byte[][] splitAvcParams(byte[] params) {
        byte[] sps = null, pps = null;
        int start = nextStart(params, 0);
        while (start >= 0 && start < params.length) {
            int next = nextStart(params, start);
            int end = next < 0 ? params.length : startCodeBegin(params, next);
            byte[] nal = new byte[4 + end - start];
            System.arraycopy(START_CODE, 0, nal, 0, 4);
            System.arraycopy(params, start, nal, 4, end - start);
            int type = params[start] & 0x1f;
            if (type == 7 && sps == null) sps = nal;
            else if (type == 8 && pps == null) pps = nal;
            start = next;
        }
        if (sps == null) return new byte[][]{params, null};
        return new byte[][]{sps, pps};
    }

    /** Index of the first byte after the next start code at or after from, or -1. */
    private static int nextStart(byte[] d, int from) {
        for (int i = from; i + 2 < d.length; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
                return i + 3;
            }
        }
        return -1;
    }

    /** Given the index after a start code, returns where that start code begins. */
    private static int startCodeBegin(byte[] d, int afterStart) {
        int i = afterStart - 3;
        if (i > 0 && d[i - 1] == 0) i--;
        return i;
    }
}
