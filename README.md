# Side Button Bulb

A minimal, zero-UI Android app for **Samsung Galaxy** phones (tested on **Galaxy S25 Ultra running Android 17 / One UI**) that turns a **long-press of the Side button (power button)** into an instant local Wi-Fi switch for **Elgin Smart / Tuya** bulbs — **even with the screen off or locked, with zero UI flash, zero PC required, and zero cloud dependency after setup**.

## Features

- **100% Phone-Only Setup + Built-In Setup Guide:** Discover your bulb on Wi-Fi and fetch its 16-character Tuya `localKey` right inside the app—no PC, no Python, and no Tuya IoT developer account needed. Tap **Setup Guide** in the app anytime for a live checklist.
- **Zero-UI Lock-Screen Execution:** Implements Android's `VoiceInteractionService` + `VoiceInteractionSession` (`supportsLaunchVoiceAssistFromKeyguard="true"`) with an invisible 0×0 session window, a short partial wake lock for screen-off reliability, an `ACTION_ASSIST` fallback, and a bonus Quick Settings tile.
- **Full Local Tuya Protocol Support (v3.3, v3.4, and v3.5):**
  - **v3.5:** `0x00006699` framing, 3-way session key negotiation, AES-128-GCM with 14-byte header AAD.
  - **v3.4:** `0x000055AA` framing, 3-way session key negotiation, AES-128-ECB + HMAC-SHA256.
  - **v3.3:** `0x000055AA` framing, AES-128-ECB + CRC32 (including `device22` fallback).
  - **Auto mode:** Auto-detects the protocol (`3.5 → 3.4 → 3.3`), caches the working version for fast toggles, and auto-detects the power DP (`20` for modern Elgin/Tuya RGBCW bulbs, `1` for legacy switches).
- **Android 17 Ready (`API 37`):** Properly declares and requests Android 17's `ACCESS_LOCAL_NETWORK` runtime permission for local `192.168.x.x` TCP/UDP discovery and control.
- **Smart Wi-Fi Scanner:** Listens on Tuya UDP ports `6666`, `6667`, and `7000` (with v3.5 `REQ_DEVINFO` broadcast) **plus** a parallel `/24` TCP port `6668` fallback (works even if Tuya Smart / Smart Life is holding UDP port `6667` in the background).
- **Built-In QR Local Key Fetcher:** Uses Tuya's official device-sharing QR login flow (`tuya-device-sharing-sdk` protocol), automatically saves the QR code to your Gallery for single-phone scanning, pulls your bulb's `local_key`, and deletes the temporary QR image when finished.
- **Encrypted Local Key Storage:** Encrypts your 16-character `localKey` at rest using **Android Keystore (AES-256-GCM)**.
- **Subtle Haptic Feedback:** Single crisp click on trigger, optional double buzz if the bulb is unreachable.

---

## Install

### Option 1: Download Prebuilt APK (Fastest)
Download `SideButtonBulb-v1.0.0.apk` from [GitHub Releases](https://github.com/aaron-lopes-eng/samsung-power-button-light-bulb/releases/latest) and install it on your Galaxy phone (or via `adb install -r SideButtonBulb-v1.0.0.apk`).

### Option 2: Build from Source
Requires JDK 17+ (tested with JDK 21) and Android SDK Platform 37:

```powershell
.\gradlew.bat assembleRelease
adb install -r app\build\outputs\apk\release\app-release.apk
```

---

## Complete Setup (6 Steps — All on Your Phone)

You can also view this live checklist inside the app by tapping **Setup Guide**.

1. **Pair your bulb in Tuya Smart or Smart Life:**
   Elgin Smart bulbs are Tuya devices. Ensure the bulb is paired in **Tuya Smart** or **Smart Life** on your home 2.4 GHz Wi-Fi. *(Tip: reserve a static DHCP IP for the bulb in your router so its LAN IP never changes.)*
2. **Allow Local Network access (Android 17+):**
   Open **Side Button Bulb** and allow the **Local Network** permission prompt so Android permits local `192.168.x.x` Wi-Fi traffic.
3. **Discover your bulb on Wi-Fi:**
   Tap **Scan Wi-Fi**. If one bulb is found, its LAN IP, Device ID, and protocol version (`3.5` / `3.4` / `3.3`) fill automatically.
4. **Fetch your bulb's Local Key via QR:**
   - In **Tuya Smart** or **Smart Life**, go to **Me → ⚙ (Settings) → Account and Security → User Code** and copy your User Code.
   - Back in **Side Button Bulb**, tap **Get Key (QR)** and paste your User Code.
   - The QR code is generated and **automatically saved to your Gallery** (`Pictures/SideButtonBulb`).
   - Tap **Open Tuya Smart** (or **Open Smart Life**) → tap **+** → **Scan** → **Album** (top right) → select the QR image → tap **Confirm login**.
   - Switch back to **Side Button Bulb** — your 16-character Local Key fills and saves automatically, and the temporary QR image is removed from Gallery.
5. **Test toggling your bulb:**
   Tap **Toggle Now** on the main screen to verify your light switches cleanly over local Wi-Fi.
6. **Map the Samsung Side Button:**
   - Tap **Set as Default Assistant** in the app and pick **Side Button Bulb**.
   - On your Samsung Galaxy phone, open:
     **Settings → Advanced features → Side button → Long press → Digital assistant**
   - Lock your phone (even with the screen completely off) and **long-press the Side button** — your bulb toggles instantly with a subtle haptic click and zero screen flash.

*(Bonus: Add the **Elgin Bulb** Quick Settings tile from your notification shade's Edit Tiles menu.)*

---

## Running Unit Tests

The JVM test suite verifies Tuya v3.3/v3.4/v3.5 framing, crypto, UDP discovery decryption, Tuya Cloud QR API cryptographic signing/AES-GCM parity, and end-to-end loopback TCP mock bulb servers for all three protocol versions:

```powershell
.\gradlew.bat testDebugUnitTest
```

## License

Proprietary — All Rights Reserved. Personal, non-commercial use of unmodified copies only; no modifications or commercial use permitted without prior written permission. See [LICENSE](LICENSE).
