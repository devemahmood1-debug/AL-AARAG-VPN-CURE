# MAHMOOD VPN

Native Android WireGuard client by AL-AARAG SYSTEMS.

## Build 0.3.0

- Native Kotlin Android application; minimum Android 8.0 (API 26).
- Arabic RTL interface with animated blue/silver controls.
- Official WireGuard Android tunnel library and its GoBackend / wireguard-go data plane.
- Android VPN consent flow and the official backend's Android VpnService.
- Local WireGuard .conf parsing with a strict 256 KiB input limit.
- Persistent foreground session notification while the WireGuard tunnel is active.
- Peer handshake timestamp monitoring; freshness is displayed separately from authentication.
- GitHub Actions debug APK build and artifact upload.

## What the current implementation proves

The app invokes the real WireGuard backend to create and stop an Android VPN tunnel. It is no longer a UI-only mock-up. A successful CI build proves compilation and APK packaging, not successful interoperability with a particular VPN server or correct routing on a physical device.

## Trust and security boundaries

- A WireGuard UP state means the local tunnel was established. It does not by itself authenticate the server identity.
- A recent WireGuard peer handshake is transport/protocol evidence, not the signed native attestation required to authorize an authenticated session.
- CYBER / cipher-core is not linked into this APK yet. Its current package is a platform-neutral TypeScript core; its documented WireGuard adapter is configuration-validation-only, and its native Android Keystore attestation bridge is not shipped. Do not bypass its trust gate or label an unverified tunnel as authenticated.
- No Kill Switch, Always-On lockdown guarantee, DNS leak resistance, IPv4/IPv6 leak protection, network-handoff reliability, or physical-device interoperability has been proven.
- The app does not store or upload imported configuration files. Keep server configs, private keys, credentials, and signing keys out of this repository.

## Build and verification

GitHub Actions builds app-debug.apk from the repository's Android project and checks that the arm64 wireguard-go native library plus both Android services are present in the packaged APK. The artifact is a debug build, not a release-signed APK. A production release requires a separately managed signing key, reproducible release build, security review, and physical-device validation.

Do not use this development build for sensitive traffic until the outstanding trust, routing, DNS, IPv4/IPv6, and lifecycle tests pass.
