package com.aurawave.music;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings Tile ("LIVAN Play") for 1-tap play/pause from Samsung's top notification panel.
 */
public class QuickPlayTileService extends TileService {

    public static void requestTileUpdate(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        try {
            TileService.requestListeningState(ctx, new ComponentName(ctx, QuickPlayTileService.class));
        } catch (Exception ignored) {}
    }

    @Override
    public void onStartListening() {
        super.onStartListening();
        syncTileUi();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (MusicService.instance != null) {
            MusicService.instance.togglePlay();
        } else {
            Intent svc = new Intent(this, MusicService.class).setAction(MusicService.ACTION_TOGGLE);
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc);
                } else {
                    startService(svc);
                }
            } catch (Exception ignored) {}
        }
        syncTileUi();
    }

    private void syncTileUi() {
        Tile tile = getQsTile();
        if (tile == null) return;
        MusicService svc = MusicService.instance;
        boolean playing = svc != null && svc.isCurrentlyPlaying();
        MusicService.Track cur = svc != null ? svc.getCurrentTrack() : null;

        tile.setState(playing ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.setLabel(playing ? "Pausar LIVAN" : "LIVAN Play");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.setSubtitle(cur != null && cur.title != null ? cur.title : "Toca para sonar");
        }
        tile.updateTile();
    }
}
