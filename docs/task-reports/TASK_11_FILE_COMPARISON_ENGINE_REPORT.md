# Task 11 — File Version Comparison Engine Report

**Status:** Complete (verified by unit, integration, security, and performance tests via `mvn clean verify` — 55/55 passing).
**Prerequisites verified:** Version history (`V2__file_versions.sql`), immutable storage keys (`StorageService`), author tracking (`uploader_user_id`), centralized `FileAccessService`, and Task 10 version history UI are all operational.

## 1. Selected Diff Algorithm & Dependency Rationale

- **Algorithm:** Myers $O((N+M) \cdot D)$ shortest-edit-script line diff implemented cleanly in [`MyersLineDiff.java`](../../backend/src/main/java/com/cloudstorage/service/comparison/MyersLineDiff.java), enhanced with linear $O(\min(N, M))$ common-prefix and common-suffix trimming prior to graph search.
- **No external dependency added:** Implementing compact-trace Myers directly in pure Java 21 eliminates third-party supply-chain and Spring Boot 4 / Java 21 compatibility risk, requires zero external processes or network calls, never executes file content, and allows an exact, deterministic complexity cap (`maxEditDistance`) directly inside the diff loop.
- **Determinism & canonical ordering:** Equal inputs always produce identical edit scripts and hunk coordinates. Modified lines are represented canonically as `DELETION` followed by `ADDITION` rather than inventing a heuristic "modified" count.

## 2. Supported File Formats, Encoding, Whitespace, and Line-Ending Policy

Implemented in [`TextVersionDecoder.java`](../../backend/src/main/java/com/cloudstorage/service/comparison/TextVersionDecoder.java):

- **Filename allowlist:** Plain-text and source extensions (`.txt`, `.md`, `.markdown`, `.csv`, `.tsv`, `.json`, `.xml`, `.yaml`, `.yml`, `.html`, `.htm`, `.css`, `.js`, `.mjs`, `.cjs`, `.ts`, `.tsx`, `.jsx`, `.java`, `.kt`, `.kts`, `.py`, `.c`, `.cpp`, `.cc`, `.cxx`, `.h`, `.hpp`, `.cs`, `.go`, `.rs`, `.rb`, `.php`, `.sql`, `.sh`, `.bash`, `.zsh`, `.ps1`, `.bat`, `.properties`, `.ini`, `.toml`, `.conf`, `.cfg`, `.env`, `.gradle`, `.gitignore`, `.log`, `.svg`) plus standard extensionless text names (`Dockerfile`, `Makefile`, `README`, `LICENSE`, `Procfile`).
- **Content inspection (never extension-only):** Bounded streaming read rejects files containing NUL (`0x00`) or non-whitespace binary control bytes (`0x01`–`0x08`, `0x0B`, `0x0C`, `0x0E`–`0x1F`), so binary files disguised with a `.txt` extension fail cleanly with HTTP `415` (`comparison_unsupported_file`).
- **Strict UTF-8 decoding:** Uses `StandardCharsets.UTF_8.newDecoder()` with `CodingErrorAction.REPORT` on malformed/unmappable input (HTTP `415` `comparison_invalid_encoding`). Strips an optional leading UTF-8 BOM (`\uFEFF`) cleanly and supports full Unicode (accents, CJK, emoji).
- **Comparison direction:** Explicit `base → target`. `ADDITION` lines exist in `target` relative to `base`; `DELETION` lines exist in `base` and not in `target`.
- **Whitespace & line endings:** Leading, trailing, and interior whitespace differences are preserved and reported as real line changes. Line terminators (`LF`, `CRLF`, `CR`, `MIXED`, `NONE`) are normalized during line matching so line-ending-only changes do not falsely mark every line changed; instead, `baseLineEnding`, `targetLineEnding`, `lineEndingChanged`, `baseTrailingNewline`, `targetTrailingNewline`, and `trailingNewlineChanged` are explicitly reported, and `identical` is `false` whenever line endings or trailing newlines differ.

## 3. Structured DTOs & Hunk Generation

- [`DiffLineType.java`](../../backend/src/main/java/com/cloudstorage/dto/DiffLineType.java): `CONTEXT`, `ADDITION`, `DELETION`.
- [`FileComparisonResult.java`](../../backend/src/main/java/com/cloudstorage/dto/FileComparisonResult.java):
  - File identity (`fileId`, `fileName`), `baseVersion` and `targetVersion` summaries (`id`, `versionNumber`, `uploaderUserId`, `createdAt`, `sizeBytes`, `sha256`, `changeMessage`), `status` (`"IDENTICAL"` / `"COMPARED"`), `identical`, exact total `addedLines` and `removedLines`, `contextLines`, line-ending and trailing-newline flags, and `List<DiffHunk>`.
  - Each `DiffHunk` contains standard unified coordinates (`oldStart`, `oldCount`, `newStart`, `newCount`) and `List<DiffLine>` (`type`, `oldLineNumber`, `newLineNumber`, `content`), suitable for both unified and side-by-side rendering in Task 12.
