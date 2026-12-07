package com.tvmirror.receiver;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Log;

import android.os.Handler;
import android.os.Looper;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Wraps the native AirPlay server (UxPlay library) and wires its callbacks
 * to Android: service discovery via NsdManager, video/audio via MediaCodec.
 * The methods named on* are called from native threads.
 */
public final class AirPlayServer {

    static {
        System.loadLibrary("airplay-native");
    }

    public interface Listener {
        void onClientConnecting(String name, String model);
        void onMirroringStarted();
        void onMirroringStopped();
        void onVideoSizeChanged(int width, int height);
        void onServiceNameChanged(String name);
        /** A device is pairing and its user must enter this PIN. */
        void onPinRequested(String pin);
        /** A device entered the right PIN; remember it. */
        void onClientRegistered(String deviceId, String publicKey, String name);
        /** Whether a device that paired before is still allowed. Called on a native thread. */
        boolean isClientKnown(String publicKey);

        // ---- "send video" (all on native threads)
        void onVideoPlay(String url, float startSeconds);
        void onVideoRate(float rate);
        void onVideoSeek(float seconds);
        /** The device pressed stop. */
        void onVideoStop();
        /** The video session is over (stop, end, or another device took over). */
        void onVideoEnded();
        /** Pauses and returns the position in seconds. */
        float onVideoPlaylistRemove();
        /** {duration, position, seekStart, seekDuration, rate, bufferEmpty, bufferFull, active}. */
        double[] getVideoPlaybackInfo();
        void onVolumeDb(float db);
    }

    private static final String TAG = "AirPlayServer";

    private final NsdManager nsd;
    private final Listener listener;
    private final VideoDecoder video;
    private final AudioDecoder audio;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<String, NsdManager.RegistrationListener> registrations = new HashMap<>();
    // Android 14's mDNS advertiser can leave a registration stuck in probing when two are
    // started at the same moment, so registrations are sent one after another.
    private final ArrayDeque<Object[]> pendingRegistrations = new ArrayDeque<>();
    private NsdManager.RegistrationListener inFlight;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final Object lifecycle = new Object();
    private volatile boolean mirroring = false;
    private final AtomicInteger connections = new AtomicInteger();

    public AirPlayServer(Context context, Listener listener) {
        this.nsd = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        this.listener = listener;
        this.video = new VideoDecoder(listener::onVideoSizeChanged);
        this.audio = new AudioDecoder();
    }

    public VideoDecoder getVideoDecoder() {
        return video;
    }

    /** Starts the server; returns the TCP port or a negative error code. Blocking. */
    public int start(String name, byte[] hwAddr, String keyFile, int width, int height, int fps,
                     boolean requirePin) {
        synchronized (lifecycle) {
            return nativeStart(name, hwAddr, keyFile, width, height, fps, false, BuildConfig.DEBUG,
                    requirePin, languages());
        }
    }

    /** Stops the server and all decoders. Blocking. */
    public void stop() {
        synchronized (lifecycle) {
            nativeStop();
        }
        synchronized (registrations) {
            for (String type : new java.util.ArrayList<>(registrations.keySet())) {
                removeRegistration(type);
            }
            pendingRegistrations.clear();
            inFlight = null;
        }
        stopMedia();
        connections.set(0);
    }

    /** Makes the shown PIN invalid and picks a new one for the next pairing. */
    public void rotatePin() {
        worker.execute(() -> {
            synchronized (lifecycle) {
                nativeRotatePin();
            }
        });
    }

    /** Drops the current connections, which ends the session on the Apple device. */
    public void disconnect() {
        worker.execute(() -> {
            stopMedia();
            synchronized (lifecycle) {
                nativeResetConnections();
            }
            connections.set(0);
        });
    }

    private synchronized void stopMedia() {
        video.stop();
        audio.stop();
        if (mirroring) {
            mirroring = false;
            listener.onMirroringStopped();
        }
    }

    // ------------------------------------------------------------ native

    private native int nativeStart(String name, byte[] hwAddr, String keyFile, int width, int height,
                                   int fps, boolean h265, boolean debug, boolean pin, String lang);

    /** Preferred languages for YouTube audio tracks, e.g. "de-DE:de:en". */
    private static String languages() {
        java.util.Locale l = java.util.Locale.getDefault();
        StringBuilder sb = new StringBuilder();
        String tag = l.toLanguageTag();
        if (!tag.isEmpty() && !"und".equals(tag)) sb.append(tag);
        if (!l.getLanguage().isEmpty() && !l.getLanguage().equals(tag)) {
            if (sb.length() > 0) sb.append(':');
            sb.append(l.getLanguage());
        }
        if (!"en".equals(l.getLanguage())) {
            if (sb.length() > 0) sb.append(':');
            sb.append("en");
        }
        return sb.length() > 0 ? sb.toString() : "en";
    }

    private native void nativeStop();

    private native void nativeResetConnections();

    private native void nativeRotatePin();

    // ------------------------------------------------------------ callbacks from native

