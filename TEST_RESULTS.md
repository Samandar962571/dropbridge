# V1 pre-release verification

- Python server integration: PASS (approval gate, unauthorized relay rejection, recipient-only routing, cross-room isolation, host removal, origin and health headers).
- Node WebCrypto regression: PASS (matching pairwise keys, unique ciphertext, decrypt, tamper rejection, sender binding, wrong peer/key rejection).
- Real Chromium mobile-size/desktop three-client relay-mode smoke: PASS (QR generation and invite link, host approval, broadcast, selected recipient only, clipboard copy, 512 KiB byte-exact file receive on both guest clients, zero-byte file, phone-to-PC text, host revocation and room close, no page errors).
- Direct WebRTC negotiation exercised through offer and answer in the browser, but the cloud browser produced **zero ICE candidates** even in a standalone ICE-gathering test. Direct data channel did not open in this environment. Therefore actual P2P file transfer and public-network speed remain **unverified**. A full direct+relay browser CI job is included, alongside relay-only CI. Test this on actual Windows / Android networks after deployment.
- The initial build does not include compiled Android APK or Windows tray application, persistent trust, resume, offline storage, or automatic clipboard sync. The Windows batch file starts the local web development server only.

- Light/dark theme: PASS on desktop and mobile-size Chromium, persisted across refresh, toggled during an active room and completed file and clipboard tests afterward.
