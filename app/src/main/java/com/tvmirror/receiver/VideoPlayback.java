package com.tvmirror.receiver;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;

/**
 * Plays a video the Apple device "sent" (YouTube via UxPlay's local HLS playlist at
 * http://localhost:port/master.m3u8, or a direct http(s) address, e.g. from Safari).
 * All methods on the main thread, except {@link #getInfo()}.
 */
final class VideoPlayback {

    interface Listener {
        /** Playback started, ended, failed or was stopped. */
        void onVideoStateChanged();
    }

    private static final String TAG = "VideoPlayback";
    /**
     * Video sites hand AirPlay receivers URLs meant for Apple's player; some CDNs only serve the
     * video segments to it (checked: 404 with ExoPlayer's default user agent, 206 with this one).
     */
    private static final String USER_AGENT =
            "AppleCoreMedia/1.0.0.21G93 (Apple TV; U; CPU OS 17_6 like Mac OS X; de_de)";

    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable snapshot = this::takeSnapshot;

    private ExoPlayer player;
    private boolean active;
    private String error;

    /**
     * Read by native threads (playback-info requests from the Apple device). "Pending" (position -1)
     * means "not playing yet, ask again"; "finished" (duration -1) ends the device's video session.
     */
    private volatile double[] info = pending();

    VideoPlayback(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    boolean isActive() {
        return active;
    }

    String getError() {
        return error;
    }

    ExoPlayer getPlayer() {
        return player;
    }

    void play(String url, float startSeconds) {
        if (player == null) {
            DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                    .setUserAgent(USER_AGENT)
                    .setAllowCrossProtocolRedirects(true);
            player = new ExoPlayer.Builder(context)
                    .setMediaSourceFactory(new DefaultMediaSourceFactory(new DefaultDataSource.Factory(context, http)))
                    .build();
            player.addListener(new Player.Listener() {
                @Override
                public void onPlaybackStateChanged(int state) {
                    if (state == Player.STATE_ENDED) {
                        Log.i(TAG, "video ended");
                        finish(null);
                    }
                    takeSnapshot();
                }

                @Override
                public void onPlayerError(PlaybackException e) {
                    Log.e(TAG, "playback failed", e);
                    finish(e.getErrorCodeName());
                }

                @Override
                public void onIsPlayingChanged(boolean isPlaying) {
                    takeSnapshot();
                }
            });
        }
        Log.i(TAG, "play " + url + " from " + startSeconds + " s");
        MediaItem.Builder item = new MediaItem.Builder().setUri(Uri.parse(url));
        if (url.contains(".m3u8")) item.setMimeType(MimeTypes.APPLICATION_M3U8);
        player.setMediaItem(item.build(), startSeconds > 0 ? (long) (startSeconds * 1000) : 0);
        player.prepare();
        player.setPlayWhenReady(true);
        active = true;
        error = null;
        takeSnapshot();
        listener.onVideoStateChanged();
    }

    void setRate(float rate) {
        if (player == null) return;
        if (rate == 0f) {
            player.pause();
        } else {
            player.play();
        }
    }

    void seek(float seconds) {
        if (player != null) player.seekTo((long) (seconds * 1000));
    }

    /** Pauses and returns the position (the device is about to replace the video). */
    float pauseAndGetPosition() {
        if (player == null) return 0f;
        player.pause();
        return player.getCurrentPosition() / 1000f;
    }

    void setVolumeDb(float db) {
        if (player == null) return;
        float v = db <= -144f ? 0f : (float) Math.pow(10, Math.max(-30f, Math.min(0f, db)) / 20f);
        player.setVolume(v);
    }

    /** Stops playback; the next playback-info answer tells the device the video is over. */
    void stop() {
        finish(null);
    }

    void release() {
        finish(null);
        if (player != null) {
            player.release();
            player = null;
        }
    }

    private void finish(String err) {
        if (player != null) {
            player.stop();
            player.clearMediaItems();
        }
        boolean wasActive = active;
        active = false;
        if (err != null) error = err;
        main.removeCallbacks(snapshot);
        info = finished();
        if (wasActive) listener.onVideoStateChanged();
    }

    /** The device's video session is over; the next one starts as "pending". */
    void sessionEnded() {
        if (active) finish(null);
        info = pending();
    }

    double[] getInfo() {
        return info;
    }

    private void takeSnapshot() {
        main.removeCallbacks(snapshot);
        if (!active || player == null) return;
        long dur = player.getDuration();
        double duration = dur == C.TIME_UNSET ? 0 : dur / 1000.0;
        double position = Math.max(0, player.getCurrentPosition() / 1000.0);
        boolean buffering = player.getPlaybackState() == Player.STATE_BUFFERING;
        double rate = player.isPlaying() ? 1 : 0;
        info = new double[]{duration, position, 0, duration, rate, buffering ? 1 : 0, buffering ? 0 : 1, 1};
        main.postDelayed(snapshot, 500);
    }

    private static double[] pending() {
        return new double[]{0, -1, 0, 0, 0, 0, 1, 1};
    }

    private static double[] finished() {
        return new double[]{-1, -1, 0, 0, 0, 0, 0, 0};
    }
}
