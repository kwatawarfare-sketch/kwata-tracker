<p align="center"><img src="assets/brand/blackhalt-lockup.png" width="420" alt="Blackhalt"></p>

# Blackhalt Safety

**Family safety app · Counter kidnapping · Counter human trafficking**

By **Blackhalt**, a Motswana Intelligence defence division.

Blackhalt keeps families connected to the people they love and gets help moving fast when someone is in danger: live location sharing, silent SOS, anti-theft tracking and walk-home check-ins, built for Botswana and Africa.

## Features
**Emergency**
- SOS with countdown, stopped only with your PIN; works offline by SMS
- Silent SOS: press the power button 3 times, shake hard 4 times, or press volume down 5 times. Records 30 seconds of sound for your circle
- Fall and crash detection: "Are you OK?" with a 30-second countdown, then SOS
- Push alerts to your circle even when their app is closed

**Everyday safety**
- Walk Me Home: your circle follows your route, and you're flagged if you're not there 10 minutes after your ETA (checked by the server, even if your phone dies)
- Places: arrive and leave alerts for Home, School and Work
- Live map of your circle, stale-location warnings, Buzz, steps, home-screen widgets

**Anti-theft**
- Stolen Phone Mode: wrong PIN attempts send a front-camera photo, location and battery to your circle, then lock with the Blackhalt screen
- SIM-change alerts with last location
- Minute-by-minute trail and a printable police timeline

**Privacy**
- Consent-based circles (codes, QR or links), row-level security on every table, private storage for photos and recordings

## Try it
- **Web app:** https://kwatawarfare-sketch.github.io/kwata-tracker/
- **Android:** download the APK from the [latest release](../../releases/latest), allow installs from unknown sources, then grant location access. (Debug-signed build for sideloading.)

## Project layout
| Path | What it is |
|---|---|
| `index.html` | The web app (served by GitHub Pages) |
| `trail.html` | Public police timeline for a stolen phone (token link) |
| `android-app/` | Capacitor 6 Android project (`com.kwata.tracker`, kept so updates install over earlier versions) |
| `supabase/` | Database migrations and the `send-buzz` push Edge Function |
| `releases/KwataTracker.apk` | Prebuilt Android APK |

## Build the Android app
```bash
cd android-app
npm install
npx cap copy android
cd android && ./gradlew assembleDebug
```
The APK lands in `android/app/build/outputs/apk/debug/`.

## Backend & security
Supabase (Postgres with row-level security and realtime, anonymous sign-in). The key in the app is the public publishable key; access is enforced by RLS. No secret keys are in this repo — see [SECURITY.md](SECURITY.md).

---
© Kwata Enterprise · Motswana Intelligence. Founded by Thuto Leseane.
