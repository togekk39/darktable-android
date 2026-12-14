#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Audit a devDebug engine APK pair and optionally run the ARM64 smoke tests."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import time
import uuid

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


def signer(apk, package):
    badging = command("aapt2", "dump", "badging", apk)
    lines = badging.splitlines()
    require(badging.startswith(f"package: name='{package}' ") and "minSdkVersion:'26'" in lines
            and "targetSdkVersion:'35'" in lines, f"Expected {package} with minSdk 26 and targetSdk 35")
    if package == APP:
        require("application-debuggable" in lines and "native-code: 'arm64-v8a'" in lines,
                "Smoke tests require a debuggable ARM64 APK")
    else:
        manifest = command("aapt2", "dump", "xmltree", apk, "--file", "AndroidManifest.xml")
        require(re.search(r'android:targetPackage\(0x[0-9a-f]+\)="' + re.escape(APP) + '"', manifest)
                and f'"{RUNNER.split("/")[1]}"' in manifest, "Unexpected instrumentation target or runner")
    command("zipalign", "-c", "-P", "16", "4", apk)
    certs = command("apksigner", "verify", "--verbose", "--print-certs", "--min-sdk-version", "26", apk)
    digests = re.findall(r"Signer #\d+ certificate SHA-256 digest: ([a-fA-F0-9]{64})", certs)
    require(len(digests) == 1, f"Expected one verified signer for {package}")
    return digests[0]


def audit(args):
    runtime = json.loads(command(sys.executable, ROOT / "mobile/dependencies/verify-android-runtime-stage.py",
                                 "--stage", args.stage, "--apk", args.apk))
    # Keep the verifier's measurements. This report tracks execution separately.
    runtime.pop("status", None)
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
    # API 28 AOSP images can lack getconf. Read the shell process's own mapping.
    if output.isdecimal() and int(output) > 0:
        return int(output)
    match = re.fullmatch(r"KernelPageSize:\s+(\d+) kB", output)
    require(match, "Cannot determine device page size")
    return int(match[1]) * 1024


def copy_fixture(adb, source, fixture):
    adb("shell", "run-as", APP, "mkdir", "-p", "files/engine-smoke")
    # exec-in can return before adbd has written the entire input. A raw shell
    # closes stdin, waits for cat and returns the remote exit status.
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
    api = int(adb("shell", "getprop", "ro.build.version.sdk"))
    abi = adb("shell", "getprop", "ro.product.cpu.abi")
    arch = adb("shell", "uname", "-m")
    emulator = bool(args.emulator_mode) or adb("shell", "getprop", "ro.kernel.qemu") == "1" or (
        adb("shell", "getprop", "ro.boot.qemu") == "1")
    pages = adb("shell", "getconf PAGESIZE 2>/dev/null || grep -m1 ^KernelPageSize /proc/self/smaps")
    report["device"] = dict(api=api, abi=abi, arch=arch, model=adb("shell", "getprop", "ro.product.model"),
                            pageSize=page_size(pages), emulator=emulator)
    require(api >= 26 and abi == "arm64-v8a" and arch == "aarch64", "ARM64 Android API 26+ required")
    require(not emulator or args.emulator_mode, "Specify --emulator-mode for emulated execution")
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
            # Preserve the runner error even when a crash prevented a report.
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("stage", "native-build", "apk", "test-apk", "report"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--serial")
    parser.add_argument("--gpr", type=Path)
    parser.add_argument("--emulator-mode")
    parser.add_argument("--boot-timeout", type=int, default=300)
    args = parser.parse_args()
    if args.report.exists() or args.report.is_symlink():
        parser.error("Choose a new report path")
    if bool(args.serial) != bool(args.gpr):
        parser.error("Provide --serial and --gpr together to run the device tests")
    if (args.emulator_mode and not args.serial) or args.boot_timeout <= 0:
        parser.error("Emulator mode requires a serial and boot timeout must be positive")
    report = {"phase": "package", "package": "FAIL", "androidExecution": "NOT RUN"}
    try:
        report.update(audit(args))
        report["package"] = "PASS"
        if args.serial:
            run_device(args, report)
            report["androidExecution"] = "PASS"
        report["phase"] = "complete"
        return 0
    except (OSError, ValueError, KeyError, TypeError, subprocess.TimeoutExpired) as error:
        if report["phase"] in ("boot", "device"):
            report["androidExecution"] = "BLOCKED — Android execution"
        elif report["phase"] != "package":
            report["androidExecution"] = "FAIL"
        report["error"] = str(error).replace(args.serial, "SERIAL") if args.serial else str(error)
        print(error, file=sys.stderr)
        return 1
    finally:
        with args.report.open("x", encoding="utf-8") as output:
            output.write(json.dumps(report, indent=2, ensure_ascii=False) + "\n")


if __name__ == "__main__":
    sys.exit(main())
