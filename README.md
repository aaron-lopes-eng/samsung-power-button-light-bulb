# Side Button Bulb

A minimal, zero-UI Android app for **Samsung Galaxy** phones (tested target: **Galaxy S25 Ultra / Android 17 / One UI**) that maps a **long-press of the Side button (power button)** to instantly toggle an **Elgin Smart (Tuya)** bulb directly over your local Wi-Fi — **even with the screen off or locked, with zero UI flash and zero cloud dependency**.

## Features

- **Zero-UI Lock-Screen Execution:** Implements Android's `VoiceInteractionService` + `VoiceInteractionSession` (`supportsLaunchVoiceAssistFromKeyguard="true"`) with a transparent 0×0 window that hides immediately, plus a fallback `ACTION_ASSIST` trampoline and a Quick Settings tile.
- **Full Local Tuya Protocol Support (v3.3, v3.4, and v3.5):**
  - **v3.5:** `0x00006699` framing, 3-way session key negotiation, AES-128-GCM with 14-byte header AAD.
  - **v3.4:** `0x000055AA` framing, 3-way session key negotiation, AES-128-ECB + HMAC-SHA256.
  - **v3.3:** `0x000055AA` framing, AES-128-ECB + CRC32 (including `device22` fallback).
  - **Auto mode:** Automatically detects your bulb's protocol (`3.5 → 3.4 → 3.3`), caches the working version for fast (~80–150 ms) toggles, and auto-detects the power DP (`20` for modern Elgin/Tuya RGBCW bulbs, or `1` for legacy devices).
- **Built-in Wi-Fi LAN Scanner:** Listens on UDP ports `6666`, `6667`, and `7000` (with v3.5 `REQ_DEVINFO` broadcast) to auto-fill your bulb's IP, Device ID, and protocol version.
- **Encrypted Local Key Storage:** Your 16-character Tuya `localKey` is encrypted at rest using Android Keystore (AES-256-GCM).
- **Subtle Haptic Feedback:** Crisp single click when triggered, optional double buzz if the bulb is unreachable (e.g., away from home Wi-Fi).

---

## Step 1: Get Your Elgin Bulb's `localKey` (One-Time Setup)

Elgin Smart bulbs are Tuya devices. Once you extract the 16-character `localKey`, the app talks straight to the bulb over LAN forever—no cloud renewal needed.

1. Pair your Elgin bulb in the **Smart Life** (or **Tuya Smart**) app. *(If it's already in the Elgin Smart app, you can pair it in Smart Life so Tuya IoT Platform can read its key.)*
2. Create a free developer account at [iot.tuya.com](https://iot.tuya.com) → **Cloud → Development → Create Cloud Project** (choose **Smart Home** and the data center matching your region, e.g., **Western America** for Brazil).
3. Link your **Smart Life** account under **Devices → Link App Account** (scan the QR code in Smart Life).
4. On your PC, install [TinyTuya](https://github.com/jasonacox/tinytuya) and run the wizard:
   ```bash
   pip install tinytuya
   python -m tinytuya wizard
   ```
5. Copy the bulb's **`local_key`** (16 characters) from the generated `devices.json`.
6. *(Recommended)* Set a **DHCP static IP reservation** for your bulb in your Wi-Fi router so its LAN IP never changes.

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
