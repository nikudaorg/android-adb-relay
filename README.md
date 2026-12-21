# Android ADB Relay

Access an Android phone through a remote server using an outbound, mutually authenticated TLS tunnel. Forwarded ADB ports listen only on server loopback.

Build the Go server with `mkdir -p dist && cd relay && go build -o ../dist/adb-relay ./cmd/adb-relay`. Build the Android app with JDK 17, SDK 36, and `cd android && ./gradlew assembleDebug`.

Initialize your own server, enroll the phone, then use `scripts/phone --host YOUR_SSH_HOST status`. See [setup](docs/setup.md) for enrollment, pairing, and revocation. Android 11+ is required; pairing automation depends on Android Settings language and vendor layout.

Keep enrollment files, server state, ADB keys, and signing keys private. The server has trusted ADB access to enrolled phones.
