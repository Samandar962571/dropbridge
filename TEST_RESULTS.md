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

## V1.2 recovery and automatic route selection

- V1.1 baseline GitHub PR #1 (merge dc9174c0729416da1647f6868d9c5c6eee021b73) passed the direct and relay workflow.
- V1.2 route classification: nine Node tests overall, including seven WebRTC selected-pair test groups; host-host private/mDNS only, remote internet/TURN/unknown handled conservatively, mixed room label. No actual same-Wi-Fi claim from a device name.
- Chromium relay test deliberately drops one binary frame at sequence 5 in a 4 MiB file: sender checks authenticated receiver prefix, resumes, receives byte-exact file, status shows recovered. Consent, revoke, decline, cancel, zero-byte, disk stream, and responsive layout tests pass as before.
- The strict full browser CI also deliberately closes the direct channel mid-file and verifies recovery through a permitted route. This new direct-path regression must pass on GitHub before merging; local cloud Chromium does not expose usable RTC candidates.
- Local host candidates are attempted first before STUN-assisted online negotiation. Actual LAN and WAN throughput is network/device dependent. No promise of zero freezes, continuous transfers after browser refresh, or unlimited server relay bandwidth.
- V1.2 protocol version 3: refresh every participant after deployment. A deployment interrupts existing sessions and incomplete transfers.

## V1.3 room chat, code + PIN, and 50 MiB relay
- Local server: 8 tests passed, including 4-character code plus four-digit PIN; wrong/missing/numeric PINs rejected, forced identical room-code/different-PIN collision, leading zero preservation, expired/single-use combinations, per-room-code attempt caps across IPs, pending isolation and approval gating, relay pacing and health v1.3.0.
- 10 Node crypto/network tests passed, including pairwise encryption and short-pair key agreement, matching SAS, invite wrapping, and transcript-binding rejection.
- Real Chromium relay regression: short code + mutually checked six-digit verification, group and private chat, per-conversation unread, delivery acknowledgements, separate transfer inbox, back navigation, Enter-to-send and successful draft clearing. QR/full invite still works.
- Actual 50 MiB relay transfer: verified byte-for-byte in browser via download, and separately via local aiohttp WebSocket test. This is a local test, NOT a measured Render or physical hotspot speed.
- Responsive modal tested at desktop, 390px and 320px portrait, and mobile landscape; keyboard navigation, back and focus recovery. Existing UI layout and themes preserved.
- Prior recovery/consent/auto-accept/revoke/cancel/decline/OPFS/direct-to-disk regression retested on relay. Direct path with host and STUN candidates gathered together must still pass strict direct GitHub CI; real Android hotspot and WAN speed are unverified.
- Protocol v4: refresh all clients, recreate rooms after deploy. Short lookup is one-use and expires in two minutes; short code and PIN are not the full invite encryption secret. Both devices must compare the displayed verification digits before approving. This remains an early, unaudited project.

## V1.4 LAN preference and bounded direct transfer pipeline
- Python server: 9 tests passed, including SEO endpoints and unchanged encrypted relay limits.
- Node: 11 tests passed, including private peer-reflexive/public/missing route evidence and encrypted, ordered four-chunk batches (partial final block and ACK-window bound).
- Chromium: relay-mode QR/pair/PIN, chat, theme, device selection, 4 MiB exact transfer, injected missing-chunk prefix recovery, accept/revoke/cancel, zero byte, OPFS streaming, exact 50 MiB relay and room leave passed. Responsive layout passed.
- Chromium signaling smoke with an intentionally nonconnecting RTC stub confirmed host-only first then STUN-enabled fallback and no false LAN label. This does not prove a physical LAN path.
- Strict direct Chromium test cannot establish an ICE path in this restricted cloud environment (timed out at direct negotiation); retain strict direct CI with new byte-exact 85 MiB phone-to-PC test. MUST wait for CI and test on actual devices before claiming direct throughput improvement.
- Local Node WebCrypto + in-memory Blob microbenchmark, 85 MiB preparation only (no network): serial 1.057/0.972s, four-chunk batch 0.527/0.467s. Same 89,217,846 wire bytes, about 2x faster preparation in this environment; NOT a transfer speed measurement.
- Protocol v4 and encryption format unchanged; Google verification meta tag and sitemap preserved.
