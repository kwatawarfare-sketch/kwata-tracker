package com.kwata.tracker;

import android.annotation.TargetApi;
import android.app.PendingIntent;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Quick Settings "Blackhalt SOS" tile. One tap from the pull-down shade, even on the lock screen. */
@TargetApi(24)
public class SosTileService extends TileService {
    @Override public void onStartListening() {
        Tile t = getQsTile(); if (t == null) return;
        t.setState(Tile.STATE_ACTIVE); t.setLabel("SOS"); t.updateTile();
    }

    @Override public void onClick() {
        Intent i = new Intent(this, SosTriggerActivity.class).putExtra("source", "tile").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 7105, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        else startActivityAndCollapse(i);
    }
}
