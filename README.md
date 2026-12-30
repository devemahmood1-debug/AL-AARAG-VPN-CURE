# MAHMOOD VPN

Native Android WireGuard client by AL-AARAG SYSTEMS.

## Release candidate 1.2.0 — trustworthy network intelligence and guarded recovery

- Refined Arabic RTL interface with a Midnight Titanium palette: graphite backgrounds, layered slate surfaces, titanium text, and restrained cyan accents.
- Five native bottom-navigation tabs: Home, Countries, Profiles, Performance/Diagnostics, and Security, with custom vector icons and selected-state feedback.
- Country tiles show a green check when a matching profile is stored, highlight the selected/connected profile, and distinguish an active tunnel from a saved profile.
- Connection toast and persistent foreground notification name the active country profile when it can be identified from the saved profile label.
- Country recommendations use measured speed and HTTP probe quality while connected through full IPv4 and IPv6 WireGuard routes. They require a stable tunnel lifecycle, app routing through WireGuard, at least five successful HTTP probes out of seven, and an unchanged identifiable validated physical network. When Android exposes multiple possible physical networks while the VPN is active, the app refuses to guess and rejects the benchmark. Quality-aware recommendations compare at least two countries, expire after seven days, and keep Wi-Fi/mobile/other transports separate. Legacy records remain readable internally but their obsolete speed values are hidden from country tiles and cannot enter the quality ranking; they must be re-tested.
- New adaptive launcher icon: blue and silver shield with the letter M.
- Custom animated shield artwork with restrained orbital/ripple motion; animation pauses while the Activity is not visible.
- Dedicated connection control, local configuration import panel, peer handshake indicator, and explicit trust-boundary notice.
- Custom monochrome shield icon for the persistent connection notification.
- Native Kotlin Android application; minimum Android 8.0 (API 26).
- Explicit process-local tunnel lifecycle state machine: IDLE, STARTING, CONNECTED, STOPPING, DISCONNECTED, RECONNECTING, and FAILED; stale backend callbacks cannot override a pending start/stop.
- Automatic recovery is armed only after a previously established user-requested tunnel unexpectedly falls to DOWN. Opening the app or merely observing a network never creates a connection intent.
- Recovery requires the setting to be enabled, the Activity to be in the foreground, and a validated non-VPN default network. Attempts use bounded backoff and stop after three failures; manual disconnect cancels recovery.
- Multi-endpoint Proton country detection requires consistent evidence across every endpoint. Conflicting or partially identifiable endpoint sets return unknown rather than guessing.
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
- Seven bounded HTTP latency probes report median response time, sequential-sample jitter, and failed-probe percentage. The quality measurements are stored locally beside the country benchmark. These are application-layer HTTP probe metrics, not ICMP packet-loss measurements.
- Country benchmark admission verifies that the VPN app itself is routed through the tunnel, both IP families have default routes, the same underlying Android Network handle remains active, and the tunnel lifecycle generation does not change during the test.
- Split-tunnel diagnostics explicitly distinguish included, excluded, and unknown app routing. Ambiguous or unreadable rules are not treated as proof of VPN routing.
- Download/upload/latency speed test against the dedicated endpoint at https://mahmood-vpn-speedtest.deve-mahmood1.workers.dev, with manual initiation and bounded transfers.
- Network configuration diagnostics for AllowedIPs coverage, DNS configuration, and MTU; the app does not silently rewrite server settings.
- Optional per-app split tunneling using WireGuard's native IncludedApplications / ExcludedApplications config attributes and Android VpnService allowed/disallowed application rules. Rules are saved inside the encrypted profile and only take effect after reconnecting.
- User-triggered DNS leak testing opens dnsleak.dev in an external browser so the test observes that browser's resolver path. The app warns that the chosen browser must be routed through WireGuard under the active per-app split-tunnel rules. This tests the browser only; it is not a universal proof that every app or private-DNS implementation is leak-free.
- Portable encrypted profile backup using AES-256-GCM, a random salt/nonce, and PBKDF2-HMAC-SHA256 with 600,000 iterations. The backup passphrase is separate from Android Keystore and is never stored by the app. Restore authenticates and validates every WireGuard profile before replacing the local vault. The device Keystore key is not exported.
- Manual MTU tuning presets (Auto, 1280, 1360, 1380, 1420, 1440). A changed MTU is stored in the encrypted profile and requires reconnecting; compare the existing speed and stability tests after each change. The app does not claim an automatic MTU optimum.
- Peer handshake timestamp monitoring; freshness is displayed separately from authentication.
- GitHub Actions debug APK build and artifact upload.

