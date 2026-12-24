# Android sideload and Play builds

The Android app uses Jetpack Compose Material 3 (`compose-bom:2026.11.01`), 6 pure-Kotlin JVM core modules (`:core:common`, `:core:mcoimg`, `:core:meshseq`, `:core:services`, `:core:demo`, `:core:testing`), 1 KMP Rust FFI module (`:core:rust-ffi` with `android` + `jvm("desktop")` targets), and 10 native Android library modules verified against `fixtures/protocol/`. The sideload build disables Play Billing and unlocks the bundled themes.

## Build

Use JDK 21, Android SDK platform `37` (`compileSdk = 37`, `compileSdkMinor = 0`), and NDK `30.0.16248370` (for `llvm-readelf` 16 KB ELF alignment verification). Swift is only needed on macOS to run `make -C multiplatform regen-fixtures`.

From this directory:

```sh
./gradlew :androidApp:assembleSideloadDebug
./gradlew :androidApp:assembleSideloadRelease :androidApp:exportReleaseApk :androidApp:verifySideloadReleaseApkAlignment
./gradlew :androidApp:assemblePlayRelease :androidApp:bundlePlayRelease :androidApp:verifyPlayReleaseApkAlignment :androidApp:lintPlayRelease
```

Release signing reads the gitignored `keystore.properties` file in this directory, with `storeFile`, `storePassword`, `keyAlias`, and `keyPassword`. The corresponding environment variables are `ANDROID_KEYSTORE_STOREFILE`, `ANDROID_KEYSTORE_STOREPASSWORD`, `ANDROID_KEYSTORE_KEYALIAS`, and `ANDROID_KEYSTORE_KEYPASSWORD`. Without signing credentials, the release APK is unsigned. Keep the same signing key for updates to an installed release.

The exported release is `androidApp/build/outputs/sideload/androidApp-sideloadRelease-arm64-v8a.apk`. `MESH_CORE_ONE_ABIS=x86_64` selects an Intel emulator build; a comma-separated list produces an APK with each selected ABI. The default is `arm64-v8a`. The Play flavor (`bundlePlayRelease` / `assemblePlayRelease`) targets Android 9+ (`minSdk 28`), ships 64-bit-only ABIs (`arm64-v8a`, `x86_64`), and requires Vulkan 1.0.3 (`android.hardware.vulkan.version` via MapLibre `13.7.1`). Debug uses application ID `one.meshcore.app.debug`; release uses `one.meshcore.app`, so they can coexist.

## Local verification

```sh
./gradlew verifyHost
./gradlew verifyRelease
```

Run `make -C multiplatform check-parity` to verify Android static hazards, Material Symbols drawables, and script tests. Radio communication, Android background reconnection, notification actions, and process-loss recovery require a connected phone and MeshCore radio; an emulator build alone does not establish those behaviors.

Persistence and protocol execution run on Rust `mc1-store` / `mc1-app` via `:core:rust-ffi`. Text Rules selections and the Recently Blocked archive are local to the installation and are omitted from shared backups, matching the Apple app.

## Architecture notes

- **Modules:** 6 pure-JVM headless core modules (`:core:common`, `:core:mcoimg`, `:core:meshseq`, `:core:services` [Compose-free], `:core:demo`, `:core:testing`), 1 KMP Rust FFI module (`:core:rust-ffi` with `android` + `desktop` targets), and 10 Android library modules (`:core:resources`, `:core:ui`, `:core:ui-testing`, `:feature:node-admin`, `:feature:messaging`, `:feature:nodes`, `:feature:map` [sole `maplibre-android-sdk` module], `:feature:tools`, `:feature:settings`, `:app-shell`), plus `:androidApp`, `:baselineProfile`, and `:sharedDeviceTests`.
- **Crypto & QR:** Curve25519 / Ed25519 / X25519 primitives run in Rust (`crates/meshcore`) via `:core:rust-ffi`; channel secrets and node passwords use Android Keystore AEAD in `:app-shell`; QR scanning uses CameraX `1.7.0` `ImageAnalysis` + pure-Java ZXing (`zxing:core:3.5.4`) with zero ML Kit dependencies.
- **DI & lifecycle:** `@AppScope` `CoreAppGraph` (`DefaultBackupCoordinator`, `AppSessionCoordinator`, `AndroidRadioTransport`, `RadioSettingsCommandController`, `DeviceLifecycleAndDiagnosticsController`, `OnboardingStateStore`, `MutableActiveSessionProvider` / `ActiveSessionProvider`) lives in pure-JVM `:core:services`; `androidApp` extends it directly with `AndroidAppGraph` (`ViewModelGraph`) and binds `HostTransportCapabilities`, `AppLifecycleHooks`, `AndroidPlatformDiagnostics`, and `AndroidSessionBindings`. `MainActivity` retains `ComponentActivity` launchers (`ActivityBridge`) without `@ActivityScope`, and singleton `RustHostServices` updates its active radio identity in place across connects. Core domain controllers are plain or `AutoCloseable` classes cleanly closed by their owners; Android screen/overlay ViewModels use `@ContributesIntoMap` `@ViewModelKey` or `@AssistedFactory` / `@ViewModelAssistedFactoryKey` (`SavedStateHandle`) scoped to Navigation 3 entries.
- **Navigation & Material 3:** `@AppScope` `NavigationCoordinator` drives Navigation 3 (`NavDisplay`) inside `NavigationSuiteScaffoldLayout` + `ListDetailSceneStrategy`, persisting only `radioID`-scoped scalar IDs in `SavedStateHandle`. Compact chat and node rows open contextual actions via long-press `McActionSheet` and TalkBack `customActions` without permanent trailing `⋮` buttons. Message translation uses `ACTION_PROCESS_TEXT`; charts render directly on Compose Canvas; `AppIcons` references generated Android XML vector drawables (`ic_sym_*` in `:core:resources`).
- **Localization:** `make -C multiplatform sync-strings` regenerates checked-in `:core:resources` `strings.xml` and `:androidApp` `locales_config.xml` from `MC1/Resources/Localization/` and `multiplatform/localization-supplement/`.
- **Build & release verification:** Gradle Configuration Cache is enabled (`org.gradle.configuration-cache=true`), pure-JVM core modules run `:test`, Android library modules run `testDebugUnitTest` + `lintDebug` (in `verifyLint`), Play delta tests include `PlayBillingClientTest`, and `verifyRelease` enforces 16 KB ELF alignment plus F-Droid reproducible packaging (`verifySideloadReleasePackaging`).

## Play Console submission checklist

- **Connected-device foreground service (`FOREGROUND_SERVICE_CONNECTED_DEVICE`):** Provide a Play Console demo video showing BLE/Wi-Fi radio connection lifecycle, persistent connected-device notification, and disconnect teardown.
- **Local Wi-Fi & companion association (`CHANGE_WIFI_STATE`, `REQUEST_COMPANION_*`):** Document that `CHANGE_WIFI_STATE` and Companion Device Manager associations are used strictly for local MeshCore radio discovery/binding.
- **Data Safety (Play Billing / `datatransport`):** Include `com.android.billingclient:billing-ktx` and transitive `datatransport` telemetry/purchase metadata in the Play Console Data Safety form.
- **Device hardware floor:** `play` AAB targets 64-bit ABIs (`arm64-v8a`, `x86_64`) and requires Vulkan 1.0.3 (MapLibre Android `13.7.1` on `minSdk 28+`).
