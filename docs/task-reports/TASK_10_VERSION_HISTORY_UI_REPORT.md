# Task 10 — File Version History Web Interface Report

**Status:** Complete (verified by Maven/Testcontainers integration tests and live headless Google Chrome verification).
**Prerequisites verified:** Tasks 7 (immutable version author tracking via `file_versions.uploader_user_id`), 8 (user-to-user `VIEW` sharing), and 9 (`VIEW`/`EDIT` sharing permissions and collaborative versioning) were verified operational before adding the browser presentation layer.

## 1. Version History Page Architecture

The browser version history interface is server-rendered with Spring MVC and Thymeleaf, reusing the existing services (`FileVersionService`, `FileAccessService`, `AuthService`, `StorageService`) and preserving all REST API endpoints and contracts.

```mermaid
flowchart LR
    Workspace["templates/workspace/index.html"] -->|"GET /files/{fileId}/versions"| Mvc["FileVersionMvcController"]
    Mvc --> VersionSvc["FileVersionService"]
    Mvc --> AuthSvc["AuthService"]
    VersionSvc --> AccessSvc["FileAccessService"]
    VersionSvc --> Repo["FileVersionRepository (paginated author join)"]
    VersionSvc --> Storage["StorageService"]
    Mvc --> Template["templates/workspace/versions.html"]
    Template --> Js["static/assets/versions.js (restore confirmation)"]
```

- All authorization, storage I/O, checksum verification, and optimistic concurrency (`If-Match` / `expectedEtag`) remain inside `FileVersionService` and `FileAccessService`.
- All responses from `FileVersionMvcController` send `Cache-Control: private, no-store` so stale permission controls are never cached.

## 2. MVC Routes

| Method | Route | Behavior |
|---|---|---|
| `GET` | `/files/{fileId}/versions?page=1` | Renders server-side `workspace/versions` with paginated newest-first history, effective permissions, and locale switcher support (`?lang=pt-BR` / `?lang=en`). |
| `POST` | `/files/{fileId}/versions` | Accepts multipart `file`, `expectedEtag`, and optional `changeMessage` with CSRF validation; delegates to `FileVersionService.upload`. Redirects on success or re-renders with localized conflict/validation error and refreshed ETag. |
| `POST` | `/files/{fileId}/versions/{versionId}/restore` | Accepts `expectedEtag` and optional `changeMessage` with CSRF validation; verifies `(fileId, versionId)` ownership of the revision and delegates to `FileVersionService.restore`. |
| `GET` | `/files/{fileId}/versions/{versionId}/download` | Streams the exact selected historical storage object as an attachment (`Content-Disposition`, `X-Content-Type-Options: nosniff`, `Cache-Control: private, no-store`). |

All existing REST API routes (`/api/files/{id}/versions`, `/api/files/{id}/versions/{n}`, `/download`, `/restore`) remain unchanged and compatible.

## 3. View Models and Templates

- [`VersionHistoryViewModel`](../../backend/src/main/java/com/cloudstorage/dto/VersionHistoryViewModel.java): immutable DTO containing `fileId`, `fileName`, owner-scoped `folderId` (`null` for non-owners), `effectiveRole`, `currentVersionNumber`, `currentEtag`, `canUploadVersion`, `canRestoreVersion`, pagination metadata (`page`, `pageSize`, `totalVersions`, `totalPages`), and newest-first `List<VersionItem>`.
- Author resolution uses a single paginated JPQL query (`FileVersionRepository.findPageWithAuthor`) joining `FileVersionEntity.uploader` (`UserEntity`) on immutable `uploader_user_id`. Displays `displayName` when set, falling back to `email`, and localized `"Autor desconhecido"` / `"Unknown author"` if unavailable. Never misattributes recipient edits to the file owner.
- [`templates/workspace/versions.html`](../../backend/src/main/resources/templates/workspace/versions.html): server-rendered Thymeleaf template reusing `styles.css` and `fragments/shared.html`. Escapes all user-supplied text (`fileName`, `authorDisplayName`, `changeMessage`) via `th:text`.
- [`static/assets/versions.js`](../../backend/src/main/resources/static/assets/versions.js): lightweight progressive enhancement attaching localized `window.confirm` prompts to restore forms without breaking native form submission when JavaScript is disabled.

