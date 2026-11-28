# Signed Android release build

The workflow `.github/workflows/android-release.yml` builds a signed release APK. It does not create or store a keystore for you. Create one locally and keep it backed up securely; never commit it to the repository.

Add these GitHub repository Actions secrets:

- `ANDROID_KEYSTORE_BASE64`: Base64-encoded contents of your `.jks` or `.keystore` file.
- `ANDROID_KEY_ALIAS`: the key alias inside the keystore.
- `ANDROID_KEY_PASSWORD`: that key's password.
- `ANDROID_STORE_PASSWORD`: the keystore password.

Example encoding on macOS:

```bash
base64 < cloudmail-release.jks | tr -d '\n' > cloudmail-release.jks.base64
```

Copy the one-line output into `ANDROID_KEYSTORE_BASE64`, then delete the temporary `.base64` file securely. Keep the original keystore and passwords in a safe backup. Losing the signing key can prevent updates to an installed app signed with that key.

Run **Actions → Build signed Cloud Mail release APK → Run workflow**, or push a tag such as `android-v1.4.0`. The workflow uploads `CloudMail-release.apk`, `SHA256SUMS.txt`, and `BUILD-INFO.txt` as the `cloud-mail-android-release` artifact.

The ordinary `android-apk.yml` workflow builds a debug APK and does not need secrets. A debug APK and a release APK signed with different keys cannot update each other in place; uninstalling the old app may be necessary when switching signing keys.
