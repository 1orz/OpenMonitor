# openmonitor-daemon (Rust)

Privileged data-collection daemon for OpenMonitor.
Replaces the former Go-based `monitor-daemon` and the binder/AIDL IPC layer.

## Architecture

A standalone Rust binary (`openmonitor-daemon`) that double-forks into the
background, binds an **AF_UNIX stream socket** under the app's `filesDir`
(or `/data/local/tmp/openmonitor` for shell-launched modes), and serves
**length-prefixed JSON frames** over the connection.

### Launch modes

| Mode | Launcher | UID | Socket location |
|------|----------|-----|-----------------|
| `root` | libsu `Shell.cmd` | 0 | `$filesDir/openmonitor.sock` |
| `shizuku` | Shizuku `ShellUserService` exec | 2000 | `$filesDir/openmonitor.sock` |
| `adb` | Operator via `adb shell` | 2000 | `/data/local/tmp/openmonitor/openmonitor.sock` |

All three paths exec the same binary with `--mode <mode> --data-dir <dir>`.
The binary daemonizes (double-fork + `setsid`), writes the resolved socket
path to `sock.path` in the data directory, then enters `run_daemon`.

### Authentication

No shared secret (anything inside the APK is readable by every app).
KernelSU-style app identity instead — see `src/auth.rs`:

- **Expected signer** — the SHA-256 of the certificate that signs the
  OpenMonitor APK is baked in at build time (`OPENMONITOR_SIGNER_SHA256`,
  computed by the Gradle `cargoBuild{Debug,Release}` tasks from the variant's
  keystore: debug keystore for debug, release keystore — or the debug
  keystore when none is configured — for release/alpha). Plain `cargo build`
  without it yields a daemon that trusts no app (fail closed, logged loudly).
- **Crowning** — `pm list packages -f -U com.cloudorz.openmonitor` gives the
  app id and installed `base.apk`; the APK Signing Block is parsed
  (`src/apk_sign.rs`) and the app id is trusted only if every signer of every
  v2 / v3 / v3.1 block matches. Re-done when an unknown uid connects (rate
  limited) and when the verified APK path disappears (app update / uninstall).
- **Peer uid** — every accepted TCP connection is attributed to a uid via
  `/proc/net/tcp{,6}`; only uid 0, the daemon's own uid and the crowned app
  id get through. Others receive `auth_fail` (`code: "rejected"`, with the
  reason) and are disconnected.
- **Hello** — `{"cmd":"hello","proto_version":7}` → `auth_ok` (daemon
  identity) or `auth_fail` (`code: "protocol"`) so the app can replace a
  stale daemon.

### Threads

| Thread | Purpose |
|--------|---------|
| **sampler** | Polls sysfs every ~1 s: battery, CPU freq/load, thermal zones, GPU, memory/devfreq. Writes into `SnapshotStore`. |
| **fg** | Detects foreground app via `dumpsys activity` (fork+exec with SIGKILL timeout). |
| **fps** | Parses SurfaceFlinger timestats via `dumpsys SurfaceFlinger` (fork+exec with SIGKILL timeout). |
| **main** | Accepts AF_UNIX connections; reads requests, writes JSON snapshots. |

### Wire protocol

```
[4 bytes: payload length, big-endian u32][JSON payload]
```

Request and response are `serde`-derived Rust structs mirrored by Kotlin
`@Serializable` classes in `DaemonClient.kt` / `DaemonSnapshot.kt`.

### Crate layout

```
Cargo.toml          bin + lib, release profile optimized for size
src/
  main.rs           CLI entry: arg parsing, double-fork daemonize
  lib.rs            Library surface (for host tests)
  core.rs           run_daemon: socket bind, thread spawn, serve loop
  ipc.rs            AF_UNIX accept + length-prefixed JSON framing
  auth.rs           App-identity policy + build-time expected signer digest
  peer_uid.rs       Peer uid lookup (/proc/net/tcp) + signature-verified app id
  apk_sign.rs       APK Signing Block v2/v3/v3.1 parser + cert SHA-256
  snapshot.rs       SnapshotStore (Arc<Mutex<DaemonSnapshot>>)
  logging.rs        android_log / stderr log sink
  subproc.rs        fork+exec+SIGKILL-timeout helper for dumpsys
  fg.rs             Foreground-app detection thread
  fps.rs            SurfaceFlinger timestats parser thread
  collectors/       Per-subsystem sysfs readers (sampler thread)
```

### Snapshot layout

Defined once in
[SnapshotLayout.kt](../core/core-daemon-api/src/main/java/com/cloudorz/openmonitor/daemon/SnapshotLayout.kt)
(Kotlin `@Serializable` data class) and serialized as JSON by the Rust side.

## Build

Integrated into the Android build via `rust-android-gradle`:

```bash
./gradlew :daemon-rust:cargoBuildDebug      # cross-compile arm64 binary + lib
./gradlew :daemon-rust:copyDaemonBinaryDebug # copy ELF into jniLibs
./gradlew :app:assembleDebug             # packages everything
```

`cargo-ndk` must be installed. The NDK's shipped clang/lld is used via
`rust-android-gradle`'s `prebuiltToolchains = true`.
