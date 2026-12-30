# MAHMOOD VPN 1.1.0 release gate

## Implemented in this candidate
- Security center, Android credential lock, foreground network-handoff reconnect.
- Per-app routing through WireGuard IncludedApplications / ExcludedApplications.
- External-browser DNS resolver observation with split-tunnel warning.
- Encrypted profile backup/restore with independent passphrase.
- Manual MTU presets with Auto fallback.
- IPv4/IPv6 address comparison and Android system Lockdown guidance.

## Build checks
- Android debug APK must compile with the pinned WireGuard tunnel dependency.
- APK must contain arm64 wireguard-go and both VPN/notification services.
- Package name, versionName, and versionCode must match the release candidate.
- CI source assertions must cover encrypted backup, split tunnel, DNS browser launch, and security center.

## Device-only acceptance
See DEVICE-VALIDATION-1.1.0-AR.md. CI cannot certify routing, DNS, handoff, Lockdown, biometric UI, or real-world MTU quality.

## Distribution status
This candidate is a debug build until a separately managed release signing key is used. Do not remove an existing installation to work around a signature mismatch without first exporting and verifying an encrypted profile backup.
