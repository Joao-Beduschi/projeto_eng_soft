# Task 08 — User-to-User File Sharing Report

**Status:** Complete (verified against PostgreSQL 16 via Testcontainers).
**Repository baseline:** `38e3904` on `main` (40/40 baseline tests passing prior to changes).
**Prerequisite check (Task 7 — Version Author Tracking):** Verified in `V2__file_versions.sql`, `FileVersionEntity`, `FileVersionRecord`, `FileVersionResponse`, and `FileVersionService`. Every revision row persists an immutable `uploader_user_id UUID NOT NULL REFERENCES users(id) ON DELETE RESTRICT`, enforced as append-only on `ready` rows by `trg_protect_ready_file_version_history`.

## 1. Sharing Architecture

Read-only (`VIEW`) file sharing grants registered recipients explicit read access to an existing logical file without transferring ownership or duplicating physical storage objects.

```mermaid
flowchart LR
    API["FileShareController / FileController"] --> Sharing["FileSharingService"]
    API --> Files["FileService"]
    API --> Versions["FileVersionService"]
    Sharing --> Access["FileAccessService"]
    Files --> Access
    Versions --> Access
    Access --> FileRepo["FileRepository"]
    Access --> ShareRepo["FileShareRepository"]
    Sharing --> ShareRepo
    Sharing --> UserRepo["UserRepository"]
    FileRepo --> PG[("PostgreSQL")]
    ShareRepo --> PG
    Files --> Storage["StorageService (no extra copies)"]
```

- Sharing binds `files(id)` (immutable logical file UUID) to `users(id)` (immutable recipient account UUID).
- Physical files under `StorageService` are never copied when sharing; downloads stream directly from the existing UUID object key.
- Owner workspace listings (`GET /api/files`, `GET /api/folders/{id}/contents`) remain strictly owner-scoped. Recipients discover received files through `GET /api/files/shared-with-me`.

## 2. Database Migration

Flyway migration [`V5__file_shares.sql`](../../backend/src/main/resources/db/migration/V5__file_shares.sql) adds persistent sharing without modifying V1–V4:

- Table `file_shares`:
  - `id UUID PRIMARY KEY DEFAULT gen_random_uuid()`
  - `file_id UUID NOT NULL REFERENCES files(id) ON DELETE CASCADE`
  - `recipient_user_id UUID NOT NULL REFERENCES users(id) ON DELETE RESTRICT`
  - `permission VARCHAR(20) NOT NULL DEFAULT 'VIEW'`
  - `created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`
- Constraints & trigger:
  - `CONSTRAINT unique_file_recipient UNIQUE (file_id, recipient_user_id)` prevents duplicate shares even under concurrent requests.
  - `CONSTRAINT valid_share_permission CHECK (permission IN ('VIEW'))` restricts Task 8 shares to read-only `VIEW`.
  - `trg_prevent_self_file_share` (`BEFORE INSERT OR UPDATE`) rejects self-sharing at the database level as defense-in-depth alongside the service check.
- Indexes:
  - `idx_file_shares_file_created ON file_shares (file_id, created_at, id)` for owner-side share listing.
  - `idx_file_shares_recipient_created ON file_shares (recipient_user_id, created_at DESC, id)` for recipient-side shared-file discovery.

## 3. JPA Entities, Models, and Repositories

- `SharePermission` (`com.cloudstorage.model.SharePermission`): enum defining `VIEW`.
- `FileShareRecord` (`com.cloudstorage.model.FileShareRecord`): immutable snapshot record separating JPA entities from services/DTOs.
- `FileShareEntity` (`com.cloudstorage.repository.entity.FileShareEntity`): extends `AssignedIdEntity`, maps `file_shares` with `@Enumerated(EnumType.STRING)` (`VARCHAR(20)`), `@Generated` `createdAt`, and lazy read-only `@ManyToOne` associations to `FileEntity` and `UserEntity`.
- `FileShareRepository` (`com.cloudstorage.repository.FileShareRepository`): Spring Data JPA repository with single-query DTO projections (`listForFile`, `listSharedWithUser`), `findByFileIdAndRecipientUserId`, `deleteByIdAndFileId`, and `deleteAllForFile`.
- `FileRepository` and `FileVersionRepository`: extended with file-ID ready lookups (`findReady`, `findReadyForUpdate`, `findCurrentReady`, `listReady`, `findReady`) invoked exclusively after `FileAccessService` authorization.

