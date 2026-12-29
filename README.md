# MAHMOOD VPN

Android VPN client project by AL-AARAG SYSTEMS.

## Current build scope

- Native Android application (Kotlin), minimum Android 8.0 (API 26).
- Arabic-first RTL interface with animated blue/silver visual design.
- Local WireGuard configuration structure check (conf files, maximum 256 KiB).
- No configuration upload and no private-key logging.
- GitHub Actions builds a debug APK on pushes, pull requests, or manual dispatch.

## Important security and functionality status

This initial APK is a **UI and configuration-validation foundation**. It does **not yet establish a VPN tunnel**. The connect control explicitly reports that the tunnel engine is not integrated. Do not rely on this build for privacy, anonymity, DNS protection, or traffic routing.

Next engineering milestone: integrate the official WireGuard Android tunnel backend, handle Android VPN consent and lifecycle correctly, then verify handshake, routing, DNS, IPv4/IPv6 leak behavior, reconnect, and kill-switch behavior on a physical Android device.

No server endpoints, private keys, or credentials belong in this public repository.
