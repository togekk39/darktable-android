<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# Android native engine execution test

## Phase A1

Run these Bash commands from the repository root on Linux with JDK 17,
Gradle 8.14.4, Android SDK 35, build tools 35.0.0, platform tools, NDK
27.2.12479018 and the [bootstrap prerequisites](../mobile/dependencies/ENGINE_BOOTSTRAP.md).
The [CI staging action](../.github/actions/stage-android-engine/action.yml)
lists the host packages. Set `ANDROID_SDK_ROOT` first. Use an isolated test
directory and debug signing. Keep it private and reuse it for subsequent
installs with the same debug certificate. No release signing inputs are needed.

### Build and verify both APKs

```bash
set -euo pipefail
unset ANDROID_KEYSTORE_PATH ANDROID_KEYSTORE_PASSWORD ANDROID_KEY_ALIAS ANDROID_KEY_PASSWORD
git rev-parse HEAD
git submodule update --init --recursive -- src/external/{LibRaw,OpenCL,libxcf,lua-scripts,rawspeed,whereami}
work=$(mktemp -d)
echo "$work"
python3 -B mobile/tools/assemble-source.py --source . --output "$work/review-a1-upstream" \
  --manifest mobile/upstream-lock.json --verify-only
export ANDROID_USER_HOME="$work/android-user" GRADLE_USER_HOME="$work/gradle-user"
export ANDROID_NDK_HOME="$ANDROID_SDK_ROOT/ndk/27.2.12479018"
export PATH="$ANDROID_SDK_ROOT/build-tools/35.0.0:$ANDROID_SDK_ROOT/platform-tools:$PATH"
export DT_MOBILE_VCPKG_ROOT="$work/vcpkg" DT_MOBILE_VCPKG_INSTALLED="$work/installed"
export DT_MOBILE_ENGINE_BUILD="$work/build" DT_MOBILE_ENGINE_BUILD_TYPE=Release
export DT_MOBILE_VCPKG_CLEAN_AFTER_BUILD=1 VCPKG_MAX_CONCURRENCY=4 CMAKE_BUILD_PARALLEL_LEVEL=4
export VCPKG_DOWNLOADS="$work/downloads" VCPKG_DEFAULT_BINARY_CACHE="$work/binaries"
mkdir -p "$ANDROID_USER_HOME" "$GRADLE_USER_HOME" "$VCPKG_DOWNLOADS" "$VCPKG_DEFAULT_BINARY_CACHE"
python3 -B -m unittest discover -s mobile/dependencies/tests -v
mobile/dependencies/build-android-engine.sh
cmake --install "$DT_MOBILE_ENGINE_BUILD" --config Release --prefix "$work/engine-install" --strip
python3 mobile/dependencies/stage-android-runtime.py --prefix "$work/engine-install" \
  --library-root "$DT_MOBILE_VCPKG_INSTALLED/arm64-android/lib" \
  --lensfun-data "$DT_MOBILE_VCPKG_INSTALLED/arm64-android/share/lensfun/version_1" \
  --ndk "$ANDROID_NDK_HOME" --output "$work/runtime-stage"
gradle --max-workers=2 --console=plain -p android -PdarktableRuntimeStage="$work/runtime-stage" \
  :app:assembleDevDebug :app:assembleDevDebugAndroidTest :app:verifyDevDebugPrebuiltRuntimeApk
pair=(--stage "$work/runtime-stage" --native-build "$DT_MOBILE_ENGINE_BUILD"
      --apk android/app/build/outputs/apk/dev/debug/app-dev-debug.apk
      --test-apk android/app/build/outputs/apk/androidTest/dev/debug/app-dev-debug-androidTest.apk)
python3 mobile/tools/test-android-engine.py "${pair[@]}" --report "$work/engine-apks.json"
```

The audit runs the existing final APK verifier against the exact stage. It
checks runtime hashes, dependencies, ARM64 ELF loads, JNI and module symbols,
native version, package IDs, API floor, ZIP alignment and matching signatures.
The main APK uses extracted native libraries. `zipalign -c -P 16 4` checks
uncompressed entries. All runtime ELF load segments must independently support
16 KiB pages. The package-only JSON records `androidExecution: NOT RUN`.
Fresh keys and build metadata can change APK hashes between runs.

### Run on ARM64 Android

Use an unlocked ARM64 test device running Android API 26 or later. Enable USB
debugging, authorize the host and choose its serial from `adb devices -l`.
Use a clean test profile. The installer uses `-r -t` for the `.dev` package
and its test APK. A differently signed development release conflicts with
this package ID. The runner never uninstalls an existing app or clears data.

```bash
rev=446c736a38fb14f51343605c0780d347dc602f89
curl -fL "https://codeload.github.com/gopro/gpr/tar.gz/$rev" -o "$work/gpr.tar.gz"
echo "ddb09f4910f07f43e7d93dbda41d20a6af572be5ac7032052f2fa24b33aeeb0c  $work/gpr.tar.gz" | sha256sum -c -
mkdir -p "$work/gpr"
tar -xzf "$work/gpr.tar.gz" -C "$work/gpr" --strip-components=1 "gpr-$rev/data/samples/Fusion/GPBK7066.GPR"
gpr="$work/gpr/data/samples/Fusion/GPBK7066.GPR"
echo "c03eccdc334dc5b35cf6385799b219f4c9a0bc18ccbe70fe433237d98f352247  $gpr" | sha256sum -c -
adb devices -l
read -rp 'ARM64 test serial > ' SERIAL
python3 mobile/tools/test-android-engine.py "${pair[@]}" --serial "$SERIAL" \
  --gpr "$gpr" --report "$work/device.json"
```

On an ARM64 emulator, append `--emulator-mode` with the actual image, host
architecture and acceleration or diagnostic options. The boot wait defaults
to 300 seconds. A connected ADB transport alone is insufficient. Check
`adb -s "$SERIAL" shell getprop sys.boot_completed` for `1`. On failure,
capture the emulator startup error and relevant lines from
`adb -s "$SERIAL" logcat -b crash -d -t 100`. Keep serials, photos, private
paths and raw logs out of public reports. Use a new report filename per run.

The runner installs and launches the app and verifies the uploaded GPR
before running the Fusion GPR and generated PNG JNI tests. It also requires
two Compose cases for unavailability and cancellation. Both JNI tests check
real preview edits, exact undo/redo, full-size PNG and JPEG decoding,
close/reopen and unchanged source bytes. Missing runtime
data, malformed GPR and cancellation must produce explicit failures. A
successful report requires the exact runner counts, no skipped tests and
completed native reports for the current run. The device JSON includes the
ADB commands, device configuration, hashes, dimensions and failure phase.
The PNG fixture is generated on Android, so its hash is recorded at runtime.
This covers private app files. Picker, share and physical-device UI acceptance
remain [A2](../docs/darktable-android-roadmap.md).

### A1 validation on 2026-12-14

