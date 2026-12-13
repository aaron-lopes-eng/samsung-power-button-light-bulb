# Privacy Policy — Side Button Bulb

**Effective Date:** December 13, 2026  
**Developer:** Aaron Lopes  
**Package Name:** `com.aaronlopes.sidebuttonbulb`

## 1. Overview
Side Button Bulb is a local-network utility designed to toggle Tuya-compatible smart bulbs directly over your home Wi-Fi using your phone's Side / Power button (Digital Assistant trigger).

We respect your privacy: **Side Button Bulb does not collect, sell, track, or transmit any personal data, analytics, crash reports, or advertising identifiers to the developer or any third-party analytics service.**

## 2. Data Stored Locally on Your Device
All configuration you enter is stored strictly on your device:
- Bulb LAN IP address, Device ID, protocol version, and Data Point (DP) ID are saved in private app storage (`SharedPreferences`).
- Your bulb's 16-character Tuya `localKey` is encrypted at rest on your device using **Android Keystore (AES-256-GCM)**.
- Your optional Tuya Smart / Smart Life User Code is stored only on your device for convenience during one-time QR key retrieval.

Uninstalling the app permanently deletes all stored settings and keys.

## 3. Network Access & Permissions
- **Local Network (`ACCESS_LOCAL_NETWORK`, `INTERNET`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`):** Used solely to discover Tuya-compatible smart bulbs on your local Wi-Fi network (UDP ports `6666`, `6667`, `7000` and TCP port `6668`) and send encrypted toggle commands directly over your LAN.
- **Optional QR Local Key Retrieval:** Only when you explicitly tap **Get Key (QR)**, the app communicates directly over HTTPS with Tuya's official device-sharing API (`apigw.iotbing.com` and your regional Tuya endpoint) to complete QR login and retrieve your device's `localKey`. No data passes through any developer-owned server.
- **Temporary QR Image (`MediaStore`):** When using **Get Key (QR)**, a temporary QR code PNG is saved to `Pictures/SideButtonBulb` so you can scan it from Tuya Smart / Smart Life's Gallery scanner, and is automatically deleted once login completes or is canceled.
- **Digital Assistant / Wake Lock / Vibrate:** Used solely to receive the Side button long-press over the lock screen, complete the local LAN request while the screen is off, and provide optional haptic confirmation.

## 4. Children's Privacy
Side Button Bulb does not knowingly collect any personal information from anyone, including children under 13.

## 5. Contact
For privacy questions or support, open an issue at:  
https://github.com/aaron-lopes-eng/samsung-power-button-light-bulb/issues
