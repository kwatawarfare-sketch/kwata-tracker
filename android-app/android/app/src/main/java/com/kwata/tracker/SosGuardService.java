package com.kwata.tracker;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationManager;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Blackhalt protection service (foreground, type microphone).
 *  - Power button x3: Android never hands apps the power key, so we count screen off/on changes.
 *    Three changes within 2.5 s (off, on, off) = three presses. Debounced, and at most one SOS per 30 s.
 *  - On trigger it creates the SOS row itself (works with the screen locked and the app closed),
 *    then records sound in 20-second chunks and uploads each one to the private sos-audio bucket
 *    (path uid/sos{id}/NNN.m4a), linking the newest chunk on the sos_events row so the circle is pushed.
 *  - Recording stops when the SOS is stopped in the app (PIN) or after 15 minutes.
 * It must be started while the app is on screen (Android 14 blocks starting a microphone service from the background);
 * once running it may record with the phone locked.
 */
public class SosGuardService extends Service {
    static final String TAG = "BlackhaltGuard";
    static final String PREFS = "kt_guard";
    static final String CH = "kwata_guard";
    static final int NOTE_ID = 7311;
    static final long CHUNK_MS = 20000, MAX_MS = 15 * 60 * 1000;
    static volatile SosGuardService inst;

    private BroadcastReceiver rx;
    private final long[] times = new long[3];
    private int idx = 0;
    private long lastEvent = 0, lastFire = 0;

