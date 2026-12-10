# Task 09 — VIEW and EDIT Sharing Permissions Report

**Status:** Complete (verified against PostgreSQL 16 via Testcontainers with `mvn clean verify`).
**Prerequisites verified:**
- **Task 7 — Version Author Tracking:** Verified present and reliable in `V2__file_versions.sql` (`uploader_user_id UUID NOT NULL REFERENCES users(id) ON DELETE RESTRICT`, append-only immutability trigger `trg_protect_ready_file_version_history`), `FileVersionEntity`, `FileVersionRecord`, `FileVersionResponse`, and `FileVersionService`. Every revision records the actual authenticated actor UUID (`actorUserId`) and never accepts client-supplied author IDs or silently substitutes the file owner.
- **Task 8 — Read-Only File Sharing:** Verified complete with `V5__file_shares.sql`, `FileAccessService`, `FileSharingService`, `FileShareController`, and 43/43 passing tests prior to Task 9 changes.

## 1. Final Permission Matrix

| Operation | `FileOperation` | Owner | `VIEW` | `EDIT` | Unrelated / Revoked |
|---|---|---|---|---|---|
| Read file metadata (`GET /api/files/{id}`) | `READ_FILE` | Yes | Yes (`folderId` hidden) | Yes (`folderId` hidden) | No (`404`) |
| Download current version (`GET /api/files/{id}/download`) | `READ_FILE` | Yes | Yes | Yes | No (`404`) |
| List version history (`GET /api/files/{id}/versions`) | `READ_FILE` | Yes | Yes | Yes | No (`404`) |
| Get version metadata (`GET /api/files/{id}/versions/{n}`) | `READ_FILE` | Yes | Yes | Yes | No (`404`) |
| Download previous versions (`GET /api/files/{id}/versions/{n}/download`) | `READ_FILE` | Yes | Yes | Yes | No (`404`) |
| Upload new file version (`POST /api/files/{id}/versions`) | `CREATE_VERSION` | Yes | No (`403`) | Yes (attributed to editor) | No (`404`) |
| Restore previous version (`POST /api/files/{id}/versions/{n}/restore`) | `RESTORE_VERSION` | Yes | No (`403`) | Yes (appends new revision attributed to editor) | No (`404`) |
| Rename file (`PATCH /api/files/{id}`) | `RENAME_FILE` | Yes | No (`403`) | No (`403`) | No (`404`) |
| Move file (`PATCH /api/files/{id}`) | `MOVE_FILE` | Yes | No (`403`) | No (`403`) | No (`404`) |
| Delete file (`DELETE /api/files/{id}`) | `DELETE_FILE` | Yes | No (`403`) | No (`403`) | No (`404`) |
| List shares (`GET /api/files/{id}/shares`) | `MANAGE_SHARING` | Yes | No (`403`) | No (`403`) | No (`404`) |
| Share file (`POST /api/files/{id}/shares`) | `MANAGE_SHARING` | Yes | No (`403`) | No (`403`) | No (`404`) |
| Modify share permission (`PATCH /api/files/{id}/shares/{shareId}`) | `MANAGE_SHARING` | Yes | No (`403`) | No (`403`) | No (`404`) |
| Revoke share (`DELETE /api/files/{id}/shares/{shareId}`) | `MANAGE_SHARING` | Yes | No (`403`) | No (`403`) | No (`404`) |
| Transfer ownership | — | Not implemented | No | No | No |

## 2. Permission Enforcement Architecture

`FileAccessService` provides a single centralized authorization boundary used by `FileService`, `FileVersionService`, and `FileSharingService`:

- Explicit predicate methods: `isOwner`, `canReadFile`, `canCreateVersion`, `canRestoreVersion`, `canManageSharing`, and `isAllowed(userId, fileId, FileOperation)`.
- Enforcement methods: `requireAccess(fileId, userId, operation)` (read path) and `requireAccessForUpdate(fileId, userId, operation)` (write path using `PESSIMISTIC_WRITE` row lock on `files`).
- `EDIT` permission grants only `READ_FILE`, `CREATE_VERSION`, and `RESTORE_VERSION`. Administrative operations (`RENAME_FILE`, `MOVE_FILE`, `DELETE_FILE`, `MANAGE_SHARING`) remain strictly owner-only.
- No frontend-only checks are relied upon; every REST controller and service entry point enforces authorization server-side using `@AuthenticationPrincipal UserPrincipal`.

