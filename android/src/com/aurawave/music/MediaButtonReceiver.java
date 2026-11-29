package com.aurawave.music;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.view.KeyEvent;

/**
 * Receives hardware / Bluetooth / Samsung Galaxy Fit3 MEDIA_BUTTON broadcasts
 * and dispatches them reliably to MusicService.
 */
public class MediaButtonReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_MEDIA_BUTTON.equals(intent.getAction())) return;
        KeyEvent ke = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
        if (ke == null || ke.getAction() != KeyEvent.ACTION_DOWN || ke.getRepeatCount() > 0) return;

        if (MusicService.instance != null) {
            MusicService.instance.handleMediaKeyEvent(ke);
            return;
        }

        Intent svc = new Intent(context, MusicService.class);
        svc.setAction(Intent.ACTION_MEDIA_BUTTON);
        svc.putExtra(Intent.EXTRA_KEY_EVENT, ke);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc);
            } else {
                context.startService(svc);
            }
        } catch (Exception ignored) {}
    }
}
