# MAHMOOD VPN 1.1.0 — Physical-device validation checklist

This checklist is required before treating the build as production-ready. CI compilation is not a substitute for these tests.

## Safety preparation
- Use a non-critical test network and a known-good WireGuard profile.
- Keep a copy of the original profile outside the app before changing its MTU or app-routing rules.
- Do not enable Android Lockdown until a known-good server reconnect has been confirmed.
- Never paste private keys or full WireGuard configurations into issue reports.

## App access lock
- Enable Android screen lock.
- Enable the app lock in MAHMOOD VPN.
- Background and reopen the app; confirm Android device credential authentication is required.
- Cancel authentication; confirm the app does not expose profile data.
- Disable app lock and confirm normal launch.

## Per-app split tunneling
- With the tunnel disconnected, select one test app in Include mode.
- Reconnect and verify the selected app's public IP is the VPN exit.
- Verify a non-selected app uses the underlying network.
- Repeat with Exclude mode.
- Remove split rules, reconnect, and verify full-device routing returns.
- Confirm the VPN app's own UI and tunnel control remain usable in Include mode.

## DNS resolver observation
- Connect with full-device routing first.
- Open the external DNS test from the Security tab in a browser that is routed through WireGuard.
- Confirm the resolver observations are consistent with the VPN provider you expect.
- Repeat with the browser excluded from VPN only to confirm the UI warns that this test would not measure VPN DNS.
- Treat empty/inconclusive results as inconclusive, never as proof of no leak.

## Encrypted backup and restore
- Export profiles using a strong passphrase of at least 12 characters.
- Confirm the backup file is not readable as plaintext.
- Restore on a second test install/device using the same passphrase.
- Verify profile names, configuration parsing, active profile, and successful tunnel connection.
- Try a wrong passphrase and a corrupted backup; confirm the existing vault remains unchanged.
- Verify no backup passphrase or Android Keystore key is persisted/exported.

## MTU tuning
- Record baseline latency, download, upload, and stability using the same access network.
- Change one MTU preset at a time while disconnected.
- Reconnect and repeat the same tests.
- Keep the setting that works best for that network; return to Auto if reliability degrades.
- Do not assume one MTU is optimal for every Wi-Fi/mobile network.

## Network handoff and Android Lockdown
- Test Wi-Fi to mobile-data handoff and back with Auto Reconnect enabled.
- Test the same sequence with Auto Reconnect disabled.
- Confirm manual disconnect does not trigger an unwanted reconnect.
- Only after successful reconnect testing, enable Android Always-on VPN and Block connections without VPN.
- Disable the tunnel and confirm Android blocks non-VPN traffic while Lockdown is enabled.
- Confirm access returns after reconnecting.

## Release gate
- All relevant cases above pass on the target device.
- No profile loss, private-key exposure, or silent route bypass.
- Build a separately signed Release APK and verify update compatibility before distributing it.
