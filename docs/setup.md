# ADB Relay

Personal Android wireless ADB access from a remote server, without another device on the phone's local network. The phone opens an outbound mutually authenticated TLS 1.3 WebSocket tunnel; the server exposes ADB forwarding ports on `127.0.0.1` only. Standard server-side adb performs Android pairing and speaks ADB through the app unchanged.

## Set up the phone

Android 11+ is required. No root is required. Build and install your own APK (see Build below). Allow installation from the source you used if Android asks. Allow notifications so pairing can happen while Android Settings remains open.

Create a private, one-use enrollment file from this Mac when ready:

```sh
scripts/enroll-phone --host YOUR_SSH_HOST --out /private/path/phone-setup.json
```

The helper fetches the setup file over SSH/SCP without printing its token and removes the server-side transfer copy. Default expiry is 15 minutes (`--ttl 24h` for up to a day). Transfer it privately to the phone and select **Import server setup** in the app. Delete the file after successful import. It contains the server URL, CA certificate and temporary token; the phone generates its private identity key inside Android Keystore. Do not send its contents in messages or commit it. A lost/expired ticket cannot be recovered: create a new one, choosing a free base port if the previous ticket is still unexpired.

Then tap **Connect phone**. On an unlocked phone the app starts its tunnel, restores its pairing accessibility service if needed, enables Wireless debugging, and first tries the existing ADB pairing. If pairing is missing, it opens Developer options, navigates to Wireless debugging, reads the temporary code/port, pairs the server, and connects ADB. The attempt stops after 90 seconds and reads only Android Settings. Codes are not logged or persisted.

Automatic accessibility recovery needs a one-time bootstrap on a fresh phone: declare the permission (this APK does), then run the following over an already authorized ADB connection:

```sh
adb -s PHONE_SERIAL shell pm grant dev.adbrelay android.permission.WRITE_SECURE_SETTINGS
```

Accessibility restoration is opt-in and requires the one-time permission grant above.

**Pair again automatically** in the Wireless debugging section runs the full pairing flow even if the host is already trusted, without forgetting the existing ADB key. Manual pairing, notification code entry, and local-port fields remain available below it. The current automation matches the English Android/MIUI Settings labels used by the automation; other languages/vendor layouts use the manual fallback until tested.

The tunnel resumes after app replacement or device boot when it was previously running, subject to Android/MIUI startup restrictions. Explicit **Stop tunnel** clears the resume flag and cancels any automatic pairing attempt. Locked phones cannot be navigated by this assistant; unlock first. No screen-lock bypass is implemented.

Check from the server:

```sh
scripts/phone --host YOUR_SSH_HOST status
scripts/phone --host YOUR_SSH_HOST connect
scripts/phone --host YOUR_SSH_HOST adb get-state
scripts/phone --host YOUR_SSH_HOST adb shell id
```

Use `scripts/phone --host YOUR_SSH_HOST --port <connectPort> ...` for another port. The helper reconnects the assigned localhost endpoint before running an ADB command, preserving binary stdout. Enrollment trusts the **tunnel identity**; Android pairing separately trusts the **server's ADB key**.

For Redmi/HyperOS, set app battery use to **No restrictions** if needed. Limited ADB operations may require **USB debugging (Security settings)**, where available. Reboots and network changes can disable wireless debugging or change its ports. An ordinary app cannot silently enable debugging on a fresh phone. Cellular-only operation is not promised.

## Daily use

```sh
scripts/phone --host YOUR_SSH_HOST adb shell getprop ro.build.version.release
scripts/phone --host YOUR_SSH_HOST adb exec-out screencap -p > phone.png
scripts/phone --host YOUR_SSH_HOST adb logcat -d
```

`push`, `pull`, and `install` run on `YOUR_SSH_HOST`: their computer-side files must exist **on that server**. For example, first `scp my.apk YOUR_SSH_HOST:/tmp/my.apk`, then `scripts/phone --host YOUR_SSH_HOST adb install /tmp/my.apk`. Use scp after adb pull to retrieve files from the server. The helper preserves binary stdout and quotes arguments passed through SSH; normal adb shell command semantics still apply.

