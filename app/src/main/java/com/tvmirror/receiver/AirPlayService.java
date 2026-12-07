package com.tvmirror.receiver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;

import java.io.File;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Runs the AirPlay receiver independently of the app's screen, so the box can be found whenever
 * it is on. When a device connects it brings the picture to the front (and wakes the screen if
 * needed, which turns the TV on via HDMI-CEC).
 *
 * No wake locks: in standby the Xiaomi firmware force-suspends the box after about 10 seconds
 * and ignores app wake locks, and it only wakes for system-registered ports.
 */
public class AirPlayService extends Service implements AirPlayServer.Listener {

    static final String ACTION_RESTART = "com.tvmirror.receiver.RESTART";

    private static final String TAG = "AirPlayService";
    private static final String CHANNEL = "receiver";
    private static final int NOTIFICATION_ID = 1;
    private static final long RETRY_MS = 10_000;
    private static final long PIN_TIMEOUT_MS = 90_000;

    /** UI side; all calls arrive on the main thread. */
    interface Ui {
        void onStateChanged();
    }

    final class LocalBinder extends Binder {
        AirPlayService service() {
            return AirPlayService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService serverThread = Executors.newSingleThreadExecutor();
    private final Runnable retry = this::startServer;
    private final Runnable pinTimeout = () -> {
        pin = null;
        this.server.rotatePin();
        notifyUi();
    };

    private AirPlayServer server;
    private VideoPlayback video;
    private Ui ui;
    private Ui videoUi;
    private boolean uiVisible;
    private ConnectivityManager.NetworkCallback networkCallback;

    // state, only touched on the main thread
    private String name = "";
    private int port;            // > 0 ready, < 0 error, 0 starting
    private String connecting;   // name of the device that is connecting, or null
    private String pin;          // PIN a pairing device must enter, or null
    private boolean mirroring;
    private int videoWidth, videoHeight;
    private int generation;      // ignores results of outdated server starts

    static void start(Context c) {
        Intent i = new Intent(c, AirPlayService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            c.startForegroundService(i);
        } else {
            c.startService(i);
        }
    }

    // ------------------------------------------------------------ lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        goForeground();
        server = new AirPlayServer(this, this);
        video = new VideoPlayback(this, this::notifyUi);
        watchNetwork();
        startServer();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null && !Prefs.alwaysOn(this)) {
            // restarted by the system after being killed, but only meant to run with the screen
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_RESTART.equals(intent.getAction())) {
            startServer();
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        main.removeCallbacksAndMessages(null);
        if (networkCallback != null) {
            try {
                getSystemService(ConnectivityManager.class).unregisterNetworkCallback(networkCallback);
            } catch (Exception ignored) {
            }
        }
        video.release();
        final AirPlayServer s = server;
        serverThread.execute(s::stop);
        serverThread.shutdown();
    }

