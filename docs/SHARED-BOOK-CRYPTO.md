# E-07 / M-03b-a — VSB1
Тестовая криптографическая граница общей книги. Отдельно от VRB1, backup credentials и лицензирования.

## Wire format
Big endian. 4 bytes ASCII VSB1; 16 bytes book UUID; 8 bytes positive key epoch; 16 bytes operation UUID; 8 bytes nonnegative base revision; 12 bytes random GCM nonce; ciphertext and 16-byte GCM tag. Entire 64-byte header is AAD. Key: uniformly random 256 bits. Maximum envelope 16 MiB, maximum plaintext 16 MiB minus 80 bytes. Empty plaintext rejected. Accepted revision = base + 1. Header inspection is unauthenticated: never select an epoch solely from it. Future client must check the trusted book, epoch policy, operation and revision from authenticated metadata before accepting plaintext, and validate the ledger before importing. No raw key on the server. Outbox must persist the exact encrypted bytes before sending: re-encryption would break idempotent digest matching. Random nonce use requires bounded per-key usage and planned epoch rotation; no unbounded lifetime key.

## Local storage
Android Keystore AES-256 wrapping key per book/device/epoch, independent of backup keys. AtomicFile in noBackupFilesDir. Stored key material and device credential are distinct 32-byte values, both wrapped with context-bound GCM. Explicit enrollment accepts already-authenticated material, not a remote registration flow. Duplicate epoch is rejected, loss/corruption fails closed. Forget only this local identity; do not automatically discard historical keys or unsynced work. Caller owns and should clear returned arrays; JVM/provider copies cannot guarantee secure erasure.

## Still required
- Trusted enrollment and secure key transfer, server-side durable epoch/credential authority, revocation and fresh key distribution. Revoking membership does not erase material already copied onto an offline device. Old epoch replay/rollback must be rejected by an authenticated policy, not just AAD.
- Confirm protocol metadata on real staging, bound operation count, rotate before quota, protect against rollback/identity swap, define recovery and licensing.
- M-04 immutable durable outbox and transactional ledger application. No feature activation or real data until threat-model and independent review, real two-device acceptance, and owner approval.

Unit tests cover context tamper, wrong key, tag/nonce corruption, limits and round-trip. Android tests cover real Keystore wrapping, epoch separation, persistence and corruption. CI pending.
