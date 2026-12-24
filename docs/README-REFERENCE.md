# Reference spec — copied from the Windows build

These files are **copies** from `D:\Projects\SyncPlay\docs` at SyncPlay **1.3.1**,
plus the changes made since for the release after it (paused state repeated every 5 s).
They are the contract Android implements; edit them in the Windows repo, then re-copy.

Most relevant here:

- `05-signaling-protocol.md` — wire format, message table, host key, `join_error`, auth
  rules, peer roster, `share_flow`.
- `04-sync-algorithm.md` — drift correction, latency compensation, stalls/buffering.
- `02-media-render-pipeline.md` — network sources and yt-dlp page-URL resolution.
- `06-findings-and-issues.md` — known issues; note item 1 (path traversal in file
  share), fixed on Windows and a trap any port must avoid.

Where a doc and the Windows code disagree, Android follows the code. The known cases are
listed in [WINDOWS-ISSUES.md](../WINDOWS-ISSUES.md).
