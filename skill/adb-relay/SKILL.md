---
name: adb-relay
description: Use an enrolled Android phone through your SSH server's ADB relay.
---

Use `scripts/phone --host YOUR_SSH_HOST status`, then `connect` or `adb <args>`.
Pass `--port` if the enrolled connection uses another loopback port.
Files used by adb push/install must be on the remote server. Preserve binary stdout for screenshots.
Keep enrollment JSON, signing keys, and server state private. Read `docs/setup.md` before enrollment or revocation.
