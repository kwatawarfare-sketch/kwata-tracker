// Blackhalt Safety: push an "I love you" alert to everyone who gets a Buzz.
// Triggered by Database Webhooks on INSERT into public.buzzes and public.theft_events.
// Secret needed: FCM_SERVICE_ACCOUNT (the Firebase service account JSON).
import { createClient } from "jsr:@supabase/supabase-js@2";

function b64url(bytes: Uint8Array): string {
  let s = "";
  for (const b of bytes) s += String.fromCharCode(b);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

let cached: { token: string; exp: number } | null = null;
async function googleToken(sa: any): Promise<string> {
  const now = Math.floor(Date.now() / 1000);
  if (cached && cached.exp - 60 > now) return cached.token;
  const enc = (o: unknown) => b64url(new TextEncoder().encode(JSON.stringify(o)));
  const unsigned = enc({ alg: "RS256", typ: "JWT" }) + "." + enc({
    iss: sa.client_email,
    scope: "https://www.googleapis.com/auth/firebase.messaging",
    aud: "https://oauth2.googleapis.com/token",
    iat: now,
    exp: now + 3600,
  });
  const pem = String(sa.private_key).replace(/-----[^-]+-----/g, "").replace(/\s+/g, "");
  const der = Uint8Array.from(atob(pem), (c) => c.charCodeAt(0));
  const key = await crypto.subtle.importKey("pkcs8", der, { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]);
  const sig = new Uint8Array(await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(unsigned)));
  const r = await fetch("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "content-type": "application/x-www-form-urlencoded" },
    body: "grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion=" + unsigned + "." + b64url(sig),
  });
  const j = await r.json();
  if (!j.access_token) throw new Error("Google token failed: " + JSON.stringify(j));
  cached = { token: j.access_token, exp: now + (j.expires_in || 3600) };
  return j.access_token;
}

// the secret may carry stray text after the JSON: read the first complete {...} object
function parseSA(raw: string): any {
  const start = raw.indexOf("{");
  let depth = 0, inStr = false, esc = false;
  for (let i = start; i < raw.length; i++) {
    const c = raw[i];
    if (inStr) { if (esc) esc = false; else if (c === "\\") esc = true; else if (c === '"') inStr = false; continue; }
    if (c === '"') inStr = true;
    else if (c === "{") depth++;
    else if (c === "}" && --depth === 0) return JSON.parse(raw.slice(start, i + 1));
  }
  return JSON.parse(raw);
}
const json = (o: unknown, status = 200) => new Response(JSON.stringify(o), { status, headers: { "content-type": "application/json" } });

const THEFT_TEXT: Record<string, string> = {
  wrong_pin: "Wrong PIN entered on WHO's phone. It may be stolen.",
  stop_attempt: "Someone tried to stop location sharing on WHO's phone.",
  sim_change: "The SIM card in WHO's phone was changed.",
  marked_stolen: "WHO's phone was marked stolen. Blackhalt is logging its location every minute.",
  recovered: "WHO's phone was marked recovered.",
  test: "Test theft alert from WHO. Everything works.",
};

async function push(sb: any, sa: any, access: string, userIds: string[], title: string, body: string, data: Record<string, string>, channel: string) {
  if (!userIds.length) return 0;
  const { data: toks } = await sb.from("push_tokens").select("token").in("user_id", userIds);
  let sent = 0;
  for (const t of toks || []) {
    const r = await fetch(`https://fcm.googleapis.com/v1/projects/${sa.project_id}/messages:send`, {
      method: "POST",
      headers: { authorization: "Bearer " + access, "content-type": "application/json" },
      body: JSON.stringify({
        message: {
          token: t.token,
          notification: { title, body },
          data,
          android: {
            priority: "HIGH",
            notification: {
              channel_id: channel,
              sound: "default",
              default_vibrate_timings: false,
              vibrate_timings: channel === "kwata_sos" ? ["0.6s", "0.2s", "0.6s", "0.2s", "0.6s"] : ["0.3s", "0.15s", "0.3s", "0.15s", "0.5s"],
              notification_priority: "PRIORITY_MAX",
              visibility: "PUBLIC",
              color: "#E53935",
            },
          },
        },
      }),
    });
    if (r.ok) sent++;
    else {
      const e = await r.text();
      if (/UNREGISTERED|NOT_FOUND|INVALID_ARGUMENT/.test(e)) await sb.from("push_tokens").delete().eq("token", t.token);
      console.error("FCM error", r.status, e);
    }
  }
  return sent;
}

function secretKey(): string {
  // Prefer the new sb_secret_ keys (auto-injected), fall back to the legacy service_role JWT.
  try { const k = JSON.parse(Deno.env.get("SUPABASE_SECRET_KEYS") || "{}"); const v = k["kwata_functions"] || k["default"] || Object.values(k)[0]; if (v) return String(v); } catch (_) {}
  return Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!;
}
function sameStr(a: string, b: string) { if (!a || !b || a.length !== b.length) return false; let d = 0; for (let i = 0; i < a.length; i++) d |= a.charCodeAt(i) ^ b.charCodeAt(i); return d === 0; }

