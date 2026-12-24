# Issues found in SyncPlay for Windows

## Status against 1.3.1

| # | Issue | Status |
|---|---|---|
| 1 | Invite links joined without asking | **Fixed in 1.3.0** |
| 2 | A lost pause leaves guests playing | **Fixed after 1.3.1**, not released yet |
| 3 | `04` described the latency clamp wrongly | **Fixed** |
| 4 | "Copy Session Link" from a guest has no address | **Retracted, it was never true** |
| 5 | Reference docs that disagree with the 1.3.1 code | **Fixed after 1.3.1**, not released yet |

## 5. Reference docs that disagree with the code (1.3.1)

Android follows the code in each case.

- **`05`, Transport:** says every message has a `code` field. `peer_update`, `join_error`,
  `share_flow`, `ping` and `pong` do not.
- **`05`, Roles & sessions:** says codes come from a `thread_local mt19937`. `generateCode()`
  now uses `std::random_device`, on purpose, so that codes cannot be predicted.
- **`04`, Reconnect resync:** says a reconnecting host re-pushes "any active shared URL".
  `onConnectionStateChanged` sends only the file info and state.
- **`04`, Guest control intents:** says every intent ends in `sendStateNow()`. `seek` and
  `seek_delta` return first and are broadcast when the seek lands, as the same document says
  further up. The limits (speed 0.25–4, seek at least 0) are not mentioned.
- **`04`, Tuning constants, and `01`:** give the share chunk size as 128 KB. It is 32 KB, as
  `05` says. `m_shareSendInterval` no longer exists.
- **`04`, Dead code:** describes `SyncManager::update()`, which `06` records as removed.

---

# Original report (1.3.0)

Found while porting the guest sync path to Android. Every item below was confirmed by
reading the C++ source at `D:\Projects\SyncPlay` — line numbers are from that tree.

Items already covered by `docs/06-findings-and-issues.md` are not repeated here, except
#2, which that doc lists as open and which the port made concrete.

---

## 1. `syncplay://` invite links auto-join with no confirmation and no URL validation

**Severity: high — remote attacker gains control of the local player, one click.**

`RegisterSyncplayProtocol()` (`src/main.cpp:967`) registers the `syncplay:` handler for the
current user, so any web page, chat message, or QR code can invoke it.

`ParseSyncplayLink()` (`src/main.cpp:934-962`) performs **no validation on `url`**. It
accepts any string after `url=` and only requires `code` to be non-empty. There is no
scheme check, no host check, no length limit.

Both consumers then join with no prompt:

- **Cold start** — `src/main.cpp:2291-2305`: `session.joinSession(joinUrl, pendingJoinCode)`
  is called directly.
- **Already running** — `src/main.cpp:2395-2409`: the `WM_COPYDATA` path (`platform/platform.cpp:580-593`)
  parses the link and joins the same way. **This one is worse: it will tear the user out of
  an active session and connect them to the attacker's relay with no indication.**

Once joined, the remote peer is authoritative. Its `state` frames drive
`SyncManager::applyState` (`sync/sync_manager.cpp`), which calls `play()`, `pause()`,
`seek()` and `setSpeed()` on the local player. It can also inject chat and raise the
`open_url` dialog. The `join` frame carries the user's nickname.

**Why this is a defect and not a design choice:** the app already treats remote input as
untrusted on the *lesser* path. A host-shared stream URL is staged into `pendingSessionUrl`
(`src/main.cpp:1617`) and shown in a confirm/decline dialog (`src/main.cpp:4897-4931`)
before anything opens. But the strictly more consequential decision — *which peer becomes
the authority over this machine's playback* — is taken with no prompt at all.

The browser's own "open this app?" dialog is not sufficient mitigation: it names the
application, not the relay URL, so the user cannot see where they are being pointed.

**Suggested fix**
1. In `ParseSyncplayLink`, reject a `url` whose scheme is not `ws`/`wss`/`http`/`https`,
   and bound its length (the protocol already caps URLs at 2048).
2. Stage the invite the same way `open_url` is staged, and show a dialog naming the host
   and code before calling `joinSession`. Reuse the existing dialog pattern at
   `src/main.cpp:4897`.
