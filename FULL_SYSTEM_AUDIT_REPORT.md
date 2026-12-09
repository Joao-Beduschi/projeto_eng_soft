# Full system audit

**Follow-up on November 27, 2026.** F-07 and F-01 were fixed after the audit. The original results below describe the audited revision. See the [remediation results](#11-remediation-results).

**Audited revision** `a4e85ce060075aa2aa07198322f67909a4487dd9` on `main`. The working tree and index were clean at the start. Production sources, migrations, build configuration, secrets, and primary documentation were left untouched. The audit adds test coverage and this report.

## 1. Executive summary

Tasks 01–05 passed their core checks. Tasks 06 and 07 have working backend flows but fail native form submission in Chrome. The audit independently verified the fresh schema and a populated V3-to-V4 upgrade, server-rendered HTML, file integrity through both clients, and the account lifecycle using isolated SMTP. A live application restart preserved the account, display name, folder, file bytes, revision history, and consumed reset state. Isolation checks involving three accounts rejected cross-owner requests.

The committed baseline passed **28 of 28** tests. The expanded run executed **34 tests, with 32 passed and two failed**, zero errors, and zero skips. Two tests retain four failed assertions. Native recovery and profile forms return HTTP 403 with valid CSRF in Chrome. A nonexistent static asset and a request with unsupported media type both return HTTP 500.

The native-form rejection is a confirmed **HIGH** workflow defect. Startup reconciliation poses a separate conditional data-integrity risk when instances overlap or a stale upload is still active. Public deployment, external SMTP, and dependency vulnerability status remain unverified.

**Task 08 decision.** Hold Task 08. Correct the browser blocker and re-verify Tasks 06 and 07 through native forms before treating the audit as a green gate. The client-error status defects also remain in the suite. The audit does not close Tasks 08 or 09.

## 2. Context and environment

| Item | Evidence |
|---|---|
| Milestones | `f3de2d1` MVC, `210b275` Thymeleaf, `c58ee3c` JPA, `f42d98b` DI, `9f2391e` i18n, `0d58287` recovery, `a4e85ce` profile. `e9b7b3e` introduced revision history. |
| Toolchain | OpenJDK 21.0.13.1, Maven 3.10.0, Spring Boot 4.1.2, Docker 29.8.0, PostgreSQL 16 family, Google Chrome 158.0.8127.88, Linux x86-64. |
| Execution | Maven `clean verify` on committed baseline, then `test` with audit additions. Testcontainers used PostgreSQL 16. Local packaged-JAR checks used a separate PostgreSQL 16 cluster, private filesystem, and loopback SMTP. |
| Runtime evidence | JAR tested across genuine V3 schema and current V4. Browser automation used Chrome DevTools Protocol. REST checks asserted statuses, JSON, storage state, and exact bytes. Java programs were compiled with `javac` and the interactive client was executed. |
| Academic provenance | The original PDF, root README, AGENTS instructions, and CLI prompt pack were absent from the checkout and named paths examined in local Git history. RF/RNF wording below is the repository's summary of the PDF. The professor's correction scope was supplied in the task context. |
| Dependency audit | The build resolved the dependencies it needed. No Trivy, Grype, or OSV scanner was available. No advisory database scan was executed, so dependency CVE status is unverified. |

Project evidence came from the [backend README](backend/README.md), [context](CLOUD_STORAGE_PROJECT_CONTEXT.md), [backend specification](cloud_storage_backend_requirements_java_sql.md), current code, and actual test executions. The context includes historical TCP/WebSocket material. The backend specification has historical proposals and is less authoritative than the current Flyway and API sources.

## 3. Actual architecture

```mermaid
flowchart LR
  Browser --> MVC["Home, recovery and profile MVC controllers"]
  MVC --> Views["Thymeleaf views and Spring Model"]
  Views --> JS["Browser JavaScript"]
  JS --> API["Auth, file and folder REST controllers"]
  CLI["DocsClient"] --> API
  Security["SecurityFilterChain, HTTP sessions, CSRF and credential version"] --> MVC
  Security --> API
  MVC --> Services["Account, folder, file and session services"]
  API --> Services
  Services --> Jpa["Spring Data JPA"]
  Jpa --> Hibernate --> Pg[("PostgreSQL")]
  Flyway --> Pg
  Services --> Storage["StorageService"]
  Storage --> Objects[("Private UUID-addressed files")]
  MVC --> Account["Password recovery and profile services"]
  Account --> Jpa
  Account --> Mail["Bounded executor and AccountMail"]
  Mail --> SMTP["SMTP"]
  Startup["Startup reconciliation"] --> Jpa
  Startup --> Storage
```

- [MVC controllers](backend/src/main/java/com/cloudstorage/controller/mvc) build view models and delegate account or storage operations. The [REST controllers](backend/src/main/java/com/cloudstorage/controller/api) share those services and stream downloads through service-provided responses. No controller directly queries SQL or resolves private disk paths. Profile confirmation stages a digest and an opaque identifier in the authenticated HTTP session.
- [Templates](backend/src/main/resources/templates) contain `index.html`, recovery and reset pages, and profile and email confirmation. The old static index is absent. The legacy URL is an MVC redirect. Server-rendered sign-in and registration forms, folder rows, breadcrumbs, and download links are present. Chrome verified file rows and navigation with JavaScript disabled. Recovery and profile forms are server-rendered but fail on native submission, as described in F-07. Drag-and-drop, search, and file/folder mutation dialogs remain JavaScript enhancements. Revision operations are REST-only.
- [Persistence](backend/src/main/java/com/cloudstorage/repository) maps users, folders, files, revisions, recovery tokens and email-change tokens. Production contains no direct `JdbcTemplate`, `NamedParameterJdbcTemplate`, `DriverManager`, `PreparedStatement`, or `ResultSet` domain path. Test fixture setup and the migration assertions use JDBC deliberately. The native folder CTE implements a recursive graph check. Other queries use repositories, parameterized JPQL/HQL and projections. Hibernate runs with schema validation and Open Session in View disabled.
- [Migrations](backend/src/main/resources/db/migration) are ordered V1–V4. V1 provides owner-aware foreign keys and case-insensitive email uniqueness. V2 adds revision backfill, current pointer, and ready-history trigger. V3 adds reset hashes and credential state. V4 adds nullable display names and email verification hashes. Flyway validation ran on startup; no checksum mismatch occurred in the tested schemas.
- [Dependency injection](backend/src/main/java/com/cloudstorage/CloudStorageApplication.java) uses root package discovery, explicit injected constructors, and bean method parameters. Spring Data creates repository proxies. Security builds its credential-version filter directly when assembling the chain, using injected dependencies. No unresolved cycle or ambiguous bean occurred. Test fixture field injection is intentional.
- [Locale configuration](backend/src/main/java/com/cloudstorage/config/LocaleConfig.java) combines an allowlisted locale cookie, supported browser preferences, and Portuguese fallback. The locale interceptor restricts changes to known browser routes. The same Spring bundles drive server text, escaped JS message data, and mail.
- [Credential changes](backend/src/main/java/com/cloudstorage/service/AccountCredentials.java) use a user row lock, a credential version and invalidation of both token types. The version filter checks authenticated requests against the database. Hashing and token consumption commit in one transaction. SMTP runs after commit. The tested policy revokes stale sessions on their next request.
- [File storage](backend/src/main/java/com/cloudstorage/service/StorageService.java) streams through a 64 KiB buffer, hashes writes, and keeps bytes outside web resources. The servlet multipart stage can spool before service streaming. Files move through pending, ready, and deleting states, with separate database and disk operations. Database constraints and the revision trigger support the service checks. No runtime lazy-initialization or cascading-delete failure surfaced in the audited paths.

## 4. Findings

### F-07 — Native profile and recovery forms are rejected in Chrome

| Field | Evidence |
|---|---|
| Severity and confidence | **HIGH**, reproduced in headless Chrome and by an HTTP regression carrying the browser's observed form headers. |
| Affected functionality | Native profile updates and password recovery. Other native POSTs served by the same controllers have the same response header and are at risk. |
| Source | `UserProfileController.privacyHeaders` lines 49–53, `PasswordRecoveryController.preventLinkLeakage` lines 36–40, and `SecurityConfig` lines 75–77 and 112–114. [Profile](backend/src/main/java/com/cloudstorage/controller/mvc/UserProfileController.java#L49), [recovery](backend/src/main/java/com/cloudstorage/controller/mvc/PasswordRecoveryController.java#L36), [CORS](backend/src/main/java/com/cloudstorage/security/SecurityConfig.java#L99) |
| Observed and expected | Opening the profile returns 200 and renders a valid CSRF field. Chrome's native form navigation from the `no-referrer` page sends `Origin: null` and receives 403 instead of saving the name. The recovery submission does the same. Both response bodies said `Invalid CORS request`. Valid same-origin native forms should complete and redirect. |
| Reproduction and evidence | In isolated Chrome, sign in, open **My profile**, and submit a valid name. From the recovery page, submit a validly formatted disposable email. CDP recorded the CSRF field's presence, browser Origin and status without recording its value. The retained `auditNativeNoReferrerFormsAcceptValidCsrfSubmissions` checks both expected redirects. The origin-less HTTP lifecycle passed, explaining the discrepancy with prior coverage. |
| Root cause and impact | The pages set `Referrer-Policy: no-referrer`. Chrome suppresses the form POST's origin. The CORS source applies to all routes and rejects this origin before CSRF can validate the submission. Users can see the pages but cannot use the affected native workflows in the tested browser. |
| Recommended correction | Keep token referrer protection and CSRF. Scope cross-origin API handling to the routes that need it, with appropriate same-site form protection and explicit cross-origin rejection. Verify Chrome profile, recovery, reset and email confirmation, and include cross-site and CSRF negative checks. |

### F-01 — Client errors return HTTP 500

| Field | Evidence |
|---|---|
| Severity and confidence | **MEDIUM**, confirmed independently by HTTP and the expanded test. |
| Affected functionality | Missing static resources and unsupported client request formats. |
| Source | `GlobalExceptionHandler.handleUnexpected`, lines 83–87. The specific handlers stop short of Spring's resource and media-type exceptions. [Source](backend/src/main/java/com/cloudstorage/exception/GlobalExceptionHandler.java#L83) |
| Observed and expected | A normal request for a nonexistent CSS asset returns 500 instead of 404. Chrome also requested the absent favicon and received the same 500. An authenticated folder creation request with a valid CSRF token and unsupported media type returns 500 instead of 415. |
| Reproduction and evidence | Run `CloudStorageIntegrationTest#auditExpectedClientErrorsDoNotBecomeInternalErrors` against disposable Testcontainers PostgreSQL. It retains both expected-status assertions. The JAR smoke observed the same statuses. Logs identified `NoResourceFoundException` and `HttpMediaTypeNotSupportedException`. |
| Root cause and impact | The generic advice catches framework exceptions and treats them as internal failures. Consumers cannot distinguish client errors from outages, and ordinary requests generate server stack traces. |
| Recommended correction | Preserve the framework status for those exceptions with the existing localized error envelope where appropriate. Re-run the retained regression test. |

### F-02 — Reconciliation can race live storage writes

| Field | Evidence |
|---|---|
| Severity and confidence | **HIGH if instances overlap**, static concern with high confidence in the ordering and unverified runtime impact. |
| Affected functionality | Startup reconciliation, pending uploads, revision writes, and shared storage. |
| Source | `FileReconciliationService.run`, lines 35–77, and `FileService.upload`, lines 77–95. [Reconciliation](backend/src/main/java/com/cloudstorage/service/FileReconciliationService.java#L35), [upload lifecycle](backend/src/main/java/com/cloudstorage/service/FileService.java#L77) |
| Observed and expected | Source reads a snapshot of referenced keys before scanning objects and deletes stale pending objects without rechecking their state at deletion time. Cleanup should retain objects acquired by a live writer. |
| Reproduction and evidence | Static ordering review only. Single-instance interrupted-row recovery and sequential restart passed. No live-overlap fault injection was executed. |
| Root cause and impact | Startup cleanup has no exclusive startup/storage lock and no coordinated revalidation. If a writer becomes active between checks, cleanup could remove valid bytes. Deployment procedure and exact overlap determine reachability. |
| Recommended correction | Coordinate reconciliation and writers with a cross-process lock or revalidate ownership/state immediately before deletion under a suitable database lock. Add deterministic overlap coverage in isolated storage. |

### F-03 — Java client writes directly to the chosen download path

| Field | Evidence |
|---|---|
| Severity and confidence | **MEDIUM**, static concern. |
| Affected functionality | Client-side interrupted download, especially when replacing a local file. |
| Source | `DocsClient.downloadFile`, around lines 327–346. [Source](DocsClient.java#L327) |
| Observed and expected | The response is copied into its final destination with replacement enabled. A failed transfer should preserve a prior complete local file and leave no misleading final result. |
| Reproduction and evidence | Successful byte checks passed. The direct write is source-verified. An interrupted client download was not injected. |
| Root cause and impact | No staging file and atomic publish on successful completion. An interruption could leave a partial file at the chosen destination. |
| Recommended correction | Stage the download beside the destination and replace only after completion and available integrity checks. |

### F-04 — Folder navigation and dialogs scale with hierarchy size

| Field | Evidence |
|---|---|
| Severity and confidence | **INFORMATIONAL**, source-confirmed query patterns. Production impact unmeasured. |
| Affected functionality | Deep breadcrumbs and folder destination dialogs. |
| Source | `HomeController.workspace`, lines 118–122. `getAllFolders` in `app.js`, lines 163–175, called by create/move dialogs. [Controller](backend/src/main/java/com/cloudstorage/controller/mvc/HomeController.java#L118), [JS](backend/src/main/resources/static/assets/app.js#L163) |
| Observed and expected | Breadcrumb assembly queries each ancestor. The dialog recursively awaits one list request per folder. A large workspace should avoid serial application round trips proportional to its entire tree. |
| Reproduction and evidence | Source walk and small nested-folder timings. No large-tree benchmark or statement-count instrumentation. |
| Root cause and impact | Recursive traversal in presentation paths. At larger depths or remote latency this can dominate rendering/dialog latency. |
| Recommended correction | Measure statement/request counts under a representative tree. If material, fetch ancestors in one service query and load move destinations on demand. |

### F-05 — Production exposure depends on external controls

| Field | Evidence |
|---|---|
| Severity and confidence | **INFORMATIONAL**, source-confirmed local defaults and unverified deployment. |
| Affected functionality | Origin trust, secure cookies, access logs, and high-frequency auth. |
| Source | `application.properties` lines 3–8 and `SecurityConfig.securityFilterChain` lines 67–97. `AccountMail.link` builds from configured URI. [Configuration](backend/src/main/resources/application.properties#L3), [security](backend/src/main/java/com/cloudstorage/security/SecurityConfig.java#L67) |
| Observed and expected | The local cookie default is non-Secure and the proxy configuration honors forwarded headers. Recovery/profile have targeted limits. A public origin requires restrictive proxy handling, HTTPS/Secure cookies, and controls appropriate to the deployment. |
| Reproduction and evidence | Configuration review. The audit ran on loopback. No external CORS, proxy, or abuse testing was performed. |
| Root cause and impact | Safety of these settings depends on a deployment boundary. The audit provides no public-exposure assurance. |
| Recommended correction | Verify TLS, trusted proxy boundaries, cookie flags, query redaction, and ingress rate limits as part of deployment. |

### F-06 — Documentation contains stale current-state claims

| Field | Evidence |
|---|---|
| Severity and confidence | **LOW**, confirmed. |
| Affected functionality | Project handoff and operational instructions. |
| Source | Project context sections 5.5 and 6 at lines 281 and 319, and the original backend requirements AUTH table at lines 254–257. [Context](CLOUD_STORAGE_PROJECT_CONTEXT.md#L281), [requirements](cloud_storage_backend_requirements_java_sql.md#L254) |
| Observed and expected | Current-entrypoint prose still claims the CLI and backend suite were never exercised. Some original scope tables describe now-implemented account functions as optional. Historical snapshots should remain dated, and current sections should reflect observed behavior. |
| Reproduction and evidence | Compare those sections to the README verification record and this audit's executed results. |
| Root cause and impact | Prior edits added modern status sections while leaving obsolete current-tense claims in older sections. Future reviewers can misread the historical baseline as live behavior. |
| Recommended correction | Correct current-tense statements, label original scope tables explicitly, and link to the current JPA/V4, SMTP, profile, and audit sections. Keep TCP examples and historical results as historical evidence. |

## 5. Consolidated test results

| ID | Area and scenario | Expected | Observed | Status | Evidence |
|---|---|---|---|---|---|
| B01 | Committed Maven baseline | Existing suite green | 28 passed, 0 failed/errors/skipped, 26.313 s Maven total | PASS | `clean verify`, integration and V1 backfill classes |
| A01 | Expanded Maven suite | Client errors preserve statuses and native forms submit | 32 passed, 2 failed, 0 errors/skipped across 34 tests, 28.466 s Maven total | FAIL | F-01 and F-07 retained regression tests |
| A02 | Filename unit tests | Normalize NFC and reject separators, controls, byte overflow | Both passed | PASS | `NameValidatorAuditTest` |
| A03 | SMTP rejects a recovery message | Generic confirmation, no credential change | Local SMTP rejected the send; existing credentials still worked | PASS | `auditRejectedSmtpDeliveryPreservesCredentialsAndGenericConfirmation` |
| A04 | Password recovery versus authenticated password change | One winner, no stale session or unused reset | Passed with one credential version increment | PASS | `auditRecoveryAndAuthenticatedPasswordChangeSerializeOnTheSameAccount` |
| DB01 | Fresh Flyway schema | V1–V4, Hibernate validation | JPA context started on PostgreSQL 16 | PASS | `CloudStorageIntegrationTest` and startup logs |
| DB02 | Populated V3 to V4 and earlier backfill | Retain user, folder, file, revision and bytes | Earlier JAR provisioned records; current JAR opened same DB/disk. V1 fixture backfilled on an independent test DB. | PASS | `FileVersionMigrationTest`, actual Java client and Chrome |
| AC01 | Registration, login, logout, fixation, CSRF | Valid login changes pre-auth session ID; invalid account/credentials denied | Duplicate case rejected, invalid email rejected, session ID changed, logout invalidated | PASS | HTTP lifecycle, existing auth tests |
| AC02 | Recovery, replay, expiry, other tokens, other sessions | Atomic consume, scoped revocation | Local SMTP, invalid/expired/reused handling, contention, unrelated session retained | PASS | `recoveryUsesRealSmtpPreservesDataAndRevokesOnlyTheOwnersSessions` and `expiredTokensArePurgedAndConcurrentRedemptionsHaveOnlyOneWinner` |
| AC03 | Display name, email and password profile changes | Owner-only, localized and preserving data | Unicode, escaping, invalid inputs, SMTP, race and ownership assertions passed | PASS | Three existing profile workflow tests and `concurrentClaimsAndCredentialChangesHaveOnlyOneWinner` |
| AC04 | Full account lifecycle via HTTP client and CLI | Profile, email verification, password change, recovery, same UUID and file | Both localized mail purposes completed through actual MVC form requests from the HTTP harness. New credentials worked in Java and REST. | PASS | Packaged JAR loopback lifecycle |
| AC05 | Native Chrome profile and recovery forms | Valid form data accepted with CSRF | Chrome sent a null Origin from the no-referrer pages. The POSTs returned 403. | FAIL | CDP and F-07 regression |
| WEB01 | Desktop Chrome and mobile sign-in viewport | Working pages and interactions | Chrome exercised account entry/exit, navigation, search, upload/download, create/rename/move/delete, 390 × 844 sign-in fit, no uncaught JS exceptions. Favicon fetched by Chrome returned 500 (F-01) | PASS | CDP on isolated JAR |
| WEB02 | No JavaScript | Server-rendered file rows and links | File listing and breadcrumb navigation remained usable. Authentication pages expose native forms; F-07 affects native profile and recovery submissions. | PASS | Chrome pages plus real HTTP form workflow |
| WEB03 | Localization and accessibility rendering | Locale persists and strings resolve | Chrome switched PT/EN at login and nested folder. Dialog/validation, profile/date/size, localized API errors, and SMTP passed. All 205 keys and numbered placeholder indexes matched across the UTF-8 bundles. Literal template references resolved. | PASS | Chrome and HTTP suite |
| FS01 | Eight representative files | Source, metadata, disk and download SHA-256 match | TXT, PDF, PNG, ZIP, DOCX, zero-byte, random binary and 8 MiB fixtures matched. Unicode metadata and attachment/nosniff verified. | PASS | HTTP + SQL + filesystem |
| FS02 | Filesystem lifecycle and rejected writes | Keep ready rows valid | Interrupted upload and revision cleanup, startup reconciliation, path validation, same-name concurrent upload and whole-file deletion passed | PASS | Existing integration tests and audit filename tests |
| FS03 | Live restart | Persistent state and same bytes | Profile, nested file, four revisions and consumed recovery state survived process restart | PASS | Second packaged-JAR start with the same isolated resources |
| V01 | Revisions and restore | Immutable previous bytes and correct current pointer | v1 → v2 → v3 → restored v4, ETag and history tests passed | PASS | Baseline HTTP/service tests and integrated REST sequence |
| ISO01 | Three-account resource separation | Cross-owner reads/writes denied | B/C denied metadata, attachment, rename, delete, private page, prior-version download and restore. Foreign-folder movement and cycle rejected. | PASS | HTTP and repository checks |
| CLI01 | Java commands and cross-interface data | Shared identities and exact bytes | Both entrypoints compiled. Launcher detected running instance. CLI login, listing, folder create, upload/download, rename, move, delete, logout passed. CLI-written metadata appeared in SSR. A separate Chrome-to-Java check downloaded a browser-uploaded file byte for byte. | PASS | Actual `DocsClient` subprocesses and MVC responses |
| ERR01 | Other infrastructure disruptions | Predictable failures and recovery | SMTP rejection and interrupted input tested. Database outage, disk-write failure, symlink sentinel, and interrupted output were not independently injected. | PARTIAL | A03 and FS02 |
| C01 | Additional concurrency | Consistent rows and bytes | Concurrent uploads, revision reservation, reset redemption, email uniqueness, password/password and reset/password covered. Delete/download, opposed folder moves, and login during an update were not deliberately synchronized. | PARTIAL | Baseline and A04 |
| SEC01 | Deployment and independent dependency review | Verified externally configured controls | Secure-public cookie/proxy behavior, dependency CVE database scan, and external SMTP unverified | BLOCKED | No deployed test target or dependency scanner |
| SEC02 | Further defensive scenarios | Detailed behavior measured | Session timeout waiting, negative CORS matrix, timing-enumeration sampling, SSL certificate behavior, and oversized multipart boundary not independently exercised | NOT TESTED | Source or smaller functional substitutes only |
| PERF01 | Prototype navigation target <3 s | Below threshold excluding transfers | All sampled operations <100 ms | PASS | Timing table below |

The baseline has 27 integrated workflows plus one migration test. It already inspects downloaded bytes, storage state, SQL constraints, token-purpose separation and account identity, and exercises the existing local SMTP fixture. The integrated class combines a real HTTP server, MockMvc for selected rendering checks, and service calls for precise race/failure cases. Several assertions still use HTML/JSON substrings and do not verify the complete response schema. No JaCoCo plugin was configured, so coverage was assessed qualitatively. The audit adds real HTTP error cases, a real SMTP rejection, a cross-credential race, and focused input unit tests.

### Cross-feature credential lifecycle

| Scenario | Executed evidence | Result |
|---|---|---|
| A. Reset token then profile password change | The profile password test seeds an outstanding reset token and verifies it becomes invalid, using actual PostgreSQL and HTTP for the profile action. | PASS |
| B. Email token then recovery | The real-SMTP recovery test seeds a pending email token and checks no unused email change token remains for the account after reset. | PASS |
| C. Reset token then email confirmation | The email-change integration test uses a real SMTP email link and verifies an existing reset token becomes invalid. | PASS |
| D. Multiple sessions then credential change | Integration tests exercised multiple independent HTTP cookie jars and an unrelated account. Java CLI authenticated again after credential changes. A simultaneously open CLI session was not independently observed during revocation. | PARTIAL |
| E. Multiple reset tokens then consume one | Local SMTP issued the selected token and an additional valid token was seeded. Recovery made the second unusable. | PASS |
| F. Two users claim the same address | Concurrent claims released behind a latch. One effective owner at completion. | PASS |
| G. Reset and profile password change race | New audit test released both workers together, checked exactly one version increment, verified the winner, and rejected both the loser and the prior session. Login concurrent with the change was not separately synchronized. | PASS for the race |

## 6. REST endpoint inventory

All paths below are under `/api`. **Private** means session authentication plus owner scope where applicable. All listed POST/PATCH/DELETE routes require CSRF, including public registration and sign-in. Results combine the baseline and packaged audit run. The successful contract is intact. Invalid media types have the F-01 exception.

| Method | Path | Auth | Expected and observed |
|---|---|---|---|
| GET | `/auth/csrf` | Public | 200, header/parameter/token JSON. |
| POST | `/auth/register` | Public | 201 account DTO, invalid 400, duplicate 409. |
| POST | `/auth/login` | Public | 200 account DTO, incorrect credentials 401. |
| POST | `/auth/logout` | Private | 204, prior session rejected. |
| GET | `/users/me` | Private | 200 account DTO with immutable ID and updated email. |
| POST | `/files` | Private | 201 multipart metadata and independent byte checksum. |
| GET | `/files` | Private | 200 root or scoped listing. |
| GET | `/files/{id}` | Private | 200 metadata, foreign or missing 404. |
| GET | `/files/{id}/download` | Private | 200 streamed attachment; cross-owner 404. |
| PATCH | `/files/{id}` | Private | 200 rename/move with explicit null root; unauthorized 404. |
| DELETE | `/files/{id}` | Private | 204 removes logical item and revisions; foreign 404. |
| GET | `/files/{id}/versions` | Private | 200 ordered history and ETag. |
| POST | `/files/{id}/versions` | Private | 201 multipart revision; existing policy handles missing/stale ETag and concurrent reservation. |
| GET | `/files/{id}/versions/{n}` | Private | 200 revision metadata. |
| GET | `/files/{id}/versions/{n}/download` | Private | 200 streamed historical bytes, foreign 404. |
| POST | `/files/{id}/versions/{n}/restore` | Private | 201 appends revision; foreign 404. |
| POST | `/folders` | Private | 201 JSON folder DTO; wrong media currently 500 instead of 415. |
| GET | `/folders` | Private | 200 owner-filtered children. |
| GET | `/folders/{id}` | Private | 200 metadata. |
| GET | `/folders/{id}/contents` | Private | 200 folders/files; owner check. |
| PATCH | `/folders/{id}` | Private | 200 valid rename/move; cycle 409. |
| DELETE | `/folders/{id}` | Private | 204 empty; 409 nonempty; 404 foreign. |

Account recovery and profile edits expose MVC routes only. Localized human text does not change the status or stable code in the tested ordinary error responses. Current file downloads use Content-Disposition, length and nosniff with inferred MIME where available. Revision downloads use octet-stream. The CLI accepts binary and JSON error response types through the existing download request.

## 7. Performance and resource usage

Intel Core i7-13620H Linux host on loopback. Sequential requests with connection reuse where applicable, one active benchmark client, a two-level test hierarchy, eight files in the benchmark folder, an 8 MiB largest fixture, plus the browser and migration fixtures. Measurements are client wall time after application warm-up. Login included CSRF retrieval in a fresh session. Transfer time is excluded from the navigation table.

| Operation | Samples | Median | Maximum |
|---|---:|---:|---:|
| Root API listing | 12 | 6.0 ms | 12.3 ms |
| Nested MVC folder | 12 | 21.5 ms | 28.9 ms |
| Profile | 12 | 8.2 ms | 26.8 ms |
| File metadata | 12 | 8.6 ms | 12.8 ms |
| Login and CSRF | 6 | 86.9 ms | 90.2 ms |

Packaged V4 became HTTP-responsive in 6.659 s after the V3 switch and 7.243 s after restart. Java RSS sampled after the combined workflow was 495680 KiB. This is a point-in-time process measurement, including JVM/native memory, and does not measure heap peaks or capacity. Authentication adds a credential-version lookup on authenticated requests. Folder choice currently walks the tree sequentially, and list responses are unpaginated. Mail is bounded and old token rows are purged. In-memory sessions expire without surviving restart. No production throughput, saturation limit, or resource ceiling was measured.

## 8. Academic corrections compliance

| Requirement | Expected implementation | Source evidence | Executed test evidence | Status | Finding |
|---|---|---|---|---|---|
| 01 MVC | MVC page handlers, shared services, separate REST path | Controllers, services and repositories diagram | MockMvc and live SSR plus API/CLI | PASS | F-01 affects error dispatch. F-04 concerns presentation-side queries. |
| 02 Thymeleaf | Real MVC views, data and forms | Five templates, starter, model attributes, no static index | Chrome, JS-disabled listing/navigation, live forms | PASS | Workspace mutations use client enhancements. |
| 03 JPA | Mapped entities, Spring Data and Flyway | Six entities, V1–V4, validation and OSIV disabled | Fresh and populated starts, schema constraints, rollback and revision assertions | PASS | F-02 concerns startup coordination under overlap. |
| 04 DI | Container wiring and explicit constructors | Root scanning, bean factories and repository proxies | Full Spring context, re-run with actual SMTP and JPA | PASS | No runtime bean ambiguity or cycle observed. |
| 05 i18n | PT-BR and EN, shared localized messages | Message bundles, locale resolver, Thymeleaf, JS data, mail | Chrome switching, HTTP locale tests, SMTP | PASS | Java client prompts remain English by documented boundary. |
| 06 Recovery | Browser request and reset, SMTP, expiring token, session revocation | Recovery MVC/service/repo, V3, credential version | Local SMTP and real HTTP lifecycle passed. Native Chrome recovery submission failed. | FAIL | F-07. External SMTP and repeated timing characterization unverified. |
| 07 Profile | Browser name, verified email and password updates | Profile controller/service, V4, confirmation model | HTTP lifecycle, local SMTP, ownership and Java login passed. Native Chrome profile submission failed. | FAIL | F-07. External SMTP remains unverified. |
| 08 and 09 | Deferred dedicated corrections | Existing auth and template structure | Regression checks only | NOT APPLICABLE | Audit left the assigned corrections untouched. |

## 9. Original RF/RNF traceability

The original PDF wasn't available. Scope and wording are drawn from the repository's [RF/RNF summary](CLOUD_STORAGE_PROJECT_CONTEXT.md#L150). Same-account access from browser and Java client was verified over one loopback host. Separate physical computers and LAN routing were not exercised. Independent accounts are intentionally isolated. There is no implemented sharing workflow to grant access across accounts. If the original acceptance scenario requires independent users to see the same file, that requirement remains unresolved.

| ID | Expected behavior from recovered summary | Evidence | Status |
|---|---|---|---|
| RF001 | Select an existing local file | Chrome input and CLI path | PASS |
| RF002 | Upload the selected file | HTTP multipart, Chrome and CLI | PASS |
| RF003 | Store file for access from another computer | Persistent same-account cross-client flow and restart; no physical second host | PARTIAL |
| RF004 | Inform the user when upload succeeds | Browser rendering/notice path and CLI completion | PASS |
| RF005 | Inform the user on upload failure | Interrupted input and validation produce errors; visual failure matrix incomplete | PARTIAL |
| RF006 | Show server-side file listing | SSR and REST list, CLI display | PASS |
| RF007 | Show filename in listing | SSR, REST metadata, exact Unicode fixture | PASS |
| RF008 | Same list from different computers | Same-account cross-client reads only. Independent users receive separate listings. | PARTIAL |
| RF009 | Refresh file list by refresh or request | Browser reload and repeat REST/CLI read | PASS |
| RF010 | Select listed file to download | Browser file link and CLI ID | PASS |
| RF011 | Transfer selected file to local storage | Chrome and Java client output | PASS |
| RF012 | Keep downloaded content identical | Independent SHA-256 and byte comparisons | PASS |
| RF013 | Preserve filename when possible | Browser attachment filename. CLI uses a user-selected destination. | PASS |
| RF014 | Report missing requested file | REST/CLI generic error path preserves missing-file status; static resource handling is F-01 | PASS |
| RF015 | Provide access to connected computers | Same application origin and account access on multiple client interfaces; actual LAN access unverified | PARTIAL |
| RF016 | Allow manual refresh without real-time service | Reload and explicit listing requests | PASS |
| RNF001 | Easy-to-use interface | Functional desktop/mobile smoke and CLI. No independent usability evaluation. | PARTIAL |
| RNF002 | Easy to identify upload/download actions | Chrome exercised labeled controls | PASS |
| RNF003 | Common navigation under 3 s excluding transfer | Local timing table; other hardware/networks unverified | PASS |
| RNF004 | Preserve original upload bytes | Disk object SHA-256 matched source | PASS |
| RNF005 | Download identical bytes | Source/disk/client checksums match | PASS |
| RNF006 | Support multiple file formats | Eight format/size fixtures | PASS |
| RNF007 | Never auto-execute uploads | Private storage and attachment design inspected; tested requests streamed bytes | PASS |
| RNF008 | Files accessible while server is running | Live same-account access and restart persisted data. Separate LAN client unverified. | PARTIAL |

## 10. Verification boundaries and follow-up

The audit verified neither a public Cloudflare endpoint nor an external SMTP relay. It did not certify dependencies against an advisory database. It did not time account enumeration or prove the security of every possible concurrent interleaving. The browser checks count uncaught JavaScript exceptions for the tested paths and are not a complete network, accessibility, or mobile-layout audit. There was no physical multi-device LAN run. Version comparison and sharing remain unimplemented and were outside the tested functionality.

For reproducible automated evidence, run the project-local Maven binary with `-f backend/pom.xml test` and Docker available. The retained HTTP status and native form tests are expected to fail at this revision. Surefire class summaries are under `backend/target/surefire-reports/` after a run. The packaged smoke used loopback-only listeners, regenerated credentials and contents, an isolated PostgreSQL cluster and SMTP inbox, prior V3 and current JARs, Chrome, and both Java entrypoints. This report preserves the sanitized outcomes rather than request bodies, session identifiers, recovery links, or logs containing test secrets.

Correct F-07 first, then F-01. Add deterministic reconciliation overlap coverage if concurrent instances or a restart with live traffic are planned. The full nine-task academic correction program remains incomplete.

## 11. Remediation results

| Finding | Fix and re-verification |
|---|---|
| F-07 | The configured CORS allowlist applies to REST paths. On the six profile and recovery POST routes, a browser's suppressed Origin is handled only when Fetch Metadata reports a same-origin request. CSRF, the no-referrer policy, and authentication remain in place. Chrome completed all six native POSTs against the packaged application, including local SMTP email confirmation and password recovery. Regression checks cover missing CSRF, cross-site and different-origin posts, and the existing REST allowlist. |
| F-01 | Missing resources now return 404 and unsupported request media types return 415, with localized error responses. The 415 response preserves the framework's supported-media header. The original status assertions and additional contract assertions passed. |

Maven verification passed all 34 tests with zero failures, errors, or skips. The browser run used disposable PostgreSQL, temporary storage, and loopback SMTP. Conditional findings and deployment gaps from the original audit remain outside this remediation.