## What the current implementation proves

The app invokes the real WireGuard backend to create and stop an Android VPN tunnel. A successful CI build proves compilation and APK packaging, not successful interoperability with a particular VPN server or correct routing on a physical device.

## Trust and security boundaries

- A WireGuard UP state means the local tunnel was established. It does not by itself authenticate the server identity.
- A recent WireGuard peer handshake is transport/protocol evidence, not the signed native attestation required to authorize an authenticated session.
- CYBER / cipher-core is not linked into this APK yet. Its current package is a platform-neutral TypeScript core; its documented WireGuard adapter is configuration-validation-only, and its native Android Keystore attestation bridge is not shipped. Do not bypass its trust gate or label an unverified tunnel as authenticated.
- The app does not silently enable Android Lockdown. For a system-enforced kill switch, the user must enable Android Always-on VPN and Block connections without VPN in system settings. This must be verified on the device.
- DNS resolver observation is an external diagnostic. It does not prove that every app, browser DoH implementation, or Android Private DNS path is leak-free. Resolver results must be interpreted against the DNS provider the user expects.
- IPv4/IPv6 address comparison and DNS resolver observation are tests, not a guarantee of leak protection.
- HTTP probe failure percentage is not ICMP packet loss and does not establish loss across every app or protocol. Physical-device routing, split-tunnel behavior, network handoff, Lockdown, and MTU performance still require device-level testing.
- Imported configuration is persisted only as AES-GCM ciphertext in app-private storage. The AES key is generated and held by Android Keystore and is not included in the repository or exported by the app.
- Speed tests send bounded measurement payloads to the dedicated Cloudflare Worker endpoint; tests are manual and do not run automatically. The endpoint caps individual transfers at 8 MiB and applies a best-effort per-IP rolling request/byte budget.
- QR text and private keys are never sent to the QR scanner or written to app logs. Keep server configs, private keys, credentials, and signing keys out of this repository.
- Camera access is requested only when the user explicitly starts the QR scanner. Gallery image selection uses Android's document picker.

## Tunnel lifecycle and recovery

The recovery controller is deliberately conservative and process-local. It does not claim to be a persistent background daemon and does not replace Android Always-on VPN / Lockdown.

| State | Meaning |
|---|---|
| IDLE | No active connection intent |
| STARTING | A user-requested start is in progress |
| CONNECTED | GoBackend reported the tunnel UP |
| STOPPING | A user-requested stop is in progress |
| DISCONNECTED | An established tunnel is down |
| RECONNECTING | One bounded recovery attempt is in progress |
| FAILED | Start/recovery failed or the retry budget was exhausted |

The retry budget is three attempts with increasing delays. A new user start resets the budget; a successful connection resets it; repeated DOWN callbacks do not. Recovery is attempted only while the Activity is resumed, the setting is enabled, a stored config is available, and Android reports a validated non-VPN default network.

CI unit tests exercise transition races, single-flight recovery, manual-stop cancellation, stale operation generations, and bounded retries. Physical-device checks are still mandatory for Wi-Fi/mobile handoff, captive portals, Android background restrictions, and Lockdown behavior.

## Build and verification

GitHub Actions builds app-debug.apk from the repository's Android project and checks that the arm64 wireguard-go native library plus both Android services are present in the packaged APK. The artifact is a debug build, not a release-signed APK. The new security features compile in CI, but must be exercised on a physical Android device before relying on them for sensitive traffic. A production release requires a separately managed signing key, reproducible release build, security review, and physical-device validation.

Do not use this development build for sensitive traffic until the outstanding trust, routing, DNS, IPv4/IPv6, and lifecycle tests pass.
