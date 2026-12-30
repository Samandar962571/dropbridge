# DropBridge v4 extension: remembered-host PIN pairing (V2.2)

This extension preserves the existing normal full-QR invitation and short-code + PIN + human SAS paths. A remembered-host join is a **new session**, not a resumed socket. The PIN is not a password or encryption key. It never authorizes access on its own.

## Establish trust

First pair using the existing invitation/SAS and host approval. The guest chooses whether it is willing to be remembered; the host explicitly approves and remembers a freshly proven stable guest identity. The host also chooses whether to disclose its own stable identity to approved peers. The user can decline either opt-in.

Authenticated pairwise data (existing AES-GCM relay/RTC packets) contains `file-trust-challenge` and `file-trust-proof` bound to the current room, peer IDs and current WebRTC/ECDH public keys. Both persistent P-256 ECDSA keys must validate. A host that has remembered the verified guest then creates a uniformly random 32-byte rendezvous capability encoded as 64 lowercase hex characters. Both parties persist it locally alongside a verified remote stable public key and fingerprint, display name, remote role (`host` or `guest`), and actual signaling origin. Browser records use IndexedDB; Windows protects them with DPAPI and Android stores app-private credentials.

The host sends the following *encrypted* pairwise message after it saves the verified guest record:
```json
{"t":"trusted-pair","id":"<22-char random message id>","handle":"<64hex>"}
```
The guest accepts it only if still opted in, its authenticated peer is the room host, and the host's fresh file-trust proof has passed verification. If proof has not arrived yet, it holds the grant pending verification. The guest stores the host's pinned stable public key/fingerprint and the handle. No name, device ID, generic PIN, or invite code is itself a remembered-route capability.

## Room registration and guest preflight

An approved host registers at most 100 pairs in its open room. This is a private capability routing map, held in process memory and removed on host exit. The `pairs` array replaces all that room's previous handles (empty array revokes all). Clients never request a public list or perform presence lookup by public ID.

```json
{"t":"trusted-register","payload":{"pairs":[{"handle":"<64hex>","guestPub":"<87-char uncompressed P-256 point, base64url without padding>"}]}}
```

The server returns a dedicated room-scoped PIN only to an approved host after registration: `{"t":"trusted-pin","pin":"0123"}`. The host may send `{"t":"trusted-pin-rotate"}` to obtain a different PIN. Rotation leaves the trusted routes intact. Multiple remembered guests may use the same current trusted PIN; it is not consumed.

The guest selects the locally remembered host, opens the stored signaling origin, and enters the **dedicated 4-digit Trusted device PIN displayed only on the host** (the short room code is unnecessary). It creates a fresh ephemeral P-256 ECDH key.

```json
{"t":"join-trusted","v":4,"handle":"<64hex>","pin":"0000","pub":"<guest ephemeral P-256 pub>","name":"Phone","resume":true}
```

Server rate limits attempts globally, by observed IP and by opaque handle before cryptographic work. Syntactically valid attempts get a generic challenge, irrespective of whether the handle/PIN is registered. No room ID or presence information is disclosed at this stage. Server preflight has a 12-second response timeout.

```json
{"t":"trusted-challenge","challenge":{"room":"<handle 64hex>","guest":"<random 24hex>","host":"<random 24hex>","nonce":"<random 16 bytes as 22 base64url chars>","pair":"<guest ephemeral pub>"}}
{"t":"trusted-auth","signature":"<raw ECDSA r||s, 64 bytes as 86 base64url chars>"}
```

Signed bytes are UTF-8 `DropBridge/device/v1|room|guest|host|nonce|short|pair` using the fields in that exact order. The guest verifies the challenge handle and own ephemeral pub match its local attempt. The server verifies the signature using the registered guest stable public key, checks the host room capacity and current PIN, and rejects missing, expired, revoked or invalid proof with a generic unavailable/PIN error. A successful attempt does not consume the independent first-time short code or the dedicated trusted PIN. It admits a **pending**, not approved, member:

```json
{"t":"pending","id":"<actual guest peer id>","room":"<actual room hash>","hostId":"<actual host peer id>","short":true,"trusted":true}
{"t":"request","id":"<actual guest peer id>","name":"Phone","short":true,"pub":"<guest ephemeral pub>","devicePub":"<registered guest stable pub>","trusted":true,"handle":"<64hex>"}
```

The second message goes only to the room host. The host must check the requested handle and stable pub against its own local, non-revoked guest record. It must not treat the server's `trusted:true` flag as proof or accept this path when remembered joins are disabled.

## Mutual stable proof, then encrypted room invitation

The host issues the existing `trust-challenge` and the guest returns `trust-proof`, with actual room and peer IDs and a fresh nonce, `pair` equal to the guest's short-pair ephemeral public key. Host verifies against the pinned guest identity and current remembered record. Only after this succeeds does host send the signed host short-key response:

```json
{"t":"short-key","to":"<guest peer id>","payload":{"pub":"<host ephemeral ECDH pub>","hostPub":"<host stable ECDSA pub>","challenge":{"room":"<actual room hash>","guest":"<actual guest peer id>","host":"<actual host peer id>","nonce":"<fresh 22 chars>","pair":"<host ephemeral pub>"},"signature":"<86 base64url chars>"}}
```

The guest compares the host stable key with its pinned local record; verifies fresh signature, actual room, IDs and ephemeral key; then derives the existing `shortPairKey` (P-256 ECDH + HKDF-SHA-256 transcript binding). For this path only, both persistent identities replace human SAS comparison. Normal short pairing still requires SAS. The host sends the existing encrypted `short-key.payload.wrapped`, containing the full invite secret and nonce inside AES-GCM. The guest verifies the room hash, decrypts, and returns the normal encrypted `short-key.payload.ready` proof. Host checks its persistent guest record again and sends existing `approve`; guest receives existing `welcome`. A pending guest has no normal relay/data access.

## Revocation and limits

- Forget on either device deletes its local pair credential and local automatic file acceptance permission. Host Forget unregisters the route; the host checks its local trust on every PIN attempt even if a stale server registration exists briefly. A disconnected previously approved socket's short-lived resume credential is a separate room session; use Remove/Leave to end an active approved session.
- The handle is not a public device ID, a room invite secret, or an encryption key. A compromised relay learns its routing map and current PIN but cannot decrypt the high-entropy invite or impersonate either stable private key. A stolen handle/PIN alone is insufficient.
- Native offline LAN requires the stored private address still be reachable. If that address changes or an old installation has only fingerprint trust without a pair capability, pair once again using the current invitation. Browser WebCrypto requires a secure context, so ordinary phone Chrome cannot use arbitrary HTTP LAN addresses; the native Android/Windows apps can.
- First-time room code/PIN combinations expire in 120 seconds and are one-time. The separate trusted PIN remains valid for the lifetime of the host room, or until the host rotates it. No persistent central directory, background polling of remembered host presence, or public enumeration endpoint is provided.
