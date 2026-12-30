# 1.1.0 final verification notes

- Per-app routing is encoded in the saved WireGuard profile and takes effect only after reconnect.
- If the active profile uses Include mode, the MAHMOOD VPN app itself is not added to the allowlist. Its in-app IP comparison therefore opens a browser check instead of reporting a potentially misleading in-app result.
- The DNS leak test always opens an external browser. The browser must be routed through WireGuard under the active split-tunnel policy.
- Encrypted backup restore validates the passphrase, authenticated AES-GCM envelope, profile count/size/IDs, and every WireGuard configuration before replacing the vault.
- Profile edits and backup restore temporarily block tunnel start so a stale config cannot race a vault mutation.
- MTU choices are explicit manual presets; users must reconnect and compare results on the same access network.
- System Lockdown is user-managed through Android VPN settings and must be physically verified.
