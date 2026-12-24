# SyncPlay for Android — Implementation Plan

Companion app to **SyncPlay 1.3.1** (Windows, C++/mpv/ImGui, `D:\Projects\SyncPlay`).
Goal: an Android media player that joins the *same* watch-party sessions as the PC
build, in perfect sync, over the existing relay protocol.

**Hard constraint:** the Windows app is the reference implementation and must not
change. Android speaks its wire protocol exactly as-is.

---

## 1. Compatibility contract

Everything below is extracted from the Windows source, not guessed. Sources:
`network/signaling_client.cpp`, `network/signaling_server.cpp`, `sync/sync_manager.cpp`,
`docs/04-sync-algorithm.md`, `docs/05-signaling-protocol.md`, `docs/02-media-render-pipeline.md`.
Re-verified against the SyncPlay 1.3.1 tree (host key, `join_error`, `repeat`, `share_flow`
and the auth rules all confirmed in source).

### Transport
- **Plain `ws://`**, WebSocket, JSON **text** frames. No TLS, no WebRTC, no STUN/TURN.
- Default port **49152**, then 28252–28254, then any free one. Host binds `0.0.0.0`.
- Relayed messages carry `type` and `code`. The server stamps `code` with its own lowercase
  key, so never compare against it. Server-made messages (`peer_update`, `join_error`,
  `share_flow`) and `ping`/`pong` have no `code`.
- Binary payloads (voice PCM, file chunks) are **base64 inside the JSON**.

### Session model
- Room keyed by a **6-char code** from `ABCDEFGHJKLMNPQRSTUVWXYZ23456789`
  (no `0/O/1/I`). One host socket + N guest sockets. `mode` is always `"relay"`.
- The server creates the room and a random **host key**. Only a `join` with that key may be
  host; when the real host reconnects, its previous socket is closed.
- Unknown codes are refused. Codes ignore letter case on the server; clients send them as typed,
  because older hosts compare exactly.
- A room lives until the server stops, even when empty.

### Message reference (exact field names)

| `type` | Direction | Fields |
|---|---|---|
| `join` | client to server | `code`, `role` (`host`/`guest`), `mode` (`"relay"`), `name`, `hostKey` (own host client only) |
| `join_error` | server to client | `reason`: `unknown_code`, `not_host`, `too_many_attempts` |
| `state` | host to guests | `timestamp` (seconds, **playback position**), `playing`, `speed`, `seq`, `lat` |
| `file` | host to guests | `size`, `duration`, `hash` |
| `open_url` | host to guests | `url` (max 2048 chars), `repeat?` (sent again because somebody joined) |
| `chat` | any to others | `text`, `sender`, `id` |
| `reaction` | any to others | `emoji` (max 16 bytes) |
| `buffering` | any to others | `sender`, `active` (never queued offline) |
| `intent` | guest to host | `action`, `value` |
| `ping` / `pong` | client to/from server | `t` (monotonic ms, echoed verbatim) |
| `share_meta` | sender to others | `id`, `name`, `size`, `totalChunks`, `sender` |
| `share_chunk` | sender to others | `id`, `index`, `data` (base64) |
| `share_done` | sender to others | `id`, `sha1?` |
| `share_flow` | server to sending guest | `paused` (bool) |
| `relay_voice_start` / `_stop` / `_frame` | peer to peer | `data` (base64 s16/48k/mono PCM) |
| `peer_update` | server to clients | `host` (bool), `guests` (int), `names` (array), `hostName` |

> **Note:** `join.name` and `peer_update.names` / `hostName` were undocumented on the
> Windows side when this plan was written; the reference docs now cover them
> (`docs/05-signaling-protocol.md`, "Peer roster"). Three roster rules matter:
>
> - **`names` includes you.** The server sends the same guest list to everyone, so drop
>   exactly **one** entry matching your own nickname before diffing — dropping every
>   match hides a peer who happens to share your name.
> - **Renaming re-sends `join`** on the same socket; the server updates the existing peer
>   rather than adding one.
> - **Departures are only a roster diff.** There is no leave message.
>
> Empty name entries come from peers predating the field — render them as "Guest".
> One exception to "every message carries `code`": `ping` omits it (it works pre-join),
> so an Android host must not require `code` on ping.

### Server authorization rules (mirror these when Android hosts)
- Only **guests** may send `intent`.
- Only the **host** may send `state`, `file` and `open_url`.
- After 10 wrong codes an address is refused for 5 minutes, even with the right code. Peers
  already inside, and the holder of the host key, are exempt.
