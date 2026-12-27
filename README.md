# SyncPlay for Android

An Android companion to **SyncPlay** (Windows, C++/mpv). Join the same watch-party session
as the desktop app and stay frame-aligned, with chat, reactions and subtitles.

Either side can host: the phone can join a PC-hosted session, or run the session itself
and let the desktop join.

---

## Features

**Sync**
- Full drift correction ported from the desktop build: ±3% rate nudging for small drift,
  hard seeks for large, with network-latency compensation.
- Buffering-aware — while the cache is genuinely starved it holds corrections instead of
  seek-thrashing, then makes a single catch-up seek on recovery.
- Live sync status: Synced / Drifting / Resyncing, with the drift figure.
- Auto-reconnect with backoff, and a foreground service so a session survives the screen
  going off. It gives up after a bounded number of attempts rather than holding a wake
  lock forever.

**Player**
- Local video via the system picker (MKV, MP4, WebM, and anything ExoPlayer decodes).
- Stream URLs, including HLS and DASH.
- Play/pause, seek, ±10s, playback speed.
- Subtitles: embedded track selection plus sidecar `.srt` / `.vtt` / `.ass` / `.ssa` /
  `.ttml`. Audio track selection too.
- Audio focus and becoming-noisy handling: pauses for calls, stops when headphones are
  pulled.
- **Resume where you left off** on local files, skipping the first 15 seconds and the last
  30 — the two cases where resuming is unhelpful. A notice offers a one-tap *Start over*.
- **Picture-in-Picture**, with a working play/pause action in the thumbnail. Pressing Home
  while watching shrinks the video instead of stopping it.

**Gestures and controls**
- **Double-tap** the left or right third to jump ±10s; the middle toggles play.
- **Drag vertically** — brightness on the left half, volume on the right.
- **Tap** to show or hide the controls. They fade after 3.5s while playing, and never
  while you are scrubbing.
- **Lock** hides the controls and ignores stray touches.
- **Fit / Zoom / Stretch**, and a **rotate** button cycling auto / landscape / portrait.
- The seek bar shows buffered-ahead as a separate band; tapping the duration swaps it for
  time remaining.

**Chat and session**
- **Ambient chat** — new messages surface briefly over the video and fade, so you can
  follow the conversation without opening anything.
- **Docked chat** shrinks the video rather than covering it: down the right side in
  landscape, below the video in portrait.
- Timestamps written in messages ("watch at 1:23:10") are tappable and seek everyone.
- Emoji reactions that float over the video for everyone in the session.
- Live peer roster with per-person buffering indicators.

---

## Invite links

Format, matching the desktop build exactly:

```
syncplay://join?code=<CODE>&url=<WS_URL>
```

Both values are percent-encoded with the RFC 3986 unreserved set and uppercase hex. The
host must be exactly `join`, matched case-sensitively.

`url` is **optional**. Without it Android fills in the code and leaves the address to be
supplied. The `url` carries the port, which is not always 49152: if that is taken, hosting
moves to 28252–28254 or any free one.

Three ways to use one:

1. **Tap the link** — opens the app.
2. **Paste invite link** in the join form — reads the clipboard and fills both fields.
3. **Paste it into the Host address field** — it is detected and split into both fields.

A tapped link **never joins on its own.** It shows a confirmation naming the host and the
code, and states that the host will control playback on this device. If a session is
already running, the dialog says that accepting will disconnect it. The intent filter is
browsable, so any web page or message could otherwise hand your playback to a stranger.

A URL is only accepted with a `ws` / `wss` / `http` / `https` scheme, no control
characters, and at most 2048 bytes. Bracketed IPv6 authorities are preserved. When a link
is rejected, the app says which rule failed rather than only that it failed.

> Text copied in a right-to-left locale often carries an invisible bidi mark. Those, along
> with zero-width spaces and a BOM, are stripped before parsing — otherwise a link that
> looks perfectly correct is rejected for a character nobody can see.

---

## Control model

Whoever hosts owns the authoritative playhead. Guests never drive their own: play, pause,
seek and speed are sent as `intent` messages, and the host executes them and rebroadcasts
the authoritative state, which is what actually moves playback. That is how the desktop
behaves, and it is why everyone stays together instead of drifting apart.

When hosting, Android connects to its **own** relay as an ordinary WebSocket client with
`role: host`, exactly as the desktop does. The relay stays a dumb message router with no
knowledge of playback, and there is one transport path whichever side is in charge.

Only the phone's own client can be host: the relay gives it a random key that is never shown,
logged or put in a link. Everybody else needs the session code, and after 10 wrong codes an
address is refused for 5 minutes.

If joining fails, the app says why and stops. Once you have been in a session, a dropped
connection is retried instead, also while the host blocks your address because somebody else
there guessed codes.

Outside a session, controls act on the local player directly.

Everyone must be on the same network — the advertised address is a private LAN one.
An off-LAN invite can be generated on request; it looks up the public address only when
you tap it, and requires port forwarding.

---