    private void goForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                    getString(R.string.notification_channel), NotificationManager.IMPORTANCE_MIN));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification n = b.setSmallIcon(R.drawable.ic_mirror)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.notification_text))
                .setContentIntent(open)
                .setOngoing(true)
                .build();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
        } catch (Exception e) {
            // Android 12+ may refuse this in rare background cases; keep running without it
            Log.w(TAG, "startForeground failed", e);
        }
    }

    /** After boot the network may come up after us: retry a failed start when it does. */
    private void watchNetwork() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                main.post(() -> {
                    if (port < 0) startServer();
                });
            }
        };
        try {
            getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(networkCallback);
        } catch (Exception e) {
            Log.w(TAG, "network callback failed", e);
            networkCallback = null;
        }
    }

    // ------------------------------------------------------------ server

    /** (Re)starts the AirPlay server with the stored name. Main thread. */
    void startServer() {
        main.removeCallbacks(retry);
        final String n = Prefs.serverName(this);
        final byte[] hw = Prefs.hwAddr(this);
        final String keyFile = new File(getFilesDir(), "airplay_key.pem").getAbsolutePath();
        final boolean requirePin = Prefs.requirePin(this);
        final int gen = ++generation;
        name = n;
        port = 0;
        connecting = null;
        pin = null;
        notifyUi();
        final AirPlayServer s = server;
        serverThread.execute(() -> {
            s.stop();
            int p = s.start(n, hw, keyFile, 1920, 1080, 60, requirePin);
            main.post(() -> {
                if (gen != generation) return;
                port = p;
                if (p < 0) {
                    Log.w(TAG, "server start failed (" + p + "), retrying");
                    main.postDelayed(retry, RETRY_MS);
                }
                notifyUi();
            });
        });
    }

    /** Ends the current mirroring session (the Apple device shows it as stopped). */
    void endSession() {
        // a video that was "sent" keeps playing in its own screen
        if (!video.isActive() && (mirroring || connecting != null)) server.disconnect();
        connecting = null;
    }

    VideoPlayback getVideo() {
        return video;
    }

    boolean isVideoActive() {
        return video.isActive();
    }

    void setVideoUi(Ui ui) {
        this.videoUi = ui;
        if (ui != null) ui.onStateChanged();
    }

    VideoDecoder getVideoDecoder() {
        return server.getVideoDecoder();
    }

    // ------------------------------------------------------------ UI

    void setUi(Ui ui, boolean visible) {
        this.ui = ui;
        this.uiVisible = ui != null && visible;
        notifyUi();
    }

    String getName() {
        return name;
    }

    int getPort() {
        return port;
    }

    String getConnecting() {
        return connecting;
    }

    String getPin() {
        return pin;
    }

    boolean isMirroring() {
        return mirroring;
    }

    int getVideoWidth() {
        return videoWidth;
    }

    int getVideoHeight() {
        return videoHeight;
    }

    private void notifyUi() {
        if (ui != null) ui.onStateChanged();
        if (videoUi != null) videoUi.onStateChanged();
    }

    /** True if the app may open its screen from the background (Android 10+ needs this). */
    static boolean canOpenFromBackground(Context c) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Settings.canDrawOverlays(c);
    }

    /**
     * Wakes the box and opens the picture. Waking the box makes Android TV send HDMI-CEC
     * "One Touch Play", so the TV turns on and switches to the box's input.
     */
    private void wakeAndOpen() {
        wakeAndOpen(MainActivity.class);
    }

    private void wakeAndOpen(Class<?> screen) {
        PowerManager pm = getSystemService(PowerManager.class);
        if (!pm.isInteractive()) {
            Log.i(TAG, "waking the box for an incoming connection");
            @SuppressWarnings("deprecation")
            int flags = PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP
                    | PowerManager.ON_AFTER_RELEASE;
            pm.newWakeLock(flags, "tvmirror:wake").acquire(10_000);
        }
        if (!canOpenFromBackground(this)) {
            Log.w(TAG, "not allowed to open the screen from the background (overlay permission missing)");
            return;
        }
        try {
            startActivity(new Intent(this, screen)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(MainActivity.EXTRA_AUTO, true));
        } catch (Exception e) {
            Log.w(TAG, "could not open the screen", e);
        }
    }

    // ------------------------------------------------------------ AirPlayServer.Listener (any thread)

    @Override
    public void onClientConnecting(String clientName, String model) {
        main.post(() -> {
            connecting = clientName;
            if (!uiVisible && Prefs.autoOpen(this)) wakeAndOpen();
            notifyUi();
        });
    }

    @Override
    public void onPinRequested(String newPin) {
        main.post(() -> {
            pin = newPin;
            main.removeCallbacks(pinTimeout);
            main.postDelayed(pinTimeout, PIN_TIMEOUT_MS);
            // the PIN must be readable on the TV, even if the box is showing something else
            if (!uiVisible) wakeAndOpen();
            notifyUi();
        });
    }

    @Override
    public void onClientRegistered(String deviceId, String publicKey, String clientName) {
        Prefs.addDevice(this, publicKey, clientName, deviceId);
        main.post(() -> {
            pin = null;
            main.removeCallbacks(pinTimeout);
            notifyUi();
        });
    }

    @Override
    public boolean isClientKnown(String publicKey) {
        return Prefs.isKnown(this, publicKey);
    }

    // ---- "send video" (native threads)

    @Override
    public void onVideoPlay(String url, float startSeconds) {
        main.post(() -> {
            video.play(url, startSeconds);
            wakeAndOpen(PlayerActivity.class);
        });
    }

    @Override
    public void onVideoRate(float rate) {
        main.post(() -> video.setRate(rate));
    }

    @Override
    public void onVideoSeek(float seconds) {
        main.post(() -> video.seek(seconds));
    }

    @Override
    public void onVideoStop() {
        main.post(video::stop);
    }

    @Override
    public void onVideoEnded() {
        main.post(video::sessionEnded);
    }

    @Override
    public float onVideoPlaylistRemove() {
        FutureTask<Float> task = new FutureTask<>(video::pauseAndGetPosition);
        main.post(task);
        try {
            return task.get(1, TimeUnit.SECONDS);
        } catch (Exception e) {
            return 0f;
        }
    }

    @Override
    public double[] getVideoPlaybackInfo() {
        return video.getInfo();
    }

    @Override
    public void onVolumeDb(float db) {
        main.post(() -> video.setVolumeDb(db));
    }

    @Override
    public void onMirroringStarted() {
        main.post(() -> {
            mirroring = true;
            connecting = null;
            pin = null;
            main.removeCallbacks(pinTimeout);
            notifyUi();
        });
    }

    @Override
    public void onMirroringStopped() {
        main.post(() -> {
            mirroring = false;
            connecting = null;
            notifyUi();
        });
    }

    @Override
    public void onVideoSizeChanged(int width, int height) {
        main.post(() -> {
            videoWidth = width;
            videoHeight = height;
            notifyUi();
        });
    }

    @Override
    public void onServiceNameChanged(String serviceName) {
        main.post(() -> {
            name = serviceName;
            notifyUi();
        });
    }
}
