# Security and privacy

DropBridge is an open-source file-sharing application, not an independently audited secure messenger. Trust the server operator serving the web code and the devices you approve. Use official releases and verify their SHA-256 checksums. A checksum alone does not authenticate a publisher.

- Room data is encrypted in the clients. The signaling service still sees connection metadata such as IP addresses, timing and room identifiers. STUN can reveal network addresses to its operator. Do not post invite links, PINs or logs publicly.
- Offline LAN signaling uses HTTP and is intended for a trusted private network. Do not expose the LAN listener or discovery ports to the public internet. Session-resume tokens are bearer credentials; an observer on the LAN may interfere with continuity. This is not a guarantee against a hostile LAN.
- Remembered devices and clipboard consent are local settings. Review or revoke them in Devices/Settings. Clipboard access depends on OS permissions and focus.
- The web app trusts the JavaScript served by its origin. Windows installer Authenticode signing is not configured. Android upgrades require the project's original signing certificate.
- Report suspected vulnerabilities privately through GitHub Security Advisories if enabled for this repository. If unavailable, ask the owner for a private reporting channel without posting exploit details, tokens or private files publicly.
