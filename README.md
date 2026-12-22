# Qatrati · Android build workflow

This repository preserves a [GitHub Actions workflow](.github/workflows/android.yml) for an earlier Android project. The Gradle project was removed from the default branch. The workflow remains available for reference.

> **Build status**  
> A run on the current tree stops when it looks for `settings.gradle.kts`. This branch cannot produce an APK or a JUnit report on its own.

## What the workflow expects

| Stage | Input or output |
| --- | --- |
| Locate the project | The first directory containing `settings.gradle.kts` |
| Prepare the runner | Ubuntu, Temurin JDK 17 and Gradle 8.7 |
| Assemble | `gradle assembleDebug` with an `app` module |
| Test | `gradle testDebugUnitTest` and the HTML test report |
| Collect artifacts | `tabibak-debug-apk` and `junit-test-report` when available |

The workflow accepts manual runs and pushes to `main` or `master`. The [React Native application](https://github.com/0xDraculus/qatrati-app) uses Expo's native build tools and has its own [Android workflow](https://github.com/0xDraculus/qatrati-app/blob/main/.github/workflows/build-apk.yml).

[Qatrati project guide](https://github.com/0xDraculus/qatrati-app2)