- **Hunk grouping:** Groups changes with `contextLines` unchanged lines before and after each change (default `3`, configurable up to `20`), merging overlapping/adjacent windows and separating distant changes into distinct hunks so large files only transmit changed regions while keeping `addedLines`/`removedLines` exact.

## 4. REST API Endpoint

Implemented in [`FileController.java`](../../backend/src/main/java/com/cloudstorage/controller/api/FileController.java) delegating to [`FileComparisonService.java`](../../backend/src/main/java/com/cloudstorage/service/FileComparisonService.java):

```http
GET /api/files/{id}/versions/compare?base={baseVersionId}&target={targetVersionId}&context={optional}
```

- Returns `200 OK` with `Cache-Control: private, no-store` and `FileComparisonResult` JSON.
- Never exposes physical storage keys/paths or unrelated account fields; never logs compared file contents.
- Sanitized localized error responses (`pt-BR` and `en`):
  - `400 comparison_invalid_context`
  - `401 unauthorized`
  - `404 file_not_found` / `file_version_not_found`
  - `413 comparison_file_too_large` (normal downloads remain unaffected)
  - `415 comparison_unsupported_file` / `comparison_invalid_encoding`
  - `422 comparison_too_many_lines` / `comparison_line_too_long` / `comparison_too_complex` / `comparison_output_too_large`
  - `429 comparison_busy`

## 5. Resource & Performance Limits

Configured in [`application.properties`](../../backend/src/main/resources/application.properties):

| Setting | Environment Variable | Default |
|---|---|---:|
| `app.comparison.max-file-size-bytes` | `COMPARISON_MAX_FILE_SIZE_BYTES` | `1048576` (1 MiB) |
| `app.comparison.max-lines` | `COMPARISON_MAX_LINES` | `20000` |
| `app.comparison.max-line-length` | `COMPARISON_MAX_LINE_LENGTH` | `16384` chars |
| `app.comparison.max-edit-distance` | `COMPARISON_MAX_EDIT_DISTANCE` | `2000` (caps Myers trace ≤ 16 MiB) |
| `app.comparison.max-diff-lines` | `COMPARISON_MAX_DIFF_LINES` | `10000` |
| `app.comparison.default-context-lines` | `COMPARISON_DEFAULT_CONTEXT_LINES` | `3` |
| `app.comparison.max-context-lines` | `COMPARISON_MAX_CONTEXT_LINES` | `20` |
| `app.comparison.max-concurrent` | `COMPARISON_MAX_CONCURRENT` | `8` (`Semaphore`) |

**Measured performance:** All 4 unit test methods in `FileComparisonEngineUnitTest` — including a 10,000-line localized diff, full edit-script reconstruction checks, Unicode/BOM/CRLF decoding, and complexity ceiling enforcement — completed in **36 ms total** on JVM 21 target.

## 6. Authorization & Read-Only Guarantee

- Enforces `FileAccessService.requireAccess(fileId, userId, FileOperation.READ_FILE)`: Owners, active `VIEW` recipients, and active `EDIT` recipients can compare versions; unrelated or revoked users receive `404`.
- Verifies both `base` and `target` version UUIDs exist and belong to the requested `fileId` (`FileVersionRepository.findReadyById`). Cross-file version UUID manipulation returns `404`.
- Performs zero database writes and zero storage writes; current version pointers, historical SHA-256 hashes, storage objects, ownership, and sharing relationships remain untouched.

## 7. Executed Regression Suite Results (`mvn clean verify`)

| Suite | Tests | Failures | Errors | Skipped | Time |
|---|---:|---:|---:|---:|---:|
| `CloudStorageIntegrationTest` | 37 | 0 | 0 | 0 | 33.60 s |
| `FileComparisonEngineUnitTest` | 4 | 0 | 0 | 0 | 0.036 s |
| `FileComparisonIntegrationTest` | 2 | 0 | 0 | 0 | 7.298 s |
| `FileSharingIntegrationTest` | 6 | 0 | 0 | 0 | 10.06 s |
| `FileVersionHistoryUiIntegrationTest` | 2 | 0 | 0 | 0 | 7.509 s |
| `FileVersionMigrationTest` | 2 | 0 | 0 | 0 | 8.587 s |
| `NameValidatorAuditTest` | 2 | 0 | 0 | 0 | 0.007 s |
| **Total** | **55** | **0** | **0** | **0** | **82.0 s** |

## 8. Remaining Limitations (Intentionally Out of Scope for Task 11)

- Visual GitHub-style diff UI is deferred to Task 12.
- Only strict UTF-8 plain-text files within configured size/line/complexity limits are eligible for comparison; binary, image, PDF, and Office formats remain downloadable but non-comparable.
- Comparisons are computed on demand without cross-user caching.
