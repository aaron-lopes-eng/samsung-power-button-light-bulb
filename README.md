# Side Button Bulb

A minimal, zero-UI Android app for **Samsung Galaxy** phones (tested target: **Galaxy S25 Ultra / Android 17 / One UI**) that maps a **long-press of the Side button (power button)** to instantly toggle an **Elgin Smart (Tuya)** bulb directly over your local Wi-Fi — **even with the screen off or locked, with zero UI flash and zero cloud dependency**.

## Features

- **Zero-UI Lock-Screen Execution:** Implements Android's `VoiceInteractionService` + `VoiceInteractionSession` (`supportsLaunchVoiceAssistFromKeyguard="true"`) with a transparent 0×0 window that hides immediately, plus a fallback `ACTION_ASSIST` trampoline and a Quick Settings tile.
- **Full Local Tuya Protocol Support (v3.3, v3.4, and v3.5):**
  - **v3.5:** `0x00006699` framing, 3-way session key negotiation, AES-128-GCM with 14-byte header AAD.
  - **v3.4:** `0x000055AA` framing, 3-way session key negotiation, AES-128-ECB + HMAC-SHA256.
  - **v3.3:** `0x000055AA` framing, AES-128-ECB + CRC32 (including `device22` fallback).
  - **Auto mode:** Automatically detects your bulb's protocol (`3.5 → 3.4 → 3.3`), caches the working version for fast (~80–150 ms) toggles, and auto-detects the power DP (`20` for modern Elgin/Tuya RGBCW bulbs, or `1` for legacy devices).
- **Built-in Wi-Fi LAN Scanner:** Discovers Tuya/Elgin bulbs via UDP (`6666`, `6667`, `7000`) plus a parallel TCP port `6668` fallback (supports Android 17 `ACCESS_LOCAL_NETWORK`).
- **Built-in Local Key Fetcher (No PC or Developer Account):** Tap **Get Key (QR)** in the app, enter your Tuya Smart / Smart Life User Code, confirm login via the auto-saved Gallery QR code, and your bulb's `localKey` fills automatically.
- **Encrypted Local Key Storage:** Your 16-character Tuya `localKey` is encrypted at rest using Android Keystore (AES-256-GCM).
- **Subtle Haptic Feedback:** Crisp single click when triggered, optional double buzz if the bulb is unreachable (e.g., away from home Wi-Fi).

---

## Step 1: Get Your Elgin Bulb's `localKey` (One-Time Setup)

Elgin Smart bulbs are Tuya devices. Once you extract the 16-character `localKey`, the app talks straight to the bulb over LAN forever—no cloud renewal needed.

First, make sure your Elgin bulb is paired in the **Smart Life** app (if it's currently only in the Elgin Smart app, re-pair it in Smart Life).

### Option A (Recommended — No Developer Account Needed): Smart Life QR Login
Uses Tuya's official `tuya-device-sharing-sdk` (the same QR-code login used by Home Assistant) via [tuya-local-key](https://github.com/vineetchoudhary/tuya-local-key):

1. In the **Smart Life** app, find your **User Code**: **Me → ⚙ (Settings) → Account and Security → User Code**.
2. Run **tuya-local-key** on your PC (either via Docker or Python):
   - **With Docker:**
     ```bash
     docker run --rm -p 8000:8000 ghcr.io/vineetchoudhary/tuya-local-key:latest
     ```
     Then open [http://localhost:8000](http://localhost:8000).
   - **Or with Python (no Docker):**
     ```bash
     git clone https://github.com/vineetchoudhary/tuya-local-key.git
     cd tuya-local-key
     pip install tuya-device-sharing-sdk "qrcode[pil]" cryptography tinytuya
     python tuya_devices.py
     ```
3. Enter your Smart Life **User Code**, scan the generated QR code in **Smart Life** (**+** → **Scan** → **Confirm login**), and copy your bulb's 16-character **`local_key`** and **`id`**.

### Option B: Tuya Developer Platform (`developer.tuya.com`)
*(Note: the old `iot.tuya.com` domain is retired and times out — use `developer.tuya.com` instead.)*

1. Create a free developer account at [developer.tuya.com](https://developer.tuya.com) → **Cloud → Development → Create Cloud Project** (choose **Smart Home** and the data center matching your region, e.g., **Western America** for Brazil).
2. Link your **Smart Life** account under **Devices → Link App Account** (scan the QR code in Smart Life).
3. On your PC, install [TinyTuya](https://github.com/jasonacox/tinytuya) and run the wizard:
   ```bash
   pip install tinytuya
   python -m tinytuya wizard
   ```
4. Copy the bulb's **`local_key`** (16 characters) from the generated `devices.json`.

*(Recommended)* Set a **DHCP static IP reservation** for your bulb in your Wi-Fi router so its LAN IP never changes.

---

## Step 2: Build & Install on Galaxy S25 Ultra

### Option A: Command Line (Windows PowerShell)
```powershell
$env:JAVA_HOME = "C:\Users\aaron\AppData\Local\Java\jdk-21"
.\gradlew.bat assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

### Option B: Android Studio
Open this folder in Android Studio and click **Run** onto your Galaxy S25 Ultra.

---

## Step 3: Configure the App & Samsung Side Button

1. Open **Side Button Bulb** on your phone while connected to your home Wi-Fi.
2. Tap **Scan Wi-Fi** to automatically find your Elgin bulb's IP, Device ID, and protocol version (or enter the IP manually).
3. Paste your 16-character **Local Key** and tap **Toggle Now** to verify the bulb switches cleanly.
4. Tap **Set as Default Assistant** and choose **Side Button Bulb**.
5. On your Galaxy S25 Ultra, open:
   **Settings → Advanced features → Side button → Long press → Digital assistant**
6. Lock your phone and **long-press the Side button** — your Elgin light toggles instantly with zero screen flash.

---

## Running Unit Tests

The test suite includes unit tests for Tuya 3.3/3.4/3.5 framing, crypto, UDP discovery decryption, and end-to-end loopback TCP mock bulb servers for all three protocol versions:

```powershell
.\gradlew.bat testDebugUnitTest
```

## License

MIT