## Building

Requires **JDK 17** and the **Android SDK** (platform 35, build-tools 35.0.0).

> **Note for restricted networks:** `dl.google.com` and `maven.google.com` are unreachable
> from some regions, which blocks both the SDK installer and every Google-hosted
> dependency. This project resolves artifacts through the Aliyun and Tencent mirrors — see
> [settings.gradle.kts](settings.gradle.kts). With direct access to Google's servers you
> can replace those with the standard `google()` repository.

Create `local.properties` pointing at your SDK:

```properties
sdk.dir=C\:\\Users\\<you>\\AppData\\Local\\Android\\Sdk
```

Run the unit tests:

```bash
gradlew :core:test :app:testDebugUnitTest
```

`:app` runs the relay over real loopback sockets, and ExoPlayer under Robolectric. Robolectric
downloads two Android runtime jars (about 350 MB) from Maven Central on first use. To supply
them yourself, pass `-Probolectric.deps=<folder>`.

Build the APK:

```bash
gradlew :app:assembleRelease
```

The APK is copied to `dist/SyncPlay-<version>.apk`, matching the naming the Windows build
uses. Gradle's own copy stays in `app/build/outputs/apk/release/`.

> The release build is signed with the debug key so it installs without a keystore.
> Replace `signingConfig` in [app/build.gradle.kts](app/build.gradle.kts) before any
> public distribution.

### Instrumented tests

```bash
gradlew :app:connectedDebugAndroidTest
```

These need a device or emulator. `gradlew :app:assembleDebugAndroidTest` compiles them
without one.

---

## Layout

```text
core/   pure-Kotlin sync engine and wire protocol — no Android imports, JVM unit-tested
app/    Compose UI, ExoPlayer, relay client and server, foreground service
docs/   the Windows build's protocol and sync specs, copied as the reference contract
```

`core` has no Android dependencies on purpose: the drift-correction maths is the one part
that must be provably identical to the desktop build, and it is verified by plain JUnit
tests that run in seconds without an emulator.

It is also pinned to the **Java 8 API surface** (`-Xjdk-release=1.8`). Android Lint never
inspects a plain Kotlin/JVM module, so without that pin a JDK 9+ call compiles cleanly here
and then throws `NoSuchMethodError` on device — which is exactly how a Java 10 method once
shipped and crashed the app.

---

## Interoperability

The wire format is fixed by the Windows build and must not be changed unilaterally:

- Plain `ws://`, JSON text frames, default port **49152**.
- Session codes are 6 characters (8 from desktop 2.x, shown as `K7M2-QX4P`) from `ABCDEFGHJKLMNPQRSTUVWXYZ23456789` (no `0`, `1`,
  `O` or `I`). A Windows host can also have a password that works as a code. Servers ignore
  letter case from 1.3.1 on; older ones do not, so codes are sent exactly as typed.
- Unknown message types and fields are ignored, so old and new versions work together.
- File identity is size + **SHA-1 of the first 2 MB** (lowercase hex) + duration within
  0.5 s. A shared stream URL instead reports size `1` and hash `url:<link>`.
- Numbers and booleans must be encoded as real JSON numbers and booleans — the C++ peer
  parses with `nlohmann::value<T>()`, which throws on a type mismatch rather than falling
  back to a default.

Issues found in the desktop build while writing this port are collected in
[WINDOWS-ISSUES.md](WINDOWS-ISSUES.md).

---

## Known limitations

- **No playlist or queue.** One source at a time.
- **No lock-screen or notification controls**, and no headset-button support. There is no
  `MediaSession` yet, so playback can only be controlled from inside the app.
- **No subtitle delay adjustment**, and no in-app subtitle styling.
- **No voice chat.** The desktop protocol carries uncompressed PCM over base64, roughly
  1 Mbit/s — unreasonable on mobile data. Doing it properly needs Opus, a protocol change
  on both sides.
- **No file sharing.** The desktop can send a file to peers over the relay. Android cannot
  send or receive one, but when hosting it passes files between desktop guests.
- **Codec coverage is the device's.** ExoPlayer bundles no software decoders, so DTS,
  TrueHD and some E-AC3 tracks fail where mpv or VLC would play them.
- **Subtitle styling is ExoPlayer-grade.** ASS/SSA effects render more plainly than mpv.
  `PlayerPort` exists so libmpv can be swapped in without touching the sync layer.
- **No yt-dlp.** Sessions share the original page URL, so a YouTube or Twitch link shared
  by the host cannot be resolved to a playable stream.
- **Opening a video from another app** (*Open with*) grants read access only for that
  visit. Files opened through SyncPlay's own picker keep a persistable grant.

---

## Security

Same model as the desktop app: **trusted LAN only.** There is no TLS, and the session code is
all a guest needs; chat and playback state travel in clear text. Android
blocks cleartext from API 28, so the app ships a network security config that re-enables
it — see [network_security_config.xml](app/src/main/res/xml/network_security_config.xml).

Don't expose a session to an untrusted network.