## 4. Workspace Integration & Permission-Aware Controls

- [`templates/workspace/index.html`](../../backend/src/main/resources/templates/workspace/index.html) adds a server-rendered Version History link (`/files/{id}/versions`) on every file row alongside Download, Rename, Move, and Delete.
- Permission matrix enforced in both the template and backend services:

| Control | Owner | `VIEW` | `EDIT` | Unrelated / Revoked |
|---|---|---|---|---|
| Open `/files/{id}/versions` | Yes | Yes | Yes | `404` |
| Download any historical version | Yes | Yes | Yes | `404` |
| Upload new version form & POST | Yes | Hidden & `403` | Yes | `404` |
| Restore previous version form & POST | Yes | Hidden & `403` | Yes | `404` |

- Shared-file browser listing/navigation in the workspace remains a Task 13 dependency; authorized shared users can open `/files/{fileId}/versions` directly and receive permission-scoped views without leaking the owner's private `folderId`.

## 5. Upload, Download, and Restoration Behavior

- **New-version upload:** Clearly labeled `"Enviar nova versão deste arquivo"` / `"Upload new version of this file"` on the file's version page, carrying `expectedEtag` so stale concurrent submissions fail with HTTP `412` and display a localized conflict message without overwriting newer revisions.
- **Historical download:** Streams exact stored bytes for the chosen `versionId` scoped strictly to `fileId` (cross-file `versionId` manipulation returns `404`).
- **Restoration:** POST-only with CSRF protection and confirmation message clarifying that a new current revision is created while preserving all prior revisions immutably.

## 6. Browser Screenshots (Disposable Test Data)

Captured from live headless Google Chrome (`1366×900`) against the packaged Spring Boot JAR and a disposable PostgreSQL 16 container:

- English UI: [task10-version-history-en.png](assets/task10-version-history-en.png)
- Portuguese (Brazil) UI: [task10-version-history-ptbr.png](assets/task10-version-history-ptbr.png)

## 7. Automated & Browser Verification Results

- **MVC & Integration tests (`FileVersionHistoryUiIntegrationTest`):** 2/2 passed (0 failures, 0 errors, 0 skipped):
  - Three-account lifecycle (Owner A, Collaborator B `VIEW` → `EDIT` → revoked, Unrelated User C), workspace link, native multipart upload, CSRF rejection, newest-first ordering, SHA-256 verification of historical downloads, cross-file `versionId` rejection (`404`), stale ETag conflict (`412`), collaborative upload & restore attributed to B.
  - XSS escaping of untrusted filenames and author display names, 23-version pagination across pages 1 and 2, and `pt-BR`/`en` locale switching.
- **Live Headless Google Chrome verification:** Passed end-to-end against packaged JAR + disposable PostgreSQL 16 with **0 uncaught JavaScript exceptions**: login, workspace → version history navigation, Chrome file upload (v2), PT-BR/EN rendering + screenshots, SHA-256 v1 download check, `VIEW` control hiding, `EDIT` upgrade + v3 upload attributed to B + restore of v1 as v4 via confirmation dialog, C `404`, and post-revocation B `404`.
- **i18n bundle parity:** 249/249 identical keys across `messages.properties`, `messages_pt_BR.properties`, and `messages_en.properties`.
- **Root Java CLI compilation:** `DocsServer.java` and `DocsClient.java` compiled cleanly with Java 21 target.

## 8. Remaining Limitations (Out of Scope for Task 10)

- File comparison engine (Task 11) and visual diff interface (Task 12) are not implemented here.
- Full shared-files browser listing and sharing management UI are deferred to Task 13.
