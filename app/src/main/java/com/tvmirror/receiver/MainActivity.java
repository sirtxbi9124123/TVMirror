package com.tvmirror.receiver;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.net.Inet4Address;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

public class MainActivity extends Activity implements AirPlayService.Ui, SurfaceHolder.Callback {

    /** Set when the service opened this screen for an incoming connection. */
    static final String EXTRA_AUTO = "auto";

    private static final long CLOSE_AFTER_SESSION_MS = 3000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable closeAfterSession = this::finish;

    private AirPlayService service;
    private boolean bound;
    private boolean started;
    private SurfaceHolder surfaceHolder;
    private boolean openedForConnection;
    private boolean wasMirroring;
    private boolean wasPin;

    private SurfaceView surfaceView;
    private View idleView;
    private TextView nameView;
    private TextView statusView;
    private TextView addressView;
    private TextView hintView;
    private View pinPanel;
    private TextView pinView;
    private int layoutWidth, layoutHeight;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName n, IBinder binder) {
            service = ((AirPlayService.LocalBinder) binder).service();
            if (surfaceHolder != null) service.getVideoDecoder().setSurface(surfaceHolder.getSurface());
            service.setUi(MainActivity.this, started);
        }

        @Override
        public void onServiceDisconnected(ComponentName n) {
            service = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);
        surfaceView = findViewById(R.id.surface);
        idleView = findViewById(R.id.idle);
        nameView = findViewById(R.id.name);
        statusView = findViewById(R.id.status);
        addressView = findViewById(R.id.address);
        hintView = findViewById(R.id.hint);
        pinPanel = findViewById(R.id.pin_panel);
        pinView = findViewById(R.id.pin);
        ((TextView) findViewById(R.id.pin_title)).setText(R.string.pin_title_unknown);
        surfaceView.getHolder().addCallback(this);
        statusView.setText(R.string.status_starting);
        handleIntent(getIntent());
        hideSystemUi();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        // the service only does this while the screen is not open, so close it again afterwards
        if (intent != null && intent.getBooleanExtra(EXTRA_AUTO, false)) {
            openedForConnection = true;
            wakeScreen();
        }
    }

    /** Turns the box's screen on, which also turns the TV on via HDMI-CEC. */
    private void wakeScreen() {
        if (!Prefs.autoOpen(this)) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        addressView.setText(getIpText());
        AirPlayService.start(this);
        bound = bindService(new Intent(this, AirPlayService.class), connection, Context.BIND_AUTO_CREATE);
        if (service != null) service.setUi(this, true);
    }

    @Override
    protected void onStop() {
        super.onStop();
        started = false;
        main.removeCallbacks(closeAfterSession);
        if (service != null) {
            // leaving the screen ends the session, as before; the receiver itself keeps running
            service.endSession();
            service.setUi(null, false);
        }
        if (bound) {
            unbindService(connection);
            bound = false;
        }
        service = null;
        if (!Prefs.alwaysOn(this)) {
            stopService(new Intent(this, AirPlayService.class));
        }
        openedForConnection = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setTurnScreenOn(false);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUi();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        boolean idle = idleView.getVisibility() == View.VISIBLE && pinPanel.getVisibility() != View.VISIBLE;
        if (idle && (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_MENU)) {
            showSettings();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // ------------------------------------------------------------ state from the service

    @Override
    public void onStateChanged() {
        AirPlayService s = service;
        if (s == null) return;
        nameView.setText(s.getName());
        int port = s.getPort();
        if (s.getConnecting() != null) {
            statusView.setText(getString(R.string.status_connecting, s.getConnecting()));
        } else if (port > 0) {
            statusView.setText(R.string.status_ready);
        } else if (port < 0) {
            statusView.setText(getString(R.string.status_error, port));
        } else {
            statusView.setText(R.string.status_starting);
        }
        updateHint();

        if (openedForConnection && s.isVideoActive()) {
            // the connection was for "send video": its own screen takes over
            finish();
            return;
        }
        boolean mirroring = s.isMirroring();
        idleView.setVisibility(mirroring ? View.GONE : View.VISIBLE);
        String pin = s.getPin();
        boolean showPin = pin != null && !mirroring;
        pinPanel.setVisibility(showPin ? View.VISIBLE : View.GONE);
        if (showPin) pinView.setText(pin);
        setGameMode(mirroring);
        if (s.getVideoWidth() != layoutWidth || s.getVideoHeight() != layoutHeight) {
            layoutWidth = s.getVideoWidth();
            layoutHeight = s.getVideoHeight();
            layoutVideo();
        }
        if (mirroring || showPin || s.getConnecting() != null) {
            main.removeCallbacks(closeAfterSession);
        } else if ((wasMirroring || wasPin) && openedForConnection) {
            // back to whatever was on the TV before (unless a new session starts right away);
            // also when a pairing was cancelled or timed out
            main.postDelayed(closeAfterSession, CLOSE_AFTER_SESSION_MS);
        }
        wasMirroring = mirroring;
        wasPin = showPin;
    }

    private void updateHint() {
        if (Prefs.autoOpen(this) && !AirPlayService.canOpenFromBackground(this)) {
            hintView.setText(getString(R.string.hint_permission, getPackageName()));
            hintView.setVisibility(View.VISIBLE);
        } else {
            hintView.setVisibility(View.GONE);
        }
    }

    // ------------------------------------------------------------ settings

    private void showSettings() {
        String on = getString(R.string.on), off = getString(R.string.off);
        final List<String> items = new ArrayList<>();
        final List<Runnable> actions = new ArrayList<>();
        items.add(getString(R.string.settings_rename, Prefs.serverName(this)));
        actions.add(this::showRenameDialog);
        items.add(getString(R.string.settings_require_pin, Prefs.requirePin(this) ? on : off));
        actions.add(() -> {
            Prefs.setRequirePin(this, !Prefs.requirePin(this));
            if (service != null) service.startServer();   // the PIN mode is announced in mDNS
            showSettings();
        });
        items.add(getString(R.string.settings_devices, Prefs.devices(this).size()));
        actions.add(this::showDevices);
        items.add(getString(R.string.settings_always_on, Prefs.alwaysOn(this) ? on : off));
        actions.add(() -> {
            Prefs.setAlwaysOn(this, !Prefs.alwaysOn(this));
            showSettings();
        });
        items.add(getString(R.string.settings_auto_open, Prefs.autoOpen(this) ? on : off));
        actions.add(() -> {
            Prefs.setAutoOpen(this, !Prefs.autoOpen(this));
            updateHint();
            showSettings();
        });
        if (!AirPlayService.canOpenFromBackground(this)) {
            items.add(getString(R.string.settings_permission));
            actions.add(this::requestOverlayPermission);
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.settings_title)
                .setItems(items.toArray(new String[0]), (d, which) -> actions.get(which).run())
                .show();
    }

    private void showDevices() {
        final List<Prefs.Device> devices = Prefs.devices(this);
        AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle(R.string.devices_title);
        if (devices.isEmpty()) {
            b.setMessage(R.string.devices_empty).setPositiveButton(android.R.string.ok, (d, w) -> showSettings());
        } else {
            DateFormat df = DateFormat.getDateInstance(DateFormat.MEDIUM);
            String[] names = new String[devices.size()];
            for (int i = 0; i < names.length; i++) {
                Prefs.Device dev = devices.get(i);
                names[i] = deviceName(dev) + "  ·  " + getString(R.string.device_added, df.format(new Date(dev.addedAt)));
            }
            b.setItems(names, (d, which) -> confirmRemove(devices.get(which)))
                    .setNeutralButton(R.string.devices_remove_all, (d, w) -> {
                        Prefs.clearDevices(this);
                        showDevices();
                    })
                    .setNegativeButton(android.R.string.cancel, (d, w) -> showSettings());
        }
        b.show();
    }

    private void confirmRemove(final Prefs.Device dev) {
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.device_remove_title, deviceName(dev)))
                .setMessage(R.string.device_remove_message)
                .setPositiveButton(R.string.device_remove, (d, w) -> {
                    Prefs.removeDevice(this, dev.publicKey);
                    showDevices();
                })
                .setNegativeButton(android.R.string.cancel, (d, w) -> showDevices())
                .show();
    }

    private String deviceName(Prefs.Device dev) {
        return dev.name == null || dev.name.isEmpty() ? getString(R.string.device_unnamed) : dev.name;
    }

    private void showRenameDialog() {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setText(Prefs.serverName(this));
        input.setSelectAllOnFocus(true);
        new AlertDialog.Builder(this)
                .setTitle(R.string.rename_title)
                .setView(input)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    Prefs.setName(this, input.getText().toString());
                    if (service != null) service.startServer();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** Opens the system page for "display over other apps", if this firmware has one. */
    private void requestOverlayPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + getPackageName()));
        try {
            startActivity(i);
        } catch (Exception e) {
            new AlertDialog.Builder(this)
                    .setTitle(R.string.settings_permission)
                    .setMessage(getString(R.string.permission_adb, getPackageName()))
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
        }
    }

    // ------------------------------------------------------------ surface

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceHolder = holder;
        if (service != null) service.getVideoDecoder().setSurface(holder.getSurface());
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceHolder = null;
        if (service != null) service.getVideoDecoder().setSurface(null);
    }

    private void layoutVideo() {
        View root = findViewById(R.id.root);
        int rw = root.getWidth(), rh = root.getHeight();
        if (rw == 0 || rh == 0 || layoutWidth == 0 || layoutHeight == 0) {
            if (layoutWidth != 0) root.post(this::layoutVideo);
            return;
        }
        float scale = Math.min((float) rw / layoutWidth, (float) rh / layoutHeight);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        lp.width = Math.round(layoutWidth * scale);
        lp.height = Math.round(layoutHeight * scale);
        surfaceView.setLayoutParams(lp);
    }

    // ------------------------------------------------------------ helpers

    private String getIpText() {
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            Network n = cm.getActiveNetwork();
            LinkProperties lp = n == null ? null : cm.getLinkProperties(n);
            if (lp != null) {
                for (LinkAddress a : lp.getLinkAddresses()) {
                    if (a.getAddress() instanceof Inet4Address) {
                        return getString(R.string.address, a.getAddress().getHostAddress());
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return getString(R.string.no_network);
    }

    /**
     * Asks the TV (via HDMI "game" content type / ALLM) to skip its picture processing while
     * mirroring, which removes a large part of the visible delay. Only if the TV's game mode
     * is set to automatic.
     */
    private void setGameMode(boolean on) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setPreferMinimalPostProcessing(on);
        }
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }
}
