# V1.1 pre-release verification

- V1 baseline: published at commit 43d88487a079894a2bd1764c1c682521dbce8592, CI direct + relay passed, and user demonstrated local direct delivery in Chrome/Brave/Edge. Hosted version 1.0.0 has working signaling and targeted relay.
- V1.1 server tests: PASS (room approval, same-room routing of binary and text frames, cross-room and pending-device isolation, protocol version guard, remove and leave, origin and health).
- WebCrypto tests: PASS (authenticated control and binary file frames; exact bytes, tamper and sender-binding rejection, chunk size cap).
- Real Chromium forced-relay browser regression: PASS (4 MiB byte-exact file reached receiver, 48 KiB binary framing, sliding acknowledgements, zero bytes, consent/auto-accept/revoke/decline, targeted text, theme, mobile/desktop layout). Local 4 MiB file measured about 1.4 sec including click and download; this is NOT a hosted or physical device speed claim.
- Direct-to-disk path: tested by substituting an actual browser OPFS file handle for the native save-picker destination. The 4 MiB file was streamed through FileSystemWritableFileStream and verified by SHA-256. Native OS dialog and full 1 GiB end-to-end transfer remain unverified. The destination's supported limit is negotiated and enforced.
- Responsive layout: PASS at 1280/900/390/320px, persistent desktop right-side dashboard, mobile tabs, file offers and trust revocation.
- New binary direct data channel still needs V1.1 GitHub CI (default full direct + relay workflow); cloud sandbox does not gather usable ICE candidates. Do not merge if direct job fails.
- Wire efficiency: V1 double Base64 grew file bytes by about 77.8% before framing. V1.1 binary relay frame uses 48 KiB chunks with 73 bytes overhead (about 0.15%). Sliding 32-direct / 24-relay chunk window, ack every 8; no guaranteed public-network speedup. The public relay budget and per-file cap remain enforced.
- V1.1 uses protocol 2, requires clients to refresh when deployed. No APK, background clipboard, or offline/resume feature added.