- `ping` is echoed as `pong` even **before** join.
- `relay_voice_*` requires **at most 1 guest**; routes host to/from that single guest.
- Fan-out: `state`/`file`/`open_url` host to all guests. `chat`/`reaction`/`share_*`
  host to all guests, guest to host + other guests.

### File identity verification
- `hash` = **SHA-1 hex of the first 2 MB** of the file (`computePartialHashHexUtf8`).
- Guest accepts when: `size` matches **and** hash non-empty and matches **and**
  absolute duration difference is at most 0.5 s.
- **Network streams** bypass content hashing: `size = 1`, `hash = "url:<the-url>"`.

### Deep links
`syncplay://join?code=<code>&url=<ws-url>` maps to an Android `intent-filter`. It asks before joining.

---

## 2. Sync algorithm — exact port

The math is pure and small; port it **verbatim** into a Kotlin `SyncEngine` with
**no Android dependencies** so it is unit-testable on the JVM.

### Constants (do not tune without changing Windows too)

```text
tinyDrift           = 0.05 s
moderateDrift       = 0.25 s
hardSeek            = 1.00 s
maxRateAdjust       = 0.03      (plus/minus 3%)
speedEma            = 0.6 * old + 0.4 * target, dead zone below 0.001
sendInterval        = 1500 ms   (host, while playing)
pausedSendInterval  = 5000 ms   (host, while paused with media loaded)
pingInterval        = 2000 ms
immediateSeekWindow = 1500 ms
rttEma              = 0.8 * old + 0.2 * sample
reconnectBackoff    = 1000 ms, doubling, capped at 10000 ms
```

### Guest apply path (`onRelayState`)
1. Drop if `seq <= lastRemoteSeq`.
2. **Latency compensation** (only while playing): clamp `hostLat + ownHalfRtt` to
   0–1 s, **then** multiply by `speed` and add it to `time`.
3. Record `lastRemoteTime` / `lastRemoteAt`.
4. Update remote playing/speed bookkeeping (drives UI).
5. `allowImmediate` = within the 1500 ms post-local-seek window.
6. Call `applyState(state, allowImmediate)`.

### Drift correction branches (pick exactly one)

| Condition | Action |
|---|---|
| `allowImmediate` and abs(delta) > 0.05 | seek to `s.time`, reset correction, set exact speed |
| remote paused and abs(delta) > 0.05 | seek, reset, set exact speed |
| abs(delta) >= 1.0 | hard seek, reset, set exact speed |
| abs(delta) <= 0.05 | reset correction, set exact speed |
| otherwise | **soft rate nudge** |

Soft nudge: `normalized = clamp(delta / 0.25, -1, 1)`; `target = normalized * 0.03`;
`speedCorrection = 0.6 * speedCorrection + 0.4 * target`; then `setSpeed(s.speed + speedCorrection)`.

### Stalls, buffering and reloads (added after the first draft)

Three behaviours the PC build relies on for network sources. Reference:
`docs/04-sync-algorithm.md`, "Stalls, reloads and buffering". All three matter more on
mobile than on a LAN-connected PC.

**1. A buffering guest must stop applying corrections.** While the player is stalled
refilling its buffer, keep recording incoming `state` but do **not** act on it. Seeking a
starved buffer discards what little was cached and forces another rebuffer — a loop that
persists for as long as the connection stays slow. On recovery, run exactly one catch-up
seek to the newest state, extrapolated forward. Also send `buffering: active=true` on
entry and `false` on exit so other peers can show "X is buffering".

> ExoPlayer has no direct equivalent of mpv's `paused-for-cache`: `STATE_BUFFERING` also
> follows every seek. See section 9.

**2. Resync immediately after loading a shared URL.** Accepting an `open_url` starts
playback at 0:00, and a **paused host repeats its state only every 5 s** (never, up to desktop 1.3.1) — so without an explicit
resync the guest sits at the start while the host is an hour in. After the source is
ready, apply the newest known state with an immediate (non-gradual) seek, extrapolating
by elapsed time if the host was playing.

**3. Live streams have no "finished".** When a source reports no duration, treat any
end-of-stream as a drop rather than completion, reconnect, and rejoin at the **live
edge** — never seek back to a stored position.

**Phase 3 (hosting) only:** while the host's own stream is reloading it must *suppress*
`state` broadcasts entirely. A reloading player reports position 0, and broadcasting that
as authoritative hard-seeks every guest to 0:00 and then snaps them forward.

