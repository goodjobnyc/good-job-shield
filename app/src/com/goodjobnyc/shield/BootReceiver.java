package com.goodjobnyc.shield;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            android.content.SharedPreferences prefs =
                    context.getSharedPreferences("shield", Context.MODE_PRIVATE);
            if (prefs.getBoolean("watcher", false)
                    || prefs.getBoolean("overlay_guard", false)) {
                context.startForegroundService(new Intent(context, WatchService.class));
            }
        }
    }
}
