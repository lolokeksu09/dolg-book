# E-07 / M-04a — durable outbox

An independent SQLite database under noBackupFilesDir, version 1. The existing financial schema is untouched. No feature entry point.

- initialize requires trusted book/device/epoch/revision. Existing state cannot reset. One pending encrypted VSB1 snapshot per identity; no implicit overwrite. SQL transaction persists metadata and chunks (128 KiB each to avoid oversized CursorWindow rows). Read verifies size/order/SHA-256 and VSB1 routing binding. SHA-256 is a corruption check, not authentication; authenticated encryption must be verified before import.
- Exact retry reuses stored ciphertext and operation ID. Conflict marks the pending snapshot without deleting it. Receipt must match operation, epoch, expected accepted revision and ciphertext digest. Transaction advances local revision, records latest acknowledged receipt, and removes pending/chunks atomically. A duplicate latest receipt cannot delete a newer pending operation. No network acknowledgment is trusted here; authenticated transport must verify responses.
- No automatic conflict resolution, rollback of remote state, credential rotation, data import, local edit capture or scheduling. A separate DB cannot promise atomicity with LedgerStore. Before enabling sync, integrate with serialized ledger write/snapshot boundary and durable change detection, authenticated pull and explicit resolution, safe restore point, reconnect worker and two independent devices. Current test checks close/reopen, not actual process kill. Production not enabled.

CI: instrumented test covers >3 MiB payload, exact retry, conflicting pending, invalid receipt, identity isolation, duplicate receipt after restart of DB connection, no silent reset. Results pending.