### Guest control
The guest UI **never touches its own player directly**. It sends `intent`
(`play` / `pause` / `seek` / `seek_delta` / `speed`) and arms the 1500 ms immediate-seek
window on seeks. The host executes and rebroadcasts the authoritative `state`.

### Repeated pauses

A paused host repeats its state every 5 s, so a guest that missed the pause still stops.
Nothing is repeated while no media is loaded, because the player then reports 0:00. A guest
skips a repeat when it is paused, the position equals the paused one it last applied, and it is
within 1 s of it; otherwise a seek landing slightly off target would repeat forever. Hosts up to
desktop 1.3.1 and Android 2.1.0 send a pause only once.

---

## 3. Technology choices

| Concern | Choice | Why |
|---|---|---|
| Language | **Kotlin** | Standard; coroutines fit the async transport |
| UI | **Jetpack Compose + Material 3** | Fast to build panels / chat / playlist |
| Player | **Media3 ExoPlayer** (behind an interface) | Native, HW decode, HLS/DASH built in |
| WebSocket client | **OkHttp** | Battle-tested `ws://` support |
| WebSocket server (hosting) | **Ktor server + WebSockets** | Needed only for the host phase |
| JSON | **kotlinx.serialization** | Lenient parsing, explicit field names |
| DI | Hilt (optional) | Only if module count justifies it |
| Min SDK | **API 26 (8.0)** proposed | Broad device coverage; Media3 baseline |

### Player engine: ExoPlayer vs libmpv — the key trade-off
- **ExoPlayer (recommended for v1):** far faster to ship, excellent HLS/DASH, hardware
  decode, `PlaybackParameters(speed, pitch = 1f)` gives the fine-grained 3% adjustments
  the sync loop needs, and `SeekParameters.EXACT` gives frame-accurate seeks.
  *Weaknesses:* weaker ASS/SSA subtitle rendering, narrower exotic-codec coverage than mpv.
- **libmpv (mpv-android):** near-identical behavior to the PC build, full ASS rendering,
  plays everything mpv plays. *Cost:* NDK build pipeline, larger APK, much slower to get running.

**Decision: ship v1 on ExoPlayer, but define a `MediaEngine` interface**
(`play` / `pause` / `seek` / `setSpeed` / `position` / `duration` / `tracks`) from day one,
so libmpv can be dropped in later without touching the sync layer.

---

## 4. Module layout

```text
:app            Compose UI, navigation, deep links, foreground service
:core-sync      SyncEngine (pure Kotlin, JVM unit-tested) — the ported math
:core-protocol  Message DTOs + kotlinx.serialization, encode/decode, code generator
:core-net       RelayClient (OkHttp WS), RttTracker, reconnect/backoff, send queue
:core-host      RelayServer (Ktor) — Phase 3 only, NOT built in Phase 1
:core-media     MediaEngine interface + ExoPlayerEngine implementation
:core-files     SAF access, partial SHA-1 (first 2 MB), share transfer, resume store
```

`:core-sync` and `:core-protocol` must have **zero Android imports**, so the whole sync
algorithm is testable with plain JUnit — that is where correctness lives.

---

## 5. Android-specific problems the Windows app never had

1. **Cleartext blocked by default (API 28+).** `ws://` will fail without a
   `network-security-config` permitting cleartext. Scope it to private IPv4 ranges
   rather than enabling it globally.
2. **Doze / background sockets.** Screen-off kills the WebSocket and sync dies. Needs a
   **foreground service** (`MediaSessionService`) with a media notification for the whole
   session lifetime, plus a partial wake lock while connected.
3. **Storage is content URIs, not paths.** SAF (`OpenDocument`) returns `content://`.
   Hashing the first 2 MB works fine over an `InputStream`. Must take **persistable URI
   permission** for "resume where you left off" to survive restarts.
4. **Duration mismatch risk.** File verification demands duration within 0.5 s. ExoPlayer
   and mpv occasionally disagree on container duration. *Mitigation:* log the delta and
   provide a "match anyway" override in the UI if this proves common in testing.
5. **Audio focus / headsets / calls** — must pause and report state on focus loss.
6. **Picture-in-Picture**, rotation, and config changes must not tear down the session.
7. **Battery / data:** voice at roughly 768 kbps uncompressed PCM is unacceptable on mobile.

---

