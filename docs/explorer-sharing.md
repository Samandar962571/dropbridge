# Share from Windows Explorer

The Windows Setup installs a per-user classic **Share with DropBridge** command
and a **Send to → DropBridge** shortcut. On Windows 11 you may need to click
**Show more options** first; this is not a registered modern Windows Share
sheet target. Select multiple items with Explorer’s Send To shortcut. Setup
removes both its shortcut and registry entries on uninstall.

The selected files/folders appear in the app’s local sharing queue. If no room is open, the app opens the sender QR automatically; an existing host room with no explicitly chosen receiver also expands its QR (even if it was collapsed). Scan with the Android app or use the room code/PIN on another computer, then approve the intended receiver. No extra Send click is needed after that approval. An already-paired, explicitly selected receiver can be offered the files without scanning again. **Show QR / start sender room** remains a manual fallback. The external Share action queues only the selected files; once one intended recipient is authenticated, the file offer can start without an extra Send click. If several possible recipients are present, choose the intended device explicitly. Updated clients must approve the direct Share offer, even for remembered devices. Older clients stay queued until updated or a deliberate normal-transfer fallback is chosen. Receiver **Receive
directly** is also available as its own room shortcut. Ordinary acceptance and
remembered-device settings still apply. Closing to the system tray keeps the
session active; selecting another file invokes the running app and queues
that file for review. Leave or end the room when finished.

The queue is temporary, with up to 20 local files/folder archives, maximum 1 GiB per item and 4 GiB total; it expires after 30 minutes without file reads and clears on Quit. A folder becomes a private temporary ZIP snapshot with its hierarchy (including empty folders), at most 4,096 entries and 32 nested levels. It is stored without compression for speed; archive metadata counts toward the size limit. Links, junctions, special files, unsafe names and changing files are rejected rather than silently skipped. No absolute source path is shared. File transfer mode/receiver limits still apply. The UI can read only
bounded ranges of selected files via opaque tokens on its authenticated
loopback service. There is no network-facing directory listing or arbitrary
path endpoint. Removed, changed, oversized, and unavailable selections must
be chosen again. Files are not opened automatically on receipt. No upload begins merely because you selected a file in Explorer; an authenticated intended recipient is required. Normal in-app attachments require Send by default and have a separate opt-in Auto-send setting.

## Test before publishing using source

1. Quit the installed old DropBridge from the Windows system tray.
2. Extract this source ZIP to a regular local folder and run
   `START-DESKTOP-WINDOWS.bat` once.
3. Run `ENABLE-EXPLORER-SHARING-WINDOWS.bat`. This creates only a distinct
   local-test Send To shortcut, not a registry entry, and does not overwrite
   the installed app. It points at the source's existing virtual environment.
4. Right-click one or more test files or a test folder → Show more options → Send to →
   **DropBridge (local test)**. Check that only the selected files appear;
   repeat when app is open and minimized, and after collapsing its QR. Scan the sender's QR from Android,
   pair, then check whether the selected file offer starts automatically for the intended device. Repeat with another file without re-pairing.
5. Verify receiver received exact content and can deny a request. For a folder, open the downloaded ZIP and confirm its files and subfolders. Leave and
   create a new room to test that fresh pairing is required.
6. Run `REMOVE-EXPLORER-SHARING-WINDOWS.bat` to remove just the local-test
   shortcut before moving/deleting the extracted folder.

Linux portable tests cover the restricted file queue, expired/changed files,
and authenticated byte-range endpoint. Browser integration uses actual
Chromium and the local native proxy. The Windows installer workflow includes
a packaged named-pipe self-test and verification of exact installed shortcut and
registry commands with uninstall cleanup. Real Windows Explorer GUI and
physical Android camera/network behavior require the pre-publish hardware test.
