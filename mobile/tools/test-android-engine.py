#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""audit devDebug and run ARM64 smoke tests, or guide physical UI testing of a signed dev release"""
from __future__ import annotations

import argparse
import hashlib
import json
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

ROOT = Path(__file__).resolve().parents[2]
NAMESPACE = "org.example.darktableandroid"
APP = NAMESPACE + ".dev"
RUNNER = APP + ".test/androidx.test.runner.AndroidJUnitRunner"
GPR = "c03eccdc334dc5b35cf6385799b219f4c9a0bc18ccbe70fe433237d98f352247"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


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


def copy_fixture(adb, source, fixture):
    adb("shell", "run-as", APP, "mkdir", "-p", "files/engine-smoke")
    # exec-in can truncate the upload. A raw shell waits for cat to exit
    with source.open("rb") as stream:
        adb("shell", "-T", f"run-as {APP} sh -c 'cat > {fixture}'", stdin=stream)
    checksum = adb("shell", "run-as", APP, "sha256sum", fixture)
    require(checksum.split()[:1] == [GPR], "Device GPR hash mismatch after transfer")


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


def installed_hash(adb):
    path = adb("shell", "pm", "path", APP)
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


def finish_ui(adb, folder, start, report):
    report["sourceSha256After"] = device_hash(adb, folder + "/GPBK7066.GPR")
    report["extensionlessSha256After"] = device_hash(adb, folder + "/Fusion")
    events = adb("shell", "logcat", "-d", "-b", "events", "-v", "tag", "-T", f"{start}.000",
                 "-s", "am_crash:I", "am_anr:I")
    # both event types start with user, pid and process. Later fields can mention other apps or tags
    counts = report["eventCounts"] = {"am_crash": 0, "am_anr": 0}
    for line in events.splitlines():
        event = re.search(r"\b(am_crash|am_anr)\s*:\s*\[\s*-?\d+,\s*\d+,\s*([^,\]]+)", line)
        if event and event[2].strip().partition(":")[0] == APP:
            counts[event[1]] += 1
    require(report["sourceSha256After"] == report["extensionlessSha256After"] == GPR, "Source changed")
    for name, item in report["exports"].items():
        item["finalSha256"] = device_hash(adb, f"{folder}/{name}.png")
        require(item["finalSha256"] == item["sha256"], f"{name}.png changed")
    if report["observations"].get("cancel") == "PASS":
        require(adb("shell", f"test -s {folder}/cancel.png && echo nonempty || echo empty") == "empty",
                "canceled export left a nonempty output")
    require(installed_hash(adb) == report["apkSha256"], "Installed APK changed during the run")
    require(not any(report["eventCounts"].values()), "Android recorded an app crash or ANR")


def run_physical_ui(args, report):
    require(sha256(args.gpr) == GPR, "Expected the pinned GoPro Fusion GPBK7066.GPR")
    report.update(phase="device", fixtureSha256=GPR, observations={}, exports={})
    if not args.serial:
        args.serial = command("adb", "-d", "get-serialno")

    def adb(*parts):
        return command("adb", "-s", args.serial, *parts)

    require(adb("shell", "getprop", "sys.boot_completed") == "1", "Android has not completed boot")
    device = report["device"] = device_info(adb, None)
    require_arm64(device)
    require(not device["emulator"] and not args.serial.startswith("emulator-")
            and adb("shell", "getprop", "ro.hardware") not in ("ranchu", "goldfish", "cuttlefish"),
            "Physical ARM64 phone required")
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("stage", "native-build", "apk", "test-apk", "report"):
        parser.add_argument("--" + name, type=Path, required=name in ("apk", "report"))
    parser.add_argument("--ui-release", nargs=2, metavar=("COMMIT", "APK_SHA256"),
                        help="guide a physical test of the installed dev release with --gpr (default: one USB phone)")
    parser.add_argument("--serial")
    parser.add_argument("--gpr", type=Path)
    parser.add_argument("--emulator-mode")
    parser.add_argument("--boot-timeout", type=int, default=300)
    args = parser.parse_args()
    if args.report.exists() or args.report.is_symlink():
        parser.error("Choose a new report path")
    if args.ui_release:
        if not args.gpr or args.native_build or args.test_apk or args.emulator_mode:
            parser.error("--ui-release requires --gpr and cannot use --native-build, a test APK or emulator")
    elif not all((args.stage, args.native_build, args.test_apk)):
        parser.error("devDebug requires --stage, --native-build and --test-apk")
    elif bool(args.serial) != bool(args.gpr):
        parser.error("Provide --serial and --gpr together to run the device tests")
    if (args.emulator_mode and not args.serial) or args.boot_timeout <= 0:
        parser.error("Emulator mode requires a serial and boot timeout must be positive")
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
        else:
            report.update(audit(args))
        report["package"] = "PASS"
        if args.ui_release:
            run_physical_ui(args, report)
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
        elif report["phase"] != "package":
            report["androidExecution"] = "FAIL"
        message = str(error).strip() or type(error).__name__
        if args.serial:
            message = message.replace(args.serial, "SERIAL")
        print(message, file=sys.stderr)
        # tool diagnostics can contain private paths and Android event data
        if args.ui_release and (isinstance(error, (OSError, subprocess.TimeoutExpired)) or " failed:" in message):
            report["error"] = ("adb: no devices found" if message == "adb failed: error: no devices found"
                               else f"{report['phase']} failed ({type(error).__name__})")
        else:
            report["error"] = message
        return 1
    finally:
        with args.report.open("x", encoding="utf-8") as output:
            output.write(json.dumps(report, indent=2, ensure_ascii=False) + "\n")


if __name__ == "__main__":
    sys.exit(main())