## 6. Phased delivery

### Phase 0 — Skeleton and test harness (foundation)
- Gradle project, module split, local build.
- Port `SyncEngine` + protocol DTOs with **JUnit tests first**: dedup by `seq`, each
  drift branch, latency-compensation clamp, EMA convergence, and the buffering hold
  (state recorded but not applied while stalled, one catch-up seek on recovery).
- A JVM **fake relay** to exercise the client without the PC app.

**Exit:** `gradlew test` green; sync math proven before any UI exists.

### Phase 1 — Guest MVP (the core value)
- Join by code + URL, and via `syncplay://` deep link.
- Local file playback via SAF + ExoPlayer.
- Full `state` apply loop, `intent` sending, RTT ping/pong, reconnect with backoff.
- File verification (size + 2 MB SHA-1 + duration).
- **Buffering suppression + catch-up resync** (section 2, item 1) and sending
  `buffering`. This is Phase 1, not Phase 2: without it a guest on cellular
  seek-thrashes itself, which reads as "sync is broken".
- Foreground service; sync-confidence chip (Synced / Drifting / Resyncing).

**Exit:** an Android phone stays frame-aligned with the PC host on the same local file,
and degrades gracefully instead of thrashing when the connection dips.

### Phase 2 — Session experience
- Chat (with `sender` / `id`, clickable timestamps that seek everyone), floating emoji
  reactions, `peer_update` roster (mind the self-in-`names` rule), `buffering` indicator
  for other peers.
- `open_url` consent prompt and shared-URL streaming (direct / HLS / DASH), with the
  post-load resync and live-stream handling from section 2.
- **Page-URL resolution (yt-dlp).** *Not optional — see the interop note below.*
- Playlist / queue, resume position per file, subtitle and audio track selection.

**Exit:** an Android guest is a first-class session participant, including when the host
shares a YouTube link.

> **Interop note — why yt-dlp moved out of Phase 4.** The PC build (1.3.0) bundles yt-dlp
> and treats YouTube/Vimeo/Twitch as first-class sources. Sessions share the **original
> page URL**, never the resolved stream, because resolved CDN URLs expire and are usually
> IP-bound — so every peer must resolve for itself. An Android guest with no resolver
> therefore **cannot play what the host is watching**, and `open_url` support without it
> is only half-working.
>
> If `youtubedl-android` (~50 MB) is judged too heavy for v1, the fallback is **not**
> silence: detect page URLs (no media extension, not HLS/DASH/RTMP) and show an explicit
> "this source needs yt-dlp support" state, mirroring the PC build's behaviour when the
> binary is absent.

### Phase 3 — Hosting from Android
- Ktor WebSocket server on 49152, code generation, full authorization rules,
  fan-out, `peer_update` (roster with `names` / `hostName`), reconnect re-push of
  file / URL / state.
- Host-side `state` broadcast at 1500 ms while playing and 5 s while paused, plus immediate on local action,
  and **suppressed while the host's own stream reloads** (section 2).
- Local IPv4 discovery for the advertised URL; invite-link generation.

**Exit:** the phone hosts and the PC joins — the reverse direction works.

### Phase 4 — Optional extras (evaluate demand first)
- File share receive (chunked + SHA-1) — **must sanitize the remote filename**; the
  Windows build had a path-traversal bug here, since fixed with `sanitizeShareFileName`
  (`docs/06-findings-and-issues.md`, item 1). Reduce the name to a bare filename and
  strip separators, drive letters and `..` before touching the filesystem.
- Voice (needs Opus rather than raw PCM to be viable on mobile — a protocol extension).
- Android TV / tablet layouts, Chromecast.

---

## 7. Risks

| Risk | Impact | Mitigation |
|---|---|---|
| ExoPlayer speed changes cause audible artifacts at 3% | Sync feels bad | Test early; Sonic handles small ratios well; fall back to micro-seeks |
| Duration mismatch blocks verification | Guest cannot sync | Log deltas; add manual override |
| Doze kills sockets on some OEM ROMs (Xiaomi / Huawei) | Session drops | Foreground service + battery-optimization exemption prompt |
| Codec gaps vs mpv (exotic MKV) | File will not play | `MediaEngine` interface keeps libmpv as an escape hatch |
| Cleartext `ws://` on public networks | Security | Keep it LAN-only; warn in UI. Consider `wss://` as a *joint* upgrade later |
| `youtubedl-android` bloats the APK (~50 MB) or lags upstream yt-dlp | Host shares a YouTube link the guest cannot open | Ship it in Phase 2 anyway, or detect page URLs and fail loudly; revisit an on-demand resolver download |

