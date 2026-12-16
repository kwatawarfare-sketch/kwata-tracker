package com.kwata.tracker;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.widget.Toast;
import androidx.core.content.ContextCompat;

/** Invisible screen opened by the widget, the Quick Settings tile and shortcuts. It fires the native SOS and closes. Works on the lock screen. */
public class SosTriggerActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (Build.VERSION.SDK_INT >= 27) setShowWhenLocked(true);
        String src = getIntent() != null && getIntent().getStringExtra("source") != null ? getIntent().getStringExtra("source") : "widget";
        try {
            ContextCompat.startForegroundService(this, new Intent(this, SosGuardService.class).setAction("fire").putExtra("source", src));
            Toast.makeText(this, "SOS sent to your circle", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            startActivity(new Intent(this, MainActivity.class).setAction(MainActivity.ACTION_SOS).putExtra(MainActivity.EXTRA_SOS, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
        finish();
    }
}