    private Handler h;
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private MediaRecorder rec;
    private File cur;
    private int seq = 0;
    private volatile long sosId = -1;
    private long recStart = 0;
    private final List<Object[]> pending = new ArrayList<>(); // {File, seq} waiting for an sos id
    private final Runnable rotate = this::rotateChunk;

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, MODE_PRIVATE); }
    static boolean running() { return inst != null; }
    static boolean recording() { return inst != null && inst.rec != null; }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        h = new Handler(Looper.getMainLooper());
        if (!goForeground()) { stopSelf(); return; }
        inst = this;
        rx = new BroadcastReceiver() { @Override public void onReceive(Context c, Intent i) { onScreen(); } };
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_OFF); f.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(rx, f);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent != null ? intent.getAction() : null;
        if ("audio_start".equals(a)) startAudio(intent.getLongExtra("sos_id", -1));
        else if ("audio_stop".equals(a)) stopAudio();
        else if ("stop".equals(a)) { stopAudio(); stopSelf(); }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        try { if (rx != null) unregisterReceiver(rx); } catch (Exception e) {}
        stopAudio();
        inst = null;
        super.onDestroy();
    }

    private boolean goForeground() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null) {
                NotificationChannel ch = new NotificationChannel(CH, "Blackhalt protection", NotificationManager.IMPORTANCE_MIN);
                ch.setShowBadge(false); nm.createNotificationChannel(ch);
            }
            Intent open = new Intent(this, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH) : new Notification.Builder(this);
            Notification n = b.setContentTitle("Blackhalt protection is on")
                .setContentText("Press the power button 3 times fast for a silent SOS")
                .setSmallIcon(R.drawable.ic_shortcut_sos).setOngoing(true).setContentIntent(pi).build();
            if (Build.VERSION.SDK_INT >= 30) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            else startForeground(NOTE_ID, n);
            return true;
        } catch (Exception e) { Log.w(TAG, "foreground failed", e); return false; }
    }

    /* ---------- power button x3 ---------- */
    private void onScreen() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastEvent < 60) return;             // duplicate broadcast
        lastEvent = now;
        times[idx % 3] = now; idx++;
        if (idx >= 3 && now - times[idx % 3] < 2500) {
            idx = 0; java.util.Arrays.fill(times, 0);
            if (now - lastFire < 30000) return;       // one SOS per 30 s
            if (!prefs(this).getBoolean("power_on", true)) return;
            lastFire = now; fire();
        }
    }

    private void fire() {
        try {
            Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v != null) { if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(80, 120)); else v.vibrate(80); }
        } catch (Exception e) {}
        startAudio(-1);
        net.submit(() -> {
            long id = insertSos();
            if (id > 0) {
                h.post(() -> setSosId(id));
                MainActivity.eval("try{window.KTnativeSOS&&window.KTnativeSOS(" + id + ")}catch(e){}", id);
            } else {
                // Offline or signed out: let the app create the SOS (and fall back to SMS); it hands the id back.
                MainActivity.eval("try{window.KTpowerSOS&&window.KTpowerSOS()}catch(e){}", -1);
            }
        });
    }

    /* ---------- recording ---------- */
    void setSosId(long id) {
        if (id <= 0) return;
        sosId = id;
        List<Object[]> todo; synchronized (pending) { todo = new ArrayList<>(pending); pending.clear(); }
        for (Object[] p : todo) upload((File) p[0], (Integer) p[1], id);
    }

    void startAudio(long id) {
        h.post(() -> {
            if (rec != null) { if (id > 0 && sosId <= 0) setSosId(id); return; }
            sosId = id; seq = 0; recStart = SystemClock.elapsedRealtime();
            if (!beginChunk()) return;
            h.postDelayed(rotate, CHUNK_MS);
        });
    }

    private boolean beginChunk() {
        try {
            cur = new File(getCacheDir(), "sos_" + System.currentTimeMillis() + ".m4a");
            MediaRecorder r = Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(this) : new MediaRecorder();
            r.setAudioSource(MediaRecorder.AudioSource.MIC);
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            r.setAudioEncodingBitRate(32000); r.setAudioSamplingRate(22050); r.setAudioChannels(1);
            r.setOutputFile(cur.getAbsolutePath());
            r.prepare(); r.start(); rec = r;
            return true;
        } catch (Exception e) { Log.w(TAG, "record failed", e); rec = null; return false; }
    }

    private void endChunk() {
        if (rec == null) return;
        MediaRecorder r = rec; rec = null; File f = cur; int s = seq++;
        try { r.stop(); } catch (Exception e) { f = null; }
        try { r.release(); } catch (Exception e) {}
        if (f == null || !f.exists() || f.length() < 512) return;
        if (sosId > 0) upload(f, s, sosId);
        else synchronized (pending) { pending.add(new Object[] { f, s }); }
    }

    private void rotateChunk() {
        if (rec == null) return;
        endChunk();
        if (SystemClock.elapsedRealtime() - recStart >= MAX_MS) return;
        if (beginChunk()) h.postDelayed(rotate, CHUNK_MS);
    }

    void stopAudio() {
        h.removeCallbacks(rotate);
        if (Looper.myLooper() == Looper.getMainLooper()) endChunk(); else h.post(this::endChunk);
    }

    /* ---------- Supabase REST ---------- */
    private String[] session() {
        SharedPreferences p = prefs(this);
        String url = p.getString("url", null), key = p.getString("key", null), tok = p.getString("token", null), uid = p.getString("uid", null);
        if (url == null || key == null || tok == null || uid == null) return null;
        return new String[] { url, key, tok, uid };
    }

    private HttpURLConnection open(String[] s, String method, String path, String type) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(s[0] + path).openConnection();
        c.setRequestMethod(method); c.setConnectTimeout(15000); c.setReadTimeout(30000);
        c.setRequestProperty("apikey", s[1]); c.setRequestProperty("Authorization", "Bearer " + s[2]);
        if (type != null) { c.setRequestProperty("Content-Type", type); c.setDoOutput(true); }
        return c;
    }

    private static String read(HttpURLConnection c) throws Exception {
        InputStream in = c.getResponseCode() < 400 ? c.getInputStream() : c.getErrorStream();
        if (in == null) return "";
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream(); byte[] b = new byte[4096]; int n;
        while ((n = in.read(b)) > 0) o.write(b, 0, n);
        return o.toString("UTF-8");
    }

    private long insertSos() {
        String[] s = session(); if (s == null) return -1;
        try {
            JSONObject body = new JSONObject();
            body.put("user_id", s[3]); body.put("active", true); body.put("silent", true); body.put("reason", "Power button SOS");
            Location l = lastLocation();
            if (l != null) { body.put("lat", l.getLatitude()); body.put("lng", l.getLongitude()); }
            HttpURLConnection c = open(s, "POST", "/rest/v1/sos_events?select=id", "application/json");
            c.setRequestProperty("Prefer", "return=representation");
            try (OutputStream o = c.getOutputStream()) { o.write(body.toString().getBytes("UTF-8")); }
            int code = c.getResponseCode(); String r = read(c);
            if (code >= 300) { Log.w(TAG, "sos insert " + code + " " + r); return -1; }
            JSONArray a = new JSONArray(r);
            return a.length() > 0 ? a.getJSONObject(0).getLong("id") : -1;
        } catch (Exception e) { Log.w(TAG, "sos insert", e); return -1; }
    }

    private Location lastLocation() {
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            Location best = null;
            for (String p : lm.getProviders(true)) {
                Location l = lm.getLastKnownLocation(p);
                if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
            }
            return best;
        } catch (SecurityException e) { return null; }
    }

    private void upload(File f, int s, long id) {
        net.submit(() -> {
            for (int attempt = 0; attempt < 6; attempt++) {
                String[] ss = session(); if (ss == null) return;
                String name = ss[3] + "/sos" + id + "/" + String.format(java.util.Locale.US, "%03d", s) + ".m4a";
                try {
                    HttpURLConnection c = open(ss, "POST", "/storage/v1/object/sos-audio/" + name, "audio/mp4");
                    c.setRequestProperty("x-upsert", "true");
                    try (OutputStream o = c.getOutputStream(); FileInputStream in = new FileInputStream(f)) {
                        byte[] b = new byte[8192]; int n; while ((n = in.read(b)) > 0) o.write(b, 0, n);
                    }
                    int code = c.getResponseCode(); read(c);
                    if (code < 300) {
                        HttpURLConnection p = open(ss, "PATCH", "/rest/v1/sos_events?id=eq." + id, "application/json");
                        try (OutputStream o = p.getOutputStream()) { o.write(new JSONObject().put("audio_path", name).toString().getBytes("UTF-8")); }
                        p.getResponseCode(); read(p);
                        f.delete();
                        return;
                    }
                    Log.w(TAG, "upload " + code);
                } catch (Exception e) { Log.w(TAG, "upload", e); }
                try { Thread.sleep(10000L * (attempt + 1)); } catch (InterruptedException e) { return; }
            }
        });
    }
}