    @SuppressWarnings("unused")
    private void onRegisterService(String type, String name, int port, String[] keys, String[] values) {
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(name);
        info.setServiceType(type);
        info.setPort(port);
        for (int i = 0; i < keys.length; i++) {
            info.setAttribute(keys[i], values[i]);
        }
        final NsdManager.RegistrationListener[] self = new NsdManager.RegistrationListener[1];
        NsdManager.RegistrationListener l = new NsdManager.RegistrationListener() {
            @Override
            public void onRegistrationFailed(NsdServiceInfo s, int errorCode) {
                Log.e(TAG, "NSD registration failed for " + type + ": " + errorCode);
                registrationDone(self[0]);
            }

            @Override
            public void onUnregistrationFailed(NsdServiceInfo s, int errorCode) {
                Log.w(TAG, "NSD unregistration failed for " + type + ": " + errorCode);
            }

            @Override
            public void onServiceRegistered(NsdServiceInfo s) {
                Log.i(TAG, "registered " + type + " as '" + s.getServiceName() + "' on port " + port);
                if ("_airplay._tcp".equals(type)) {
                    listener.onServiceNameChanged(s.getServiceName());
                }
                registrationDone(self[0]);
            }

            @Override
            public void onServiceUnregistered(NsdServiceInfo s) {
                Log.i(TAG, "unregistered " + type);
            }
        };
        self[0] = l;
        synchronized (registrations) {
            removeRegistration(type);
            registrations.put(type, l);
            pendingRegistrations.add(new Object[]{info, l});
            registerNext();
        }
    }

    /** Must hold the registrations lock. */
    private void registerNext() {
        if (inFlight != null) return;
        Object[] next = pendingRegistrations.poll();
        if (next == null) return;
        final NsdManager.RegistrationListener l = (NsdManager.RegistrationListener) next[1];
        inFlight = l;
        nsd.registerService((NsdServiceInfo) next[0], NsdManager.PROTOCOL_DNS_SD, l);
        // safety net: do not block the queue forever if no callback arrives
        handler.postDelayed(() -> registrationDone(l), 5000);
    }

    private void registrationDone(NsdManager.RegistrationListener l) {
        synchronized (registrations) {
            if (inFlight == l) {
                inFlight = null;
                registerNext();
            }
        }
    }

    /** Must hold the registrations lock. */
    private void removeRegistration(String type) {
        NsdManager.RegistrationListener old = registrations.remove(type);
        if (old == null) return;
        boolean pending = false;
        for (java.util.Iterator<Object[]> it = pendingRegistrations.iterator(); it.hasNext(); ) {
            if (it.next()[1] == old) {
                it.remove();
                pending = true;
            }
        }
        if (!pending) {
            try {
                nsd.unregisterService(old);
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (inFlight == old) {
            inFlight = null;
        }
    }

    @SuppressWarnings("unused")
    private void onUnregisterService(String type) {
        synchronized (registrations) {
            removeRegistration(type);
            registerNext();
        }
    }

    @SuppressWarnings("unused")
    private void onClientRequest(String name, String model) {
        listener.onClientConnecting(name, model);
    }

    @SuppressWarnings("unused")
    private void onDisplayPin(String pin) {
        listener.onPinRequested(pin);
    }

    @SuppressWarnings("unused")
    private void onRegisterClient(String deviceId, String publicKey, String name) {
        listener.onClientRegistered(deviceId, publicKey, name);
    }

    @SuppressWarnings("unused")
    private boolean onCheckRegister(String publicKey) {
        try {
            return listener.isClientKnown(publicKey);
        } catch (Exception e) {
            Log.e(TAG, "client check failed", e);
            return false;
        }
    }

    @SuppressWarnings("unused")
    private void onVideoFormat(boolean h265, int width, int height) {
        Log.i(TAG, "video format " + (h265 ? "H.265" : "H.264") + " " + width + "x" + height);
        video.setFormat(h265, width, height);
    }

    @SuppressWarnings("unused")
    private void onVideoFrame(byte[] data, boolean h265, long ntpLocalNs) {
        if (!mirroring) {
            mirroring = true;
            listener.onMirroringStarted();
        }
        video.submit(data, h265, ntpLocalNs);
    }

    @SuppressWarnings("unused")
    private void onAudioFormat(int ct, int spf) {
        audio.setFormat(ct, spf);
    }

    @SuppressWarnings("unused")
    private void onAudioFrame(byte[] data, int ct, long ntpLocalNs) {
        audio.submit(data, ct, ntpLocalNs);
    }

    @SuppressWarnings("unused")
    private void onVolume(float db) {
        audio.setVolumeDb(db);
        listener.onVolumeDb(db);
    }

    // ------------------------------------------------------------ "send video" callbacks from native

    @SuppressWarnings("unused")
    private void onHlsPlay(String url, float start) {
        listener.onVideoPlay(url, start);
    }

    @SuppressWarnings("unused")
    private void onHlsScrub(float position) {
        listener.onVideoSeek(position);
    }

    @SuppressWarnings("unused")
    private void onHlsRate(float rate) {
        listener.onVideoRate(rate);
    }

    @SuppressWarnings("unused")
    private void onHlsStop() {
        listener.onVideoStop();
    }

    @SuppressWarnings("unused")
    private void onHlsStopped() {
        listener.onVideoEnded();
    }

    @SuppressWarnings("unused")
    private float onHlsPlaylistRemove() {
        return listener.onVideoPlaylistRemove();
    }

    @SuppressWarnings("unused")
    private double[] onHlsPlaybackInfo() {
        return listener.getVideoPlaybackInfo();
    }

    @SuppressWarnings("unused")
    private void onConnectionOpened() {
        connections.incrementAndGet();
    }

    @SuppressWarnings("unused")
    private void onConnectionClosed() {
        if (connections.updateAndGet(c -> Math.max(0, c - 1)) == 0) {
            worker.execute(this::stopMedia);
        }
    }

    @SuppressWarnings("unused")
    private void onVideoStopped() {
        worker.execute(this::stopMedia);
    }

    @SuppressWarnings("unused")
    private void onConnectionReset(int reason) {
        Log.i(TAG, "connection reset, reason " + reason);
        worker.execute(() -> {
            stopMedia();
            synchronized (lifecycle) {
                nativeResetConnections();
            }
            connections.set(0);
        });
    }
}