The base is `7a537c2aceb5826c0f53fa9aa25095579b12d6f3` (merged PR #16)
with local A1 changes. The isolated native build used that base and the
unchanged darktable lock `932be3daa01f0d1bb765bcf2bb868acfcb995fb7`
with RawSpeed `0247e2382cabbb3bb3f74b482e208e027a6c41b8`.
The roadmap's PR #15 snapshot is historical.

**APK verification passed.** The commands above built a Release engine and
two `devDebug` APKs for ARM64, minimum API 26, target API 35. The isolated
build identified itself as `7a537c2ace-dirty` in both `version_gen.c` and
`libdarktable.so`. The native source checkout was clean. The verifier matched
all 830 assets and 115 engine libraries including 111 plugins, plus the pinned
app library. The audit checked 31 JNI exports, core and plugin entry points,
16 KiB ELF and ZIP alignment, the instrumentation target and both v2 signatures.

| Input | SHA-256 |
| --- | --- |
| Main APK (43,397,446 bytes) | `fedad4fbe5d997ae6bc04c28d10cdeb8e6489410717cd11ec786ff37f416336f` |
| Test APK (1,363,137 bytes) | `2500378a96bf16f6710080ee187f403185afa45c44d8fb6f853d8fdd4dfe4524` |
| Shared debug certificate | `ad867bef3599873cd1c42f13d4aa8958949de164d0f053404e5bee3951b5c2a7` |
| Stage manifest | `95a0cd4b7f8fc7e08321e3458d2f6fd1b34321de16f19fbe12497df872c1abc1` |
| Module list | `730248ccec6bd25f5883cd1cf4fe35f71fa673cda1269514d47f5533344a6a07` |

**ARM64 execution passed.** The [boot investigation](#a1-boot-investigation)
below describes the guest. The final run used the APK pair above and the
verified Fusion sample from the pinned archive. It reported `phase=complete`,
`package=PASS` and `androidExecution=PASS`. Both JNI methods and both Compose
tests passed in that run, with zero failures and zero skips.

```bash
python3 mobile/tools/test-android-engine.py "${pair[@]}" --serial emulator-5554 \
  --gpr "$work/gpr/data/samples/Fusion/GPBK7066.GPR" \
  --emulator-mode 'AOSP arm64-v8a-28_r02, Emulator 37.3.10 x86_64 TCG, SwiftShader, -singlestep -icount shift=0,align=off,sleep=on' \
  --boot-timeout 300 --report "$work/a1-device-final.json"
```

An initial `adb exec-in` transfer returned success after writing only
2,189,308 of 3,056,384 bytes. The test rejected this prefix at
`source-hash-before`. The runner now uses `adb shell -T` and verifies the
private file's SHA-256 before starting instrumentation. The one-hour test
timeout uses the Android clock. The host allows up to two hours per
instrumentation invocation under emulation.

The GPR method passed all 47 phases with capability bits 3. Missing
`darktablerc`, malformed input and requests on a cancelled session were
rejected. No cancelled export was published. The GPR retained the pinned
SHA-256 after export and after final close. The 192×185 RGBA preview changed
from `a54528b1facfee9f4dc183146918d2f5d4bf2c80dacd78073c26f0b37e88a53f`
to `2ce70d1de7672faba7f1f56829c3bffed8aefa71462dc638883524170f9334a1`
after exposure. Undo and redo restored the corresponding pixels exactly.
Reopening the original restored the first hash.

The generated PNG passed 67 phases with 24 previews and six pixel edits.
Its source SHA-256 remained
`c6ef76f2260d8d96a8882e8687599dc433b2e76719450e1196c1f76920bcb5ec`
through final close. Adding one stop to the color-adjusted image changed
the RGB preview from
`c5d6cdeee75d37b32e023dbeda7761b3ba5dac3fdc2f451b10099a0a4ce47c51`
to `45c890efd8cdbf774864187e370664566a89039466bf6d296243a6a55f11c35b`.
Undo and redo reproduced each preview exactly. Reopening the original
restored its default exposure.

Android decoded all four native exports and checked their MIME types and
dimensions. After copying all four files out with `adb exec-out run-as`,
an independent host check confirmed the dimensions, file hashes and
nonuniform pixels. These hashes identify the files from this run. Repeating
the generated PNG test produced different file hashes, with timestamps
in the metadata changing between runs. ImageMagick `compare -metric AE`
found zero differing pixels across runs for each format.

| Input | Export | Pixels | Bytes | SHA-256 |
| --- | --- | --- | ---: | --- |
| Fusion GPR | PNG | 3104×3000 | 15,563,274 | `eff130ee491ff23fcd7e1f9135201d86d44f3b4a94545a3be1802b42d9d53f57` |
| Fusion GPR | JPEG | 3104×3000 | 4,137,953 | `212e911ebdc262dfb73bbf1f5e83f9f3b3806cd60454dbf588e9e3d11de05ce5` |
| Generated PNG | PNG | 32×24 | 15,375 | `2691c7dda486f15cd3a78232c58a0fb2e5eef3d5357d6df9f11c6d1d24e7f6ce` |
| Generated PNG | JPEG | 32×24 | 15,391 | `b022e6ba1b27a0b67c0e44660f20b4a16bfa163cddacac966b788e5470dbd169` |

Both Compose tests passed. The editor disabled opening a photo and showed
an error when the engine was unavailable. During rendering, cancellation
remained reachable and mutating actions were disabled. Coverage is limited
to the ARM64 API 28 diagnostic guest with 4 KiB pages. Performance, 16 KiB
device execution and the physical-device UI workflow in A2 remain untested.

**Regression checks.** The following commands used the local A1 sources.
The JVM tests use the host SDK 35/i7 JAR, SHA-256
`33c2d7cc4186d4605269d5d411fa1818972c5b30a9f70bfbbd3d430b076af52f`.
The [base CI build](https://github.com/togekk39/darktable-android/actions/runs/49322772465/job/151770322476)
hit HTTP 429 downloading it. The Google-hosted Maven Central mirror provided
identical bytes. Only this exact artifact version uses that additional source.

```bash
gradle --max-workers=2 --console=plain -p android :app:compileDevDebugAndroidTestKotlin \
  :app:testDevDebugUnitTest :app:testDevReleaseUnitTest :app:lintDevDebug :app:lintDevRelease
python3 -B -m unittest discover -s mobile/tests -p test_source_assembly.py -v
python3 -B -m unittest discover -s mobile/dependencies/tests -v
```

| Check | Result |
| --- | --- |
| Source isolation | The upstream verifier and `git diff --check` passed. All six selected submodules matched their gitlinks. No changes to the upstream lock, patches, image processing code or codecs. |
| JVM and Lint | With and without the prebuilt stage, Debug and Release each passed 198 tests, zero skips, 0 lint errors and 19 warnings |
| Source assembly and runtime tooling | 17 and 48 tests passed respectively |
| Standalone native CTest | 5 mobile, 2 introspection, 1 module layout and 1 sidecar test passed |
| Desktop adapter on the base | [Debug](https://github.com/togekk39/darktable-android/actions/runs/49322772465/job/151770321808) and [Release](https://github.com/togekk39/darktable-android/actions/runs/49322772465/job/151770322398) each passed 27/27 |
| Local desktop Release | 27/27 passed with `OMP_WAIT_POLICY=PASSIVE OMP_THREAD_LIMIT=2 ctest --test-dir "$host_build" -R '^dt_mobile_' --output-on-failure` after the [CI adapter build](../.github/workflows/android-ci.yml) |

Local retries used the installed Lensfun database under the build's
`share/lensfun` and limited CPU contention after a 600 s timeout. The engine
test took 419.14 s with the original limit. A supplemental SDK 35 Robolectric
run invoked the two Compose methods and both JNI methods against a Linux
Release build. It used a host-only shim for Robolectric's recursive asset
listing, a small data set and native graphics. The PNG and GPR methods passed
67 and 47 phases respectively, including both decoders and source hashes.
This uncovered obsolete field counts in the PNG test. The updated check
includes all eleven default blending and mask fields on each color module.

#### A1 boot investigation

The x86-64 Linux host had a four-CPU quota, 16 GiB
of RAM and no `/dev/kvm`. Emulator 37.3.10 (16970787) used the official
AOSP `arm64-v8a-28_r02.zip` image (SHA-1
`e209114dd0dfc2f4e0d328f5fd7367fec39ee1bd`, Linux 4.4.302), two guest CPUs
and 2048 MiB of RAM. The standard launcher failed before guest startup.

```text
emulator -accel-check
3
KVM requires a CPU that supports vmx or svm
emulator -avd a1 -port 5554 -no-window -no-audio -no-snapshot -no-boot-anim -gpu swiftshader_indirect -accel off -show-kernel -logcat '*:W'
FATAL        | Avd's CPU Architecture 'arm64' is not supported by the QEMU2 emulator on x86_64 host. System image must match the host architecture.
```

The [raw AArch64 backend diagnostic](../mobile/dependencies/PORTING_STATUS.md)
used the SDK's `qemu-system-aarch64-headless` with the Ranchu machine,
`cortex-a57`, SwiftShader, Vulkan disabled and no PCI audio device.
The host device tree mapped the MMIO disks with system root `/dev/vda1`
and vendor `/dev/block/platform/a003e00.virtio_mmio/by-name/vendor`.
The kernel command line included
`androidboot.boot_devices=a003600.virtio_mmio,a003e00.virtio_mmio`.
The system, vendor, kernel and ramdisk images were unchanged.
In normal software emulation ADB came
online, but `sys.boot_completed` stayed empty past 300 s. Zygote was stopped.
The crash buffer included these lines before any app installation.

```text
01-01 00:02:41.073  1327  1327 F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x184 in tid 1327 (audioserver), pid 1327 (audioserver)
01-01 00:03:03.989  1408  1431 F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0xffffff8eea2b9001 in tid 1431 (HwBinder:1408_3), pid 1408 (audio@2.0-servi)
```

A fresh writable overlay and `-singlestep -icount shift=0,align=off,sleep=on`
reached `sys.boot_completed=1` after about 34 minutes of host time. The
emulator's later launcher message was `Boot completed in 2226441 ms`. ADB
reported API 28, `arm64-v8a`, `aarch64`, 4096-byte pages, SELinux enforcing
and both Zygote and SurfaceFlinger running. The [standalone instruction
probe](#optional-arm64-emulator-instruction-diagnostic) exited 0 with
`canaries=preserved all65536values=exact`. These diagnostics cannot establish
a single cause for the previous PR's timeout or predict hardware performance.

## Phase A2

**PASS on a physical device, as reported by the user after
[PR #18](https://github.com/togekk39/darktable-android/pull/18).** The report
did not specify the tested APK hash, device, API, page size or individual
checklist results. The local build record below predates this confirmation.
Use [B1](#phase-b1) for performance measurements.

Use a dedicated physical ARM64 phone running Android API 26 or later. Keep
the screen unlocked and authorize USB debugging. Use the A1 environment,
verified runtime stage and [pinned GoPro Fusion fixture](#run-on-arm64-android).
Install ImageMagick on the host for independent PNG decoding. The A1 and A2
apps share a package ID. Use a clean test phone if the signing keys differ.
Keep existing apps and data intact.

### Run the phone checklist

From the repository root, build the non-debuggable development APK using the
same source revision as the engine. Local builds here use the debug key.
For an already installed, matching APK, skip the install command.

```bash
commit=$(git rev-parse HEAD)
gradle -p android --max-workers=3 --console=plain -PdarktableRuntimeStage="$work/runtime-stage" \
  :app:assembleDevRelease :app:verifyDevReleasePrebuiltRuntimeApk
apk=android/app/build/outputs/apk/dev/release/app-dev-release.apk
digest=$(sha256sum "$apk" | cut -d' ' -f1)
adb devices -l
read -rp 'Physical test phone serial > ' SERIAL
adb -s "$SERIAL" install "$apk"
python3 -B mobile/tools/test-android-engine.py --ui-release "$commit" "$digest" \
  --stage "$work/runtime-stage" --apk "$apk" --serial "$SERIAL" --gpr "$gpr" \
  --report "$work/a2-ui.json"
```

For a published APK, use the full commit and SHA-256 from its successful
development release job. Verify the downloaded file before installation.
Omit `--stage` only when relying on that job's runtime verification. The
report then marks local stage verification as unperformed. A moving
`dev-latest` tag alone cannot identify the tested build.

Use a fresh report path each time. A failed stage check records `FAIL` and
stops before device access. The runner checks the installed APK, device and
fixture, then creates a unique folder in Downloads. Follow the terminal
prompts on the phone and answer `pass`, `fail` or `blocked`. Interrupting
an incomplete run preserves any failure already recorded.

1. Open the GPR in the Android picker. Save all three PNGs in the indicated
   folder with both maximum dimensions at zero and identical encoder settings.
   Save `baseline.png` before edits. Adjust exposure, white balance and AgX.
   Check rotation, Home/Recents and activity recreation via app language.
2. Crop to the center 75% on both axes. Undo the crop for `edited.png`
   (3104×3000), then redo it for `cropped.png` (2328×2250). Reopen both
   outputs and switch back to the GPR. Share the GPR and its extensionless
   copy through a file manager. Confirm recovery from the truncated GPR.
3. Cancel an active export and check Undo, the destination and the earlier
   outputs. The editor waits for synchronous encoding or writing to return
   before cleanup. A provider can refuse deletion of the new document.
   Close and reopen the editor. Test revoked write access and a full quota
   using disposable provider storage. Leave the phone's own storage alone.
   Mark unavailable scenarios or a missed cancellation window `blocked`.

The JSON separates operator observations from measured evidence. It records
device model, API, ABI, page size, hashes, decoded dimensions and pixel
signatures. Both full-size PNGs must have nonuniform and different pixels.
The runner rechecks the inputs, exports and installed APK and counts app
crashes and ANRs in the Android event buffer. Logs can roll over, so verify
stability and unexpected native exceptions on the phone as well. The report
excludes raw logs, photos and device serials. The test folder stays on the
phone for inspection.

### A2 local validation before the phone test

**BLOCKED — Android execution.** Base `c77a3b1b1d6225bac31caee30093a8f68fbdd7de`
([PR #17](https://github.com/togekk39/darktable-android/pull/17)) plus local
Android changes, upstream `932be3daa01f0d1bb765bcf2bb868acfcb995fb7`.
The [signed development build](https://github.com/togekk39/darktable-android/actions/runs/49425254839/job/152135819654)
predates the cancellation fix. This run reused its verified ARM64 engine.
All 116 native libraries and 830 runtime assets matched byte for byte in
both local APKs. The module list matched the CI digest
`730248ccec6bd25f5883cd1cf4fe35f71fa673cda1269514d47f5533344a6a07`.
APK v2 signature and 16 KiB alignment checks passed. The local signing
certificate differs from the published certificate.

| APK | SHA-256 |
| --- | --- |
| Published base | `84b1c48add51a56047e19b9902673a01c18a8547ba9ca50835bb49063c40faa5` |
| Local devRelease with fix | `087052e92d1c41ded0f99b5d4bdd891e70d192b05e48026a718d3b15a24796af` |
| Local devDebug | `fad248ce7898460598dbb2fe547da48c20fc26645c62d24e67bec2433d315526` |
| Local devDebugAndroidTest | `b225d9b11fb80cec1ba795ea830e810ad958087cbde8b58b025fc6b1ca08064d` |

The command above with the local APK and no `--serial` passed package and
stage verification. `adb devices -l` listed no devices and
`adb -d get-serialno` returned `error: no devices found`. No physical UI,
device page size, source integrity after editing, output pixels or stability
results are available. A1 emulator results do not satisfy this gate.

The [base Android CI job](https://github.com/togekk39/darktable-android/actions/runs/49425254638/job/152135819127)
hit HTTP 429 fetching the Robolectric SDK. With dependencies cached, these
local checks passed. The unit and lint tasks also passed without the stage.

```bash
gradle -p android --max-workers=3 --console=plain --offline -PdarktableRuntimeStage="$work/runtime-stage" \
  :app:testDevDebugUnitTest :app:testDevReleaseUnitTest :app:lintDevDebug :app:lintDevRelease \
  :app:assembleDevDebug :app:assembleDevDebugAndroidTest :app:assembleDevRelease \
  :app:verifyDevDebugPrebuiltRuntimeApk :app:verifyDevReleasePrebuiltRuntimeApk
python3 -B -m unittest discover -s mobile/dependencies/tests
python3 -B -m unittest discover -s mobile/tests -p test_source_assembly.py
```

Each variant passed 205 JVM tests with zero skips, 0 lint errors and 19
warnings. Seven SDK 35 Robolectric cases use a test encoder and document
streams to exercise cancellation, replacement, cleanup and write errors.
Before the fix, canceling during encoding discarded the session and returned
the editor to `Empty`. Runtime tooling passed 56 tests, source assembly passed
17 and the standalone host suites passed 9 CTest cases. The Android
instrumentation APK was built. That local run had no attached phone.

## Test on the phone

1. Install the [engine-enabled development APK](README.md#download-a-development-apk)
   on an unlocked physical ARM64 Android 8.0 or newer phone. A temporary PR
   signing key may conflict with an installed development build. Keep your
   existing data safe if Android refuses the update.
2. Open the app with no photo selected. Tap **test RAW performance** and
   **start quick check**. In Traditional Chinese, use **RAW 效能測試** then
   **開始快速測試**.
   The first run needs a network connection to fetch a 31 MB RAF from the
   pinned darktable-tests revision on GitHub. A verified copy stays in
   the app cache until Android or the user clears it. No photo picker,
   computer, ADB, root access or USB debugging is needed.
3. Keep the screen open with the same power source. The quick check runs
   one sampled workflow per input, three full-resolution PNG exports in
   total. Each workflow checks the source and cached hashes, preview
   changes, exact undo/redo, PNG dimensions and sampled decoding. The app
   deletes each temporary PNG. Quick measurements include sampling overhead.
4. Tap **save b1.json** and choose a destination in the system file picker.
   The app sends no results to a server. Save the latest report before
   starting a new run. **new full test** is optional. It can heat the
   phone considerably. It runs one warmup and 20 alternating pairs per
   sample (123 exports in an uninterrupted run).

### Interruptions and recovery

The test checks power, battery health, Android thermal status (API 29+)
and system low memory at workflow boundaries and every two seconds during
processing. Moderate or higher thermal status or a battery overheat signal
stops the run. Cancellation can take time while native code returns.
Before starting another workflow it also stops if the native heap is at
least 1 GiB or a quarter of total RAM, whichever is lower. This precaution
applies between sessions so a temporary peak during export can subside.

After an interruption, save the report. Let the phone cool and restore the
same power source. For a memory stop, let the app process restart first.
Choose **resume** to keep completed work on the same APK and device.
The app resumes its private checkpoint, never an imported file. A partial
pair is discarded and retried. Full runs warm up again on the unfinished
sample. Starting a new test replaces the checkpoint. Older v1 reports
stay readable but cannot be resumed. Incomplete, segmented and quick
results are useful for diagnosis only.

### Reading the on-device report

The `darktable.android.on-device.v2` report records the APK digest, model,
Android API, ABI, page size, power source and battery temperature in tenths
of a degree Celsius. Each entry in `benchmarks` includes the fixture digest,
preview hashes, enabled module digest, full dimensions and trials. Quick
checks have one diagnostics row per sample. Only a full set of 20 pairs
has nearest-rank p50/p95 summaries. Each trial identifies its segment.
Operation times end at the draw of the updated benchmark preview. The
screen shows single or control timings in milliseconds
and sampled peak PSS in MiB. The JSON keeps wall times in nanoseconds,
process CPU in milliseconds, RSS and PSS in KiB, and heap and disk sizes
in bytes. RSS is a process-wide high-water mark. Sampling can miss peaks
between 250 ms readings. Compare `nativeBeforeOpenBytes` and
`nativeAfterCloseBytes` with the sampled peak. Android thermal status
uses -1 when unavailable. A safety stop includes a `stopReading`.
After unexpected process loss on API 30+, `exitReason` may give the
matching Android exit category. The report excludes traces and logs.

On-device diagnostic trials include `exportStages`. All durations are
wall times in nanoseconds. `nativeNs` covers the native export call,
including setup, metadata and cleanup. The following intervals are
parts of that call and must not be added to it again.

- `pipelineNs` measures pixel processing.
- `packNs` includes cache trimming and conversion to 8-bit pixels.
- `pngEncodeNs` covers the PNG writer, including headers, filtering,
  compression and checksums, excluding time in `fwrite` and `fclose`.
- `tempWriteNs` covers those buffered writes and close operations on the
  temporary file. This does not measure durable storage latency.

`publishNs` separately measures copying the completed file through the
document provider, including opening and closing the streams. `exportNs`
still covers the whole operation through the next draw. `outputBytes`
records the final file size. `packedInPlace` identifies reuse of the
finished float buffer and `pngWorkers` gives the configured PNG worker
count. Controls and the external runner keep their original metrics.
On eligible full-size CPU exports, Bayer and X-Trans RAW images can
use smaller working buffers for point operations and full-frame flips
that preserve the axes. A transpose, crop or blend can require the
regular path. The PNG worker policy is independent of buffer reuse.

On-device trials include `diagnostics.previewStages` entries for
`firstPreview`, `exposure`, `undo` and `redo`. Each records `controlsNs` for
refreshing the editing controls and `previewNs` for obtaining the bitmap.
The first preview also reports `copyNs` and `openNs`. Subsequent actions
report `changeNs` and `historyNs`. These intervals exclude the final draw.
Inside `controlsNs`, `controlsBuildNs` measures native control generation,
`controlsCopyNs` measures the UTF-8 transfer to the JVM and `controlsReadNs`
covers the snapshot comparison and any JSON parsing. A `controlsReused`
value of true means the complete UTF-8 payload matched one of the last
two cached descriptions. A bitmap hit and a controls hit are independent.
Within `controlsBuildNs`, `controlsGeometryNs` covers the crop input check,
`controlsScalarNs` covers parameters and editor actions, `controlsBlendingNs`
covers blend and mask options, and `controlsDetailNs` covers the remaining
controls such as curves, white balance and lens metadata. Lock acquisition,
module labels and the final string copy are outside these four intervals.

Each preview entry and `diagnostics.exportStages` contain a `modules` array
in processing order. Each row records the operation (`op`), its `instance`,
elapsed wall time (`elapsedNs`) and whether it reused processed pixels
(`reused`). Module times exclude upstream modules. X-Trans demosaicing
includes the cache lookup and all processed bands. A whole bitmap hit
sets `previewReused` to true and leaves `modules` empty. Module times are
part of `previewNs` or `pipelineNs`, so do not add them to those totals.
Expand the module table in a quick check to compare the first preview
and export in milliseconds. The saved JSON retains all four previews
and individual calls, including repeated instances.

Tap a module row marked with a plus sign for processing steps.
Demosaicing opens first. The table also compares control refresh steps
for Undo and Redo. Older reports can still show module totals.
Each new module row includes a `stages` object. Its wall times in
nanoseconds accumulate across calls and fall within `elapsedNs`.

- `lookupNs` measures the X-Trans preview cache probe.
- `inputNs`, `processNs` and `finishNs` cover CPU input preparation,
  module processing and post-processing respectively.
- `copyNs` covers writing completed export bands back to the image.
- `calls` counts CPU processing calls. `bands` counts demosaic passes
  over image regions or export bands. A single call can span many bands.
- `directBands` counts export bands where colorout writes the finished
  pixels into the consumed input after converting RGB to Lab in scratch.
  Those bands do not require a copy back.
- `inputDetails.transformNs` and `inputDetails.histogramNs` measure the
  input color conversion and histogram steps within `inputNs`.
  `processDetails.kernelNs` measures the module callback, including any
  internal tiling. `finishDetails.blendNs` covers blend preparation and
  application within `finishNs`.
- In `processDetails`, `profileNs` covers the input or output color profile
  conversion. Input color also records `dngLookNs` for the DNG look table.
  Output color records `encodeNs` for output transfer and clipping. The
  PNG encoder has its own `pngEncodeNs` outside the pixel pipeline.

For demosaicing, `stages.processDetails` breaks down part of `processNs`
into `interpolateNs`, `borderNs`, `resampleNs` and `storeNs` (preview cache
write). A step can be zero if skipped or measured inside another step,
for example when an algorithm handles borders during interpolation.
Setup and dispatch can leave some time unclassified. Avoid adding any
nested timings to their parent.

For Markesteijn, `processDetails.skippedRows` counts overlapping output
rows discarded by outer tiling. Input samples on those rows are still
available to the interpolation kernel. The separate `stages.tileWorkers`
object sums elapsed time across parallel tiles for loading (`loadNs`),
green interpolation (`greenNs`), refining the colors (`refineNs`),
directional derivatives (`derivativeNs`) and direction selection
(`selectNs`). These intervals can overlap across threads. Compare them
with each other and use `interpolateNs` for the elapsed time on the phone.

Compare reports from this mode using the same physical phone and conditions.
Sessions reopen within the same app process. Cold and warm activity starts,
system crash and ANR logs, and independent package verification require an
external runner. Even on success, `package` stays `NOT AUDITED` so the
[external comparison](#compare-two-complete-suites-offline) rejects these
reports. A complete phone report is useful for investigating editing costs
while the full Phase B gate remains pending.

The dev flavor alone includes the test activity, private provider and Internet
permission. Its [A1 build](#build-and-verify-both-apks) uses host CMake, a C++
compiler and Python to generate the two GoPro resources with the pinned
reference SDK. The resulting APK includes the MIT notice. The Android engine
continues to use RawSpeed. The first-run HTTPS request is limited to the
fixed RAF URL. All three files must match their expected sizes and hashes.

### Check RAF preview speed

Compare quick checks on the same cool phone with the same power source.
In the RAF row, check that `previewWidth`, `previewHeight`, `baseline`,
`edited` and `exposure` still match. Compare `firstPreview`, `exposure`,
`undo` and `redo` individually. The first timing includes opening the
document. A quick check gives one observation per operation. It cannot
establish p50 or p95.

For a manual check, open an X-Trans RAF with Markesteijn demosaicing.
Change exposure, undo, then redo. Change the RAW white balance and check
that the preview changes again. Undo that change and verify the previous
colors return. Export a full-size PNG and check its dimensions.

The mobile engine can retain one scaled demosaic result per open photo
up to 64 MiB (about 43 MiB for the 2048 × 1365 fixture preview). It
checks the prepared sensor samples, sensor pattern, render area, scale,
tiling and demosaic settings before reuse. A file export discards the
buffer and runs the full pipeline. Check both the sampled peak and the
native allocation after closing the photo.

For the first preview, compare the same RAF at 2048 and 1024 pixels on
the long edge. Check both one-pass and three-pass Markesteijn, including
on a phone where the engine splits the sensor into tiles. Look for seams
across fine detail. The mobile path keeps overlapping rows for the
resampler and falls back to the whole frame if a band cannot supply all
the required samples. Color smoothing and dual demosaicing use the
whole-frame path.

Compare `exportNs` and `sampledPeakPssKiB` across quick checks. For the
X-Trans IV sample, the full PNG should decode to 6240 × 4160. Compare
the decoded pixels and color profile. The default 8-bit RAW export uses
a different lossless PNG filter and compression strategy at level 5,
so file sizes and encoded checksums can change.

## Phase B1

Use one dedicated, unlocked physical ARM64 phone (API 26+) and one freshly
built pair from [A1](#build-and-verify-both-apks). Keep its shell variables
`work`, `pair` and `DT_MOBILE_ENGINE_BUILD`. The benchmark uses the real
Release CPU engine with OpenCL off inside `devDebug`. Rebuild the engine
after changing mobile patches. Keep the same APK pair throughout each suite.
Across builds, keep the same phone, OS, battery temperature band, power
source, power mode, orientation, brightness and background load. Record room
temperature and cooling conditions separately. Battery temperature is a
proxy for device temperature.
Do not use an emulator, simulated battery readings or fixed virtual clocks.

The runner installs both APKs with `-r -t` and repeatedly stops the development
app. Use a test profile without pending edits. An installed release with a
different signing certificate will block installation. The runner never
uninstalls the app or clears user data. It removes its private input copy
and each temporary export. The editor retains its normal source cache.

### Reproduce the three fixtures

The full-size dimensions below are decoded PNG outputs from the host engine.
The DNG is full-resolution Bayer data decoded by the pinned host reference
SDK from HERO7 `GOPR9231.GPR`. The phone opens that DNG directly. Fusion uses
the original GPR. The RAF is from the repository's pinned integration corpus.

| Input | Full size | Pixels | Host preview |
| --- | --- | ---: | --- |
| Fusion GPR | 3104 x 3000 | 9,312,000 | 2048 x 1979 |
| HERO7 DNG | 4000 x 3000 | 12,000,000 | 2048 x 1536 |
| X-Trans IV RAF | 6240 x 4160 | 25,958,400 | 2048 x 1365 |

From the repository root in the A1 shell, prepare the reference SDK in a
separate host build. The Android engine does not link this SDK.

```bash
git submodule update --init -- src/tests/integration
ref="$work/gpr-reference"
cmake -S mobile -B "$ref" -DCMAKE_BUILD_TYPE=Release -DDT_MOBILE_WITH_GPR_SDK=ON
cmake --build "$ref" --target dt_mobile_gpr --parallel 2
samples="$ref/_deps/dt_gpr_source-src/data/samples"
echo "0c2003137feb0ca7c9a8adf6cd832bc8fba7ff1b89cf5d77822b22558b9a20fe  $samples/HERO7/GOPR9231.GPR" | sha256sum -c -
python3 - "$ref" "$work" <<'PY'
import ctypes as c
import os
from pathlib import Path
import sys
build, work = map(Path, sys.argv[1:])
source = build / "_deps/dt_gpr_source-src/data/samples/HERO7/GOPR9231.GPR"
sdk = c.CDLL(str(build / "libdt_mobile_gpr.so"))
sdk.dt_mobile_gpr_prepare.argtypes = [c.c_char_p, c.c_char_p, c.POINTER(c.c_char_p), c.c_char_p, c.c_size_t]
temporary, error = c.c_char_p(), c.create_string_buffer(512)
if sdk.dt_mobile_gpr_prepare(bytes(source), bytes(work), c.byref(temporary), error, len(error)):
    raise SystemExit(error.value)
try:
    os.link(temporary.value, work / "hero7.dng")
finally:
    sdk.dt_mobile_gpr_cleanup(temporary)
PY
```

### Measure one phone

Choose the battery limits in tenths of a degree Celsius before the first
trial. Use the same limits for all runs. Stabilize the phone between fixtures.
Each invocation needs a new report path.

```bash
adb devices -l
read -rp 'Physical phone serial > ' SERIAL
adb -s "$SERIAL" shell dumpsys battery
read -rp 'Minimum and maximum battery temperature in tenths of a degree C > ' LOW HIGH
bench=(python3 mobile/tools/test-android-engine.py "${pair[@]}" --serial "$SERIAL"
       --battery-range "$LOW" "$HIGH" --iterations 20)
"${bench[@]}" --benchmark-suite "$samples/Fusion/GPBK7066.GPR" "$work/hero7.dng" \
  src/tests/integration/images/xtransIV.raf --report "$work/b1.json"
```

The suite checks all three file hashes before contacting Android. It installs
the audited pair once and uses one ADB transport ID. Keep the phone connected.
An interactive terminal pauses between fixtures for cooling. Unattended runs
continue immediately. Both modes enforce the same temperature and power checks.
The runner saves each completed fixture's trials and summary under
`benchmarks.gpr`, `benchmarks.dng` or `benchmarks.raf` before moving to
the next input. Use the report as a baseline only when
`package` and `androidExecution` both say `PASS` and `phase` is `complete`.
On failure, keep the partial report, including `activeFixture` when present,
and repeat the suite with a new report path.

For a single input, the original command still produces a standalone report.

```bash
"${bench[@]}" --diagnostics --benchmark "$samples/Fusion/GPBK7066.GPR" 3104 3000 \
  c03eccdc334dc5b35cf6385799b219f4c9a0bc18ccbe70fe433237d98f352247 --report "$work/b1-gpr.json"
```

- The runner verifies both installed APK hashes before and after each fixture.
  One untimed setup workflow extracts runtime assets and populates the source
  cache. The first preview of **every** session is checked, including setup.
- `startup` uses Android's `am start -W` TotalTime in ms. Cold starts force-stop
  the package. Warm starts recreate the activity with the same PID. The runner
  checks LaunchState when available. This measures activity launch with
  existing app data. It excludes fresh-install extraction and RAW opening.
- Each instrumentation invocation starts a new editor process and waits for
  runtime initialization. `firstPreview` starts at content URI import, including
  the private copy. `exposure` adds 1 EV to the original value. Undo and redo
  must restore the exact corresponding pixels and history positions. The
  preview limit is 2048 x 2048. `export` writes a full-size PNG at quality 95
  through a private dev-flavor provider. The test checks its decoded bounds,
  a sampled decode and the hashes of the input and cached source.
- Operation times run from the editor command through the Compose draw of the
  updated state, in ns, with elapsed process CPU in ms. Touch dispatch, display
  scanout and external document-provider latency are outside these intervals.
  `workflow` includes the preview checks and optional resource collection.
- The suite always pairs diagnostics with controls. For a single input, omit
  `--diagnostics` for controls only. With diagnostics, each trial runs both
  modes, alternating their order. The test retains only a count and sampled
  maxima for PSS (KiB) and native heap allocation (bytes) at 250 ms intervals.
  Brief peaks can be missed. RSS is the process high-water mark in KiB.
  Cache size and available storage are snapshots in bytes before and after
  the workflow, while the output still exists.
- The summary uses nearest-rank p50/p95 for 20–100 trials per mode. At 20,
  p95 is the second highest observation. Increase the count for noisy tails.
  `pairedOverhead` summarizes each sampled run minus its paired control.
  It estimates the added diagnostics cost, including noise and possible negative
  differences. Both modes include the test harness and timing probes.
- Temperature excursions, power changes, unexpected pixels or modules, failed
  tests, or app crash/ANR events prevent a complete summary. Event counts
  cover the retained Android events buffer. Review any device alerts separately.
  Reports contain hashes, device model and numeric results. They omit serials,
  private filenames, image contents and raw logs. Keep fixture hashes private
  when substituting personal files.

### Compare two complete suites offline

After collecting a baseline and measuring a candidate on the same phone,
run the comparison on the two suite files. Each run needs its own verified
APK pair. Keep both source reports for the absolute values and build records.

```bash
python3 mobile/tools/test-android-engine.py --compare-benchmarks \
  "$work/b1.json" "$work/candidate.json" --report "$work/delta.json"
```

The command recomputes the summaries and rejects incomplete or inconsistent
trials, crash or ANR events, differences in recorded device details, upstream
revision, trial count, power source, temperature limits, modules, exposure
or preview pixels. Confirm the same physical unit and environmental conditions
separately. Reports omit device serials, so two identical models can match.

`afterMinusBefore` gives the candidate percentile minus the baseline percentile
in each metric's original units. Negative time deltas mean shorter times.
Review variability and paired overhead before choosing a bottleneck. The
comparison sets no performance threshold and does not check full-size pixel
parity or establish long-session stability.

### First PNG preview

On `a445b6f0fe546a6f85d08a8d8fe04de6578cfde5`, a fresh session rendered
`data/pixmaps/256x256/darktable.png` (SHA-256
`eb32e16477010280d8cdddd880e50c76fcd0dac877264e1744a9269d8f3f0db3`)
ten times at 96 x 96 without edits. Frame 1 differed from frames 2–10 by
up to 80 levels in RGB. Alpha was unchanged. The new host regression failed
on its first byte comparison before the fix.

During node synchronization, `colorin` can update the cached input color
space (`src/common/iop_profile.c:779–794`) after the development snapshot
was taken. Scaling reads the snapshot (`src/develop/pixelpipe_hb.c:2486`).
Tracing showed gamma correction only on frames 2–10. The isolated mobile
image I/O patch now refreshes this field immediately after synchronization.
It leaves the scaler, profile math and full-size export unchanged.

| Host Release preview | SHA-256 of opaque BGRA bytes |
| --- | --- |
| Original frame 1 | `026efba94e5bf1a34235fa93f54877c85888db715d5590a36ae0dead01f4cd11` |
| Original frames 2–10 and fixed frames 1–10 | `25d4729d38720eafed26e8c1393cff17b7cc7125dad29ea10cf568ec1873aa8c` |

A separate Debug probe also returned the same hash on all ten frames.
The host test now compares the first two previews immediately after open.
The Android color-controls test checks the same condition at 16 x 12 before
editing its 32 x 24 fixture. Neither test discards the first render.

### B1 local verification

**BLOCKED for phone measurements.** The checkout used the PR #18 merge
`a445b6f0fe546a6f85d08a8d8fe04de6578cfde5` plus the B1 changes, with the
upstream lock unchanged at `932be3daa01f0d1bb765bcf2bb868acfcb995fb7`.
`adb devices -l` listed no devices and `adb -d get-serialno` returned
`error: no devices found`. No B1 phone API, page size, startup, edit latency,
memory, overhead or stability results are available. Keep B2 pending until
all three physical reports are available.

The host Release engine opened all three fixtures, changed exposure by
+1 EV, restored both preview hashes exactly with undo and redo, and exported
the full-size PNGs shown above. Input SHA-256 values were unchanged. Two
independent conversions and the standalone SDK command above produced the
same HERO7 DNG hash. The host and Android tests hash different pixel layouts.
Compare hashes within a run.

| Local check | Result |
| --- | --- |
| `python3 -B -m unittest discover -s mobile/dependencies/tests` | 62 passed, including synthetic ADB and report failures |
| `python3 -B -m unittest discover -s mobile/tests -p test_source_assembly.py` | 17 passed |
| [Android CI](../.github/workflows/android-ci.yml) standalone API, introspection, module layout and sidecar suites | 9 passed |
| `ctest --test-dir "$build" -R '^dt_mobile_' --output-on-failure` with the CI host configuration, Lensfun data and `OMP_WAIT_POLICY=PASSIVE` | Debug and Release each passed 27 tests |
| [Android Gradle checks](#a2-local-validation-before-the-phone-test) with the B1 runtime | Both variants passed 205 JVM tests each, zero skips, zero lint errors and 19 warnings each |

The [A1 commands](#build-and-verify-both-apks) built the CPU engine from
the same reviewed source view as the host tests. The Android build used
NDK 27.2.12479018, `arm64-v8a`, API 26 and Release with OpenCL disabled.
Native version `a445b6f0fe-dirty` includes the local PNG change. Both main
APKs matched the staged bytes for 115 engine libraries and 830 assets.
The package audit verified 31 JNI methods, the module symbols and 16 KiB
alignment. All three APKs used the same local debug certificate. Only
devDebug contained the private benchmark provider. The instrumentation
APK contains the benchmark class. Device execution remains pending.

| B1 APK | SHA-256 |
| --- | --- |
| devDebug | `b1c53f43f5faefad5877254f72289f12d5e89246617eab96e970b81d1d5c91d2` |
| devDebugAndroidTest | `e7f3a8fb3654dbcbf61fd5328c5306a92406bf8f1ca9ee6da2eb022503fb380a` |
| devRelease | `bc7d88aa8590e96969dc78b99eb4d49374731c84ef3cdb05b69104d99ab88e9b` |

## Earlier expanded editor controls validation

The current editor exposes the reviewed scalar and fixed-array parameters,
curves, blending and parametric masks, native path/brush forms and node editors,
retouch/spot forms, liquify point warps, native-input-aware crop aspect drafts,
photo-selected tone equalizer adjustments, mask placement, camera white-balance
presets, coupled AgX/Filmic controls, text fields and file imports described in
[control coverage](../mobile/CONTROL_PARITY.md). Runtime metadata depends on
the image, module instances and native capabilities; source-policy field counts
are not counts of independently rendered Android controls.

The current validation includes:

- The coordinated Android check passed production and instrumentation Kotlin
  compilation, Debug and Release each passed 189 JVM tests in 39 classes
  (zero failures, errors or skips), plus `lintDevDebug` and `lintDevRelease`.
  Additional instrumentation-source checks remain separate from
  actually running those component tests on Android.
- The final expanded source passed all seven host native CTest cases in
  238.13 seconds, including the original-engine regression in 237.87 seconds.
  Its RGB fixture traversed 1,197
  advertised ordinary parameters, including live-instance and blending fields;
  this runtime count is distinct from the source-policy field counts. The run
  includes minimum-node and invalid-topology checks for paths and brushes.
  Inactive lens-method controls and automatic-mode manual gamma/hardness are
  hidden; dedicated controls and camera catalogs appear when applicable.
- The preceding `9e749eeb6e` snapshot also passed production JNI compilation with the pinned
  AArch64/API 26 NDK, plus a host
  JNI test using the original engine: four Unicode round trips and five invalid
  UTF-16/NUL rejections. The host JVM uses `-Xint` because desktop darktable's
  signal handler conflicts with HotSpot JIT; Android already omits that handler.
- The generated-C enum and aligned-double introspection regressions.

The native engine regression uses the original processing modules with a small
RGB fixture. It traverses every advertised ordinary parameter, sets allowed
current values through the public API and verifies exact metadata restoration
after undo. Imported values outside the reviewed write domain must reject
without changing metadata or history. Separate comparisons exercise actual
pixel changes and exact undo/redo for representative expanded modules, native
blending/mask/liquify controls, and imported LUT/overlay/raster resources. Native
repair forms additionally have render, reset and metadata/history checks.
The close/reopen path explicitly exports a PNG using the default color profile
to guard against retaining unloaded colorin/colorout modules across runtimes.
The fixture's runtime metadata lists 85 visible RGB modules. Each has specific
numeric, curve, text or dedicated controls except legacy `colortransfer`, whose
original desktop editor also retains only enable/disable. RAW-only modules are
omitted for that RGB fixture.

The expanded regression adds real parametric threshold pixels and undo/redo,
inclusive-mode neutral channels, boost-coordinate preservation, invalid handle
ordering and unsupported-channel rejection. Path/brush checks exercise original
form creation, precise nodes/handles, insertion/deletion, group combinations,
native rendering and history; special repair consumers follow their original
supported shape families. Crop geometry checks use preceding pixel-aspect and
orientation edits to distinguish the crop input ROI from its processed output.
Android JVM tests separately cover threshold bounds/graphs, mask address and
node selection, crop aspect fitting and optional native dimension metadata.

The fixed workspace layout adds six JVM category/selection checks and ten
`EditorWorkspaceTest` component tests. The component sources compile with the
production editor and cover the split panes, explicit power switch, stable
instance selection, scrolling, Settings/license access, busy actions, saved tab
restoration and offscreen history/draft restoration. They use bitmap/callback
fixtures and have not been executed on an Android device in this validation.
The layout revision does not change the native processing code.

Tool-search navigation adds six compiled `WorkspaceToolSearchTest` component
cases. They cover explicit cross-category result selection, complete controls
after selection, query/filter changes without automatic selection, exact
disabled-instance identities, no-match cancellation and busy-state rejection.
These bitmap/callback tests have not been executed on Android in this validation.

Five `WorkspaceTabNavigationTest` cases execute the production Compose workspace
on a host Robolectric 4.14.1 / Android SDK 35 runtime with native graphics and
compiled app resources. They cover delayed previous-tab selection, closing
search on tab navigation, exact disabled-instance restoration, deferring active
selection while an edit is running, and returning from Settings. This is host
UI execution using bitmap/callback fixtures, not physical-device or native
image-engine validation. Both Debug and Release passed all five cases without adding
a test Activity to the application manifest. Gradle prepares the pinned host SDK
under the build directory; Robolectric uses it offline instead of maintaining
a second downloader and lock in the user's home directory.
Re-running the two targeted cases against the preceding `5acf686182` workspace
reproduced both failures: search stayed over the destination controls, and a late
crop selection stayed active after returning to Light / Color. The fixed
workspace passed all five host navigation cases.

```sh
android/gradlew -p android :app:testDevDebugUnitTest \
  --tests org.example.darktableandroid.WorkspaceTabNavigationTest
android/gradlew -p android :app:testDevReleaseUnitTest \
  --tests org.example.darktableandroid.WorkspaceTabNavigationTest
```

Six `WorkspaceTabPairsTest` cases passed in Debug and Release. They use the
production `ModuleControls`, with physical
pointer taps across all six directed pairs of the three editing tabs. It covers
Exposure and mandatory Orientation (`flip`) before and after Detail / Repair,
including EV and rotation callbacks, non-default instances, white balance and
lens controls, and saved crop drafts/scroll with an offscreen native refresh.
The click-event assertion requires the remembered target to become active before
recomposition. On the preceding `6bab601832` workspace, that assertion failed
with `flip` still active after the Light / Color click. The other eventual-render
checks passed in the host runtime; this baseline does not reproduce the device's
persistent stale-render symptom. The new explicit tool composition key also
prevents cross-tool node reuse; physical-device rendering remains unverified.

Eight `IncomingPhotoIntentTest` and four `ManifestShareIntentTest` host cases
passed in Debug and Release and cover single-file Android sharing. The actual merged MainActivity manifest is
resolved for GPR/image MIME types, opaque generic-binary document URIs and a
wildcard sender, with no synthetic share target registered. Existing RAW
View/Edit matching remains covered. Parser checks exercise stream precedence,
ClipData/data fallbacks, unchanged grant flags, malformed extras and rejection
of missing, multi-file or unsupported-URI payloads. These do not launch the native
engine, transfer real provider grants, execute an OEM file manager/share sheet,
or establish a new GPR decode result.

The [language menu](LOCALIZATION.md) adds 24 host tests for translated resource
resolution, regional/script fallback, platform language storage, legacy resource
wrapping, System-default restoration, the Settings menu, gettext parsing/context
and display-only binding preservation, and decimal-comma inputs with original
native validation. All pass in Debug and Release. Each of the three translated
resource sets covers all 357 translatable default strings, with matching format
arguments. A separate probe compiled the actual Kotlin gettext reader and loaded
the complete `zh_TW`, `zh_CN` and `es` desktop MO files, verifying exposure,
orientation, white balance, its context-sensitive presets and unknown-label
fallback. The tests do not establish physical-device Activity recreation during
RAW editing; the legacy branch is exercised under a host SDK 35 runtime.

Three `DarktableThemeTest` host cases passed in Debug and Release. They render the production workspace and module
controls under the previous Material tokens and the desktop-grey theme. They
compare measured bounds, touch/semantic actions and typography, and exercise
search, exact disabled-tool selection, Settings restoration, toolbar actions,
numeric Apply, boolean and power callbacks. Native-graphics view captures also
check the neutral `#777777` photo surround and produce PNG previews under
`android/app/build/reports/theme-preview/`. The example JPEG/bitmap is a UI
fixture, not native RAW rendering evidence. The Material-token comparison uses
the same current workspace, not a screenshot of a previous APK. Neither these
host captures nor the platform colour changes establish physical-device
system-bar or document-picker execution.

Six `AppThemeTest` host cases cover the saved Desktop gray / Light / OLED black
menu, preference defaults and invalid-value fallback, live preference observation,
and access without an image or processing engine. Production workspace captures
check true-black OLED pixels and readable foreground contrast. Switching among
all three themes preserves measured control bounds, an unsent numeric draft,
the Activity and preview identities, and the native callback history; applying
the draft afterward sends the original parameter address and value. Host window
checks cover icon-appearance flags, decor background and navigation contrast
enforcement. Captures are saved as `app-theme-{desktop,light,oled}.png` in the
same theme-preview directory. These tests use SDK 35 bitmap/callback fixtures;
they do not measure physical OLED power use or establish OEM system-bar rendering.

The lens regression uses the installed Canon EOS 5D Mark II / EF 24–105mm f/4L
IS USM calibration with the original RGB pixelpipe. Distortion, vignetting and
TCA each change actual pixels, Undo restores the baseline, and manual vignette
has exact Undo/Redo checks. A deliberately unmatched body with a valid lens
guards the processing crop-factor fallback; invalid profile selections and
numeric settings leave metadata and history unchanged. Separate production
classifier fixtures distinguish identity, CA-only, geometric, vignette,
tangential-only and invalid DNG coefficient data. These are not HERO12 RAW
rendering evidence. Profile-action aliases and native buffer limits are
covered by JVM tests. See
[lens correction and HERO12 scope](LENS_CORRECTION.md).

The updated official Lensfun database was converted with the pinned upstream
converter and lxml 6.0.2, then loaded by the original 0.3.4 library: 56 XML
files, 1,059 cameras and 1,578 lenses. The final native run explicitly required
that database with `DT_MOBILE_TEST_REQUIRE_UPDATED_LENSFUN=1`; canonical mobile
profile actions found both HERO10 and HERO11 pairs and their distortion
capabilities. Desktop adapter runs using older distribution data report those
optional pairs as absent. The automatic-default fixture separately verifies
that unknown HERO12 EXIF cannot select HERO4, read-only metadata leaves stored
parameters unchanged, and reset/method changes cannot revive that automatic
selection. Explicit legacy settings remain unverified and preserve their
existing behavior. All 37 offline database/staging tests passed. The six lens
component tests compile, including the screenshot regression; they have not
been executed on Android. The preceding `8f1cf85e4b` snapshot passed both the
complete engine-APK workflow and Android CI with the updated dependency overlay.

Tone equalizer's [photo-selected adjustment](TONE_EQUALIZER_TOUCH.md) adds five
JVM geometry/target model tests, eight target-queue tests and ten compiled
Compose component tests. The original-engine
regression samples the actual filtered mask without changing metadata/history,
rejects invalid/off selections, changes multiple exposure bands in one history
step, checks actual pixels and exact Undo/Redo, and isolates additional module
instances. Changing its mask exposure changes the input sample, while changing
only its nine gains leaves that input stable and changes the selected output.
An oriented image with a crop after
tone equalizer checks the mapped point against its uncropped reference at the
same mask resolution; the deliberately wrong direct coordinate differs.

The preceding live-tone production JNI bridge compiled with NDK 27.2 for AArch64/API 26 and
linked against the host engine with no undefined symbols. A real host JVM
`-Xint` probe changed all nine gains through the grouped action, added exactly
one history step, verified changed pixels and exact metadata/pixel Undo/Redo,
and rejected 24 invalid/no-preview/disabled/wrong-module/target calls without state
changes. The RGB source hash remained unchanged. This verifies JNI and native
behavior, not execution of the new Android touch component on a device.

The live-adjustment regression additionally reproduces input samples at
`+4`, `+8` and `-12 EV`, outside the processor's `[-8,0] EV` interpolation
domain. Adjustments now target the same boundary bands that processing uses.
Selected output queries evaluate the actual quantized LUT, rather than adding
the requested offset to the unchanged input sample. A real mask boosted by
8 EV changed both the reported output and actual preview pixels. The JNI run's
8.269397 EV input changed from output 8.268071 to 8.368225 EV after a 0.1 EV
target increase; separate +8/-12 targets were reached within 0.002 EV.
Consecutive live targets share one gesture history snapshot, while a new
gesture, another edit or Undo ends the grouping. Exact target Undo/Redo,
unreachable limits and invalid inputs are covered. The JVM queue tests cover
latest-target coalescing during in-flight work, duplicate finish events and
stale selection/completion rejection. Compose sources cover immediate fine
buttons, streamed slider targets, preserved gestures across preview updates and
Selected tone feedback/rejection. These component sources compile; no Android
device or emulator was available for their execution.

The [additional controls](ADVANCED_CONTROLS.md) add six WB preset metadata JVM
tests, five mask projection JVM tests, and fourteen compiled Compose component
tests. Original temperature-plugin fixtures verify real catalog grouping and
interpolation, four-channel exact entries and rejected interpolation gaps,
inactive-channel preservation and calibrated gains above the manual limit.
LDR/monochrome/unmatched fixtures omit unrelated catalogs. These are catalog
and parameter fixtures, not a new camera-specific RAW rendering result.

AgX/Filmic tests compare original primaries, range/pivot, grey-point and
automatic hardness/gamma behavior, including atomic invalid-value rejection
and automatic-mode visibility. Real RGB renders check native action and range
changes, exact history and pixel Undo/Redo. Photo-mask tests cover atomic centre
and clone-source placement, crop/orientation, fractional pixel aspect ratio,
perspective and off-image rejection, inactive lens geometry, exact history and
pixel restoration, and omitted rotated path/brush source handles. The pixel
aspect callbacks now use the same committed input/output ratios as processing,
instead of the previous swapped-axis resampling-ROI calculation.

The three new JNI methods compiled for AArch64/API 26 and linked against the
host engine with no undefined symbols. A real host JVM probe verified LDR
preset rejection, read-only mask projections, changed pixels after placement,
one history item for both axes, and exact metadata/projection/pixel Undo/Redo.
All 25 invalid requests rejected without mutation and the PNG source hash
remained unchanged. These compiled component tests have not run on Android.

These checks do not establish execution of the new Compose instrumentation
tests on Android, complete physical-device picker/edit/export behavior, every
parameter's pixel effect, or new RAW/GPR coverage. Build the matching
engine-enabled APK and execute the instrumentation classes on an ARM64 Android
device for that evidence. Historical Android execution results below apply to
their named source snapshots only.

## Sliders and expanded desktop controls

`ParameterControlTest` exercises production numeric drag/release, native-default
reset callbacks, enum choice menus, boolean switches and busy-state disabling.
`SpecialSliderControlsTest` exercises the white-balance Kelvin/gain sliders and
crop sliders, ensuring the grouped values remain drafts until Apply. These
component tests use callback fixtures; they do not establish native pixel edits.
Run them together with the existing three `ModuleControlsTest` methods:

```sh
"$ADB_BIN" -s "$TEST_SERIAL" shell am instrument -w -r \
  -e class org.example.darktableandroid.ModuleControlsTest,org.example.darktableandroid.ParameterControlTest,org.example.darktableandroid.SpecialSliderControlsTest \
  "$APP_PACKAGE.test/androidx.test.runner.AndroidJUnitRunner"
```

`NativeAdditionalControlsTest` separately uses the real JNI engine with a
generated 32x24 RGB PNG. It checks the screenshot's tone-mapping contrast/spatial
extent, vignette pixel changes and strict undo/redo, native enums and booleans,
exact nested paths, narrower safe domains, desktop slider extents, original
default resets and unchanged source hashes. It requires two byte-identical previews
without a discarded readiness pass. Other new controls use native metadata,
setter and history round trips. Their pixel algorithms
are covered separately by the host fixture and are not all rendered here.

```sh
"$ADB_BIN" -s "$TEST_SERIAL" shell am instrument -w -r \
  -e class org.example.darktableandroid.nativecore.NativeAdditionalControlsTest \
  -e requireAdditionalControls true \
  "$APP_PACKAGE.test/androidx.test.runner.AndroidJUnitRunner"
"$ADB_BIN" -s "$TEST_SERIAL" exec-out run-as "$APP_PACKAGE" \
  cat files/additional-controls/result.json > android-additional-controls-result.json
```

Require the runner's successful counts and a JSON report whose `status` is
`passed` and `phase` is `complete`. Compiling these tests is not execution
evidence. This historical test covers the earlier 103-field review boundary;
see [control coverage](../mobile/CONTROL_PARITY.md) for the current scope and
outstanding desktop controls.

The source content committed locally as `ca5a4875d4` passed all 12 production
Compose component tests and all 50 JNI phases on the official ARM64/API 28
guest. The native test made 11 previews, found 103 original defaults and 15
desktop soft ranges, and preserved source SHA-256
`c6ef76f2260d8d96a8882e8687599dc433b2e76719450e1196c1f76920bcb5ec`
before edits, after edits and after close. Both runner counts and the completed
JSON report passed. Host single-step emulation with `icount` shift 0 and sleep
enabled was used; virtual durations do not measure phone performance.

The actual tested main APK is 40,464,814 bytes, SHA-256
`11f267a9ce621b38876ff0459a190d9edb3161c33a09a7a29bb13c9cc7351632`;
the paired test APK is 1,183,173 bytes, SHA-256
`285eca0a4948f8c26c2a043b3bf23af14554bb6ddd0c2f0b4a591d29843c873a`.
Native version metadata was built before the local commit as
`41753a3006-dirty`; the source content and recorded native source hashes match
the commit. Final runtime bytes, all 111 native libraries' 16 KiB load
alignment, v2 signatures and compact APK ZIP layout passed. Curated evidence
is under `work/deliverables/tool-sliders-validation/`, with the actual parsed
report at `work/deliverables/android-additional-controls-result.json`.
These are component and small RGB native tests, separate from a complete
physical-device picker/edit/export workflow and broader RAW/GPR coverage.

## Parameter editor and color-control regression

`ModuleControlsTest` uses the production Compose module component with callback
fixtures. It tests explicit expansion, entering and applying signed exposure,
enabling a module to reveal its editor, collapse and the unavailable-controls
explanation. It does not simulate a native pixelpipe.

`NativeColorControlsTest` separately creates a 32x24 RGB PNG fixture and uses real
JNI plus the original `colisa` and `colorize` modules. Set
`-e requireColorControls true` so a missing engine is a failure. It verifies all
seven fields, native bounds, private-version rejection, native-to-Kotlin control
discovery and initial selection, pixel changes, exact undo/redo and source hashes.
The first two 16x12 downsampled previews must agree before any edit.
See the [first-frame regression](#first-png-preview) for the host result.
The A1 test also exercises exposure, export and reopen.

```sh
"$ADB_BIN" -s "$TEST_SERIAL" shell am instrument -w -r \
  -e class org.example.darktableandroid.ModuleControlsTest \
  "$APP_PACKAGE.test/androidx.test.runner.AndroidJUnitRunner"
"$ADB_BIN" -s "$TEST_SERIAL" shell am instrument -w -r \
  -e class org.example.darktableandroid.nativecore.NativeColorControlsTest \
  -e requireColorControls true \
  "$APP_PACKAGE.test/androidx.test.runner.AndroidJUnitRunner"
"$ADB_BIN" -s "$TEST_SERIAL" exec-out run-as "$APP_PACKAGE" \
  cat files/color-controls/result.json > android-color-controls-result.json
```

The pair built from the source content committed locally as `6283ef1858` passed
all three Compose tests and the 53-phase JNI test on the official ARM64/API 28
guest using host single-step emulation with fixed virtual timing. Main APK SHA-256
`1cb0f7e1e07149105149a31825cfbb9b7e34851c543790bfb36ce1458f19cdbf`;
test APK `87bbc1c9e0e208973eb9719960b70d3bb1df2c95cd16a0c38e24bd113a6f2e7b`.
Native version metadata was built before that commit as `d2ec88d415-dirty`;
the actual source content matches the committed change. This is a small RGB
fixture/component test, separate from RAW/GPR and complete app/physical-device
coverage. Require both the runner's successful test counts and a completed JSON
report with status `passed`.

## Fusion RAW/GPR execution

`NativeEngineSmokeTest` runs the installed Android JNI/core/modules through the
same public adapter used by the editor. It requires an ARM64 Android API 26+
device or an actual ARM64 Android emulator, a complete engine-enabled APK and an
original RAW/GPR fixture. The default dependency-only APK fails its capability
check. Building the test APK alone is not Android execution evidence.

Build both APKs from a complete verified stage, using the tools described in
[PREBUILT_ENGINE.md](PREBUILT_ENGINE.md):

```sh
android/gradlew --no-daemon -p android \
  :app:assembleDevDebug :app:assembleDevDebugAndroidTest \
  -PdarktableRuntimeStage=/absolute/path/to/real-runtime-stage
```

The test APK is
`android/app/build/outputs/apk/androidTest/dev/debug/app-dev-debug-androidTest.apk`.
It contains no RAW sample or native processing replacement. In the managed
development environment, the local Gradle init script instead redirects both
APKs to `work/android-build/_app/outputs/apk/` and supplies the private work
directory's debug signing key.

Copy a fixture into the target application's private files directory. This does
not require image/storage permissions, a document-picker mock or a gallery UI.
For example, `GPBK7066.GPR` from the pinned official GoPro archive has the
previously verified output dimensions `3104 x 3000`:

```sh
ADB_BIN="$ANDROID_SDK_ROOT/platform-tools/adb"
TEST_SERIAL=emulator-5554
APP_PACKAGE=org.example.darktableandroid.dev

"$ADB_BIN" -s "$TEST_SERIAL" install -r /path/to/app-dev-debug.apk
"$ADB_BIN" -s "$TEST_SERIAL" install -r /path/to/app-dev-debug-androidTest.apk
"$ADB_BIN" -s "$TEST_SERIAL" shell run-as "$APP_PACKAGE" mkdir -p files/engine-smoke
"$ADB_BIN" -s "$TEST_SERIAL" shell -T \
  "run-as $APP_PACKAGE sh -c 'cat > files/engine-smoke/input.GPR'" \
  < /path/to/original/GPBK7066.GPR
DEVICE_HASH=$("$ADB_BIN" -s "$TEST_SERIAL" shell run-as "$APP_PACKAGE" sha256sum files/engine-smoke/input.GPR)
test "${DEVICE_HASH%% *}" = c03eccdc334dc5b35cf6385799b219f4c9a0bc18ccbe70fe433237d98f352247 || exit 1
APP_DATA_DIR=$("$ADB_BIN" -s "$TEST_SERIAL" shell run-as "$APP_PACKAGE" pwd | tr -d '\r')

"$ADB_BIN" -s "$TEST_SERIAL" shell am instrument -w -r \
  -e class org.example.darktableandroid.nativecore.NativeEngineSmokeTest \
  -e inputFile "$APP_DATA_DIR/files/engine-smoke/input.GPR" \
  -e expectedWidth 3104 -e expectedHeight 3000 \
  -e expectedSha256 c03eccdc334dc5b35cf6385799b219f4c9a0bc18ccbe70fe433237d98f352247 \
  -e timeout_msec 3600000 \
  "$APP_PACKAGE.test/androidx.test.runner.AndroidJUnitRunner"

"$ADB_BIN" -s "$TEST_SERIAL" exec-out run-as "$APP_PACKAGE" \
  cat files/engine-smoke/result.json > android-engine-result.json
python3 -c 'import json; r=json.load(open("android-engine-result.json")); assert r["status"] == "passed", r'
```

Use the device's actual serial and matching debug signatures. Fixture files,
APKs, keys, exports and result logs are generated inputs/outputs and must remain
outside source control. The fixture path must resolve inside the target app's
private files directory. No original input is overwritten.

The single execution test checks the real engine and VC-5 capability bits,
runtime extraction/configuration, original RAW open, actual preview pixels,
exposure changes, Kelvin/tint through the shared desktop calculation core,
pixel-exact undo/redo, new default exposure instances with independent settings,
topology undo/redo and retired-selector rejection, native full-size PNG and JPEG export and Android decoding,
source SHA-256 protection, and close/reopen with the original pixels restored.
Export checks establish format, full dimensions and decodability. Pixel
comparisons use the previews. There is no second unedited full-size export.
The current test requires the native `canCreateInstance` capability and fails an
older engine instead of skipping those checks. Use a matching main/test APK pair.

`files/engine-smoke/result.json` records the device/API/ABI, current phase,
completed phase durations, preview hashes, original-source hashes and completed
export location/hash. The file is updated before each native operation; a
native crash can leave `status: running` at its last phase. A Java/JNI exception
records `status: failed`. Require both the instrumentation runner's successful
test result and `status: passed`; a shell command's exit status alone is not
sufficient. Successful exports remain under a unique private `run-*` directory
for inspection. The tag `NativeEngineSmoke` in logcat provides live phase markers.

Even a successful run covers one fixture on that Android runtime. It does not
establish all RAW/camera types, hardware/driver behavior, every desktop editing
tool, all optional codecs, UI interaction, lifecycle interruption or complete
desktop feature parity.

## XCF precision and independent pixel validation

`NativeXcfExportTest` separately exercises the original XCF writer through JNI.
Use a matching main/test APK pair built from an XCF-enabled runtime. This test
requires the original official Fusion `GPBK7066.GPR`, with SHA-256
`c03eccdc334dc5b35cf6385799b219f4c9a0bc18ccbe70fe433237d98f352247`.
The supplied path must resolve inside the target application's private files
directory; the preceding fixture-copy example can be reused.

```sh
"$ADB_BIN" -s "$TEST_SERIAL" shell am instrument -w -r \
  -e class org.example.darktableandroid.nativecore.NativeXcfExportTest \
  -e requireXcf true \
  -e inputFile "$APP_DATA_DIR/files/engine-smoke/input.GPR" \
  -e timeout_msec 3600000 \
  "$APP_PACKAGE.test/androidx.test.runner.AndroidJUnitRunner"

"$ADB_BIN" -s "$TEST_SERIAL" exec-out run-as "$APP_PACKAGE" \
  cat files/engine-xcf/result.json > android-xcf-result.json
python3 -c 'import json; r=json.load(open("android-xcf-result.json")); assert r["status"] == "passed" and r["phase"] == "complete" and len(r["exports"]) == 3, r'
```

`requireXcf=true` makes a missing real engine, VC-5 decoder or XCF module fail
the test. Without this argument, unavailable capabilities can produce an
explicit skipped result; a skipped result is not validation. Require both the
instrumentation runner's successful test result and the completed JSON report.

The test opens that original GPR, applies exposure through the desktop module,
and exports three XCF/TIFF pairs with the same settings: 8-bit unsigned,
16-bit unsigned and 32-bit float, sRGB output, source metadata excluded, and
both dimensions bounded to 128 pixels. It checks XCF v012, RGB dimensions and
the requested gamma precision codes (`150`, `250`, `650`). Source SHA-256 is
checked before opening, after all exports and after closing the native session.
The existing 41-phase smoke test remains a separate execution test.

`files/engine-xcf/result.json` is updated atomically before every named native
phase and records completed phases, device details, settings, source hashes and
each output's private path, byte count and SHA-256. Exports remain under a
unique `files/engine-xcf/run-*` directory. Pull each XCF and its `referenceTiff`
from those recorded paths using `exec-out run-as`, then verify their hashes.
The `NativeXcfExport` logcat tag identifies live phases.

The instrumentation checks container headers; it does not decode XCF pixels.
Independent host GIMP loading and pixel comparison against each paired TIFF
must preserve the requested precision, especially 32-bit float. Keep that
separate evidence with the report. Successful XCF export does not establish XCF
import, mask/channel export or complete format parity.

The pair built from local source `d866419cb5` passed all 18 phases on the official
ARM64/API 28 guest with host single-step emulation and fixed virtual timing.
Main APK SHA-256 is `8a564200bb31a006d2b93b685d3635841c379cc5913484336a838575492b4d90`;
test APK is `a1a9b993d24d9750995c7186984face0a33662802c4d766b647ef86a0792c515`.
GIMP 3.0.4 independently loaded all three pulled 128x123 XCF/TIFF pairs and
compared complete native RGB bytes without reducing precision. Pixels and
embedded sRGB ICC profiles matched exactly at all three precisions; float values
were finite. Source hashes matched before/after exports and after close. This
is one fixture under the recorded emulator mode, not physical-device or
performance evidence. The work-only reports are `work/xcf-validation/android-result.json`
and `android-gimp-report.json` in that directory.

## Optional ARM64 emulator instruction diagnostic

The standalone sources in
[`mobile/platform/android/tests`](../mobile/platform/android/tests) reproduce an
ARM64 vector instruction sequence independently of darktable. They are not
linked into the APK or engine and are not RAW processing tests. The assembly
preserves the contiguous sequence from an NDK 27.2 vectorized `size_t` loop; the
C checker is compiled at `-O0`, checks allocation canaries and verifies all
65,536 resulting values. The executable uses neither OpenMP nor libm.

Build it with the pinned NDK into an explicitly supplied fresh directory, then
run it on the Android runtime being investigated:

```sh
PROBE_BUILD="$PWD/work/vector-sequence-probe"
mobile/platform/android/tests/build-vector-sequence.sh \
  --ndk "$ANDROID_NDK_HOME" --output "$PROBE_BUILD"
"$ADB_BIN" -s "$TEST_SERIAL" push "$PROBE_BUILD/vector-sequence" \
  /data/local/tmp/dt-vector-sequence
"$ADB_BIN" -s "$TEST_SERIAL" shell chmod 700 /data/local/tmp/dt-vector-sequence
"$ADB_BIN" -s "$TEST_SERIAL" shell /data/local/tmp/dt-vector-sequence \
  > vector-sequence-result.txt
cat vector-sequence-result.txt
```

Require exit status zero and the final `all65536values=exact` marker. Capture
logcat/tombstone evidence on a native crash. Generated binaries and logs stay
outside source control; the build script rejects an existing output directory
and checks the ELF's shared-library dependencies.

On 2026-10-26, the original standalone assembly reproducer failed with
`SIGSEGV` on official emulator 30.8.4 build 7600983, running the unmodified
official ARM64 API 26 image. Official emulator 37.2.12 subsequently reproduced
the failure with that image and with the official AOSP API 28 ARM64 image.
QMP on emulator 37.2.12 reports QEMU `2.12.0-19097-g85fa07f04ef`, so those SDK
release numbers do not establish independent QEMU implementations.

On 2026-10-27 the same API 28 guest and original dynamic diagnostic binary
(SHA-256 `819f9b660db90649402c349199c2ca93697439cb78cd5a5580b93f27044a854c`)
failed in normal host mode, then passed after QMP/HMP `singlestep on`. The host
reported `singlestep: true`; the diagnostic returned exit 0 with
`canaries=preserved all65536values=exact`. This setting changes host emulation,
not the Android images, authentication, SELinux policy, engine algorithms or
production compiler flags. The API 28 framework also completed boot with
`sys.boot_completed=1` and SELinux enforcing. A later cold boot with fixed host
instruction timing (`-singlestep -icount shift=0,align=off,sleep=on`) passed the
earlier main/test pair's complete Fusion JNI edit/undo/full-size PNG export/
source-protection/reopen test. The newer test described above additionally
requires default-instance checks and also passed all 41 phases with main APK
`734cfbdafff4cbac0f69cd7fb00f6ff5e0d25f61dd0044d80ad441be4840d225`
and test APK `228022cacd52d795d5e36002d184883dfb1bb5594e04e16fb32545a50f289b20`.
The actual exported 3104×3000 PNG was pulled and SHA-256 verified; its full
8-bit RGB pixel data match the earlier APK's output exactly. Record exact
APK hashes and host settings; this evidence is one fixture/runtime and does not
establish physical-device behavior or performance.

An independent, checksum-verified Debian QEMU 10.0.13 user-mode run also passes
with the exact original dynamic executable and original API 28 Bionic
linker/libc/libdl files. This is useful architecture evidence, but it is not an
Android guest or darktable processing test. Individual `powf` ABI, DUP and
simple zero-vector store probes also pass, while prefix snapshots change the
execution context. The evidence does not identify a single defective opcode or
prove a particular translation bug. Keep the diagnostic and host-mode details
with any execution report; these observations do not justify changing desktop
algorithms or disabling production vectorization.
