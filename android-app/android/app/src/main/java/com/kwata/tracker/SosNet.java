package com.kwata.tracker;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Network;
import android.util.Log;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import org.json.JSONObject;

/** Talks to the Blackhalt sos-device function with the phone's own SOS key. No login token, so nothing expires. */
final class SosNet {
    static volatile Network cell; // mobile network handed to us when Wi-Fi has no internet

    static String[] session(Context c) {
        SharedPreferences p = SosGuardService.prefs(c);
        String url = p.getString("url", null), key = p.getString("key", null), sec = p.getString("secret", null);
        if (url == null || key == null || sec == null) return null;
        return new String[] { url, key, sec };
    }

    static HttpURLConnection open(String[] s, String query, String type) throws Exception {
        URL u = new URL(s[0] + "/functions/v1/sos-device?" + query);
        Network n = cell;
        HttpURLConnection c = (HttpURLConnection) (n != null ? n.openConnection(u) : u.openConnection());
        c.setRequestMethod("POST"); c.setConnectTimeout(15000); c.setReadTimeout(30000);
        c.setRequestProperty("apikey", s[1]); c.setRequestProperty("Authorization", "Bearer " + s[1]);
        c.setRequestProperty("x-device-secret", s[2]); c.setRequestProperty("Content-Type", type); c.setDoOutput(true);
        return c;
    }

    static String read(HttpURLConnection c) throws Exception {
        InputStream in = c.getResponseCode() < 400 ? c.getInputStream() : c.getErrorStream();
        if (in == null) return "";
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream(); byte[] b = new byte[4096]; int n;
        while ((n = in.read(b)) > 0) o.write(b, 0, n);
        return o.toString("UTF-8");
    }

    static String postJson(Context ctx, String query, JSONObject body) throws Exception {
        String[] s = session(ctx); if (s == null) throw new Exception("no device key");
        HttpURLConnection c = open(s, query, "application/json");
        try (OutputStream o = c.getOutputStream()) { o.write(body.toString().getBytes("UTF-8")); }
        int code = c.getResponseCode(); String r = read(c);
        if (code >= 300) throw new Exception(code + " " + r);
        return r;
    }

    /** Sends the queued SOS (saved on the phone the moment it fired). Same event id every try, so it is never sent twice. Returns the server id, or -1. */
    static synchronized long sendQueued(Context ctx) {
        SharedPreferences p = SosGuardService.prefs(ctx);
        String cid = p.getString("queued_cid", null);
        if (cid == null) return p.getLong("last_sos", -1) > 0 && p.getString("last_cid", "").length() > 0 ? -2 : -1;
        try {
            JSONObject b = new JSONObject();
            b.put("client_id", cid);
            b.put("reason", p.getString("queued_reason", "Power button SOS"));
            b.put("pressed_at", p.getLong("queued_at", System.currentTimeMillis()));
            if (p.contains("queued_lat")) { b.put("lat", Double.longBitsToDouble(p.getLong("queued_lat", 0))); b.put("lng", Double.longBitsToDouble(p.getLong("queued_lng", 0))); }
            long id = new JSONObject(postJson(ctx, "action=start", b)).getLong("id");
            p.edit().remove("queued_cid").remove("queued_at").remove("queued_reason").putLong("last_sos", id).putString("last_cid", cid).apply();
            return id;
        } catch (Exception e) { Log.w(SosGuardService.TAG, "sos start", e); return -1; }
    }
}