## 4. Centralized Authorization Rules

`FileAccessService` centralizes all file authorization using explicit `FileOperation` checks (`READ_FILE`, `CREATE_VERSION`, `RESTORE_VERSION`, `RENAME_FILE`, `MOVE_FILE`, `DELETE_FILE`, `MANAGE_SHARING`):

- **Owner (`file.ownerId().equals(userId)`):** permitted for all operations on `ready` files.
- **Active `VIEW` recipient:** permitted only for `READ_FILE` (file metadata, current download, version history listing, single version metadata, previous version downloads). All write and sharing-management operations return `403 Forbidden` (`forbidden`).
- **Unrelated or revoked user:** returns `404 Not Found` (`file_not_found`) across all operations to prevent file-existence disclosure.
- **Private owner metadata protection:** `FileService.toResponse(file, requesterId)` masks `folderId` as `null` for non-owners so the owner's private folder structure is never leaked.

## 5. REST Endpoints

All endpoints require an authenticated session. Mutating endpoints require a valid CSRF token (`X-CSRF-TOKEN`).

| Method | Route | Auth / Role | Request | Response |
|---|---|---|---|---|
| `POST` | `/api/files/{fileId}/shares` | Owner only | `{"email":"recipient@example.com"}` | `201 Created` (`FileShareResponse`) |
| `GET` | `/api/files/{fileId}/shares` | Owner only | — | `200 OK` (`List<FileShareResponse>`) |
| `DELETE` | `/api/files/{fileId}/shares/{shareId}` | Owner only | — | `204 No Content` |
| `GET` | `/api/files/shared-with-me` | Authenticated user | — | `200 OK` (`List<SharedFileResponse>`) |

Sanitized error responses (localized in `pt-BR` and `en`):
- `400 invalid_request`: missing/malformed email.
- `400 cannot_share_with_self`: owner attempting to share with themselves.
- `403 forbidden`: shared recipient attempting owner-only operations or re-sharing.
- `404 file_not_found`: missing file or unrelated/revoked user.
- `404 share_recipient_not_found`: complete email does not match a registered account (checked only after verifying file ownership).
- `404 file_share_not_found`: `shareId` does not exist or does not belong to `{fileId}`.
- `409 file_already_shared`: duplicate share for the same `(fileId, recipientUserId)`.

## 6. File Lifecycle Behavior

- **Rename / Move:** Shares reference immutable `files(id)`. Renaming or moving updates what recipients see in `GET /api/files/{id}` and `GET /api/files/shared-with-me` without invalidating the share and without exposing the owner's destination folder or sibling files.
- **New version / Restore by owner:** Recipients immediately see the updated current version and complete retained version history.
- **Email / Display Name changes:** Relationships store immutable `users(id)` foreign keys; changing owner or recipient email/display name preserves access and reflects updated display info.
- **Revocation:** Deleting the `file_shares` row immediately blocks all subsequent metadata, download, and version requests (`404`). Already completed downloads cannot be recalled; an in-progress HTTP stream that already passed authorization before revocation finishes streaming its opened object, while any new request is rejected immediately.
- **File deletion:** `FileService.delete` acquires a `PESSIMISTIC_WRITE` lock on the file row, marks `files.status = 'deleting'` (immediately blocking all `status = 'ready'` reads), deletes associated `file_shares` in the same transaction, removes physical storage keys and `file_versions`, and deletes the `files` row (`ON DELETE CASCADE` also guarantees zero orphaned rows at the database level). `FileReconciliationService` also cleans up any shares for reconciled non-ready files.

## 7. Security and Concurrency Verification

- **Row locking & transactional boundaries:** `shareFile`, `revokeShare`, and `delete` acquire `PESSIMISTIC_WRITE` on the target `files` row (`lockReady`), serializing sharing mutations and file deletion on the same logical file.
- **Concurrent duplicate share protection:** Two concurrent share requests for the same recipient serialize cleanly and are further backed by PostgreSQL `unique_file_recipient`, producing one `201` and one `409 file_already_shared` with exactly one persisted row.
- **No public user directory:** Recipient lookup occurs only after verifying the requester owns `{fileId}` and requires an exact normalized email address.
- **Share/File ID manipulation:** `revokeShare` scopes deletion to `WHERE id = :shareId AND file_id = :fileId`; manipulating a share ID from another file returns `404` and leaves the target share untouched.
- **CSRF / CORS / Auth:** Preserved unchanged in `SecurityConfig`.

