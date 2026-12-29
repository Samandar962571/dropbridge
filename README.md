# DropBridge 🔗

DropBridge is an open-source browser file-sharing app for sending files, links and text between phones and computers — without an account. Pair devices in temporary invite-only rooms using QR invitations or a room code and PIN. Direct sharing is preferred when supported, with an encrypted relay fallback.

**[Open DropBridge](https://dropbridge-6oq8.onrender.com/) · [File sharing and pairing guide](https://dropbridge-6oq8.onrender.com/guide)**

**V2.0.1 Windows preview + web app** — a shared protocol foundation for future Android and Windows clients. Windows desktop preview is available from the source launcher or successful Windows CI artifact; Android APK is planned.

## Windows desktop V2 preview
- Run `START-DESKTOP-WINDOWS.bat` once after extracting/cloning the source. Python 3.12 and Microsoft Edge WebView2 Runtime are recommended. First source launch downloads dependencies into a private virtual environment; after installation, LAN mode works without Internet. The Windows CI workflow also creates a portable `DropBridge.exe` folder; download the artifact, extract the whole folder, then run the EXE.
- **Auto (default):** the Windows app automatically checks the online signaling service at startup. When reachable, online pairing supports phone browsers and direct WebRTC already prefers local candidates. If unreachable and a private adapter is available, Auto hosts an offline LAN server. When the cloud is waking, choose Online manually and allow it time to start. Change Auto/Online/Host offline LAN/Join offline LAN in the setup screen before joining a room. An invite link from another mode can select its corresponding connection; a private LAN address is validated locally. Active rooms are never silently moved or disconnected.
- **Online:** the packaged local interface connects to the existing Render room server. Pair by QR/full invite or room code and PIN with phones and PCs. Opening a QR invite on the phone shows a prominent Join invitation button; verify the intended host and wait for approval. Pairing with the updated phone UI requires the deployed web update. File data prefers encrypted WebRTC direct, with 50 MiB online relay fallback.
- **Host local LAN:** select the active Wi-Fi/Ethernet/hotspot adapter. The native app starts an embedded local server on that private IPv4 address and TCP port 8766; allow Windows Firewall only on Private networks if prompted. It does not need an internet connection or AWS/Render. **Join local LAN:** on the other Windows app choose Join offline LAN, enter the displayed host IPv4, then pair in the room. The offline host shows native-PC instructions instead of a browser QR that cannot work over insecure HTTP. A local relay can handle up to 256 MiB per file (subject to receiver memory/storage), paced at 8 MiB/s per sender and 24 MiB/s aggregate; direct still preferred and supports up to 1 GiB where disk saving is available. Actual speed depends on the devices/network. Ethernet and hotspot require devices to be able to reach each other (client isolation can block them).
- Android browser can use Online mode on the same Wi-Fi, hotspot or separate networks. Completely offline phone-browser access to an HTTP LAN address cannot use required secure WebCrypto; the future Android native app is needed for easy offline phone-to-PC mode. No browser security bypass or certificate installation is required in this preview.
- **Appearance:** the header and setup-screen Light/Dark controls are synchronized. The Windows preference is saved locally across restarts (independent of the changing loopback port); browsers save their own theme. Branded SVG, PNG and multi-resolution Windows ICO are used for the app header, browser favicon, tray and packaged EXE.
- **Remembered devices:** the desktop has a persistent P-256 identity encrypted with Windows DPAPI, and browser identity is generated locally when the joiner opts in (non-extractable key stored per browser origin). The host can approve and remember a verified device after comparing the displayed ID. On a later full-invite join the host can auto-approve only after a fresh signed challenge. A new valid invitation is still required. For short room-code/PIN, a remembered guest signature also binds the ephemeral pairing key; the host can auto-approve, but the guest must still compare and confirm SAS. First-time short pairing still requires mutual confirmation, and the host may remember after that confirmation. Forget revokes future auto-approval; remove a current peer separately. Remembering a device does not enable automatic file acceptance or clipboard sync.
- **Clipboard:** native Windows text sharing is opt-in for the selected approved devices in the current room. Optional incoming auto-copy is separate from sending. Old clipboard content is not sent when enabling; auto-copy suppresses echo loops, and best-effort filtering skips likely passwords/tokens/OTPs, single words and suspicious links. No filter catches every secret: pause before copying sensitive information. Web browser recipients get a manual Copy button. Native clipboard state is never stored to disk. Close hides to tray; tray Pause stops sync and Quit closes the session. Physical Windows/WebView2 behavior and LAN speeds must be tested on real devices.
- Local UI binds to loopback with a random port, strict Host/Origin/token checks, serves only bundled assets and forwards encrypted messages to the chosen server. No native clipboard API is exposed to remote websites. LAN mode is intended for trusted private networks; signaling on LAN is not TLS, but messages/files use the same end-to-end encryption and pairing protocol. Never expose the LAN port publicly.

## What works in V2 preview

- Calm light and dark themes, switchable from the header; your selection is saved locally in that browser.
- Temporary invite-only room with a local QR image, deep link and 128-bit pairing code. The host approves or denies each device. Up to 8 devices including host. Quick pairing automatically displays a four-character room code when the host creates a room and separately random four-digit PIN (single use, valid for two minutes; regenerate or use QR as needed; preserve leading zeros). Both values are required, and different rooms may have the same room code with different PINs. Both users must compare the short authentication digits shown on their own devices and explicitly confirm; do not approve if they differ. The room-code/PIN combination is a lookup, not the encryption secret, and guessing attempts are rate-limited. The invite secret is transferred in encrypted form after the confirmation exchange.
- Send plain text or HTTP(S) links to selected recipients or all connected devices; copy a received item or explicitly open a link. Enter sends and Shift+Enter inserts a line break; successfully sent drafts clear. A separate room chat screen supports group and one-to-one messages, delivery acknowledgements, typing indicators and unread counts without mixing chat bubbles into the file/text transfer inbox. No automatic clipboard monitoring or persistent chat history.
- Drag/drop or choose up to 20 files at a time. Receivers can accept once, or explicitly trust a specific verified device for the current room. Revoke trust in Devices. Auto-accept is off by default and never runs files or chooses an arbitrary disk path. Progress, speed, estimated time remaining, cancellation and explicit download.
- Direct-first WebRTC negotiation: host and (when configured) STUN candidates gather together; ICE prefers viable host paths without prematurely tearing down a connection attempt. Retry direct is available for relay peers. ICE selects the actual network path; local/direct/relay labels use selected candidate-pair statistics, not guesses based on a device name. Host-host private or mDNS addresses indicate a local network route, not proof of the same physical Wi-Fi access point. Different paths produce Mixed mode. An encrypted WebSocket relay remains available when P2P fails. Binary AES-GCM chunks avoid the previous double Base64 encoding. A bounded sliding window sends multiple chunks while earlier acknowledgements return. Direct transfer supports up to 1 GiB if the receiving browser supports the File System Access save picker; large files stream directly to a user-chosen disk file. Otherwise the safe in-memory limits are 256 MiB on desktop and 128 MiB on mobile. Relay supports up to 50 MiB per file, subject to available receiver memory. Completed in-memory files remain reserved until discarded, removed from the inbox, or the room ends. Even a trusted sender needs a manual save-picker choice for files beyond available memory.
- Browser-to-browser ECDH P-256 authenticated with the invite secret, HKDF-SHA-256 pairwise keys, AES-256-GCM per message with fresh random IVs and sender/recipient binding. The secret is kept in the invitation URL fragment and removed from the address bar when read. The server sees participant names, room hash, IP/connection metadata, WebRTC signaling and ciphertext, not file contents.
- Desktop: persistent right-side transfers dashboard (split-window sends/devices tabs), mobile: dedicated Devices / Send / Transfers tabs. Incoming offers open the inbox except while the independent chat view is active.
- Stalled transfers show waiting/connection recovery state. A verified receiver reports its contiguous accepted chunk position, and the sender retransmits only the missing suffix (bounded retries, no duplicate writes). If a direct link drops, the app can reconnect or fall back to relay where the file fits the relay limit; large files require reconnection to direct. If recovery fails, the sender gets a Retry file action. Recovery only works while both approved devices remain in the same room and browser sessions; refresh, room exit, server restart, or long disconnection loses in-memory state. Disk writes are finalized only on full file completion.
- No cloud file inbox, accounts, database or persistent server upload storage. Host departure ends the room. Connections must remain active; reconnect requires joining again. A room has a maximum 8-hour lifetime, an unapproved request expires after 2 minutes, and a file offer expires after 2 minutes.

**V1.4:** Local host candidates get the first connection attempt, with STUN-enabled direct negotiation and encrypted relay fallback if needed. Direct file sends use a bounded four-chunk encryption pipeline and larger acknowledgement window; the recipient confirms acceptance over the direct channel when available. The route label depends on the selected ICE path, not just Wi-Fi membership. Physical transfer speeds are network/device-dependent.

**Security caveat:** this is an early open-source implementation, not an independently audited messenger. Trust the website operator who serves the JavaScript and the people you approve. A party with the invitation secret can request access; do not post it publicly or send sensitive credentials. Opening files/links is your choice; verify unexpected content. The configurable STUN service (default Google public STUN) sees connection metadata/IP addresses. Set `STUN_URL=` to disable that external service when appropriate. Relay is deliberately bounded using non-lossy backpressure instead of dropping chunks at the previous rolling-minute quota. Default sustained relay budgets are 120 MiB/min per sender (~2 MiB/s) and 480 MiB/min across the server (~8 MiB/s), with small bursts; these are upper bounds, not paid traffic guarantees. The budgets count relayed encoded frames and are configurable via `RELAY_BYTES_PER_MINUTE` and `RELAY_GLOBAL_BYTES_PER_MINUTE`. Broadcasts share the sender budget. The server does not hold complete files. Direct speed depends on network and device. Cross-network connectivity is not guaranteed by WebRTC: fallback uses the server's bandwidth. A phone hotspot can be a local network, but Android/browser restrictions, client isolation, NAT/firewalls or inaccessible host candidates may prevent the devices from reaching each other directly. Check the actual route label; do not infer a local connection solely from sharing a hotspot. A measured 43 KiB/s relay transfer is far below the old quota, so increasing the file/rate allowance alone does not guarantee a speed improvement. Public free hosting and both devices' internet connections remain possible bottlenecks. There is no background clipboard permission bypass or automatic link execution.

## Run on Windows / local development

Install Python 3.10+ if necessary, then unzip this project, open its folder and double-click `START-WINDOWS.bat` (or run the commands below).

```bash
python -m pip install -r requirements.txt
python server.py
```

Open http://localhost:8766 in two browser tabs or windows. Join with the displayed invitation. On arbitrary LAN IPs, browsers require HTTPS for WebCrypto and the clipboard; use the hosted HTTPS version for real cross-device testing. Local HTTP localhost works for development only.

## Deploy on Render

1. Push this repository to GitHub (public or private according to your preference).
2. In [Render Dashboard](https://dashboard.render.com/), select **New → Web Service**, connect the repository, select Docker and the Singapore region if available. The provided Dockerfile starts the server on the `PORT` environment variable. Choose the free tier if available and suitable; check its current limits.
3. Health Check Path: `/health`. The default Dockerfile path is `./Dockerfile`; keep Root Directory empty. Deploy.
4. Open the generated HTTPS URL. Open it on the host and scan the invitation on another device. Both devices require a reachable signaling server, even when direct data transfer works. Free hosting may pause or cap bandwidth. Do not expose a raw HTTP server publicly.

## Tests

```bash
python tests/test_server.py
node --test tests/crypto.test.mjs tests/network.test.mjs
python -m pip install playwright
python -m playwright install chromium
python tests/test_browser.py
```

Use `DROPBRIDGE_RELAY_ONLY=1` for restricted test environments where no ICE candidates are available. `DROPBRIDGE_CHROMIUM` optionally points to a compatible Chromium executable. The browser suite tests three clients, approval, file integrity, broadcast and selected recipients, clipboard, guest removal and room teardown; full mode also requires actual WebRTC connectivity. CI separates full direct+relay from relay-only verification. Local tests are not a claim about physical mobile-device speeds or public-network reliability.

## Roadmap (not implemented yet)

- V1.x: further harden and audit the protocol, persistent reconnect/resume across browser refresh and server restarts, TURN configuration where required.
- V2 preview: Windows tray app, LAN hosting, opt-in clipboard sync and remembered-device pairing implemented; real Windows testing remains.
- V3: Android APK with Share menu, foreground clipboard actions and native downloads. Modern Android restricts background clipboard reads; no silent monitoring or accessibility workaround.
- Later: optional self-hosted relay/TURN and configurable storage-free quotas.

## Updating from V1 / V1.1 / V1.2

V2 retains protocol version 4 with optional remembered-device authentication messages. After deploying, refresh all browser tabs and recreate rooms to use the new features; existing protocol-v4 clients can still pair manually. The review-branch publisher supplied with the release refuses to overwrite a diverged main branch. Upload changes through a PR and wait for both CI jobs.

## License

MIT. Local QR generator: Kazuhiko Arase, MIT (`web/vendor/LICENSE`). No external JavaScript/CDN is loaded.
