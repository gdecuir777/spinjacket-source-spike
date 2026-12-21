# SpinJacket - Standalone Source Spike

An Android / Fire OS device, **with no PC**, finds a Sonos or BluOS player on the
local network, reads what is playing, resolves the cover on the **broker**, and
renders the **real SpinJacket jacket full-screen**. This is the standalone Fire TV
path proven end to end (tasks #231 + #232).

How it works: the app embeds a tiny localhost server (`DisplayServer`) that serves
the real `/tv` display engine (`local_display.html`, unchanged) at `/localtv` and
feeds it now-playing state at `/localtv/state` - the same contract the PC app's
Flask server uses. A WebView loads `http://127.0.0.1:<port>/localtv`; the LAN read
loop pushes `title/artist` + the broker-resolved cover into the server; the web
engine draws the jacket. No PC anywhere. Cover art comes from the broker
`/resolve` endpoint (not the old placeholder iTunes lookup).

---

## What it does
- **Discover** button -> finds Sonos (SSDP multicast) AND BluOS (mDNS/Bonjour `_musc._tcp`) players, lists any it finds. (BluOS keeps listening a few seconds longer than the 3s Sonos scan.)
- Tap a speaker (or type its IP + **Read IP**) -> the screen switches to the **full-screen jacket display**. Works for **Sonos** (port 1400) **and BluOS** (port 11000); it auto-detects which.
- Every 4 seconds it reads now-playing; on a track change it resolves the cover on the broker and the web display updates to the new jacket.
- **Back** returns to the speaker list.
- The picker screen still logs everything (reading logcat on a Fire TV is painful); the jacket itself is the real `/tv` engine.

**Why the two buttons:** they split the risk. "Discover" tests multicast
discovery; "Read IP" tests the now-playing read by itself. If Discover finds
nothing but a typed IP reads fine, the thing to fix is discovery, not reading.

---

## Build it (cloud, no Android Studio)

1. Create a **new, empty GitHub repo**, e.g. `spinjacket-source-spike` (public if you want the Downloader-URL path below; private is fine if you use the Artifacts download).
2. From the folder that contains this README, push everything up:
   ```
   git init
   git add .
   git commit -m "Source spike: Sonos/BluOS now-playing read"
   git branch -M main
   git remote add origin https://github.com/<your-user>/spinjacket-source-spike.git
   git push -u origin main
   ```
3. On the repo's **Actions** tab, watch the `build` job (first run provisions the SDK, ~2-4 min).
4. Get the APK:
   - **Actions run -> Artifacts -> `app-debug`** (download, unzip), **or**
   - if the repo is public: `https://github.com/<your-user>/spinjacket-source-spike/releases/download/spike-latest/app-debug.apk`

---

## Install + test

Put the phone / Fire TV on the **same Wi-Fi as the speaker.**

**Easiest first test = an Android phone** (same LAN read as the Fire TV, no ADB dance):
- Copy `app-debug.apk` to the phone and open it (allow "install from this source"), or `adb install app-debug.apk` over USB.
- Open **SJ Source Spike**, play something on the Sonos/BluOS, tap **Discover Sonos** (or type the speaker IP and tap **Read IP**).
- You should see the player found, then `NOW PLAYING: ...` lines and a cover.

**Then the Fire TV** (ADB over Wi-Fi, same path you used for SpinJacket Screens):
- `adb connect <firetv-ip>:5555` (accept "Allow debugging" on the TV), then `adb install app-debug.apk`.
- It appears on the Fire TV home row ("SJ Source Spike"). Open it and test the same way. (Norton gutting `adb.exe` = the 0-byte/"access denied" issue from before; exclude `C:\platform-tools` and re-download if it recurs.)

---

## What "pass" looks like
- Pick the speaker that's playing -> the screen fills with the **album jacket** for
  the current song, blurred cover behind it, title/artist shown, and it **changes
  when the song changes**. Idle (nothing playing) shows the SpinJacket logo.
- That proves the whole PC-free loop: LAN read -> broker `/resolve` -> real `/tv`
  display, all on the stick.

If the jacket doesn't appear, press Back to return to the picker and report what the
log says (multicast / timeout / cleartext / resolve errors).

---

## Where this fits (the standalone plan)

- **Fire TV app** grows from a thin WebView wrapper into **reader + display**: this LAN-read logic + the `/tv` engine, licensed to the stick. No PC.
- **Broker** gains the **art-resolution endpoint** (decided: resolution runs on the broker). The stick posts `title/artist/album`, gets back the cover + artist images, renders `/tv`. No live-polling Durable Object needed, because the stick does the reading, not the cloud.
- **Android companion app** (phase 2) = the universal "ear":
  - v2a: relay streaming metadata / read this same Sonos-BluOS LAN path from a phone.
  - v2b: **vinyl / DJ via audio capture** - a wired USB-C ADC (line feed into the phone) is the reliable route (Bluetooth A2DP-sink is patchy across Android); the phone runs the community fingerprint recognizer on the captured audio and reports now-playing to the broker. This is "PC line-in, moved onto a phone."
- **Licensing:** standalone (no host PC) gets its own structure, likely a monthly charge - decided later once there's a real product.

Streaming-direct is the first path; Soundtrack Your Brand (broker-direct, with
the live connection) comes after the LAN-source path is proven.