The server's `status` returns device metadata and last session state. A status file can outlive a crash: verify its `updated` timestamp (within 45 seconds), service health, and `adb get-state`. `connectReady` indicates a discovered or manually configured endpoint, not successful ADB authentication.

## Stop, revoke, and renew

**Stop tunnel** closes current remote streams; it does not remove Android's trusted ADB host key. To revoke a relay identity:

```sh
ssh YOUR_SSH_HOST '~/.local/bin/adb-relay status --dir ~/.local/share/adb-relay'
ssh YOUR_SSH_HOST '~/.local/bin/adb-relay revoke --dir ~/.local/share/adb-relay --id DEVICE_ID'
```

Revocation closes an active session within two seconds and blocks new ones. To revoke Android ADB trust too, select the server under **Wireless debugging → Paired devices → Forget** on the phone. Server service shutdown: `ssh YOUR_SSH_HOST 'systemctl --user stop adb-relay'`. To disable boot startup use `disable --now` instead.

Server and client certificates last one year. Before client expiry, stop the app session, revoke its old relay identity, generate a fresh ticket, and import it. The existing Android ADB pairing can remain valid. For server certificate renewal use `adb-relay renew-server --dir ...`; this retains the CA, URL and phone trust. Restart the service after renewal. Back up the state directory and the server user's `~/.android/adbkey*` privately if you need recovery. Losing the CA requires securely distributing new setup files. This personal version has no automatic key rotation or public reverse-proxy TLS termination; use direct TLS or a TCP pass-through proxy.

## Architecture and trust

Control uses `/v1/control` with an enrolled client certificate. Each server localhost TCP connection gets a single-use random stream ID and a separate authenticated `/v1/stream` WebSocket. Frames carry raw bytes, with a directional `eof` message preserving TCP half-closes. The server requests only `pair` or `connect`; it never sends a destination host/port. The app accepts discovery only for addresses owned by the phone and dials loopback first. Manual fallback accepts only local ports. Pairing forwarding requires a user-enabled three-minute window.

Enrollment is a one-use 256-bit bearer token with an expiry, sent over server-authenticated TLS. Tickets are consumed with an atomic rename. The embedded CA validates server certificates **and hostnames**; the app does not use a trust-all manager. Client private keys are non-exportable Keystore keys. Server-side device revocation is checked at connection and during active sessions. Data frames are bounded, each phone has a 16-stream limit, and stalled writes time out. Reconnect uses capped backoff; Stop cancels sessions and retry timers.

The server user and processes able to use its localhost ports/ADB server are trusted with phone ADB access. This is a personal deployment under the owner's account, not tenant isolation. A compromised server can use its authorized ADB access. Native Wireless debugging may also advertise on the phone's LAN; this app does not firewall Android's listener. Android ADB pairing/TLS remains in place. Do not enable legacy `adb tcpip 5555` or expose server port 5037.

## Build

Go 1.24+:

```sh
cd relay
go test -race ./...
go vet ./...
go build -o ../dist/adb-relay ./cmd/adb-relay
```

Android: JDK 17, Android SDK 36, Gradle wrapper 8.13, AGP 8.13.2. Set `ANDROID_HOME` to your SDK or use an untracked `android/local.properties` with `sdk.dir=...`.

```sh
cd android
./gradlew :app:assembleDebug :app:lintDebug
```

Release signing is optional and configured in untracked `android/signing.properties`. Supply your own keystore and passwords. Package ID: `dev.adbrelay`.

For a fresh server, build the relay and install platform-tools, then:

```sh
adb-relay init --dir /private/state --url https://YOUR_HOST:8443
adb-relay serve --dir /private/state --listen :8443 --adb /path/to/adb
adb-relay enroll --dir /private/state --name phone --base-port 37101 --out /private/phone-setup.json
```

Use `deploy/adb-relay.service` as the personal systemd-user template. Preserve TLS end to end; HTTP TLS termination discards the phone certificate and is unsupported.

