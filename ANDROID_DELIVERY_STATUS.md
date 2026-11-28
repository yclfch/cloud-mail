# Cloud Mail Android delivery status

Current client: native Kotlin + Jetpack Compose (`android/`), version **1.4.0 (versionCode 9)**.

## Implemented in source

- Multiple Cloud Mail server instances and multiple login identities, with separately stored authentication tokens.
- Multiple mailbox accounts per identity, account switching, and combined inbox support in the app UI.
- Mail list/detail, sent mail, search, star, trash/restore/permanent deletion, reply/forward, sending, attachment selection/download, and local drafts.
- EncryptedSharedPreferences for credentials and local drafts; draft attachments retain filename, MIME type, and Base64 payload.
- Per-identity/per-mailbox encrypted first-page inbox and sent cache, used as a fallback when a refresh fails. Full offline body/attachment access is not implemented.
- WorkManager polling with a 15-minute minimum interval and network constraint; notification cursors are isolated by identity and mailbox. Android 13+ notification permission is requested. This is periodic polling, not instant server push, and Android may defer execution.
- Removing an identity clears its drafts, cached list pages, and notification cursors.
- GitHub Actions workflows for debug APK builds, signed release APK builds, and Worker tests.

## Build workflows

- Debug: **Actions → Build Cloud Mail Android APK → Run workflow**. Produces `CloudMail-debug.apk`, checksum, and build metadata.
- Signed release: configure the four secrets described in `android/RELEASE_SIGNING.md`, then run **Build signed Cloud Mail release APK** or push an `android-v*` tag. Produces `CloudMail-release.apk`, checksum, and build metadata.

## Verification and limitations

- `node --check` passed for all repository JavaScript files.
- All GitHub Actions workflow YAML files parsed successfully.
- Android manifest XML parsed successfully.
- Kotlin source was checked for parser-level syntax diagnostics; a full Android compilation was not possible in this environment.
- Worker Vitest tests were not executed locally because dependencies are not installed and package hosts cannot be resolved.
- No APK has been compiled in this environment; no emulator or physical-device test has been performed.
- The GitHub connector is not connected in this session. The project has not been pushed to `yclfch/cloud-mail` and no remote Actions run has been triggered.

## Still requiring external access or validation

- Run the GitHub Actions build and install/test the resulting APK on a real Android device.
- Configure and protect the release keystore secrets before creating a signed release.
- Validate the API behavior against the user's deployed Cloud Mail server, including all mailbox permissions and edge cases.
- Full offline mail-body/attachment caching, server-push delivery, and Play Store publishing are not included.