Deno.serve(async (req) => {
  const hook = Deno.env.get("KWATA_HOOK_SECRET") || "";
  if (!sameStr(req.headers.get("x-kwata-hook") || "", hook)) return new Response(JSON.stringify({ error: "unauthorized" }), { status: 401, headers: { "Content-Type": "application/json" } });
  try {
    const body = await req.json().catch(() => ({}));
    const rec = body.record;
    const table = body.table || "buzzes";
    const raw = Deno.env.get("FCM_SERVICE_ACCOUNT");
    if (!raw) return json({ error: "FCM_SERVICE_ACCOUNT secret missing" }, 500);
    const sa = parseSA(raw);
    const sb = createClient(Deno.env.get("SUPABASE_URL")!, secretKey(), { auth: { persistSession: false } });

    const circleOf = async (uid: string) => ((await sb.from("circle_members").select("member_id").eq("owner_id", uid)).data || []).map((r: any) => r.member_id);
    const nameOf = async (uid: string) => { const { data: p } = await sb.from("profiles").select("username,name").eq("id", uid).maybeSingle(); return (p && (p.name || (p.username ? "@" + p.username : ""))) || "Someone"; };
    const hhmm = (t: string) => new Date(t).toLocaleTimeString("en-GB", { timeZone: "Africa/Gaborone", hour: "2-digit", minute: "2-digit" });

    if (table === "sos_events") {
      if (!rec || !rec.user_id) return json({ error: "no sos record" }, 400);
      if (body.type === "INSERT" && !rec.active) return json({ sent: 0 });
      const who = await nameOf(rec.user_id);
      const where = rec.lat != null ? ` Location ${Number(rec.lat).toFixed(5)}, ${Number(rec.lng).toFixed(5)}.` : "";
      const isAudio = body.type === "UPDATE";
      if (isAudio && !rec.audio_path) return json({ sent: 0 });
      if (isAudio && body.old_record && body.old_record.audio_path) return json({ sent: 0 }); // live recording: push once, for the first part
      if (!isAudio && body.type === "UPDATE") return json({ sent: 0 });
      const access = await googleToken(sa);
      const sent = await push(sb, sa, access, await circleOf(rec.user_id), isAudio ? "🎙️ SOS recording from " + who : "🚨 " + who + " sent an SOS",
        isAudio ? "Live sound from " + who + "'s phone is coming in. Open Blackhalt to listen." : (rec.reason ? rec.reason + ". " : "") + "Open Blackhalt to see where they are." + where,
        { type: "sos", user_id: String(rec.user_id) }, "kwata_sos");
      return json({ sent });
    }

    if (table === "walks") {
      if (!rec || !rec.user_id) return json({ error: "no walk record" }, 400);
      const old = body.old_record;
      if (old && old.status === rec.status) return json({ sent: 0 });
      const who = await nameOf(rec.user_id), dest = rec.dest_name || "their destination";
      let title = "", text = "", ch = "kwata_buzz";
      if (body.type === "INSERT") { title = "🚶 " + who + " is walking home"; text = who + " started Walk Me Home to " + dest + ". ETA " + hhmm(rec.eta) + "."; }
      else if (rec.status === "arrived") { title = "✅ " + who + " arrived"; text = who + " arrived safely at " + dest + "."; }
      else if (rec.status === "overdue") { title = "⚠️ " + who + " hasn't arrived"; text = who + " was due at " + dest + " by " + hhmm(rec.eta) + " and hasn't checked in. Open Blackhalt to see their last location."; ch = "kwata_sos"; }
      else return json({ sent: 0 });
      const access = await googleToken(sa);
      const sent = await push(sb, sa, access, await circleOf(rec.user_id), title, text, { type: "walk", status: String(rec.status), user_id: String(rec.user_id) }, ch);
      return json({ sent });
    }

    if (table === "place_events") {
      if (!rec || !rec.user_id) return json({ error: "no place record" }, 400);
      const who = await nameOf(rec.user_id);
      const access = await googleToken(sa);
      const sent = await push(sb, sa, access, await circleOf(rec.user_id), rec.kind === "arrive" ? "📍 " + who + " arrived at " + rec.place_name : "📍 " + who + " left " + rec.place_name,
        hhmm(rec.created_at), { type: "place", user_id: String(rec.user_id) }, "kwata_buzz");
      return json({ sent });
    }

    if (table === "theft_events") {
      if (!rec || !rec.user_id) return json({ error: "no theft record" }, 400);
      const { data: p } = await sb.from("profiles").select("username,name").eq("id", rec.user_id).maybeSingle();
      const who = (p && (p.name || (p.username ? "@" + p.username : ""))) || "Someone";
      const { data: cm } = await sb.from("circle_members").select("member_id").eq("owner_id", rec.user_id);
      const ids = (cm || []).map((r: any) => r.member_id);
      const text = (THEFT_TEXT[rec.kind] || "Theft alert for WHO.").replace("WHO", who);
      const where = rec.lat != null ? ` Last location ${Number(rec.lat).toFixed(5)}, ${Number(rec.lng).toFixed(5)}.` : "";
      const bat = rec.battery != null ? ` Battery ${rec.battery}%.` : "";
      const access = await googleToken(sa);
      const sent = await push(sb, sa, access, ids, rec.kind === "recovered" ? "Blackhalt: phone recovered" : "⚠️ Blackhalt theft alert", text + where + bat,
        { type: "theft", kind: String(rec.kind), user_id: String(rec.user_id) }, "kwata_sos");
      return json({ sent });
    }

    if (!rec || !rec.to_id || !rec.from_id) return json({ error: "no buzz record" }, 400);
    const { data: from } = await sb.from("profiles").select("username,name").eq("id", rec.from_id).maybeSingle();
    const who = (from && (from.name || (from.username ? "@" + from.username : ""))) || "Someone";
    const access = await googleToken(sa);
    const sent = await push(sb, sa, access, [rec.to_id], "I love you ❤️", who + " buzzed you", { type: "buzz", from_id: String(rec.from_id) }, "kwata_buzz");
    return json({ sent });
  } catch (e) {
    console.error(e);
    return json({ error: String(e) }, 500);
  }
});
