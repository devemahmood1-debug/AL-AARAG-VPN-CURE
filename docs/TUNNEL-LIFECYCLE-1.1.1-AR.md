# MAHMOOD VPN 1.1.1 — Tunnel lifecycle and recovery

## Scope

This document describes the guarded, process-local recovery controller added around the official WireGuard GoBackend. It does not introduce another VPN engine or claim a permanent Android background daemon.

## State model

- `IDLE`: no desired connection.
- `STARTING`: an explicit user start is being processed.
- `CONNECTED`: GoBackend has confirmed `UP`.
- `STOPPING`: a user stop is being processed.
- `DISCONNECTED`: an established user-requested tunnel unexpectedly went down.
- `RECONNECTING`: one guarded recovery start is in flight.
- `FAILED`: an initial start failed or the bounded recovery budget was exhausted.

Every start/stop operation receives a monotonically increasing generation token. Stale completion callbacks cannot finalize a newer operation. Recovery is single-flight: a second retry cannot begin while the first is in progress.

## Recovery gate

Automatic recovery is eligible only if all of the following are true:

1. This process observed a successful user-requested tunnel start.
2. The backend later reported an unexpected DOWN transition.
3. Automatic recovery is enabled by the user.
4. The Activity is resumed and the app still has a valid saved configuration.
5. Android reports a validated active default network that is not itself a VPN transport.

Opening the app, a DOWN event while STARTING, or a network appearing without a preceding established tunnel does not create a connection intent.

## Bounded retry policy

The controller allows at most three recovery attempts. The scheduler uses increasing delays (initial attempt after 1.2 seconds; subsequent retries after 2.5 and 5 seconds). The active default network is rechecked immediately before each recovery. Repeated DOWN callbacks do not reset the retry budget. A successful connection or a new user-initiated start resets it. A manual disconnect clears recovery intent and pending scheduled retries.

The Activity unregisters the network callback and cancels its pending retry while backgrounded. When the user returns, the app rechecks the retained recovery intent and registers the callback again. This intentionally limits automatic recovery to the visible app lifecycle.

## What this does not guarantee

- No recovery after Android kills the app process or reboots the device.
- No guarantee that a particular server is reachable or that the WireGuard peer will authenticate.
- No background daemon or service independent of the Activity.
- No automatic Android Always-on VPN / Lockdown activation.
- No proof of DNS, IPv4, or IPv6 leak prevention.

Enable Android Always-on VPN and Block connections without VPN separately in system settings, and verify their behavior on the target device before relying on them.

## Verification

JVM tests cover:
- no recovery intent when the app opens without a prior tunnel;
- transient DOWN during STARTING;
- unexpected DOWN after a confirmed connection;
- single-flight recovery;
- stale operation generations;
- manual disconnect cancellation;
- retry budget exhaustion after three failures;
- duplicate DOWN events not resetting the budget.

Device tests are still required for Wi-Fi/mobile handoff, captive portals, OEM background restrictions, VPN consent, and Lockdown.

## Handling secrets

The lifecycle controller receives no WireGuard configuration text or private keys. Configurations remain in the existing encrypted profile vault, protected by Android Keystore. Do not include VPN configs, private keys, or QR payloads in logs, bug reports, or screenshots.
