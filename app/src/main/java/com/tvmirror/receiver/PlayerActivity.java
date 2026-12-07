package com.tvmirror.receiver;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.view.View;
import android.view.WindowManager;
import android.widget.Toast;

import androidx.media3.ui.PlayerView;

/** Full-screen player for a video the Apple device "sent" (AirPlay video, e.g. from YouTube or Safari). */
public class PlayerActivity extends Activity implements AirPlayService.Ui {

    private PlayerView playerView;
    private AirPlayService service;
    private boolean bound;
    private boolean wasActive;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName n, IBinder binder) {
            service = ((AirPlayService.LocalBinder) binder).service();
            playerView.setPlayer(service.getVideo().getPlayer());
            service.setVideoUi(PlayerActivity.this);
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
        if (Prefs.autoOpen(this)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                setShowWhenLocked(true);
                setTurnScreenOn(true);
            } else {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                        | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
            }
        }
        setContentView(R.layout.activity_player);
        playerView = findViewById(R.id.player_view);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override
    protected void onStart() {
        super.onStart();
        bound = bindService(new Intent(this, AirPlayService.class), connection, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (service != null) {
            // leaving the player (Back/Home) stops the video; the Apple device then ends the session
            if (service.isVideoActive()) service.getVideo().stop();
            service.setVideoUi(null);
        }
        playerView.setPlayer(null);
        if (bound) {
            unbindService(connection);
            bound = false;
        }
        service = null;
        if (!isFinishing()) finish();
    }

    @Override
    public void onStateChanged() {
        AirPlayService s = service;
        if (s == null) return;
        VideoPlayback v = s.getVideo();
        if (playerView.getPlayer() != v.getPlayer()) playerView.setPlayer(v.getPlayer());
        if (v.isActive()) {
            wasActive = true;
        } else if (wasActive || v.getError() != null) {
            if (v.getError() != null) {
                Toast.makeText(this, getString(R.string.video_error, v.getError()), Toast.LENGTH_LONG).show();
            }
            finish();
        }
    }
}
