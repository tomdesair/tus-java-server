# Changelog

All notable changes to this project will be documented in this file.

## [2.0.0]

Major release adding the IETF Resumable Uploads for HTTP (RUFH) protocol and cloud storage backends. **Upgrading from `1.0.0-3.x`? Read the [Upgrade Guide](docs/UPGRADING.md).**

### Highlights
- IETF Resumable Uploads for HTTP (`draft-ietf-httpbis-resumable-upload-12`) served alongside Tus 1.0.0 on the same endpoint.
- S3-compatible and Azure Blob storage backends with distributed, database-free locking.
- NFS/SMB-safe lease locking as the new default for disk storage.
- Server-side `UploadCompletionListener` callbacks and `process()` returning `UploadInfo`.

### Upgrade notes (breaking & behavioural changes)
See [docs/UPGRADING.md](docs/UPGRADING.md) for details and code examples.
- **Java 17 and Jakarta EE**: requires Java 17+ and `jakarta.servlet.*` (Tomcat 10+, Jetty 11+, Spring Boot 3+). `javax.servlet` is no longer supported.
- **Default locking**: `withStoragePath(String)` now uses `LeaseFileLockingService` instead of `DiskLockingService`. Opt out with `withUploadLockingService(new DiskLockingService(path))`; see [docs/DISK_BASED_LOCKING.md](docs/DISK_BASED_LOCKING.md).
- **Lock-holding streams**: `getUploadedBytes(...)` keeps the upload locked until the returned stream is closed. Always use `try-with-resources`.
- **`process(...)` return value**: returns the created or updated `UploadInfo` on successful `POST`, `PATCH`, and `HEAD` requests (or `null` on errors, `OPTIONS`, or `DELETE`).
- **Download extension (breaking)**: no longer returns `204` for in-progress uploads or sets the `Tus-Resumable` header. `UploadInProgressException` was removed.
- **Jackson bundled**: `jackson-databind`, `jackson-annotations`, and `jackson-core` are now compile-scope dependencies.
- **Protocol detection**: `ProtocolVersion.AUTO` is the default. Restrict with `withSupportedProtocolVersions(...)`; see [docs/PROTOCOLS.md](docs/PROTOCOLS.md).
- **Checksum deduplication index**: updated index layout for reference tracking and cleanup across Disk, S3, and Azure Blob storage; see [docs/DEDUPLICATION.md](docs/DEDUPLICATION.md) for migration steps.

### New
- **IETF Resumable Uploads for HTTP (RUFH)**: full `draft-12` support with automatic protocol detection, RFC 9651 structured headers (`Upload-Offset`, `Upload-Complete`, `Upload-Length`, `Upload-Limit`), RFC 7807 `application/problem+json` errors, RFC 9530 HTTP digests, `104` interim responses, and a conformity test suite (`scripts/rufh_conformity_test.py`). See [docs/PROTOCOLS.md](docs/PROTOCOLS.md), [docs/MIGRATION.md](docs/MIGRATION.md), and [docs/INTERIM_RESPONSES.md](docs/INTERIM_RESPONSES.md).
- **NFS- & SMB-safe lease locking (`LeaseFileLockingService`)**: distributed TTL lease files with atomic mutex arbitration, heartbeat renewal, and ownership fencing; safe on NFS v3/v4, AWS EFS, Azure Files, SMB/CIFS, and local disks without external databases. See [docs/DISK_BASED_LOCKING.md](docs/DISK_BASED_LOCKING.md).
- **S3-compatible storage**: `S3StorageService`, `S3LockingService`, and `S3ConcatenationService` with conditional writes, TTL leases, automatic non-CAS fallback, and server-side multipart composition. See [docs/S3_STORAGE.md](docs/S3_STORAGE.md).
- **Azure Blob Storage**: `AzureBlobStorageService`, `AzureBlobLockingService`, and zero-copy `AzureBlobConcatenationService` using native Blob Leases. See [docs/AZURE_BLOB_STORAGE.md](docs/AZURE_BLOB_STORAGE.md).
- **`UploadCompletionListener`**: register via `withUploadCompletionListener(...)` / `addUploadCompletionListener(...)` to process completed uploads after lock release. Added `getUploadedBytes(UploadInfo)` and `deleteUpload(UploadInfo)` overloads.
- **`withLockWaitTimeout(Duration)`** (default 60 s): configurable wait budget for contended upload locks and cloud chunk draining. See [docs/LOCKING.md](docs/LOCKING.md).
- **JSON serialization**: opt-in JSON storage for `UploadInfo` metadata via `withJsonSerialization(true)`.
- **Absolute base URLs**: `withUploadUri(String)` accepts full URLs (e.g. `https://upload.example.com/files`) for `Location` headers.
- **Multi-backend upload deduplication**: extended `withUploadDeduplication(true)` to S3 and Azure Blob storage with automatic reference tracking and index cleanup. See [docs/DEDUPLICATION.md](docs/DEDUPLICATION.md).
- **`NoOpUploadLockingService`**: zero-overhead `UploadLockingService` implementation for custom or single-threaded setups.