## 8. Executed Test Results

Command executed against PostgreSQL 16 via Testcontainers (`backend/.tools/apache-maven-3.9.11/bin/mvn.cmd -B -ntp test`):

| Suite | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| `CloudStorageIntegrationTest` | 37 | 0 | 0 | 0 |
| `FileSharingIntegrationTest` | 3 | 0 | 0 | 0 |
| `FileVersionMigrationTest` | 1 | 0 | 0 | 0 |
| `NameValidatorAuditTest` | 2 | 0 | 0 | 0 |
| **Total** | **43** | **0** | **0** | **0** |

Verified scenarios in `FileSharingIntegrationTest`:
- Three-account isolation (Owner A, Recipient B, Unrelated User C) across metadata, downloads, version history, historical version downloads, and share management.
- Exact SHA-256 byte preservation with zero extra physical storage copies.
- PostgreSQL row assertions (`file_shares`, `files.owner_id`, self-share DB trigger, zero orphans after file delete).
- Blocking of rename, move, delete, version upload, version restore, re-share, share listing, and revocation by `VIEW` recipient (`403`).
- Concurrent duplicate share creation behind `CyclicBarrier` (one winner, one `409`, one DB row).
- Cross-file `shareId` manipulation rejection (`404`).
- Rename/move/email-change lifecycle preservation without folder/sibling leakage.
- Persistence across full Spring Boot application context restart against the same PostgreSQL instance and storage directory.

## 9. Files Created and Modified

Created:
- `backend/src/main/resources/db/migration/V5__file_shares.sql`
- `backend/src/main/java/com/cloudstorage/model/SharePermission.java`
- `backend/src/main/java/com/cloudstorage/model/FileShareRecord.java`
- `backend/src/main/java/com/cloudstorage/repository/entity/FileShareEntity.java`
- `backend/src/main/java/com/cloudstorage/repository/FileShareRepository.java`
- `backend/src/main/java/com/cloudstorage/dto/FileShareRequests.java`
- `backend/src/main/java/com/cloudstorage/dto/FileShareResponse.java`
- `backend/src/main/java/com/cloudstorage/dto/SharedFileResponse.java`
- `backend/src/main/java/com/cloudstorage/service/FileAccessService.java`
- `backend/src/main/java/com/cloudstorage/service/FileSharingService.java`
- `backend/src/main/java/com/cloudstorage/controller/api/FileShareController.java`
- `backend/src/test/java/com/cloudstorage/FileSharingIntegrationTest.java`
- `docs/task-reports/TASK_08_FILE_SHARING_REPORT.md`

Modified:
- `backend/src/main/java/com/cloudstorage/repository/entity/UserEntity.java`
- `backend/src/main/java/com/cloudstorage/repository/FileRepository.java`
- `backend/src/main/java/com/cloudstorage/repository/FileVersionRepository.java`
- `backend/src/main/java/com/cloudstorage/service/FileService.java`
- `backend/src/main/java/com/cloudstorage/service/FileVersionService.java`
- `backend/src/main/java/com/cloudstorage/service/FileReconciliationService.java`
- `backend/src/main/resources/messages.properties`
- `backend/src/main/resources/messages_pt_BR.properties`
- `backend/src/main/resources/messages_en.properties`
- `backend/src/test/java/com/cloudstorage/CloudStorageIntegrationTest.java`

## 10. Remaining Limitations (Intentionally Out of Scope for Task 8)

- Only `VIEW` permission is enabled in Task 8 (`EDIT` permission and collaborative versioning are delivered in Task 9).
- No sharing management UI, folder sharing, public/anonymous links, temporary links, group permissions, ownership transfer, unregistered invitations, or automatic sharing notification emails.
- In-flight HTTP downloads that began prior to revocation complete streaming the already-opened storage handle; all subsequent requests are rejected immediately.
