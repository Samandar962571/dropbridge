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

## V2 Windows desktop preview
- 5 portable native unit tests: default-off clipboard/echo prevention and sensitive filtering; private LAN address validation; ephemeral-key-bound signatures, persistence/revoke with a test protector; loopback Host/Origin/token enforcement.
- Browser/native-proxy integration: packaged UI pairs through the real local protocol-v4 server, invite points to the selected server rather than localhost, explicit clipboard opt-in/pause, likely OTP skipped, remote manual text not auto-copied, exact 1 MiB relay transfer, room leave. Real Chromium, mocked OS clipboard.
- Real Chromium remembered-device integration: browser and native persistent P-256 identities, host explicit remember, verified auto-rejoin with a fresh challenge, same-name new device must be approved, revoke requires approval again, short SAS first-time and remembered-host auto-approval (guest SAS confirmation remains). LAN server configured with no STUN and 256 MiB local relay cap. 64 MiB local encrypted relay file received byte-for-byte; local relay label correct. This was isolated loopback, no WAN/public load or real Wi-Fi measurement.
- Existing server and JavaScript regression checks retained. Strict WebRTC direct CI still required; physical Windows WebView2/tray/OS clipboard behavior, Ethernet, Wi-Fi/hotspot, and LAN throughput require Windows device testing. The Windows workflow builds a portable folder and self-tests packaged dependencies and actual Windows DPAPI; it has not run until the PR is published.
- Public web app preserves protocol v4, 50 MiB Internet relay fallback, Google verification tag and SEO assets. No paid hosting or AWS resource required.

## V2.0.1 automatic connection, phone QR and native appearance
- Recommendation tests: verified service reachability => Online with LAN-first WebRTC; unavailable service + private adapter => offline host; no adapter => Online retry. TLS edge reachability avoids mistaken offline selection when Render is waking. Manual mode switching is token-protected and refuses switching with an active WebSocket/room. Private IPv4 validation retained.
- Chromium native-app integration: automatic default control, manual host selection, offline-only native join instructions (no misleading phone QR), return to Auto, dark/light header + settings controls and persistent preference file; mobile-sized fresh browser opens the QR invitation URL, sees a prominent Join invitation action, obtains host approval, receives text, and leaves. Local simulated network/clipboard, not actual Windows/phone hardware.
- Consistent branded SVG, PNG and 7-resolution ICO; executable build passes icon and bundled assets into PyInstaller. Windows actual icon, tray and GUI must be verified after package build.
- Server: 9 tests; Node: 11 tests; native portable: 8 tests. Chromium: QR, short PIN/SAS, theme/layout, chat, selection, 4 MiB and 50 MiB relay integrity, prefix recovery, file consent/revoke, disk stream, responsive desktop/mobile; 64 MiB local relay and remembered-device approval/revoke passed. Strict direct CI and physical devices still required. The QR UI update needs publication to the hosted website. No paid cloud resource created.

## V2.0.2 clipboard improvements
- Reproduced consent timing risk by delaying native configure requests by 1.3 seconds while polling normally. Both native clipboard toggles remained enabled; automatic Windows clipboard text reached a fresh mobile-sized browser's inbox, and explicit browser Send as clipboard wrote the expected text to the consented Windows clipboard (mocked OS clipboard). Ordinary Send text never auto-copied; pause and likely OTP filtering retained.
- Added native WebView2 wake timer while clipboard consent is active, without injecting clipboard content or bypassing browser permissions. Actual minimized/hidden Windows behavior still needs physical verification.
- Phone browser background clipboard access remains unsupported: paste/review and Send as clipboard to a Windows receiver, tap Copy for incoming. No clipboard contents persisted or sent by default.
- 9 portable native, 9 server, 11 Node, browser/native QR and clipboard integration passed locally. Single words blocked by default; optional short alphabetic words, numeric/opaque-secret filtering and reset after pause verified. Strict direct and all full regression checks remain required on the published branch.
