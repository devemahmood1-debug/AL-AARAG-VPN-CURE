# MAHMOOD VPN

Native Android WireGuard client by AL-AARAG SYSTEMS.

## Release 1.0.0 — four-tab interface, country intelligence, and WireGuard management

- Refined Arabic RTL interface with a Midnight Titanium palette: graphite backgrounds, layered slate surfaces, titanium text, and restrained cyan accents.
- Four native bottom-navigation tabs: Home, Countries, Profiles, and Performance/Diagnostics, with custom vector icons and selected-state feedback.
- Country tiles show a green check when a matching profile is stored, highlight the selected/connected profile, and distinguish an active tunnel from a saved profile.
- Connection toast and persistent foreground notification name the active country profile when it can be identified from the saved profile label.
- Country recommendations use the user's actual speed-test results while connected through full IPv4 and IPv6 WireGuard routes. Results are compared only on the same validated underlying transport, expire after seven days, and require at least two different tested countries. Measurements are kept separately by transport, and a test is excluded if the access network changes during measurement.
- New adaptive launcher icon: blue and silver shield with the letter M.
- Custom animated shield artwork with restrained orbital/ripple motion; animation pauses while the Activity is not visible.
- Dedicated connection control, local configuration import panel, peer handshake indicator, and explicit trust-boundary notice.
- Custom monochrome shield icon for the persistent connection notification.
- Native Kotlin Android application; minimum Android 8.0 (API 26).
- Official WireGuard Android tunnel library and GoBackend / wireguard-go data plane.
- Android VPN consent flow and the official backend's Android VpnService.
- Local WireGuard .conf parsing with a strict 256 KiB input limit.
- Integrated QR camera scanner for WireGuard text configurations; QR payloads are parsed on-device and never uploaded.
- Import a QR image from the gallery with bounded image bytes, pixel count, and decode dimensions.
- QR payloads must contain a valid WireGuard [Interface] section and at least one [Peer]; unrelated QR formats are rejected.
- Ten Proton Free country entries can activate matching saved profiles or guide first-time setup through a QR image or pasted WireGuard configuration text. Both are parsed locally and saved in the encrypted profile vault. They do not create server access or bypass Proton Free account limits; verify the endpoint and public IP after connecting.
- Encrypted multi-profile vault for up to 20 WireGuard configurations, with active-profile selection and local deletion. Profile names and configs are stored inside an AES-256-GCM envelope protected by a non-exportable Android Keystore key.
- One-time migration from the legacy encrypted single-profile vault; legacy data is cleared only after the new encrypted record is written and verified.
- Arabic first-run welcome screen with a clear start action and local-processing notice.
- Encrypted local WireGuard profile persistence using AES-256-GCM and a non-exportable Android Keystore key; retained across disconnects and app restarts.
- Live RX/TX throughput derived from WireGuard GoBackend peer counters, separate from active speed-test results.
- Download/upload/latency speed test against the dedicated endpoint at https://mahmood-vpn-speedtest.deve-mahmood1.workers.dev, with manual initiation and bounded transfers.
- Network configuration diagnostics for AllowedIPs coverage, DNS configuration, and MTU; the app does not silently rewrite server settings.
- Peer handshake timestamp monitoring; freshness is displayed separately from authentication.
- GitHub Actions debug APK build and artifact upload.

## What the current implementation proves

The app invokes the real WireGuard backend to create and stop an Android VPN tunnel. A successful CI build proves compilation and APK packaging, not successful interoperability with a particular VPN server or correct routing on a physical device.

## Trust and security boundaries

- A WireGuard UP state means the local tunnel was established. It does not by itself authenticate the server identity.
- A recent WireGuard peer handshake is transport/protocol evidence, not the signed native attestation required to authorize an authenticated session.
- CYBER / cipher-core is not linked into this APK yet. Its current package is a platform-neutral TypeScript core; its documented WireGuard adapter is configuration-validation-only, and its native Android Keystore attestation bridge is not shipped. Do not bypass its trust gate or label an unverified tunnel as authenticated.
- No Kill Switch, Always-On lockdown guarantee, DNS leak resistance, IPv4/IPv6 leak protection, network-handoff reliability, or physical-device interoperability has been proven.
- Imported configuration is persisted only as AES-GCM ciphertext in app-private storage. The AES key is generated and held by Android Keystore and is not included in the repository or exported by the app.
- Speed tests send bounded measurement payloads to the dedicated Cloudflare Worker endpoint; tests are manual and do not run automatically. The endpoint caps individual transfers at 8 MiB and applies a best-effort per-IP rolling request/byte budget.
- QR text and private keys are never sent to the QR scanner or written to app logs. Keep server configs, private keys, credentials, and signing keys out of this repository.
- Camera access is requested only when the user explicitly starts the QR scanner. Gallery image selection uses Android's document picker.

## Build and verification

GitHub Actions builds app-debug.apk from the repository's Android project and checks that the arm64 wireguard-go native library plus both Android services are present in the packaged APK. The artifact is a debug build, not a release-signed APK. A production release requires a separately managed signing key, reproducible release build, security review, and physical-device validation.

Do not use this development build for sensitive traffic until the outstanding trust, routing, DNS, IPv4/IPv6, and lifecycle tests pass.
