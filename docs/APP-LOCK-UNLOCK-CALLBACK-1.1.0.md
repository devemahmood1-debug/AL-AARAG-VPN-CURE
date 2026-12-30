# Final unlock callback note

After a successful device-credential result, the Activity restores its WireGuard state listener, handshake polling, shield animation, and network callback whether Android delivers the result before or after the next onResume callback. This prevents a successful unlock from leaving the dashboard detached from the running tunnel.
