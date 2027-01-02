# DropBridge changelog

Historical release notes. See [GitHub Releases](https://github.com/Samandar962571/dropbridge/releases) for published artifacts.

**V2.2.0** introduces a native Android APK with Android camera QR pairing, native storage, built-in clipboard actions, trusted host PIN shortcuts and optional internet-free Nearby mode. Windows and web remain compatible with protocol v4. No paid service or Python installation is required for the packaged Windows application.

**V2.2.2** refines the interface into Normal, Chat and Clipboard workspaces, adds collapsible invitations, Nearby devices on private LAN, persistent acceptance settings and per-session chat attachment approvals. Only approved, freshly verified remembered peers can automatically join or receive eligible ordinary files. Select **Find nearby** on a native Windows/Android device while the intended host has made an active local room visible. First-time Nearby invitations require receiver approval and mutual verification; no typed PIN or QR is required for that flow. Discovery stays on private LAN, using UDP 8767 and TCP 8766, one-use 45-second tickets, and no persistent identifier or room secret in advertisements. If detection fails, scan again or use QR. Allow only private-network firewall traffic; ordinary browser discovery is not supported. Clipboard sharing remains separately opt-in. Android 10+ and normal browsers cannot read the clipboard while unfocused; Windows has native tray clipboard support. Use the system Share menu from other Android apps and the Windows Explorer DropBridge command, review queued items, pair to the receiver or reuse the current session, and transfer to the authenticated intended recipient. Normal file attachments and drag-and-drop require Send by default; optional Auto-send attached files starts an offer immediately to explicitly selected eligible recipients. External Share/Explorer files may be offered automatically after secure recipient pairing, with mandatory receiver approval on updated clients. Older clients lack this capability and must be updated or used only for an explicitly reviewed ordinary offer. Chat attachments require first-time approval (Accept or Always accept for this session only); leaving the room clears the chat grant. Android uses an active-session foreground notification for background file transfers; Android OS battery restrictions, user stop, network loss and permission denial can still interrupt them. See [release testing](PRE-PUBLISH-TESTING.md), [Windows Explorer sharing](docs/explorer-sharing.md), and [test results](TEST_RESULTS.md).

**V2.2.3** introduces the six persistent Toss, Dark, Indigo, Mint, Sunset and Mono themes on all three platforms, a centered Android Scan QR shortcut, and **Download all** in Transfers. Windows Explorer Send To now expands the QR automatically when a host needs a recipient, offers to the verified intended device without an extra Send click, and packages explicitly selected folders into bounded local ZIP snapshots. Completed received files can be exported as one ZIP, including chat attachments. Existing individual downloads remain available. Browsers/Windows package only downloads still available in the current room; files already saved directly to disk are excluded. Android can also export its persistent Received files inbox. Archives are formed locally, use bounded buffers, disambiguate duplicate names and never upload file data to the server.

## V3.0.2 (unreleased)

- Stage Windows custom-folder saves before publishing complete files; reject unknown save tokens.
- Isolate signaling state and configuration per server, bound incoming queues and persist Windows connection preferences.
- Improve Android export error handling and restrict room requests to the approved origin.
- Require an explicit release workflow dispatch with the approved main commit SHA.

## V3.0.1

Connection mode is selectable from the top bar. The LAN shortcut toggles between LAN-first and Auto without interrupting an active room. Remembered devices start collapsed, and the Connected devices heading opens local history. Settings and the guide use the app theme. Received files remain available in Transfers.

Android upgrades require the same private signing key as the official v3.0.0 APK and a higher version code. Windows upgrades can run the newer Setup over the existing per-user installation after quitting the tray app. The v3.0.0 Windows build has no pinned update-signing public key, so its in-app installer cannot install updates; use the official Setup manually. Do not merge a version bump until release publication is approved: the main-branch workflow can publish automatically.

## V3.0.0

Native apps prefer a private LAN room when a suitable interface can be bound, and fall back to online if necessary. Use **Create online room** for remote or browser-only guests. Browser sessions still need a reachable signaling service; the LAN preference is not an offline web server.

Transfers now includes **Save location**: always ask, or select a custom folder. Windows Setup also offers a separate received-files folder. Android uses the system folder picker and persists its permission. Received files are staged in app storage until exported; the operating system controls app installation locations. Browser folder features depend on browser support and permission.

The book button beside Settings opens a feature guide in Hinglish (default), English, Hindi, Spanish, French or Arabic. Credits to KKM with Chiku.