## 3. Database Migrations

- `V5__file_shares.sql` (unchanged from Task 8): creates `file_shares` with `DEFAULT 'VIEW'`, `unique_file_recipient`, `valid_share_permission CHECK (permission IN ('VIEW'))`, and `trg_prevent_self_file_share`.
- [`V6__file_share_edit_permission.sql`](../../backend/src/main/resources/db/migration/V6__file_share_edit_permission.sql) (new): replaces `valid_share_permission` with `CHECK (permission IN ('VIEW', 'EDIT'))`.
- Existing `VIEW` rows are preserved untouched and are never automatically upgraded to `EDIT`. Verified by `FileVersionMigrationTest#migrationV5ToV6PreservesExistingViewSharesAndAllowsEdit`.

## 4. REST Endpoints

All endpoints require authentication; state-changing endpoints require a valid CSRF token (`X-CSRF-TOKEN`).

| Method | Route | Auth / Role | Request Body | Response |
|---|---|---|---|---|
| `POST` | `/api/files/{fileId}/shares` | Owner only | `{"email":"user@example.com"}` or `{"email":"user@example.com","permission":"EDIT"}` | `201 Created` (`FileShareResponse`); omitted `permission` defaults to `VIEW` for Task 8 compatibility |
| `GET` | `/api/files/{fileId}/shares` | Owner only | — | `200 OK` (`List<FileShareResponse>`) |
| `PATCH` | `/api/files/{fileId}/shares/{shareId}` | Owner only | `{"permission":"VIEW"}` or `{"permission":"EDIT"}` | `200 OK` (`FileShareResponse`) |
| `DELETE` | `/api/files/{fileId}/shares/{shareId}` | Owner only | — | `204 No Content` |
| `GET` | `/api/files/shared-with-me` | Authenticated user | — | `200 OK` (`List<SharedFileResponse>`) |

Invalid permission values (blank, null on `PATCH`, `"ADMIN"`, `"OWNER"`, etc.) return `400 Bad Request` with localized error code `invalid_share_permission`.

## 5. Collaborative Version Creation & Restoration

- **Version Creation (`POST /api/files/{id}/versions`):** Authorized `EDIT` recipients upload new revisions against the same logical `files(id)` using optimistic concurrency (`If-Match` strong ETag). `files.owner_id` remains the original owner throughout. Each new revision receives a fresh UUID storage key, monotonic `version_number`, SHA-256 checksum, creation timestamp, and `uploader_user_id = actorUserId`.
- **Version Restoration (`POST /api/files/{id}/versions/{versionNumber}/restore`):** Non-destructive append-only restoration. Copies the historical revision's exact bytes (verified by SHA-256) to a new UUID storage key, appends the next monotonic version number (e.g., restoring v1 after v3 creates v4), records `uploader_user_id = actorUserId`, and leaves all prior revisions immutable (enforced by PostgreSQL trigger `trg_protect_ready_file_version_history`).

## 6. Concurrency, Locking, and Revocation Policy

All file-level mutations (`reserve`, `complete`, `shareFile`, `updateSharePermission`, `revokeShare`, `delete`) acquire a `PESSIMISTIC_WRITE` row lock on `files(id)` via `FileRepository.lockReady(id)` inside short database transactions, while keeping filesystem streaming outside DB transactions:

1. **Reservation (`reserve`):** Locks `files(id)`, verifies `CREATE_VERSION`/`RESTORE_VERSION`, validates `If-Match` ETag (`412 stale_file_version`), and reserves `version_number = current + 1` as `pending` (`409 revision_in_progress` if another writer holds the next slot).
2. **Streaming:** Writes staged bytes to a unique UUID object key in private storage outside any DB transaction.
3. **Final Authorization & Commit (`complete`):** Re-acquires `PESSIMISTIC_WRITE` on `files(id)` and **re-verifies** authorization (`requireAccessForUpdate`) and current version pointer BEFORE marking the revision `ready` and advancing `files.current_version_id`.
   - **Downgrade during upload (`EDIT` → `VIEW`):** Rejected at commit with `403 forbidden`; rollback + `abort` removes the staged storage object and deletes the `pending` revision row.
   - **Revocation during upload:** Rejected at commit with `404 file_not_found`; rollback + `abort` cleans up the staged storage object and `pending` row.
   - **File deletion during upload:** Rejected at commit with `404 file_not_found`; rollback + `abort` cleans up the staged storage object so zero orphaned files remain on disk.
   - **Already-committed revisions before revocation:** Revisions committed prior to revocation remain part of the file's immutable audit history with the editor's `uploader_user_id` preserved; no subsequent writes or reads are allowed once revoked.
   - **Concurrent edits on same base version:** Serialized cleanly via `(file_id, version_number)` uniqueness (`409`) and `If-Match` ETag validation (`412`), preventing silent overwrites.

