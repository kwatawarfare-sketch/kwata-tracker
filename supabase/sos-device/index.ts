// Blackhalt background SOS endpoint for the phone's protection service.
// Auth: x-device-secret (random 32-byte key the signed-in app registered for this phone). No login token needed,
// so a power-button SOS works hours after the app was last opened.
import { createClient } from "jsr:@supabase/supabase-js@2";

const cors = { "Access-Control-Allow-Origin": "*", "Access-Control-Allow-Headers": "authorization, apikey, content-type, x-device-secret", "Access-Control-Allow-Methods": "POST, OPTIONS" };
const json = (b: unknown, s = 200) => new Response(JSON.stringify(b), { status: s, headers: { ...cors, "content-type": "application/json" } });
function secretKey(): string {
  try { const k = JSON.parse(Deno.env.get("SUPABASE_SECRET_KEYS") || "{}"); const v = k["kwata_functions"] || k["default"] || Object.values(k)[0]; if (v) return String(v); } catch (_) {}
  return Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!;
}
async function sha(s: string) { const d = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s)); return [...new Uint8Array(d)].map((b) => b.toString(16).padStart(2, "0")).join(""); }
const num = (v: unknown) => (v == null || v === "" || isNaN(Number(v)) ? null : Number(v));

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: cors });
  const sb = createClient(Deno.env.get("SUPABASE_URL")!, secretKey(), { auth: { persistSession: false } });
  const u = new URL(req.url);
  const action = u.searchParams.get("action") || "";
  try {
    if (action === "register") {
      const jwt = (req.headers.get("authorization") || "").replace(/^Bearer\s+/i, "");
      const { data, error } = await sb.auth.getUser(jwt);
      if (error || !data.user) return json({ error: "not signed in" }, 401);
      const raw = crypto.getRandomValues(new Uint8Array(32));
      const secret = [...raw].map((b) => b.toString(16).padStart(2, "0")).join("");
      const ins = await sb.from("sos_devices").insert({ user_id: data.user.id, secret_hash: await sha(secret) });
      if (ins.error) return json({ error: ins.error.message }, 500);
      return json({ secret, uid: data.user.id });
    }

    const secret = req.headers.get("x-device-secret") || "";
    if (secret.length < 32) return json({ error: "no device key" }, 401);
    const dev = await sb.from("sos_devices").select("id,user_id").eq("secret_hash", await sha(secret)).maybeSingle();
    if (!dev.data) return json({ error: "unknown device" }, 401);
    const uid = dev.data.user_id as string;
    sb.from("sos_devices").update({ last_used: new Date().toISOString() }).eq("id", dev.data.id).then(() => {});
    const own = async (id: number) => { const r = await sb.from("sos_events").select("id,user_id").eq("id", id).maybeSingle(); return r.data && r.data.user_id === uid; };

    if (action === "start") {
      const b = await req.json().catch(() => ({}));
      const late = b.pressed_at && Date.now() - Number(b.pressed_at) > 90000;
      const reason = (b.reason || "Power button SOS") + (late ? ` (pressed at ${new Date(Number(b.pressed_at)).toLocaleTimeString("en-GB", { timeZone: "Africa/Gaborone", hour: "2-digit", minute: "2-digit" })}, sent when the phone got signal)` : "");
      const cid = typeof b.client_id === "string" && /^[0-9a-f-]{36}$/i.test(b.client_id) ? b.client_id : null;
      if (cid) { // same phone event id = same SOS: a retry never raises a second alert
        const ex = await sb.from("sos_events").select("id,user_id").eq("client_id", cid).maybeSingle();
        if (ex.data) return ex.data.user_id === uid ? json({ id: ex.data.id, dup: true }) : json({ error: "not yours" }, 403);
      }
      let r = await sb.from("sos_events").insert({ user_id: uid, active: true, silent: true, reason, lat: num(b.lat), lng: num(b.lng), client_id: cid }).select("id").single();
      if (r.error && cid && /duplicate|unique/i.test(r.error.message)) { const ex = await sb.from("sos_events").select("id").eq("client_id", cid).eq("user_id", uid).maybeSingle(); if (ex.data) return json({ id: ex.data.id, dup: true }); }
      if (r.error) return json({ error: r.error.message }, 500);
      if (num(b.lat) != null) await sb.from("locations").upsert({ user_id: uid, lat: num(b.lat), lng: num(b.lng), accuracy: num(b.acc), updated_at: new Date().toISOString() }).then(() => {}, () => {});
      return json({ id: r.data.id });
    }
    if (action === "loc") {
      const b = await req.json().catch(() => ({}));
      const id = Number(b.sos_id); if (!(await own(id))) return json({ error: "not yours" }, 403);
      if (num(b.lat) == null) return json({ ok: false });
      await sb.from("sos_events").update({ lat: num(b.lat), lng: num(b.lng) }).eq("id", id);
      await sb.from("locations").upsert({ user_id: uid, lat: num(b.lat), lng: num(b.lng), accuracy: num(b.acc), battery: num(b.battery), updated_at: new Date().toISOString() }).then(() => {}, () => {});
      return json({ ok: true });
    }
    if (action === "chunk") {
      const id = Number(u.searchParams.get("sos_id")), seq = Number(u.searchParams.get("seq") || 0);
      if (!(await own(id))) return json({ error: "not yours" }, 403);
      const name = `${uid}/sos${id}/${String(seq).padStart(3, "0")}.m4a`;
      const body = new Uint8Array(await req.arrayBuffer());
      if (body.length < 256) return json({ error: "empty" }, 400);
      const up = await sb.storage.from("sos-audio").upload(name, body, { contentType: "audio/mp4", upsert: true });
      if (up.error) return json({ error: up.error.message }, 500);
      await sb.from("sos_events").update({ audio_path: name }).eq("id", id);
      return json({ path: name });
    }
    return json({ error: "unknown action" }, 400);
  } catch (e) { return json({ error: String(e) }, 500); }
});
