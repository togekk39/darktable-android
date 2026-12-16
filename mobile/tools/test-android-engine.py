#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""audit devDebug, run ARM64 smoke tests or phone benchmarks, or guide physical UI testing of a signed dev release"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
import uuid
import zipfile

ROOT = Path(__file__).resolve().parent.parent.parent
NAMESPACE = "org.example.darktableandroid"
APP = NAMESPACE + ".dev"
RUNNER = APP + ".test/androidx.test.runner.AndroidJUnitRunner"
GPR = "c03eccdc334dc5b35cf6385799b219f4c9a0bc18ccbe70fe433237d98f352247"
BENCHMARK_FIXTURES = {
    "gpr": (3104, 3000, GPR),
    "dng": (4000, 3000, "d97c8abefea87ed522f9d5d723632685daf1708e5722ae92facbeab4f2032a51"),
    "raf": (6240, 4160, "53c4f64a9bb9d25eec1919721f5b4d8dfd9c7d7d3fe7b726a31888f74b209cd9"),
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def command(*args, timeout=120, stdin=None):
    result = subprocess.run(args, capture_output=True, text=True, timeout=timeout, stdin=stdin)
    if result.returncode:
        raise ValueError(f"{args[0]} failed: {result.stderr.strip()} {result.stdout.strip()}")
    return result.stdout.strip()


def check_symbols(libs, nm):
    source = ROOT / "android/app/src/main/kotlin/org/example/darktableandroid/nativecore/NativeCore.kt"
    methods = re.findall(r"external fun (\w+)\(", source.read_text())
    require(methods, "No JNI declarations found")
    prefix = "Java_org_example_darktableandroid_nativecore_NativeCore_"
    required = {"libdt_mobile.so": {prefix + method for method in methods},
                "libdarktable.so": {"dt_init", "dt_cleanup", "darktable_package_version"}}
    for plugin in libs.glob("libdt_*_*.so"):
        required[plugin.name] = {"dt_module_dt_version", "dt_module_mod_version"}
    for name, symbols in required.items():
        exported = command(nm, "-D", "--defined-only", "-j", libs / name)
        missing = symbols.difference(exported.splitlines())
        require(not missing, f"{name} missing exported symbols: {sorted(missing)}")
    return len(methods)


def signer(apk, package, *, debug=True):
    badging = command("aapt2", "dump", "badging", apk)
    lines = badging.splitlines()
    require(badging.startswith(f"package: name='{package}' ") and "minSdkVersion:'26'" in lines
            and "targetSdkVersion:'35'" in lines, f"Expected {package} with minSdk 26 and targetSdk 35")
    if package == APP:
        require(("application-debuggable" in lines) == debug and "native-code: 'arm64-v8a'" in lines,
                "Expected a debuggable ARM64 APK" if debug else "Expected a non-debuggable ARM64 release APK")
    else:
        manifest = command("aapt2", "dump", "xmltree", apk, "--file", "AndroidManifest.xml")
        require(re.search(r'android:targetPackage\(0x[0-9a-f]+\)="' + re.escape(APP) + '"', manifest)
                and f'"{RUNNER.split("/")[1]}"' in manifest, "Unexpected instrumentation target or runner")
    command("zipalign", "-c", "-P", "16", "4", apk)
    certs = command("apksigner", "verify", "--verbose", "--print-certs", "--min-sdk-version", "26", apk)
    digests = re.findall(r"Signer #\d+ certificate SHA-256 digest: ([a-fA-F0-9]{64})", certs)
    require(len(digests) == 1, f"Expected one verified signer for {package}")
    return digests[0]


def verify_runtime(args):
    runtime = json.loads(command(sys.executable, ROOT / "mobile/dependencies/verify-android-runtime-stage.py",
                                 "--stage", args.stage, "--apk", args.apk))
    # the verifier's status covers packaging only
    runtime.pop("status", None)
    return runtime


def audit(args):
    runtime = verify_runtime(args)
    digest = signer(args.apk, APP)
    require(digest == signer(args.test_apk, APP + ".test"), "Main and test APK signers differ")
    ndk = Path(os.environ["ANDROID_NDK_HOME"])
    nm, = (ndk / "toolchains/llvm/prebuilt").glob("*/bin/llvm-nm")
    libs = args.stage / "jniLibs/arm64-v8a"
    count = check_symbols(libs, nm)
    version = command("sh", ROOT / "tools/parse_version_c.sh", args.native_build / "bin/version_gen.c")
    require(version and b"darktable " + version.encode() + b"\0" in (libs / "libdarktable.so").read_bytes(),
            "Native version does not match this build")
    return dict(variant="devDebug", sourceCommit=command("git", "-C", ROOT, "rev-parse", "HEAD"),
                localChanges=bool(command("git", "-C", ROOT, "status", "--porcelain", "--", "android", "mobile")),
                upstream=json.loads((ROOT / "mobile/upstream-lock.json").read_text())["upstream"]["commit"],
                nativeVersion=version, abi="arm64-v8a", minSdk=26, targetSdk=35, runtime=runtime, jniMethods=count,
                stageManifestSha256=sha256(args.stage / "manifest.json"),
                testApkSha256=sha256(args.test_apk), signerSha256=digest, alignmentKiB=16)


def check_runner(output, count):
    require(re.search(rf"^OK \({count} tests?\)$", output, re.M)
            and re.search(r"^INSTRUMENTATION_CODE: -1$", output, re.M)
            and not re.search(r"^(FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_STATUS_CODE: -)", output, re.M),
            f"Instrumentation failed, skipped or incomplete (expected {count}): {output[-1000:]}")


def check_report(result, run_id, raw):
    require(result["status"] == "passed" and result["phase"] == "complete" and result["runId"] == run_id,
            "Missing, stale or incomplete native result")
    mask = 3 if raw else 1
    require(result["capabilities"] & mask == mask, "Required native capabilities missing")
    source = result["sourceSha256Before"]
    require(re.fullmatch("[0-9a-f]{64}", source) and (not raw or source == GPR)
            and source == result["sourceSha256After"] == result["sourceSha256AfterFinalClose"],
            "Fixture hash mismatch")
    summary = {key: result[key] for key in ("sourceSha256Before", "sourceSha256After", "sourceSha256AfterFinalClose",
                                            "capabilities")}
    for key, fmt in (("export", "png"), ("jpegExport", "jpeg")):
        item = result[key]
        require((item["width"], item["height"]) == ((3104, 3000) if raw else (32, 24))
                and item["format"] == fmt and item["bytes"] > 0 and re.fullmatch("[0-9a-f]{64}", item["sha256"]),
                f"Invalid {fmt} export")
        summary[fmt] = {field: item[field] for field in ("width", "height", "sha256", "bytes")}
    if raw:
        for key in ("baselinePreview", "exposurePreview", "reopenedPreview"):
            preview = result[key]
            require(re.fullmatch("[0-9a-f]{64}", preview["sha256"])
                    and 0 < preview["width"] <= 192 and 0 < preview["height"] <= 192,
                    f"Invalid {key}")
        require(result["baselinePreview"] == result["reopenedPreview"]
                and result["baselinePreview"]["sha256"] != result["exposurePreview"]["sha256"],
                "RAW preview comparison failed")
        summary.update({key: result[key] for key in ("baselinePreview", "exposurePreview", "reopenedPreview")})
    else:
        exposure, = (edit for edit in result["edits"] if edit["operation"] == "exposure")
        baseline, edited = exposure["baselinePreviewSha256"], exposure["editedPreviewSha256"]
        require(all(re.fullmatch("[0-9a-f]{64}", value)
                    for value in (baseline, edited, result["reopenedPreviewSha256"])) and baseline != edited,
                "Invalid or unchanged PNG preview")
        summary["exposure"] = exposure
        summary["reopenedPreviewSha256"] = result["reopenedPreviewSha256"]
    return summary


def page_size(output):
    # some API 28 images lack getconf but expose the page size in /proc/self/smaps
    if output.isdecimal() and int(output) > 0:
        return int(output)
    match = re.fullmatch(r"KernelPageSize:\s+(\d+) kB", output)
    require(match and int(match[1]) > 0, "Cannot determine device page size")
    return int(match[1]) * 1024


def device_info(adb, emulator_mode):
    api = int(adb("shell", "getprop", "ro.build.version.sdk"))
    abi = adb("shell", "getprop", "ro.product.cpu.abi")
    arch = adb("shell", "uname", "-m")
    emulator = bool(emulator_mode) or adb("shell", "getprop", "ro.kernel.qemu") == "1" or (
        adb("shell", "getprop", "ro.boot.qemu") == "1")
    pages = adb("shell", "getconf PAGESIZE 2>/dev/null || grep -m1 ^KernelPageSize /proc/self/smaps")
    return dict(api=api, abi=abi, arch=arch, model=adb("shell", "getprop", "ro.product.model"),
                pageSize=page_size(pages), emulator=emulator)


def require_arm64(device):
    require(device["api"] >= 26 and device["abi"] == "arm64-v8a" and device["arch"] == "aarch64",
            "ARM64 Android API 26+ required")


def copy_fixture(adb, source, fixture, expected=GPR):
    adb("shell", "run-as", APP, "mkdir", "-p", fixture.rsplit("/", 1)[0])
    # exec-in can truncate the upload. A raw shell waits for cat to exit
    with source.open("rb") as stream:
        adb("shell", "-T", f"run-as {APP} sh -c 'cat > {fixture}'", stdin=stream)
    checksum = adb("shell", "run-as", APP, "sha256sum", fixture)
    require(checksum.split()[:1] == [expected], "Device fixture hash mismatch after transfer")


def run_device(args, report):
    require(sha256(args.gpr) == GPR, "Expected the pinned GoPro Fusion GPBK7066.GPR")
    report["fixtureSha256"] = GPR
    report["bootTimeoutSeconds"] = args.boot_timeout
    if args.emulator_mode:
        report["emulatorMode"] = args.emulator_mode
    report["phase"] = "boot"
    report["commands"] = []

    def adb(*parts, **kwargs):
        line = shlex.join(["adb", "-s", "SERIAL", *map(str, parts)])
        if "stdin" in kwargs:
            line += " < GPBK7066.GPR"
        if not report["commands"] or report["commands"][-1] != line:
            report["commands"].append(line)
        if args.emulator_mode:
            kwargs.setdefault("timeout", 600)
        return command("adb", "-s", args.serial, *parts, **kwargs)

    end = time.monotonic() + args.boot_timeout
    while True:
        try:
            remaining = max(1, end - time.monotonic())
            if adb("shell", "getprop", "sys.boot_completed", timeout=min(120, remaining)) == "1":
                break
            reason = "sys.boot_completed != 1"
        except (ValueError, subprocess.TimeoutExpired) as error:
            reason = str(error)
        if time.monotonic() >= end:
            raise ValueError(f"Boot timeout after {args.boot_timeout}s: {reason}")
        time.sleep(3)

    report["phase"] = "device"
    report["device"] = device_info(adb, args.emulator_mode)
    require_arm64(report["device"])
    require(not report["device"]["emulator"] or args.emulator_mode, "Specify --emulator-mode for emulated execution")
    report["phase"] = "install"
    for apk in (args.apk, args.test_apk):
        print(f"Installing {apk.name}", flush=True)
        installed = adb("install", "-r", "-t", apk, timeout=1800 if args.emulator_mode else 600)
        require("Success" in installed, f"APK installation failed: {installed}")
    report["phase"] = "launch"
    launch = adb("shell", "am", "start", "-W", "-n", APP + "/" + NAMESPACE + ".MainActivity")
    require("Status: ok" in launch, f"Activity did not start: {launch}")

    run_id = uuid.uuid4().hex
    fixture = f"files/engine-smoke/{run_id}.GPR"
    report["phase"] = "copy-fixture"
    copy_fixture(adb, args.gpr, fixture)
    data = adb("shell", "run-as", APP, "pwd")
    require(re.fullmatch(r"/data/(?:user/\d+|data)/" + re.escape(APP), data), "Unexpected app data directory")

    def instrument(selector, count, *extras):
        print(f"Running {selector}", flush=True)
        output = adb("shell", "am", "instrument", "-w", "-r", "-e", "class", selector,
                     "-e", "runId", run_id, "-e", "timeout_msec", "3600000", *extras, RUNNER,
                     timeout=7200 if args.emulator_mode else 3660)
        check_runner(output, count)

    for name, folder, extras in (
        ("NativeEngineSmokeTest", "engine-smoke", ("-e", "inputFile", f"{data}/{fixture}",
                                                   "-e", "expectedWidth", "3104", "-e", "expectedHeight", "3000",
                                                   "-e", "expectedSha256", GPR)),
        ("NativeColorControlsTest", "color-controls", ("-e", "requireColorControls", "true")),
    ):
        report["phase"] = name
        def read_result():
            return json.loads(adb("exec-out", "run-as", APP, "cat", f"files/{folder}/result.json"))

        try:
            instrument(NAMESPACE + ".nativecore." + name, 1, *extras)
        except (ValueError, subprocess.TimeoutExpired):
            # a missing report after a crash must not mask the runner error
            try:
                failure = read_result()
                if failure.get("runId") == run_id:
                    report["lastNativePhase"] = failure.get("phase")
            except (ValueError, OSError, subprocess.TimeoutExpired):
                pass
            raise
        result = read_result()
        report[folder] = check_report(result, run_id, folder == "engine-smoke")

    report["phase"] = "workspace"
    workspace = NAMESPACE + ".EditorWorkspaceTest#"
    instrument(workspace + "licenseRemainsReachableWithoutAnImageOrProcessingEngine," +
               workspace + "renderingKeepsCancelReachableAndDisablesMutatingActions", 2)
    report["workspaceTests"] = 2


def audit_release(apk, commit, digest):
    # a published release has no local build tree. Bind the run to the independently verified APK
    require(re.fullmatch("[0-9a-f]{40}", commit) and sha256(apk) == digest, "Invalid commit or release APK hash")
    lock = json.loads(command("git", "-C", ROOT, "show", f"{commit}:mobile/upstream-lock.json"))
    cert = signer(apk, APP, debug=False)
    with zipfile.ZipFile(apk) as archive:
        libraries = "lib/arm64-v8a/"
        for name in ("libdt_mobile", "libdt_iop_exposure", "libdt_iop_temperature", "libdt_iop_agx",
                     "libdt_iop_crop", "libdt_format_png"):
            require(archive.getinfo(libraries + name + ".so").file_size, f"Missing engine component {name}")
        require(archive.getinfo("assets/darktable-runtime/data/darktablerc").file_size, "Missing engine data")
        version = re.search(rb"darktable ([0-9a-f]{7,40}(?:-dirty)?)\0", archive.read(libraries + "libdarktable.so"))
        require(version and commit.startswith(version[1].decode().removesuffix("-dirty")), "Different native revision")
    return dict(variant="devRelease", sourceBaseCommit=commit, upstream=lock["upstream"]["commit"],
                apkSha256=digest, signerSha256=cert, nativeVersion=version[1].decode())


def device_hash(adb, path):
    fields = adb("shell", "sha256sum", shlex.quote(path)).split()
    require(fields and re.fullmatch("[0-9a-f]{64}", fields[0]), "Missing device SHA-256")
    return fields[0]


def installed_hash(adb, package=APP):
    path = adb("shell", "pm", "path", package)
    require(re.fullmatch(r"package:/[^\r\n]+/base\.apk", path), "Install the single signed development APK first")
    return device_hash(adb, path.removeprefix("package:"))


def inspect_png(adb, remote, cropped):
    # compare decoded pixels separately from file hashes, which include export timestamps
    with tempfile.TemporaryDirectory() as directory:
        local = Path(directory) / "export.png"
        adb("pull", remote, local)
        digest = device_hash(adb, remote)
        require(sha256(local) == digest, "Export changed during transfer")
        pixels = command(shutil.which("magick") or "convert", "-regard-warnings", f"png:{local}",
                         "-format", "%m %w %h %# %[fx:standard_deviation>0]", "info:")
        fmt, width, height, signature, varied = pixels.split()
        require(fmt == "PNG" and varied == "1" and re.fullmatch("[0-9a-f]{64}", signature),
                "Expected a nonuniform PNG")
        w, h = int(width), int(height)
        expected = (2328, 2250) if cropped else (3104, 3000)
        require((w, h) == expected, f"Expected {expected[0]}x{expected[1]} PNG, got {w}x{h}")
        return dict(sha256=digest, bytes=local.stat().st_size, width=w, height=h, pixelSignature=signature)


class Blocked(ValueError):
    pass


def observe(report, step, instruction):
    report["phase"] = step
    print(instruction, flush=True)
    while True:
        answer = input("Result [pass/fail/blocked] > ").strip().upper()
        if answer in ("PASS", "FAIL", "BLOCKED"):
            report["observations"][step] = answer
            return answer


def exercise_ui(adb, folder, report):
    def check(step, instruction):
        result = observe(report, step, instruction)
        if result == "BLOCKED":
            raise Blocked(f"{step} blocked")
        require(result == "PASS", f"{step} failed")

    def export(name):
        filename = name + ".png"
        check(name, f"Export PNG as {filename} in {folder}. Keep both maximum dimensions at 0 "
                    "and the other settings unchanged. Wait for Export complete.")
        report["exports"][name] = inspect_png(adb, folder + "/" + filename, name == "cropped")

    report["phase"] = "launch"
    launch = adb("shell", "am", "start", "-W", "-n", APP + "/" + NAMESPACE + ".MainActivity")
    require("Status: ok" in launch, "Activity did not start")
    check("picker", f"Use Open photo and the system picker to open {folder}/GPBK7066.GPR. Wait for the preview.")
    export("baseline")
    check("exposure", "Enable exposure if needed. Increase exposure by 1 EV and check the preview.")
    check("whiteBalance", "Change white balance to 5000 K (5500 if already 5000). Apply and check the preview.")
    check("agx", "Enable AgX. Set saturation to 0.8 and check the preview.")
    check("rotation", "Rotate to landscape and back. Verify the edits and Undo remain available.")
    check("background", "Press Home and return via Recents. Check the same photo and edits.")
    check("recreation", "Change the app language and restore it. Verify the recreated editor retains the edits.")
    check("crop", "Enable crop. Set left/top to 0.125 and right/bottom to 0.875. Apply and verify the crop.")
    check("undo", "Undo the crop. Check full framing with the previous color and exposure edits.")
    export("edited")
    exports = report["exports"]
    require(exports["edited"]["pixelSignature"] != exports["baseline"]["pixelSignature"],
            "Full-resolution pixels did not change after editing")
    check("redo", "Redo the crop and check the framing.")
    export("cropped")
    check("reopen", "Use Open photo to reopen edited.png. Verify full framing and the edited appearance.")
    check("replacement", "Open cropped.png and then the GPR. Check for the correct image and fresh history each time.")
    observe(report, "share", "From the file manager, share GPBK7066.GPR with this editor. Check the RAW preview.")
    observe(report, "extensionless", "Share the extensionless copy named Fusion. Check the same RAW preview opens.")
    observe(report, "corrupt", "Open broken.GPR. Check for a visible error and recovery by opening GPBK7066.GPR.")
    observe(report, "cancel", f"Open the GPR, edit exposure, export to {folder}/cancel.png and tap Cancel while "
            "exporting. Check the edit and Undo survive and no partial output remains. "
            "If the export finishes first, enter blocked.")
    observe(report, "close", "Close the editor task from Recents. Relaunch and verify a new photo opens.")
    observe(report, "permissionLoss", "Use a test provider with revoked access. Verify a visible error and retry.")
    observe(report, "lowStorage", "Use a quota-limited test provider. Verify a failed export preserves edits and files.")
    observe(report, "noCrash", "Confirm the app did not crash during this run.")
    observe(report, "noAnr", "Confirm Android did not report that the app stopped responding.")
    observe(report, "noNativeException", "Confirm no unexpected native exception occurred during this run.")


def app_events(adb, start):
    events = adb("shell", "logcat", "-d", "-b", "events", "-v", "tag", "-T", f"{start}.000",
                 "-s", "am_crash:I", "am_anr:I")
    # both event types start with user, pid and process. Later fields can mention other apps or tags
    counts = {"am_crash": 0, "am_anr": 0}
    for line in events.splitlines():
        event = re.search(r"\b(am_crash|am_anr)\s*:\s*\[\s*-?\d+,\s*\d+,\s*([^,\]]+)", line)
        if event and event[2].strip().partition(":")[0] == APP:
            counts[event[1]] += 1
    return counts


def finish_ui(adb, folder, start, report):
    report["sourceSha256After"] = device_hash(adb, folder + "/GPBK7066.GPR")
    report["extensionlessSha256After"] = device_hash(adb, folder + "/Fusion")
    report["eventCounts"] = app_events(adb, start)
    require(report["sourceSha256After"] == report["extensionlessSha256After"] == GPR, "Source changed")
    for name, item in report["exports"].items():
        item["finalSha256"] = device_hash(adb, f"{folder}/{name}.png")
        require(item["finalSha256"] == item["sha256"], f"{name}.png changed")
    if report["observations"].get("cancel") == "PASS":
        require(adb("shell", f"test -s {folder}/cancel.png && echo nonempty || echo empty") == "empty",
                "canceled export left a nonempty output")
    require(installed_hash(adb) == report["apkSha256"], "Installed APK changed during the run")
    require(not any(report["eventCounts"].values()), "Android recorded an app crash or ANR")


def require_phone(adb, serial, report):
    if adb("shell", "getprop", "sys.boot_completed") != "1":
        raise Blocked("Android has not completed boot")
    device = report["device"] = device_info(adb, None)
    require_arm64(device)
    if (device["emulator"] or serial.startswith("emulator-")
            or adb("shell", "getprop", "ro.hardware") in ("ranchu", "goldfish", "cuttlefish")):
        raise Blocked("Physical ARM64 phone required")
    return device


def run_physical_ui(args, report):
    require(sha256(args.gpr) == GPR, "Expected the pinned GoPro Fusion GPBK7066.GPR")
    report.update(phase="device", fixtureSha256=GPR, observations={}, exports={})
    if not args.serial:
        args.serial = command("adb", "-d", "get-serialno")

    def adb(*parts):
        return command("adb", "-s", args.serial, *parts)

    device = require_phone(adb, args.serial, report)
    report["installedApkSha256"] = installed_hash(adb)
    require(report["installedApkSha256"] == report["apkSha256"], "Installed APK differs from release")
    require(shutil.which("magick") or shutil.which("convert"), "Install ImageMagick to decode PNG exports")
    if observe(report, "physicalPhone", f"Confirm {device['model']} is a physical test phone. "
               "Use a disposable profile with no pending edits.") != "PASS":
        raise Blocked("Physical phone not confirmed")

    report["phase"] = "prepare"
    folder = "/sdcard/Download/dt-" + uuid.uuid4().hex[:12]
    report["testFolder"] = folder
    source = folder + "/GPBK7066.GPR"
    adb("shell", "mkdir", folder)
    adb("push", args.gpr, source)
    report["sourceSha256Before"] = device_hash(adb, source)
    require(report["sourceSha256Before"] == GPR, "Device GPR hash mismatch after transfer")
    adb("shell", "cp", source, folder + "/Fusion")
    require(device_hash(adb, folder + "/Fusion") == GPR, "Extensionless copy differs")
    adb("shell", f"head -c 12 {source} > {folder}/broken.GPR")
    start = int(adb("shell", "date", "+%s"))
    try:
        exercise_ui(adb, folder, report)
        report["phase"] = "integrity"
    finally:
        finish_ui(adb, folder, start, report)
    report["phase"] = "observations"
    require("FAIL" not in report["observations"].values(), "Failed UI checks")
    if "BLOCKED" in report["observations"].values():
        raise Blocked("Incomplete UI checks")


STEPS = ("firstPreview", "exposure", "undo", "redo", "export")
TIMINGS = tuple(step + unit for step in (*STEPS, "workflow") for unit in ("Ns", "CpuMs"))
RESOURCES = ("peakRssKiB", "sampledPeakPssKiB", "sampledPeakNativeBytes", "samples",
             "cacheBeforeBytes", "cacheAfterBytes", "freeBeforeBytes", "freeAfterBytes")


class InvalidMeasurement(ValueError):
    """only use fixed messages safe for the benchmark report"""


def validate(condition, message):
    if not condition:
        raise InvalidMeasurement(message)


def benchmark_sample(output, run_id, diagnostics, report):
    check_runner(output, 1)
    lines = re.findall(r"^INSTRUMENTATION_STATUS: darktableBenchmark=(.+)$", output, re.M)
    validate(len(lines) == 1, "Expected one benchmark result")
    result = json.loads(lines[0])
    validate(isinstance(result, dict) and result.get("runId") == run_id
             and result.get("diagnostics") is diagnostics and result.get("sourceSha256") == report["fixtureSha256"],
             "Unexpected benchmark result")
    validate(all(type(result.get(key)) is int for key in ("width", "height"))
             and [result["width"], result["height"]] == report["fullSize"], "Wrong full-size export dimensions")
    check_workload(result, report)
    identity = {k: result[k] for k in ("previewWidth", "previewHeight", "baseline", "edited", "modules", "exposure")}
    validate(report.setdefault("workload", identity) == identity,
             "Preview, modules or exposure changed between trials")
    return check_metrics(result.get("metrics"), diagnostics)


def check_workload(result, report):
    limit = min(report["previewLimit"], max(report["fullSize"]))
    validate(all(type(result.get(key)) is int and result[key] > 0 for key in ("previewWidth", "previewHeight"))
             and limit - 1 <= max(result["previewWidth"], result["previewHeight"]) <= limit,
             "Wrong preview dimensions")
    for key in ("baseline", "edited", "modules"):
        validate(isinstance(result.get(key), str) and re.fullmatch("[a-f0-9]{64}", result[key]),
                 "Invalid benchmark digest")
    validate(result["baseline"] != result["edited"] and type(result.get("exposure")) in (int, float)
             and -18 <= result["exposure"] <= 17, "Invalid exposure edit")


def check_metrics(metrics, diagnostics):
    keys = TIMINGS + (RESOURCES if diagnostics else ())
    validate(isinstance(metrics, dict) and set(metrics) == set(keys), "Incomplete or unexpected metrics")
    for key in keys:
        minimum = 0 if key.endswith("CpuMs") or key.startswith(("cache", "free")) else 1
        validate(type(metrics[key]) is int and minimum <= metrics[key] < 2**63, "Invalid benchmark measurement")
    for unit in ("Ns", "CpuMs"):
        validate(sum(metrics[step + unit] for step in STEPS) <= metrics["workflow" + unit],
                 "Workflow shorter than the measured operations")
    return metrics


def battery(adb, report):
    data = adb("shell", "dumpsys", "battery")
    validate("UPDATES STOPPED" not in data.upper(), "Battery readings are simulated")
    fields = dict(re.findall(r"^\s*([\w ]+):\s*(-?\d+|true|false)\s*$", data, re.M))
    names = ["AC powered", "USB powered", "Wireless powered"]
    if "Dock powered" in fields:
        names.append("Dock powered")
    validate(all(fields.get(name) in ("true", "false") for name in names), "Missing battery power state")
    power = {name: fields[name] == "true" for name in names}
    validate(report.setdefault("power", power) == power, "Power source changed")
    validate("temperature" in fields, "Missing battery temperature")
    value = int(fields["temperature"])
    low, high = report["batteryRangeDeciC"]
    if not low <= value <= high:
        report["outsideRangeDeciC"] = value
        raise Blocked("Battery temperature outside the selected range")
    return value


def startup(adb, cold):
    # NEW_TASK | CLEAR_TASK creates a new activity, including for a warm process
    component = APP + "/" + NAMESPACE + ".MainActivity"
    output = adb("shell", "am", "start", "-W", *(("-S",) if cold else ()), "-f", "0x10008000", "-n", component)
    values = dict(re.findall(r"^(\w+):\s*(\S+)", output, re.M))
    expected = "COLD" if cold else "WARM"
    validate(values.get("Status") == "ok" and values.get("Activity") == component
             and values.get("LaunchState", expected) == expected and values.get("TotalTime", "").isdecimal()
             and int(values["TotalTime"]) > 0 and "not started" not in output, "Unconfirmed " + expected + " start")
    return int(values["TotalTime"])


def percentiles(rows, keys):
    # nearest ranks keep p95 on an observed sample
    validate(len(rows) >= 20, "Need at least 20 measurements per group")
    result = {}
    for key in keys:
        ordered = sorted(row[key] for row in rows)
        result[key] = {f"p{p}": ordered[math.ceil(p * len(rows) / 100) - 1] for p in (50, 95)}
    return result


def summarize(trials, diagnostics):
    summary = dict(n=len(trials), startup=percentiles(trials, ("coldMs", "warmMs")),
                   control=percentiles([t["control"] for t in trials], TIMINGS))
    if diagnostics:
        summary["diagnostics"] = percentiles([t["diagnostics"] for t in trials], TIMINGS + RESOURCES)
        differences = [{key: t["diagnostics"][key] - t["control"][key] for key in TIMINGS} for t in trials]
        summary["pairedOverhead"] = percentiles(differences, TIMINGS)
    return summary


def benchmark_input(raw, width, height, digest):
    source = Path(raw)
    extension = source.suffix[1:].lower()
    formats = ("gpr", "dng", "cr2", "cr3", "arw", "nef", "raf", "rw2", "orf", "pef")
    validate(source.is_file() and extension in formats and 0 < source.stat().st_size <= 512 * 1024**2
             and sha256(source) == digest, "Check the RAW file and hash")
    width, height = int(width), int(height)
    validate(0 < width < 2**31 and 0 < height < 2**31, "Invalid full-size dimensions")
    return source, dict(fixtureSha256=digest, format=extension, fullSize=[width, height],
                        pixels=width * height, previewLimit=2048, trials=[])


def phone_transport(serial):
    # stop on disconnect instead of silently switching to a new transport
    devices = command("adb", "devices", "-l")
    matches = re.findall(rf"^{re.escape(serial)}[ \t]+device[ \t]+.*?\btransport_id:(\d+)\b", devices, re.M)
    if len(matches) != 1:
        raise Blocked("Expected one connected, authorized phone with the selected serial")
    return matches[0]


def verify_installed_pair(adb, report):
    validate(installed_hash(adb) == report["runtime"]["apkSha256"]
             and installed_hash(adb, APP + ".test") == report["testApkSha256"], "Installed APK pair changed")


def check_benchmark_build(build):
    cache = (build / "CMakeCache.txt").read_text().splitlines()
    validate("USE_OPENCL:BOOL=OFF" in cache and "CMAKE_BUILD_TYPE:STRING=Release" in cache,
             "Use the Release CPU engine with OpenCL disabled")


def hero7_dng(reference, source, directory):
    import ctypes as c

    validate(sha256(source) == "0c2003137feb0ca7c9a8adf6cd832bc8fba7ff1b89cf5d77822b22558b9a20fe",
             "Unexpected HERO7 input")
    decoder = c.CDLL(str(reference.resolve() / "libdt_mobile_gpr.so"))
    decoder.dt_mobile_gpr_prepare.argtypes = [c.c_char_p, c.c_char_p, c.POINTER(c.c_char_p), c.c_char_p, c.c_size_t]
    decoder.dt_mobile_gpr_cleanup.argtypes = [c.c_char_p]
    decoder.dt_mobile_gpr_cleanup.restype = None
    temporary, error = c.c_char_p(), c.create_string_buffer(512)
    status = decoder.dt_mobile_gpr_prepare(os.fsencode(source), os.fsencode(directory), c.byref(temporary),
                                           error, len(error))
    validate(status == 0, "Could not convert the HERO7 reference sample")
    try:
        return Path(os.fsdecode(temporary.value)).read_bytes()
    finally:
        decoder.dt_mobile_gpr_cleanup(temporary)


def prepare_benchmark_kit(args, package):
    reference, target = args.pack_benchmark
    check_benchmark_build(args.native_build)
    manifest = command("aapt2", "dump", "xmltree", args.apk, "--file", "AndroidManifest.xml")
    validate(re.search(r'android:authorities\(0x[0-9a-f]+\)="' + re.escape(APP + ".benchmark") + '"', manifest),
             "Missing benchmark provider")
    descriptor = f"L{NAMESPACE.replace('.', '/')}/EditorBenchmarkTest;".encode()
    with zipfile.ZipFile(args.test_apk) as test:
        validate(any(descriptor in test.read(name) for name in test.namelist()
                     if re.fullmatch(r"classes\d*\.dex", name)), "Missing benchmark test")
    sdk = reference / "_deps/dt_gpr_source-src"
    samples = sdk / "data/samples"
    with tempfile.TemporaryDirectory(dir=target.parent) as directory:
        gpr = (samples / "Fusion/GPBK7066.GPR").read_bytes()
        validate(hashlib.sha256(gpr).hexdigest() == GPR, "Unexpected Fusion GPR")
        dng = hero7_dng(reference, samples / "HERO7/GOPR9231.GPR", directory)
        validate(hashlib.sha256(dng).hexdigest() == BENCHMARK_FIXTURES["dng"][2], "Unexpected HERO7 DNG")
        archive = Path(directory) / "b1.pyz"
        with zipfile.ZipFile(archive, "x") as kit:
            kit.write(__file__, "engine.py")
            kit.writestr("__main__.py", "from engine import kit_main\nraise SystemExit(kit_main())\n")
            kit.writestr("audit.json", json.dumps(dict(package, backend="CPU", openCL=False, buildType="Release")))
            kit.write(args.apk, "main.apk")
            kit.write(args.test_apk, "test.apk")
            kit.writestr("fusion.gpr", gpr)
            kit.writestr("hero7.dng", dng, compress_type=zipfile.ZIP_DEFLATED)
            kit.write(sdk / "LICENSE-MIT", "GoPro-LICENSE-MIT")
            for name in ("LICENSE", "NOTICE.md", "THIRD_PARTY_LICENSES.md"):
                kit.write(ROOT / name, name)
        # publish only a complete archive, without replacing a previous kit
        os.link(archive, target)
    return sha256(target)


def kit_main():
    parser = argparse.ArgumentParser(description="check the B1 kit or measure all three inputs on one ARM64 phone")
    parser.add_argument("--raf", required=True, type=Path, help="pinned X-Trans IV RAF from darktable-tests")
    parser.add_argument("--report", required=True, type=Path)
    parser.add_argument("--serial", help="omit for offline verification without installing the APKs")
    parser.add_argument("--battery-range", type=int, nargs=2, metavar=("MIN", "MAX"))
    parser.add_argument("--iterations", type=int)
    args = parser.parse_args()
    if args.report.exists() or args.report.is_symlink():
        parser.error("Choose a new report path")
    if args.serial:
        check_benchmark_options(parser, args)
    elif args.battery_range or args.iterations is not None:
        parser.error("Phone measurements require --serial")
    args.ui_release = args.benchmark = args.native_build = None
    args.diagnostics = True
    with tempfile.TemporaryDirectory() as directory, args.report.open("x", encoding="utf-8") as output:
        args.apk, args.test_apk, gpr, dng = (Path(directory) / name for name in
                                             ("main.apk", "test.apk", "fusion.gpr", "hero7.dng"))
        args.benchmark_suite = [gpr, dng, args.raf]
        return run_checks(args, output, benchmarking=True, kit_path=Path(sys.argv[0]))


def unpack_benchmark_kit(archive, args):
    with zipfile.ZipFile(archive) as kit:
        package = json.loads(kit.read("audit.json"))
        validate(isinstance(package, dict) and not {"phase", "package", "androidExecution", "error"} & package.keys(),
                 "Unexpected execution status in build audit")
        validate(package["variant"] == "devDebug" and package["abi"] == "arm64-v8a" and package["backend"] == "CPU"
                 and package["openCL"] is False and package["buildType"] == "Release", "Invalid B1 build")
        for path in (args.apk, args.test_apk, *args.benchmark_suite[:2]):
            with kit.open(path.name) as source, path.open("xb") as output:
                shutil.copyfileobj(source, output)
    validate(sha256(args.apk) == package["runtime"]["apkSha256"] and sha256(args.test_apk) == package["testApkSha256"],
             "APK pair differs from the build audit")
    return dict(package, benchmarkKitSha256=sha256(archive))


def run_benchmark(args, report, output=None):
    report["phase"] = "benchmark-input"
    if args.benchmark:
        source, case = benchmark_input(*args.benchmark)
        report.update(case)
        inputs = [(source, report)]
    else:
        inputs = []
        for path, (extension, expected) in zip(args.benchmark_suite, BENCHMARK_FIXTURES.items()):
            report["activeFixture"] = extension
            validate(path.suffix.lower() == "." + extension, "Expected Fusion GPR, HERO7 DNG and X-Trans IV RAF")
            inputs.append(benchmark_input(path, *expected))
        del report["activeFixture"]
        report["benchmarks"] = {case["format"]: case for _, case in inputs}
    if args.native_build is not None:
        check_benchmark_build(args.native_build)
    else:
        validate("benchmarkKitSha256" in report, "Missing build audit")
        if not args.serial:
            return
    report.update(backend="CPU", openCL=False,
                  edit="exposure +1 EV", export="PNG full size, quality 95", iterations=args.iterations,
                  batteryRangeDeciC=args.battery_range, diagnostics=args.diagnostics)

    report["phase"] = "device"
    selector = ("-s", args.serial) if args.benchmark else ("-t", phone_transport(args.serial))

    def adb(*parts, **kwargs):
        return command("adb", *selector, *parts, **kwargs)

    if not args.benchmark:
        validate(adb("get-serialno") == args.serial, "ADB transport changed before installation")
    phone = require_phone(adb, args.serial, report)
    battery(adb, report)
    report["phase"] = "install"
    for apk in (args.apk, args.test_apk):
        validate("Success" in adb("install", "-r", "-t", apk, timeout=600), "Benchmark APK installation failed")

    for index, (source, case) in enumerate(inputs):
        if not args.benchmark:
            report["activeFixture"] = case["format"]
            report["phase"] = "device"
            if index and sys.stdin and sys.stdin.isatty():
                input("Let the phone cool to the starting conditions, then press Enter to continue. ")
            print(f"Benchmarking {case['format'].upper()}", flush=True)
            validate(adb("get-serialno") == args.serial and require_phone(adb, args.serial, {}) == phone,
                     "Device changed between fixtures")
            battery(adb, report)
        report["phase"] = "integrity"
        verify_installed_pair(adb, report)
        measure_fixture(adb, source, case, report)
        case["summary"] = summarize(case["trials"], args.diagnostics)
        if output and index + 1 < len(inputs):
            report.update(phase="between-fixtures", androidExecution="IN PROGRESS")
            del report["activeFixture"]
            write_report(output, report)
    report.pop("activeFixture", None)


def measure_fixture(adb, source, case, report):
    digest = case["fixtureSha256"]
    name = uuid.uuid4().hex + "." + case["format"]
    fixture = "files/engine-benchmark/" + name

    def sample(diagnostics):
        run_id = uuid.uuid4().hex
        output = adb("shell", "am", "instrument", "-w", "-r", "-e", "class", NAMESPACE + ".EditorBenchmarkTest",
                     "-e", "runId", run_id, "-e", "benchmarkInput", name, "-e", "expectedSha256", digest,
                     "-e", "diagnostics", str(diagnostics).lower(), "-e", "timeout_msec", "1800000", RUNNER,
                     timeout=1860)
        return benchmark_sample(output, run_id, diagnostics, case)

    report["phase"] = "copy-fixture"
    start = None

    def check_events():
        nonlocal start
        # overlap the boundary so a slow logcat call never leaves an unobserved gap
        boundary = int(adb("shell", "date", "+%s"))
        case["eventCounts"] = app_events(adb, start)
        validate(not any(case["eventCounts"].values()), "Android recorded an app crash or ANR")
        start = boundary

    try:
        copy_fixture(adb, source, fixture, digest)
        report["phase"] = "setup"
        start = int(adb("shell", "date", "+%s"))
        sample(False)  # extract runtime data and populate the source cache before cold process starts
        check_events()
        for index in range(report["iterations"]):
            print(f"Trial {index + 1}/{report['iterations']}", flush=True)
            report["phase"] = "startup"
            trial = {"batteryDeciC": [battery(adb, report)]}
            case["trials"].append(trial)
            trial["coldMs"] = startup(adb, True)
            pid = adb("shell", "pidof", APP)
            trial["warmMs"] = startup(adb, False)
            validate(pid.isdecimal() and pid == adb("shell", "pidof", APP), "Warm start changed process")
            modes = [False, True] if report["diagnostics"] else [False]
            for enabled in reversed(modes) if index % 2 else modes:
                report["phase"] = mode = "diagnostics" if enabled else "control"
                trial["batteryDeciC"].append(battery(adb, report))
                trial[mode] = sample(enabled)
            trial["batteryDeciC"].append(battery(adb, report))
            check_events()
        report["phase"] = "integrity"
        verify_installed_pair(adb, report)
        after = adb("shell", "run-as", APP, "sha256sum", fixture)
        validate(sha256(source) == digest and after.split()[:1] == [digest], "Benchmark source changed")
    finally:
        try:
            if start is not None and not any(case.get("eventCounts", {}).values()):
                check_events()
        finally:
            adb("shell", "run-as", APP, "rm", "-f", fixture)


def checked_suite(path):
    data = json.loads(path.read_bytes())
    validate(data["package"] == data["androidExecution"] == "PASS" and data["phase"] == "complete"
             and "error" not in data and "activeFixture" not in data, "Incomplete benchmark suite")
    device = data["device"]
    require_arm64(device)
    validate(device["emulator"] is False and type(device["api"]) is int and isinstance(device["model"], str)
             and device["model"] and type(device["pageSize"]) is int and device["pageSize"] > 0,
             "Missing physical phone details")
    validate(data["variant"] == "devDebug" and data["backend"] == "CPU" and data["openCL"] is False
             and data["diagnostics"] is True and data["edit"] == "exposure +1 EV"
             and data["export"] == "PNG full size, quality 95", "Unexpected benchmark settings")
    validate(all(re.fullmatch("[0-9a-f]{40}", data[key]) for key in ("upstream", "sourceCommit")),
             "Missing source or upstream revision")
    for digest in (data["runtime"]["apkSha256"], data["testApkSha256"], data["stageManifestSha256"]):
        validate(re.fullmatch("[0-9a-f]{64}", digest), "Missing build digest")
    count = data["iterations"]
    low, high = data["batteryRangeDeciC"]
    validate(type(count) is int and 20 <= count <= 100 and type(low) is int and type(high) is int and low <= high
             and "outsideRangeDeciC" not in data, "Invalid trial count or temperature range")
    validate({"AC powered", "USB powered", "Wireless powered"} <= data["power"].keys()
             and all(type(v) is bool for v in data["power"].values()), "Missing power state")
    validate(data["benchmarks"].keys() == BENCHMARK_FIXTURES.keys(), "Expected all three B1 fixtures")
    for name, (width, height, digest) in BENCHMARK_FIXTURES.items():
        case = data["benchmarks"][name]
        validate(case["format"] == name and case["fixtureSha256"] == digest and case["previewLimit"] == 2048
                 and case["fullSize"] == [width, height] and case["pixels"] == width * height, "Wrong B1 input")
        check_workload(case["workload"], case)
        validate(case["eventCounts"] == {"am_crash": 0, "am_anr": 0}
                 and isinstance(case["trials"], list) and len(case["trials"]) == count,
                 "Missing trials or Android reported a crash or ANR")
        for trial in case["trials"]:
            validate(all(type(trial[k]) is int and trial[k] > 0 for k in ("coldMs", "warmMs"))
                     and len(trial["batteryDeciC"]) == 4
                     and all(type(t) is int and low <= t <= high for t in trial["batteryDeciC"]),
                     "Invalid launch times or battery readings")
            check_metrics(trial["control"], False)
            check_metrics(trial["diagnostics"], True)
        computed = summarize(case["trials"], True)
        validate(computed == case["summary"], "Summary differs from recorded trials")
        case["summary"] = computed
    return data


def compare_benchmarks(before, after):
    for key in ("device", "upstream", "iterations", "power", "batteryRangeDeciC"):
        validate(before[key] == after[key], f"Different {key} between suites")
    delta = {}
    for name in BENCHMARK_FIXTURES:
        base, candidate = (run["benchmarks"][name] for run in (before, after))
        validate(base["workload"] == candidate["workload"], f"Different {name} preview pixels, modules or exposure")
        delta[name] = {}
        for group in ("startup", "control", "diagnostics", "pairedOverhead"):
            old, new = base["summary"][group], candidate["summary"][group]
            delta[name][group] = {key: {p: new[key][p] - old[key][p] for p in ("p50", "p95")} for key in old}

    def build(run):
        return dict(sourceCommit=run["sourceCommit"], apkSha256=run["runtime"]["apkSha256"],
                    testApkSha256=run["testApkSha256"],
                    stageManifestSha256=run["stageManifestSha256"])

    return dict(before=build(before), after=build(after), trialsPerMode=before["iterations"], afterMinusBefore=delta)


def write_report(output, report):
    output.seek(0)
    output.write(json.dumps(report, indent=2, ensure_ascii=False) + "\n")
    output.truncate()
    output.flush()


def check_benchmark_options(parser, args):
    if not args.battery_range or args.battery_range[0] > args.battery_range[1]:
        parser.error("Benchmarks require an ordered --battery-range MIN MAX")
    if args.iterations is None:
        args.iterations = 20
    if not 20 <= args.iterations <= 100:
        parser.error("--iterations must be between 20 and 100")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument("--apk", type=Path)
    action.add_argument("--compare-benchmarks", nargs=2, type=Path, metavar=("BEFORE", "AFTER"),
                        help="compare two complete three-fixture suite reports offline")
    for name in ("stage", "native-build", "test-apk", "report"):
        parser.add_argument("--" + name, type=Path, required=name == "report")
    parser.add_argument("--ui-release", nargs=2, metavar=("COMMIT", "APK_SHA256"),
                        help="guide a physical test of the installed dev release with --gpr (default: one USB phone)")
    parser.add_argument("--pack-benchmark", nargs=2, type=Path, metavar=("GPR_REFERENCE_BUILD", "OUTPUT.pyz"),
                        help="package the audited devDebug pair and GoPro inputs for B1 phone testing")
    benchmarks = parser.add_mutually_exclusive_group()
    benchmarks.add_argument("--benchmark", nargs=4, metavar=("RAW", "WIDTH", "HEIGHT", "SHA256"),
                            help="benchmark one fixture on a dedicated physical phone using the audited devDebug pair")
    benchmarks.add_argument("--benchmark-suite", nargs=3, type=Path, metavar=("GPR", "DNG", "RAF"),
                            help="measure all three pinned B1 fixtures on one phone with paired diagnostics")
    parser.add_argument("--battery-range", type=int, nargs=2, metavar=("MIN", "MAX"), help="battery tenths of a degree C")
    parser.add_argument("--iterations", type=int, help="benchmark trials per group (20-100, default 20)")
    parser.add_argument("--diagnostics", action="store_true", help="pair each trial with a memory-sampled run")
    parser.add_argument("--serial")
    parser.add_argument("--gpr", type=Path)
    parser.add_argument("--emulator-mode")
    parser.add_argument("--boot-timeout", type=int)
    args = parser.parse_args()
    if args.report.exists() or args.report.is_symlink():
        parser.error("Choose a new report path")
    benchmarking = bool(args.benchmark or args.benchmark_suite)
    if args.compare_benchmarks:
        if any((args.stage, args.native_build, args.test_apk, args.ui_release, args.pack_benchmark, benchmarking,
                args.battery_range, args.iterations is not None, args.diagnostics, args.serial, args.gpr, args.emulator_mode,
                args.boot_timeout is not None)):
            parser.error("Offline comparison only needs --compare-benchmarks and --report")
        try:
            comparison = compare_benchmarks(*(checked_suite(path) for path in args.compare_benchmarks))
        except InvalidMeasurement as error:
            parser.error(str(error))
        except (OSError, ValueError, TypeError, KeyError, AttributeError):
            parser.error("Unreadable or malformed benchmark suite")
        with args.report.open("x", encoding="utf-8") as output:
            write_report(output, comparison)
        return 0
    if args.pack_benchmark:
        target = args.pack_benchmark[1]
        if target.exists() or target.is_symlink() or target.resolve() == args.report.resolve():
            parser.error("Choose a new kit path separate from the report")
        if args.ui_release or args.serial or args.gpr or args.emulator_mode or benchmarking or args.boot_timeout is not None:
            parser.error("Pack only the devDebug pair without device options")
    if args.boot_timeout is None:
        args.boot_timeout = 300
    if benchmarking:
        if args.ui_release or args.gpr or args.emulator_mode or not args.serial:
            parser.error("Benchmarks require --serial and cannot use --ui-release, --gpr or an emulator")
        check_benchmark_options(parser, args)
        if args.benchmark_suite:
            args.diagnostics = True
    elif args.iterations is not None or args.battery_range or args.diagnostics:
        parser.error("Benchmark options require --benchmark or --benchmark-suite")
    if args.ui_release:
        if not args.gpr or args.native_build or args.test_apk or args.emulator_mode:
            parser.error("--ui-release requires --gpr and cannot use --native-build, a test APK or emulator")
    elif not all((args.stage, args.native_build, args.test_apk)):
        parser.error("devDebug requires --stage, --native-build and --test-apk")
    elif not benchmarking and bool(args.serial) != bool(args.gpr):
        parser.error("Provide --serial and --gpr together to run the device tests")
    if (args.emulator_mode and not args.serial) or args.boot_timeout <= 0:
        parser.error("Emulator mode requires a serial and boot timeout must be positive")
    # reserve the destination before installing anything or starting a long measurement
    with args.report.open("x", encoding="utf-8") as output:
        return run_checks(args, output, benchmarking)


def run_checks(args, output, benchmarking, kit_path=None):
    report = {"phase": "package", "package": "FAIL", "androidExecution": "NOT RUN"}
    try:
        if args.ui_release:
            report.update(audit_release(args.apk, *args.ui_release))
            if args.stage:
                report["stageVerification"] = "FAIL"
                report["runtime"] = verify_runtime(args)
                require(report["runtime"]["apkSha256"] == report["apkSha256"], "Release changed during verification")
                report["stageVerification"] = "PASS"
            else:
                report["stageVerification"] = "NOT RUN locally - check the matching development release job"
        elif kit_path:
            report.update(unpack_benchmark_kit(kit_path, args))
        else:
            package = audit(args)
            report.update(package)
            if args.pack_benchmark:
                report["benchmarkKitSha256"] = prepare_benchmark_kit(args, package)
        report["package"] = "PASS"
        if args.ui_release:
            run_physical_ui(args, report)
            report["androidExecution"] = "PASS"
        elif benchmarking:
            run_benchmark(args, report, output)
            if args.serial:
                report["androidExecution"] = "PASS"
        elif args.serial:
            run_device(args, report)
            report["androidExecution"] = "PASS"
        report["phase"] = "complete"
        return 0
    except (OSError, ValueError, KeyError, TypeError, subprocess.TimeoutExpired, zipfile.BadZipFile,
            EOFError, KeyboardInterrupt) as error:
        interrupted = isinstance(error, (EOFError, KeyboardInterrupt))
        if interrupted and "FAIL" in report.get("observations", {}).values():
            report["androidExecution"] = "FAIL"
        elif report["phase"] in ("boot", "device") or isinstance(error, Blocked) or interrupted:
            report["androidExecution"] = "BLOCKED — Android execution"
        elif report["phase"] not in ("package", "benchmark-input"):
            report["androidExecution"] = "FAIL"
        message = str(error).strip() or type(error).__name__
        if args.serial:
            message = message.replace(args.serial, "SERIAL")
        if benchmarking and not isinstance(error, (InvalidMeasurement, Blocked)):
            # runner failures and malformed responses can include file names, serials and logs
            message = f"{report['phase']} failed ({type(error).__name__})"
        print(message, file=sys.stderr)
        # tool diagnostics can contain private paths and Android event data
        if args.ui_release and (isinstance(error, (OSError, subprocess.TimeoutExpired)) or " failed:" in message):
            report["error"] = ("adb: no devices found" if message == "adb failed: error: no devices found"
                               else f"{report['phase']} failed ({type(error).__name__})")
        else:
            report["error"] = message
        return 1
    finally:
        write_report(output, report)


if __name__ == "__main__":
    sys.exit(main())
