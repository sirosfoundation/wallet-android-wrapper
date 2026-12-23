# Disposable Android passkey fixture

This standalone test provider is limited to the manually dispatched Android evidence job on a fresh Google Play API 37 x86_64 emulator. It has no network permission. It stores one synthetic resident passkey for `localhost`. No release variant exists. A build outside the GitHub-hosted CI job has an empty caller pin and refuses all operations.

## Build and enable

Run `bash evidence/authenticator/build.sh "$apk"` from the Android wrapper checkout after building its fresh debug APK. The script verifies the wallet APK signature and embeds the public certificate fingerprint. It does not import a signing key. The only installable output needed is `evidence/authenticator/build/outputs/apk/debug/LoopbackAuthenticator-debug.apk`.

Install the provider as a test-only package on that disposable emulator using the Android installer’s test flag (`-t`). Enable **SIROS CI passkey** in Android’s credential provider settings. The service is `org.siros.test.authenticator/.Provider`. Complete enrollment of a fresh screen lock and strong biometric using the existing CI setup before starting the wallet. Destroy the emulator at the end of the run.

Select **SIROS loopback test** in Credential Manager. The foreground confirmation activity is `org.siros.test.authenticator/.Confirm`. Use the enrolled emulator fingerprint when Android requests verification for that activity. Creation normally requires one biometric. Each assertion signature and each requested PRF salt require separate biometric authorization. The provider never asks for a PIN. The wallet’s own authentication flow is separate.

## Scope and evidence

- The final Android Credential Manager request must identify the installed debuggable `org.siros.wwwallet.debug` and the pinned signing certificate. A preliminary query without caller details offers only a generic entry, with no key access.
- The provider verifies the RP ID. An explicit privileged origin must be `https://localhost:17443`. A native request without a web origin uses the pinned APK origin supported by the test backend. It rejects an opaque client data hash without a verified web origin.
- Android Keystore generates non-exportable P-256 and HMAC-SHA256 keys. Each operation requires its own [biometric authorization](https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec.Builder#setUserAuthenticationParameters(int,%20int)). Registration uses none attestation. [WebAuthn PRF](https://www.w3.org/TR/webauthn-3/#prf-extension) uses the per-credential HMAC key with the domain-separated input digest. No input, result or signature is written to the logs.
- The `LoopbackPasskey` Android log tag emits fixed phase labels. Check for `prf_requested`, `biometric_complete`, `prf_complete` and `create_complete` or `get_complete`. A successful provider response alone cannot establish that the WebView forwarded the extension to the wallet or that the backend verified it. Check the actual wallet result as well.
- The app verifies an active strong biometric and expires after one hour of emulator uptime or build age. The fresh-emulator job provides the enrollment-time guarantee. This fixture has no independent way to determine the original enrollment time.

The source allowlist is in `files.txt`. Exclude all generated outputs and debug signing files.
