---
name: build-and-verify
description: >-
  Use this skill when building, testing, or cross-compiling the Windows relay
  executable (gecko-relay.exe) or building and testing the Android GeckoView
  application.
---

# Build and Verify Runbook

## 1. Windows Relay Server (`windows-server/`)

1. Run unit, SSRF, and deterministic AEAD wire-vector tests natively:
   ```bash
   cd windows-server && go test -v ./...
   ```
2. Cross-compile the standalone Windows x64 executable (`gecko-relay.exe`):
   ```bash
   cd windows-server && GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o dist/gecko-relay.exe ./cmd/gecko-relay
   ```
3. Verify the output binary header (`PE32+ executable (console) x86-64, for MS Windows`):
   ```bash
   file windows-server/dist/gecko-relay.exe
   ```

## 2. Android Hardened GeckoView App (`android-app/`)

Requires **JDK 17+** (`JAVA_HOME`) and **Android SDK API 35** (`ANDROID_HOME`).

1. Run `:relay` crypto/protocol unit tests (verifies exact hex test vectors against Go):
   ```bash
   cd android-app && ./gradlew :relay:testDebugUnitTest
   ```
2. Assemble Debug & Release APKs:
   ```bash
   cd android-app && ./gradlew :app:assembleDebug :app:assembleRelease
   ```
3. Confirm R8 keeps `SnakeYAML` in release builds:
   - Check `android-app/app/proguard-rules.pro` contains `-keep class org.yaml.snakeyaml.** { *; }`.

## 3. Post-Verification State Update
Update [../../../docs/ai/PROJECT_STATE.md](../../../docs/ai/PROJECT_STATE.md) with any changed commands, versions, or test results.