---

## 8. Locked decisions

| Decision | Choice | Consequence |
|---|---|---|
| **Phase 1 scope** | **Guest-only** | `:core-host` (Ktor server) is deferred to Phase 3 and is not built now. Android joins PC-hosted sessions only. |
| **Player engine** | **Media3 ExoPlayer** | Still consumed through the `MediaEngine` interface — that costs nothing now and keeps libmpv available as an escape hatch if codec or subtitle gaps appear. |
| **Targets** | **Phones only, API 26+** | One layout. No D-pad / Leanback / 10-foot UI work. Tablet and TV are out of scope until revisited. |
| **Repo** | **Standalone git repo** in `D:\Projects\SyncPlayAndroid` | Independent release cycle. The Windows protocol and sync docs are copied into `docs/` as the reference spec so the contract travels with the code. |

### Consequences for the phase plan
- Phase 1 ships **no** `:core-host` module; `RelayServer` work moves wholly into Phase 3.
- Subtitle rendering is ExoPlayer-grade for now. If ASS/SSA quality proves unacceptable
  against the PC build, that is the trigger to reconsider libmpv — not a v1 blocker.
- Page-URL resolution (yt-dlp) moved from Phase 4 to **Phase 2**: the PC build treats
  YouTube as a first-class source and shares page URLs, so an unresolving guest cannot
  watch what the host is watching.
- Android TV is explicitly **not** a Phase 1–3 concern.

---

## 9. Status

This document is the original plan, kept for the reasoning behind the locked decisions.
Where the plan and the code disagree, **the code is what shipped** — see
[README.md](README.md) for what the app actually does today.

| Phase | State | Notes |
|---|---|---|
| 0 — Skeleton and sync core | **Done** | `SyncEngine`, protocol and codec, JVM-tested |
| 1 — Guest MVP | **Done** | Join, play, verify, drift-correct, reconnect |
| 2 — Session experience | **Mostly done** | Chat, reactions, roster, `open_url` consent, resume, subtitle/audio tracks. **yt-dlp not done** |
| 3 — Hosting from Android | **Done in 2.1.0** | Never worked in 2.0.0: the server start did not return. Now covered by tests over real sockets |
| Parity with Windows 1.3.1 | **Done in 2.1.0** | Host key, `join_error`, guess limit, `repeat`, `share_flow`, port fallback |
| 4 — Optional extras | **Not started** | File share, voice, TV/tablet, Chromecast |

Departures from the plan worth recording:

- **Two modules, not seven.** `:core` (pure Kotlin, JVM-tested) and `:app`. The seven-way
  split would have been scaffolding around code that has no independent consumers; the one
  boundary that earns its keep — Android-free sync maths — is the one that exists.
- **Ktor for the host relay**, rather than hand-rolling RFC 6455 framing. A masking or
  fragmentation bug would only surface against the real desktop client.
- **Phase 2's yt-dlp resolution is still absent.** The interop note in §6 stands: a host
  sharing a YouTube link is something this build cannot follow.

### The one thing the plan under-weighted

An early draft of section 2 mapped mpv's `paused-for-cache` onto `Player.STATE_BUFFERING`.
They are **not** equivalent: ExoPlayer enters that state after *every* seek, including an
instant one on a local file, while mpv only reports a genuinely starved cache. Taking the
mapping at face value produced a self-sustaining loop — seek, "stall", catch-up seek,
"stall" — that reported buffering to every peer forever. The translation now lives in
`ExoPlayerEngine`, keeping the shared sync core identical to the reference.


### Where hosting differs from Windows on purpose

- **The share backlog limit follows the phone's memory.** Windows drops `share_*` for a peer
  more than 256 MB behind. Many phones give an app 256 MB in total, so the limit here is that
  or a quarter of the heap, whichever is smaller. Only senders that ignore `share_flow`
  (Windows 1.3.0 and older) can reach it.
- **A peer with 4 MB of ordinary messages unread is disconnected.** Windows has no limit.
- **The host's own client connects over loopback**, not the advertised address. It survives
  Wi-Fi dropping, and the host key never touches the network.
- **Guest seeks are broadcast at once.** ExoPlayer reports the target immediately, which
  `ExoPlayerEngineTest` checks against the real player; mpv has to wait for the seek to land.
