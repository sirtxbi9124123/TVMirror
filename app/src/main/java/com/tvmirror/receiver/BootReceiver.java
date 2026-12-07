package com.tvmirror.receiver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Starts the receiver after the box boots and after an app update, if "always ready" is on. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        if (!Prefs.alwaysOn(context)) return;
        try {
            AirPlayService.start(context);
        } catch (Exception e) {
            Log.w("BootReceiver", "could not start the receiver", e);
        }
    }
}
