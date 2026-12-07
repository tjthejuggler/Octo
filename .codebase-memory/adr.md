# WorkManager on-demand initialization (remove default initializer)

**Status:** accepted
**Date:** 2026-12-06

## Context
`OctoApplication` implements `androidx.work.Configuration.Provider` and supplies a custom `workManagerConfiguration` built with `OctoWorkerFactory(appContainer)` so workers get dependency injection. However the merged manifest still contained the library's default `androidx.work.WorkManagerInitializer` (via `androidx.startup.InitializationProvider`).

This is a correctness bug: WorkManager would be default-initialized by the startup provider *before* the custom `Configuration.Provider` is consulted, so `OctoWorkerFactory` would never be used for worker construction. It also failed `lintVitalRelease` (`RemoveWorkManagerInitializer`), which blocked the signed release build.

## Decision
Added a `<provider android:name="androidx.startup.InitializationProvider" ... tools:node="merge">` block in `app/src/main/AndroidManifest.xml` containing a `<meta-data android:name="androidx.work.WorkManagerInitializer" tools:node="remove"/>` entry. This is the AndroidX-prescribed way to opt into on-demand initialization. Using `tools:node="merge"` (not `remove`) on the provider is important: it strips only the WorkManager initializer meta-data while leaving the rest of the InitializationProvider intact for other AndroidX libraries (e.g. ProfileInstaller, EmojiCompat).

## Consequences
- `lintVitalRelease` now passes; the signed release APK builds.
- Workers are guaranteed to be created through `OctoWorkerFactory`, preserving DI in both debug and release.
- Verified in the final merged manifest: zero `WorkManagerInitializer` occurrences in the built APK.