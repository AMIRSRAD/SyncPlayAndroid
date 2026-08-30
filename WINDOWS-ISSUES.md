# Issues found in SyncPlay for Windows (1.3.0)

Found while porting the guest sync path to Android. Every item below was confirmed by
reading the C++ source at `D:\Projects\SyncPlay` — line numbers are from that tree.

Items already covered by `docs/06-findings-and-issues.md` are not repeated here, except
#2, which that doc lists as open and which the port made concrete.

Items #1 and #4 both concern `syncplay://` invite links and are worth reading together:
one is a security hole in how links are *consumed*, the other a correctness bug in how
they are *produced*.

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

## 4. "Copy Session Link" produces an unusable link unless you are the host

**Severity: medium — the button silently yields something the recipient cannot act on.**

Found while implementing invite links on Android. This one is a real interop break, not a
cosmetic issue: a link copied from a guest machine cannot be used by anyone.

`buildInviteLink` (`src/main.cpp:2032-2040`) and the identical inline copy behind the
menu item (`src/main.cpp:4790-4800`) both build the URL half from `session.serverUrl()`:

```cpp
std::string link = "syncplay://join?code=" + UrlEncodeComponent(code);
const std::string url = session.serverUrl();
if (!url.empty())
    link += "&url=" + UrlEncodeComponent(url);
```

But `SignalingServer::serverUrl()` returns an empty string unless *this machine's own
relay is running* (`network/signaling_server.cpp` — `if (!isRunning()) return
std::string();`). It is the address of the local server, not of the session.

So when the machine is a **guest**, the copied link is:

```
syncplay://join?code=ZRM792
```

No host address. The OSD still says "Session link copied", so nothing indicates the link
is incomplete. A recipient who has never joined this session has no way to use it — the
code alone does not say which machine to connect to.

**What makes this clearly a defect:** the app already knows the right answer, and already
applies it in the opposite direction. When *receiving* a code-only link it falls back to
`app.serverUrl` — the address it joined through — at `src/main.cpp:2379` and `:2482`:

```cpp
const std::string joinUrl = linkUrl.empty() ? std::string(app.serverUrl) : linkUrl;
```

A guest therefore holds the host's address in `app.serverUrl` the entire time. It is
simply not consulted when building the link. The same fallback on the producing side
makes every copied link complete.

**Suggested fix.** In both places, fall back to the address this client joined through:

```cpp
std::string url = session.serverUrl();       // set only while hosting
if (url.empty())
    url = Trim(std::string(app.serverUrl));  // otherwise, the host we are connected to
if (!url.empty())
    link += "&url=" + UrlEncodeComponent(url);
```

Both sites are lambdas capturing by reference, so `app` is already in scope. Worth
extracting the shared body while touching it — the two copies have already diverged once.

If a code-only link is still possible (no session, nothing in `app.serverUrl`), say so
rather than reporting success: "Session link copied — without a host address" or similar,
so the sender knows to send the address separately.

**For reference, the format Android implements** (`core/.../protocol/Invites.kt`, 17 tests):

```
syncplay://join?code=<urlencoded>&url=<urlencoded>
```

- `code` — required, non-empty. Percent-encoded, `+` decodes to space, matching
  `UrlEncodeComponent` / `UrlDecodeComponent`.
- `url` — **optional**, and Android now accepts a link without it, falling back to the
  address already entered exactly as the desktop does. When present it must carry a
  `ws` / `wss` / `http` / `https` scheme; a bare `host:port` is rejected, since the client
  would otherwise coerce it to `http://` and dial an arbitrary host.
- Parameter order is not significant; a trailing `/` is tolerated.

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
