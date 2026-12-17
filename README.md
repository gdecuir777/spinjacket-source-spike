# SpinJacket - Standalone Source Spike

A throwaway proof: can an Android / Fire OS device, **with no PC**, find a
Sonos or BluOS player on the local network, read what is playing, and turn it
into on-screen art? If yes, the standalone Fire TV path is mostly wiring you
already have.

This is a SPIKE, not product code. The cover art here is a placeholder iTunes
lookup; the real resolver will live on the broker.

---

## What it does
- **Discover Sonos** button -> SSDP multicast search for Sonos players, lists any it finds, starts reading the first one.
- **Read IP** -> type a speaker's IP and read it directly. Works for **Sonos** (port 1400) **and BluOS** (port 11000); it auto-detects which.
- Every 4 seconds it reads now-playing and, when the track changes, logs `title - artist [album]` and shows a placeholder cover.
- Everything prints to the on-screen log (reading logcat on a Fire TV is painful).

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
- **Discovery** lists your Sonos (ideal), OR
- **Read IP** shows `NOW PLAYING` lines that change when the track changes.

Either proves the device can be the "ear" on the LAN with no PC. Report back
what the on-screen log says (especially any multicast / timeout / cleartext
errors) and we take the next step.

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