## 7. Security & Account Identity Verification

- Immutable `users(id)` foreign keys power `files.owner_id`, `file_shares.recipient_user_id`, and `file_versions.uploader_user_id`.
- Password changes increment `credential_version`, invalidating stale sessions (`401`) on their next request while preserving `EDIT` shares and historical revision authorship.
- Email and display name changes preserve ownership, sharing relationships, and immutable historical authorship.
- Cross-file `shareId` manipulation on `PATCH`/`DELETE` returns `404 file_share_not_found`.
- CSRF protection, exact-origin API CORS allowlist, no-referrer same-origin form handling, and localized HTTP error handling remain intact.

## 8. Regression & Executed Test Results

Command executed against PostgreSQL 16 via Testcontainers (`backend/.tools/apache-maven-3.9.11/bin/mvn.cmd -B -ntp clean verify`):

| Suite | Tests | Failures | Errors | Skipped | Time |
|---|---:|---:|---:|---:|---:|
| `CloudStorageIntegrationTest` | 37 | 0 | 0 | 0 | 23.61 s |
| `FileSharingIntegrationTest` | 6 | 0 | 0 | 0 | 9.584 s |
| `FileVersionMigrationTest` | 2 | 0 | 0 | 0 | 6.059 s |
| `NameValidatorAuditTest` | 2 | 0 | 0 | 0 | 0.016 s |
| **Total** | **47** | **0** | **0** | **0** | **53.097 s** |

Covered Task 9 verification scenarios:
- Full three-account permission lifecycle (`VIEW` → reject upload/restore → upgrade `EDIT` → B uploads v2 attributed to B → B blocked from rename/move/delete/re-share/PATCH/revoke → A uploads v3 attributed to A → B restores v1 as v4 attributed to B → PostgreSQL immutability trigger rejects author tampering → downgrade `VIEW` → reject upload/restore → revoke → reject download/read → C denied throughout).
- Direct `EDIT` creation, Task 8 backward-compatible default `VIEW`, and invalid permission rejection (`400`).
- Deterministic concurrency tests using `BlockingMultipartFile`: competing concurrent edits (`409`), stale ETag (`412`), downgrade-during-upload race (`403` + staged byte & pending row cleanup), revocation-during-upload race (`404` + cleanup), and file-deletion-during-upload race (`404` + cleanup).
- Password change session invalidation (`401`) with preserved `EDIT` permissions and authorship across full Spring Boot application context restart.
- Genuine Flyway V5 → V6 migration preserving existing `VIEW` rows without auto-upgrade while enabling `EDIT` and rejecting invalid values in PostgreSQL.

## 9. Files Created and Modified (Task 9 Delta)

Created:
- `backend/src/main/resources/db/migration/V6__file_share_edit_permission.sql`
- `docs/task-reports/TASK_09_SHARING_PERMISSIONS_REPORT.md`

Modified:
- `backend/src/main/java/com/cloudstorage/model/SharePermission.java`
- `backend/src/main/java/com/cloudstorage/dto/FileShareRequests.java`
- `backend/src/main/java/com/cloudstorage/repository/FileShareRepository.java`
- `backend/src/main/java/com/cloudstorage/service/FileAccessService.java`
- `backend/src/main/java/com/cloudstorage/service/FileSharingService.java`
- `backend/src/main/java/com/cloudstorage/controller/api/FileShareController.java`
- `backend/src/test/java/com/cloudstorage/FileSharingIntegrationTest.java`
- `backend/src/test/java/com/cloudstorage/FileVersionMigrationTest.java`

## 10. Remaining Limitations (Intentionally Out of Scope for Task 9)

- No sharing management browser UI (deferred to Task 10).
- No folder sharing, public/anonymous links, temporary links, group permissions, ownership transfer, or permission levels beyond `VIEW` and `EDIT`.
- No automatic sharing notification emails or unregistered user invitations.
