package com.tvmirror.receiver;

import android.util.Log;

import java.util.Locale;

/**
 * Measures the audio/video offset while mirroring. For each stream: actual output time minus the
 * intended presentation time UxPlay gives for the frame (both on the wall clock). The difference
 * between the two is the offset the box adds (TV picture processing and soundbar not included).
 */
final class SyncStats {

    private static final String TAG = "AVSync";

    private static long vSum, vCount, vMin = Long.MAX_VALUE, vMax = Long.MIN_VALUE;
    private static long aSum, aCount, aMin = Long.MAX_VALUE, aMax = Long.MIN_VALUE;
    private static long lastLog;

    private SyncStats() {
    }

    static long wallNowNs() {
        return System.nanoTime() + wallMinusMonoNs();
    }

    static long wallMinusMonoNs() {
        return System.currentTimeMillis() * 1_000_000L - System.nanoTime();
    }

    static synchronized void video(long lateNs) {
        if (Math.abs(lateNs) > 10_000_000_000L) return;
        vSum += lateNs;
        vCount++;
        vMin = Math.min(vMin, lateNs);
        vMax = Math.max(vMax, lateNs);
        maybeLog();
    }

    static synchronized void audio(long lateNs) {
        if (Math.abs(lateNs) > 10_000_000_000L) return;
        aSum += lateNs;
        aCount++;
        aMin = Math.min(aMin, lateNs);
        aMax = Math.max(aMax, lateNs);
        maybeLog();
    }

    private static void maybeLog() {
        long now = System.nanoTime();
        if (lastLog == 0) lastLog = now;
        if (now - lastLog < 10_000_000_000L || vCount == 0 || aCount == 0) return;
        double v = vSum / (double) vCount / 1e6, a = aSum / (double) aCount / 1e6;
        Log.i(TAG, String.format(Locale.ROOT,
                "picture after sound by %+.0f ms | video late avg %.0f (%.0f..%.0f) ms n=%d"
                        + " | audio late avg %.0f (%.0f..%.0f) ms n=%d",
                v - a, v, vMin / 1e6, vMax / 1e6, vCount, a, aMin / 1e6, aMax / 1e6, aCount));
        vSum = vCount = aSum = aCount = 0;
        vMin = aMin = Long.MAX_VALUE;
        vMax = aMax = Long.MIN_VALUE;
        lastLog = now;
    }
}
