# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.4.1] - 2026-12-02

### Fixed
- Fixed TDLib downloads prematurely failing at `0 B` with `"Telegram download stopped unexpectedly"` by running `TdApi.DownloadFile` synchronously (`synchronous = true`) while streaming progress via per-file update channels and surfacing exact TDLib errors.
- Updated `TDLibClient.uploadDocument` to await `UpdateMessageSendSucceeded` / `UpdateMessageSendFailed` so persisted files store the real server `message.id` and confirmed `remote.id` instead of temporary pending message IDs.
- Added fallback message-history lookup by immutable `remote.uniqueId` in `refreshFileFromMessage` and persisted recovered `telegram_message_id` / `telegram_file_id` references in `TransferEngine` when existing records carry stale pending IDs or expired file references.

## [1.4.0] - 2026-12-02

### Added
- Centralized `TransferEngine` in `:core-data` supporting 2 concurrent downloads, immediate per-job cancellation, startup/unlock recovery of interrupted transfers, and live speed/ETA/phase status.
- Automatic `ConnectivityManager` + TDLib connection/auth gating so offline transfers pause cleanly and resume automatically when connectivity returns without burning retry budget.
- Automatic `GetMessage` file-reference refresh in `TDLibClient` when cached `remoteFileId` tokens expire or cannot be downloaded.
- Atomic `.part` decryption, pre-flight storage/permission checks, `MediaScannerConnection` registration, and inline error reporting (`lastError`) in Transfers UI.
- JVM unit test suite for `TransferEngine` and `DownloadPaths`.

### Fixed
- Fixed downloads staying stuck in `Queued` due to missing active vault key recovery, `stopSelf()` races, zombie `isDownloading` flags, inverted TDLib download priority (`32` is highest), silent `synchronous = false` download stops, and `_fileUpdates` buffer overflow.
- Unified file tap-to-download/open logic across Folders, Categories, and Search so failed/paused/canceled/deleted downloads restart cleanly instead of saying "Already downloading".

## [Unreleased]

### Added
- Core architecture (Clean Architecture, MVVM) with Hilt for dependency injection.
- Complete TDLib integration using native JNI bindings.
- Tink AES-256-GCM-HKDF streaming encryption for secure, zero-knowledge file uploads and downloads.
- Room database for local metadata caching and file tree structure (Migrations V1 -> V5).
- Jetpack Compose UI (Material 3) featuring:
  - File/Folder browser
  - Category views (Photos, Videos, Audio, Documents)
  - Full-text search engine
  - Active transfers management and live progress indicators
- Foreground `TransferService` for reliable, background-resilient file transfers.

### Security
- Master Vault Key securely managed via Android Keystore and `EncryptedSharedPreferences`.
- Disabled Android auto-backup to prevent credential leakage.
- Removed debug keystore signing from the release configuration.
