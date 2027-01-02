# Contributing to Luna Explorer

Bug reports, focused fixes and improvements are welcome. For substantial changes, open an issue first to discuss the intended behavior and scope.

## Development setup

Follow the [build instructions](README.md#build) and use the checked-in Gradle wrapper. Dependencies and toolchain versions are pinned in the Gradle files. Keep local SDK paths, credentials, signing keys and generated files out of version control.

Install NDK 30.0.16248370 and CMake 3.22.1 through the SDK manager for the terminal and vault libraries. Install Go 1.26.0 or later and put `go` on PATH for gocryptfs.

Install Rust 1.89 or later and put `cargo` on PATH for LunaCrypt and LunaLockbox. Install the Android targets with `rustup target add aarch64-linux-android armv7-linux-androideabi i686-linux-android x86_64-linux-android`.

Put GNU Make (`make` or `gmake`) and a POSIX `sh` on PATH for FFmpeg and LAME. CMake downloads and verifies the pinned source archives in `app/build/media-sources` on the first build. For an offline build, place the archives there as `ffmpeg-8.1.4.tar.xz` and `lame-3.100.tar.gz`. The source links are in [Third-party notices](THIRD_PARTY_NOTICES.md#third-party-notices).

The app targets Java 17 bytecode. The `app` module uses Android Gradle Plugin's built-in Kotlin support; the `core` module uses the Kotlin JVM plugin.

## Code changes

- Follow Kotlin's official style and the repository's `.editorconfig`. Keep formatting changes limited to the code being modified.
- Keep portable algorithms and storage contracts in `core`; Android APIs and UI belong in `app`.
- Run blocking storage and parsing work off the main thread. Propagate coroutine cancellation and close streams, handles and viewers when their work ends.
- Treat storage capabilities as provider-specific. Recheck permissions and identity before mutation, preserve existing files on failure, and report incomplete work accurately.
- Preserve file names and paths exactly, including Unicode and invisible characters. Keep validation focused on constraints imposed by the destination storage.
- Add tests for observable behavior and failure cases. Avoid tests that repeat source text, menu labels or implementation details without protecting a contract.
- Keep dependencies focused. Check Android compatibility, license notices, APK size and lifecycle requirements before adding one.

## Testing

### Choosing a test boundary

For a storage rule, start with a portable provider fixture. Procedure conditions, step order and file outcomes run in `:core` against the same planner and engine the Android worker calls. Use the app tests when the question involves claiming a database row, recovering after process death, delivering a notification or determining when scheduled work is due. WorkManager can reschedule a worker after a restart. Luna's journal determines which mutations need inspection. [WorkManager scheduling](https://developer.android.com/develop/background-work/background-tasks/persistent)

For browser state, the ViewModel harness supplies a graph with test providers. A search belongs to its tab and can finish while another tab is visible. The screen collects the published state with its lifecycle. A viewer's player and a dialog's listeners have shorter lifetimes, so their cleanup belongs with the composition that creates them. Exercise opening, replacing and closing these owners when changing an effect. [Android architecture](https://developer.android.com/topic/architecture/recommendations) · [State hoisting](https://developer.android.com/develop/ui/compose/state-hoisting) · [Compose effects](https://developer.android.com/develop/ui/compose/side-effects)

When testing cancellation during a blocking open, check who closes the handle if the caller leaves before the dispatcher delivers it. The SMB and B2 tests use fake connectors so the handoff can be exercised independently of Android networking. [Android coroutines](https://developer.android.com/kotlin/coroutines/coroutines-best-practices)

### Android compatibility

The project compiles against Android 37.1 and targets API 36. Before raising the target to 37, add [local network permission](https://developer.android.com/privacy-and-security/local-network-permission) handling at the point of use. Test first connection, denial and revocation with LAN servers, remote vaults, document providers, scheduled procedures and background transfers. Keep public internet connections independent of the LAN grant.

Test large manual network transfers with the app visible and in the background. On Android 14 and later, check both the user-initiated job and the WorkManager fallback. Confirm that cancellation and vault lock stop the transfer, that a stopped move is never replayed and that simultaneous transfers respect the same limits. On Android 17, test playback across screen lock, app lock, picture in picture and fullscreen transitions.

### Running checks

Run checks for the affected area during development:

```sh
./gradlew :core:test --tests '*ArchiveEngineTest'
./gradlew :app:testDebugUnitTest --tests '*NavigationTest'
```

For LunaLockbox, exercise the native adapter on Linux and the Android storage and tag workflows with temporary test vaults.

```sh
cargo test --locked --manifest-path app/src/main/cpp/lunacrypt/Cargo.toml \
  --target-dir "$PWD/app/build/native/lockbox-tests" lockbox
./gradlew :app:testDebugUnitTest --tests '*Lockbox*' --tests '*BrowserSettingsUiTest.lockbox*'
```

Before submitting a change, run the complete verification:

```sh
./gradlew --no-daemon --max-workers=1 :check \
  :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease
```

The root `check` task runs source hygiene, core JVM tests, Android JVM tests and Android lint. Release assembly additionally checks that R8 preserves required reflective constructors, SMB event handlers and the B2 SDK's JSON structures. `assembleDebugAndroidTest` compiles device tests; it does not execute them.

CI checks the large Robolectric dependencies against [pinned SHA-256 hashes](.github/scripts/robolectric.sha256) before testing. When upgrading Robolectric or adding an Android SDK level to the tests, verify the corresponding Maven Central files and update that list. Include the native runtime POM and JAR if their version changes. The runtime cache key follows the list.

To reproduce the CI setup locally, use an empty directory for the first run. The preparation script also verifies cached files on subsequent runs. Regular Gradle commands keep their usual repositories and Robolectric defaults.

```sh
bash .github/scripts/test-ci.sh
export LUNA_ROBOLECTRIC_DIR="$PWD/build/robolectric"
bash .github/scripts/prepare-robolectric.sh "$LUNA_ROBOLECTRIC_DIR"
bash .github/scripts/ci-gradle.sh :check
unset LUNA_ROBOLECTRIC_DIR
```

On Linux, the local PTY also has native host tests:

```sh
cmake -S app/src/main/cpp -B /tmp/luna-pty-tests
cmake --build /tmp/luna-pty-tests
ctest --test-dir /tmp/luna-pty-tests --output-on-failure
```

These exercise the PTY lifecycle on Linux; the Android instrumentation test covers the JNI boundary on a device.

With an emulator or device connected:

```sh
./gradlew :app:connectedDebugAndroidTest
```

Storage grants, removable drives, NAS disconnections, vendor codecs, accessibility and background execution require device testing. Include the device, Android version and relevant storage provider in your test notes. A passing JVM suite does not establish those platform behaviors.

Provider implementations should run the shared contract in `core/src/testFixtures` and add tests for provider-specific behavior. UI tests should exercise actual interaction; state-only tests should avoid Activity setup where practical.

## Pull requests and bug reports

Explain the problem, the resulting behavior and how the change was verified. Include reproduction steps or a regression test where possible. Keep unrelated refactoring separate.

For a bug report, include the app version, Android version, storage type, expected result and actual result. For layout problems, include a screenshot when useful. Review diagnostic logs before sharing them: paths, server addresses and file names may contain personal information.

## Release signing

`./gradlew :app:assembleRelease` produces an unsigned optimized APK at `app/build/outputs/apk/release/app-release-unsigned.apk`.

For an installable local test build, opt into debug signing:

```sh
./gradlew :app:assembleRelease -PsignReleaseWithDebugKey=true
```

The output is `app/build/outputs/apk/release/app-release.apk`. Debug keys are for testing and can differ between development machines.

For a distribution build, supply all four environment variables through your environment or a CI secret store:

| Variable | Value |
| --- | --- |
| `LUNA_KEYSTORE_FILE` | Keystore path, absolute or relative to the repository root |
| `LUNA_KEYSTORE_PASSWORD` | Keystore password |
| `LUNA_KEY_ALIAS` | Signing-key alias |
| `LUNA_KEY_PASSWORD` | Signing-key password |

Run `./gradlew :app:assembleRelease` without the debug-signing flag. The signed APK is written to `app/build/outputs/apk/release/app-release.apk`. The build rejects incomplete signing configuration or conflicting signing modes.

Use a consistent signing identity for updates. Keep the matching `app/build/outputs/mapping/release/mapping.txt` with each distributed APK so obfuscated crash reports can be decoded. Include the dependency notices packaged in the app when redistributing it.

The **Verify** job runs tests and lint, builds the debug and instrumentation APKs, and builds the unsigned release APK with its reflection checks. It runs without signing secrets.

## GitHub releases

The [CI workflow](.github/workflows/ci.yml) queues verification by commit SHA. A branch push and a tag push for the same commit share the verified unsigned APK and R8 mapping. A tag can build the commit if its verified artifact is missing or expired. If verification already failed for that commit, rerun the workflow after investigating the failure.

A `v*` tag calls the [release workflow](.github/workflows/release.yml) to sign the verified APK. The signing job checks the source commit, APK alignment, package and version against the tag, and signing certificate against the configured keystore alias.

### Set up the signing key

If a release has already been distributed, reuse its signing key so installed copies can update. Otherwise, generate a key once with the JDK's `keytool`, choosing a path outside the repository:

```sh
keytool -genkeypair -v -keystore /path/to/luna-release.jks \
  -storetype JKS -alias luna -keyalg RSA -keysize 4096 -validity 10000
```

Enter the keystore password, certificate details and key password at the prompts. Back up the keystore, alias and passwords securely; future releases need the same signing identity. See Android's [app signing guide](https://developer.android.com/studio/publish/app-signing) for key management details.

In the GitHub repository's **Settings → Secrets and variables → Actions**, add these repository secrets:

| Secret | Value |
| --- | --- |
| `LUNA_KEYSTORE_BASE64` | Base64-encoded contents of the keystore |
| `LUNA_KEYSTORE_PASSWORD` | Keystore password |
| `LUNA_KEY_ALIAS` | Signing-key alias, `luna` for the command above |
| `LUNA_KEY_PASSWORD` | Signing-key password |

With an authenticated GitHub CLI, run these commands from the repository on Linux or macOS. The password and alias commands prompt for their values:

```sh
base64 < /path/to/luna-release.jks | gh secret set LUNA_KEYSTORE_BASE64
gh secret set LUNA_KEYSTORE_PASSWORD
gh secret set LUNA_KEY_ALIAS
gh secret set LUNA_KEY_PASSWORD
```

All four secrets are required. The release workflow decodes the keystore into the runner's temporary directory, supplies the signing environment only to the signing step, and removes the keystore afterward. See GitHub's [Actions secrets guide](https://docs.github.com/en/actions/how-tos/write-workflows/choose-what-workflows-do/use-secrets) for access and management.

### Prepare a release

1. Increase `versionCode` for every release and set `versionName` in `app/build.gradle.kts`.
2. Commit and push the reviewed changes, including the release workflow.
3. Tag that commit with `v` followed by the exact `versionName`, then push the tag. For example, for `versionName = "1.0.0"`:

   ```sh
   git tag -a v1.0.0 -m "Luna Explorer 1.0.0"
   git push origin v1.0.0
   ```

The workflow creates a **draft** GitHub Release with these assets, using the APK's version name:

- `LunaExplorer-1.0.0.apk` — signed, optimized APK.
- `LunaExplorer-1.0.0.apk.sha256` — APK checksum.
- `LunaExplorer-1.0.0-mapping.txt` — R8 mapping for crash reports.
- `LunaExplorer-1.0.0-signing-certificate.txt` — signature verification and certificate fingerprints from `apksigner verify --verbose --print-certs`.

Review the draft's notes and assets, test the APK on a device, and provide the [corresponding source instructions](#licensing) before publishing it in GitHub. Ordinary runs do not overwrite an existing draft or published release. Deliberately force-updating a release tag rebuilds and replaces its assets while preserving its notes and publication status.

If a run fails before creating the draft, rerun its failed jobs after fixing the problem. If asset upload fails after draft creation, download the `signed-release-v<versionName>` workflow artifact and finish uploading its files to the draft manually. Alternatively, delete only the unfinished draft, keep its tag, and rerun the workflow. Use a new version for changes to a published release. Replace its assets only when deliberately rebuilding the same release.

## Licensing

Submit contributions under the project's [GPL-3.0-only license](LICENSE). Preserve existing copyright notices and the separate licenses of third-party components.

When distributing an APK, provide access to its matching corresponding source under the GPL, including the required build scripts and non-system dependency sources. A project-only source archive is not a substitute for any required dependency sources. Keep clear source-download instructions alongside the APK and retain its license and dependency notices.

<!-- luna-tools begin -->
## Shared maintenance

This checkout builds independently. You can propose changes here without a second checkout.
The LunaFOSS maintainers sync the Gradle and Robolectric CI helpers, their download tests,
the APK checker and the Dependabot configuration from `luna-tools`. Run
`bash .github/scripts/test-ci.sh` after editing the scripts.

When updating dependencies, review licenses, notices and the final APK permissions.
After building the unsigned release with `ANDROID_HOME` set, run
`python3 .github/scripts/check-apk.py app/build/outputs/apk/release/app-release-unsigned.apk`.
Explain any permission change in the pull request and update `.github/apk-policy.json`
only after verifying why the installed app needs it.
<!-- luna-tools end -->
