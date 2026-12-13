# Google Play Store Listing Copy (`com.aaronlopes.sidebuttonbulb`)

## App Name (max 30 chars)
Side Button Bulb

## Short Description (max 80 chars)
Long-press your Side/Power button to toggle local Tuya Wi-Fi bulbs — even locked

## Full Description
Turn your phone's Side / Power button into a physical light switch for your smart bulb — even with the screen completely off or locked, with zero UI flash and zero cloud delay.

Side Button Bulb registers as a lightweight, zero-UI Digital Assistant so long-pressing your phone's Side / Power button (e.g., Samsung Galaxy Side button → Long press → Digital assistant) toggles your Tuya-compatible Wi-Fi smart bulb directly over your local LAN.

KEY FEATURES
• Instant Lock-Screen Control: Runs silently over the lock screen without unlocking or flashing a UI.
• 100% Local LAN Control: Talks directly to your bulb over Wi-Fi (Tuya local protocols v3.3, v3.4, and v3.5 with AES-GCM / HMAC session negotiation) — no ongoing cloud dependency.
• Built-In Wi-Fi Scanner: Automatically discovers Tuya-compatible bulbs on your local network and fills their LAN IP, Device ID, and protocol version.
• Built-In QR Local Key Fetcher: Retrieve your bulb's 16-character Local Key right on your phone via Tuya Smart / Smart Life QR login — no PC or developer portal required.
• Step-by-Step In-App Setup Guide: Interactive checklist with live status badges.
• Encrypted Key Storage: Your Local Key is encrypted at rest using Android Keystore (AES-256-GCM).
• Subtle Haptic Feedback & Bonus Quick Settings Tile.

REQUIREMENTS
• A Tuya-compatible Wi-Fi smart bulb (such as Elgin Smart, Smart Life, or Tuya Smart bulbs) on the same local Wi-Fi network.
• Android 12 or newer (full Android 17 Local Network permission support).

DISCLAIMER
Side Button Bulb is an independent utility and is not affiliated with, endorsed by, or sponsored by Samsung, Tuya, Smart Life, or Elgin.

---

## Privacy Policy URL
https://github.com/aaron-lopes-eng/samsung-power-button-light-bulb/blob/main/PRIVACY_POLICY.md

## Data Safety Form Answers
- Does your app collect or share any of the required user data types? **No**
- All bulb settings and Local Keys stay encrypted on-device; no developer servers, analytics, or ads.

## Android 17 `ACCESS_LOCAL_NETWORK` Permission Declaration (Play Console → App content)
> **Core functionality justification:**
> Side Button Bulb's sole core functionality is discovering and toggling local Tuya-protocol Wi-Fi smart bulbs directly over the user's home LAN (UDP ports 6666/6667/7000 for device broadcasts and TCP port 6668 for encrypted local control). Tuya smart bulbs do not advertise via standard mDNS/NSD or Cast protocols, so Android's system-mediated NSD/Cast device pickers cannot discover or communicate with them. Without `ACCESS_LOCAL_NETWORK`, the app cannot find or toggle the user's local smart bulb on Android 17+.