3. On the `WM_COPYDATA` path, additionally warn if a session is already active, since
   accepting will drop the current one.

---

## 2. A lost pause packet leaves guests playing forever

**Severity: medium — silent, and the guest cannot recover on its own.**

Already listed as item #6 in `docs/06-findings-and-issues.md`; re-raised because the port
had to work around it.

`SyncSession::tick()` (`sync/sync_session.cpp:351-358`) only broadcasts periodically while
the host is playing:

```cpp
if (m_hostingSession && transportConnected()) {
    if (m_player && m_player->isPlaying()) {
        if (now - m_lastSend >= m_sendInterval) { sendStateNow(); ... }
    }
}
```

A pause is therefore a **single** `sendStateNow()` via `notifyLocalAction()`. If that one
datagram is lost, nothing re-sends it. The guest keeps playing, and because the host is now
paused it will never receive another `state` to correct itself. Reconnect resync covers a
*dropped connection*, but not a lost packet on a live socket.

This is more visible on mobile than on a LAN. The Android client has to treat a long
`state` silence during "playing" as a resync trigger rather than as truth — a workaround
that would be unnecessary if the host kept a slow heartbeat while paused.

**Suggested fix:** broadcast at a reduced rate (e.g. every 3-5 s) while paused as well.
It is a few bytes per second, guests already de-duplicate by `seq`, and it makes pause
convergent instead of best-effort. This also fixes a guest that joins while the host is
paused, which currently receives nothing until playback resumes.

---

## 3. `docs/04-sync-algorithm.md` describes the latency clamp incorrectly

**Severity: low, but it will mis-lead any reimplementation.**

The doc (lines 47-51) says the transit estimate is added to `time`, "scaled by `speed`.
Clamped to ≤ 1 s". That reads as though the clamp bounds the amount finally added.

The C++ (`sync/sync_session.cpp:726-730`) clamps **before** scaling:

```cpp
const double transit = std::clamp(hostLatency + m_signalingClient.rttSeconds() * 0.5, 0.0, 1.0);
time += transit * (speed > 0.0 ? speed : 1.0);
```

So the maximum added is `1.0 * speed`, not `1.0`. At 2x playback with a 0.8 s transit
estimate the C++ adds **1.6 s** where the documented reading adds 1.0 s — a 0.6 s
divergence, well past the 1.0 s hard-seek threshold.

The `speed > 0.0 ? speed : 1.0` guard (against a zero/garbage speed on the wire) is also
undocumented.

**Suggested fix:** reword to "clamp the transit estimate to ≤ 1 s, *then* multiply by
speed", and mention the non-positive-speed guard. Worth doing because this file is the
contract other implementations are written against — the Android port had to read the C++
to get it right.

---

## 4. "Copy Session Link" from a guest — retracted

This claimed that a guest's copied link had no host address. That was a misreading: the
button calls `SyncSession::serverUrl()`, which returns the address the session was joined
through, not `SignalingServer::serverUrl()`, which is empty unless hosting. Checked in every
version back to before 1.3.0. No change is needed.

## Checked and found *not* to be problems

Recorded so nobody re-investigates them:

- **Drift-correction branch table** (`docs/04-sync-algorithm.md`) — the C++ enters the
  paused branch whenever the host is paused and gates only the *seek* on delta, whereas the
  table reads as though the whole branch is delta-gated. The observable outcomes are
  identical in every case, so the table is accurate enough.
- **Host state suppression during reload** — implemented, via
  `setStateBroadcastSuppressed` and the guard in `sendStateNow` (`sync/sync_session.cpp:644, 649-655`).
- **Single-instance invite handoff** — implemented and working (`src/main.cpp:1003-1030`
  forwards via `WM_COPYDATA`); `docs/06-findings-and-issues.md` still lists it as
  outstanding under "Remaining", which now appears stale.
- **`seq` gaps** — `sendStateNow` increments `m_localStateSeq` before its early-return
  checks, so aborted sends consume a number. Harmless: guests only require monotonicity.