### Changed
- **Code style tooling**: migrated from `fmt-maven-plugin` (`google-java-format` `1.37.0`) to `spotless-maven-plugin` (`3.12.0`) with Google Java Style 2.0 (`google-java-format` `2.0.0`), removed legacy `checkstyle.xml`, added `.git-blame-ignore-revs`, and documented IDE setup in [CONTRIBUTING.md](CONTRIBUTING.md#code-style).

### Fixed
- **Interrupted upload streams**: skip checksum verification and preserve declared `Upload-Length` when an in-flight stream is interrupted during lock contention resolution.
- **Thread-local cache consistency**: evict cached `UploadInfo` entries on lock acquisition and after storage write errors so `ThreadLocalCachedStorageAndLockingService` never serves stale offsets or metadata.
- **Deduplication**: guard against cyclic or chained duplicate references and in-progress parent uploads, and handle missing concatenation parts safely.
- **Content-Type matching**: match media types per RFC 9110 and tolerate parameters such as `;charset=UTF-8` instead of returning `406`.
- **Servlet container error responses**: clear `Content-Length` before `sendError(...)` for compatibility with Undertow and other strict containers ([#40](https://github.com/tomdesair/tus-java-server/issues/40)).
- **Disk storage & locking**: guard against truncate underflow in `DiskStorageService`, fix `FileChannel` leaks on lock acquisition failure in `FileBasedLock`, and restrict kernel `FileChannel.lock()` calls to `DiskLockingService`.

### Deprecated
- **`UploadStorageService.cleanupExpiredUploads(UploadLockingService)`**: deprecated in favor of the zero-argument `cleanupExpiredUploads()`.

### Security
- **Cross-tenant lock contention isolation**: verify upload ownership in `TusFileUploadService.acquireUploadLock` before triggering lock release or returning `423 Locked`, preventing another tenant from interrupting an active upload stream or probing locked uploads.
- **Deferred upload size limit enforcement**: enforce cumulative `maxUploadSize` on deferred-length and chunked `POST`/`PATCH` requests across Tus 1.0.0, IETF RUFH, S3, and Azure Blob storage to prevent multi-PATCH quota bypasses.
- **Concatenation size and nesting protection**: enforce `maxUploadSize` with overflow-safe summation on concatenated uploads and reject nested `UploadType.CONCATENATED` parts in `PartialUploadsExistValidator` and `AbstractConcatenationService` to prevent size limit bypasses and exponential amplification attacks.
- **Checksum deduplication integrity**: prevent partial chunk `Upload-Checksum` digests on multi-chunk uploads from being persisted as whole-file checksums or poisoning cross-upload deduplication, and verify byte-length equality before linking duplicate uploads.
- **UploadInfo filename sanitization**: sanitize `UploadInfo.getFileName()` to prevent directory traversal and null-byte injection, stripping directory paths and traversal sequences with safe fallback to the upload ID.
- **Content-Length overflow protection**: prevent 64-bit signed integer overflow and negative `Content-Length` bypasses in `ContentLengthValidator` and `RufhAppendValidator` when validating upload length bounds.
- **Download extension**: sanitize filenames in `Content-Disposition` to prevent client directory traversal and add `X-Content-Type-Options: nosniff`.
- **CORS origin validation**: prevent arbitrary `Origin` header reflection in CORS responses ([#132](https://github.com/tomdesair/tus-java-server/pull/132)).
- **Temporary file permissions**: use `Files.createTempFile` instead of `File.createTempFile` to enforce owner-only permissions (`0600`, CWE-378) ([#131](https://github.com/tomdesair/tus-java-server/pull/131)).

## [1.0.0-3.3]

### Added
- **Creation-with-Upload Extension**: Implemented the optional `creation-with-upload` extension, allowing clients to combine creation and initial file data upload in a single `POST` request.
- **CORS Extension**: Implemented native, out-of-the-box CORS support as an unofficial extension (`cors`) enabled by default. For backward compatibility, it can be disabled via `disableTusExtension("cors")`.

### Changed
- **Stricter Protocol Validation**:
  - Prevent modifying `Upload-Length` headers in subsequent `PATCH` requests.
  - Enforced format and Base64 validations for `Upload-Metadata` headers in `POST` requests.
  - Enforced that `Upload-Defer-Length` header values must be strictly `"1"`.
  - Reject malformed or invalid `Upload-Checksum` headers instead of silently ignoring them.
  - Enabled checksum verification on `POST` requests when using the `creation-with-upload` extension.

### Fixes
  - Only unfinished uploads can expire.
  - Fix for deduplication feature when base64-encoded checksum contains a slash.

## [1.0.0-3.2]

### Added
- **Lock Contention Resolution**: Allow resuming clients to immediately release upload locks held by stalled upload requests via `HEAD` requests. Supports both single-instance and multi-replica/Kubernetes deployments without breaking backward compatibility of the locking interfaces.
- **File Deduplication by Hash**: Implemented optional, space-saving duplicate file detection and linking based on file checksums.
  - Added `withUploadDeduplication(boolean)` builder method on `TusFileUploadService` (default: `false` for backward compatibility).
  - Introduced index system under `<storagePath>/checksums/<algorithm>/<checksum_value>` for mapping file checksums to their original completed upload IDs.
  - Implemented safe read-only recursion in `DiskStorageService` for child uploads: read operations (`getUploadedBytes`, `copyUploadTo`) recursively resolve to the parent upload, while write/truncate operations (`append`, `removeLastNumberOfBytes`) remain strictly bounded to the child ID to avoid accidental parent modifications.
  - Added parent-child expiration coordination: parent upload's expiration timestamp is automatically updated to be greater than or equal to any linked child upload's expiration.
  - Self-cleaning index system: dangling index entries resulting from parent deletion/expiration are automatically detected and removed on the fly.
  - Added new `duplicatesUploadId`, `checksum`, and `checksumAlgorithm` fields to `UploadInfo`.
- **Backward Compatibility**: Explicitly declared `serialVersionUID = -8751200491586638308L` inside `UploadInfo` to prevent serialization version mismatches for pre-existing upload data on disk.
- **Deduplication of Parsing Logic**: Introduced `Utils.ChecksumInfo` and `Utils.parseUploadChecksumHeader` to completely centralize header validation and parsing.
