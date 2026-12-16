# SPDX-License-Identifier: GPL-3.0-or-later
"""test report parsing with synthetic fixtures without running Android"""
from copy import deepcopy
import hashlib
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch
import zipfile


path = Path(__file__).resolve().parents[2] / "tools/test-android-engine.py"
spec = importlib.util.spec_from_file_location("engine_smoke", path)
smoke = importlib.util.module_from_spec(spec)
spec.loader.exec_module(smoke)


def result(raw=True):
    def preview(value):
        return {"sha256": value * 64, "width": 192, "height": 186}

    data = {"status": "passed", "phase": "complete", "runId": "current", "capabilities": 3,
            "sourceSha256Before": smoke.GPR, "sourceSha256After": smoke.GPR,
            "sourceSha256AfterFinalClose": smoke.GPR, "baselinePreview": preview("a"),
            "exposurePreview": preview("b"), "reopenedPreview": preview("a"),
            "reopenedPreviewSha256": "a" * 64,
            "edits": [{"operation": "exposure", "baselinePreviewSha256": "a" * 64,
                       "editedPreviewSha256": "b" * 64}]}
    for key, fmt in (("export", "png"), ("jpegExport", "jpeg")):
        data[key] = {"format": fmt, "width": 3104 if raw else 32, "height": 3000 if raw else 24,
                     "sha256": "c" * 64, "bytes": 500, "path": "/private/output"}
    return data


class EngineReportTest(unittest.TestCase):
    def test_private_upload_waits_for_cat_and_rejects_truncation(self):
        target = "files/engine-smoke/test.GPR"
        truncated = "f2181bc4f2be850cb2d2f15d2f4877a014100a2a6828798dc690812adbbd54e6"
        adb = Mock(side_effect=["", "", f"{truncated}  {target}"])
        with self.assertRaisesRegex(ValueError, "Device fixture hash mismatch"):
            smoke.copy_fixture(adb, path, target)
        self.assertEqual(adb.call_args_list[1].args[:2], ("shell", "-T"))
        adb.assert_called_with("shell", "run-as", smoke.APP, "sha256sum", target)
        smoke.copy_fixture(Mock(side_effect=["", "", f"{smoke.GPR}  {target}"]), path, target)

    def test_non_arm64_or_unlabelled_emulation_stops_before_install(self):
        args = SimpleNamespace(gpr=None, serial="private", boot_timeout=10, emulator_mode=None)
        for abi, arch, expected in (("x86_64", "x86_64", "ARM64"), ("arm64-v8a", "aarch64", "emulator-mode")):
            report = {}
            with patch.object(smoke, "sha256", return_value=smoke.GPR), patch.object(
                smoke, "command", side_effect=["1", "28", abi, arch, "1", "4096", "Test model"]
            ), self.assertRaisesRegex(ValueError, expected):
                smoke.run_device(args, report)
            self.assertFalse(any("install" in command or args.serial in command for command in report["commands"]))

    def test_page_size_with_and_without_getconf(self):
        self.assertEqual(smoke.page_size("16384"), 16384)
        self.assertEqual(smoke.page_size("KernelPageSize:        4 kB"), 4096)
        for value in ("", "0", "KernelPageSize: 0 kB"):
            with self.assertRaises(ValueError):
                smoke.page_size(value)

    def test_runner_checks_final_code_count_and_skips(self):
        passed = "INSTRUMENTATION_STATUS_CODE: 0\nOK (1 test)\nINSTRUMENTATION_CODE: -1"
        smoke.check_runner(passed, 1)
        for output in (passed.replace("1 test", "0 tests"), passed.replace("CODE: 0", "CODE: -3"),
                       passed.replace("CODE: -1", "CODE: 0"), "OK (1 test)", "FAILURES!!!", ""):
            with self.subTest(output=output), self.assertRaises(ValueError):
                smoke.check_runner(output, 1)

    def test_complete_results_omit_device_paths(self):
        for raw in (False, True):
            report = smoke.check_report(result(raw), "current", raw)
            self.assertEqual(report["png"]["width"], 3104 if raw else 32)
            self.assertNotIn("path", report["jpeg"])

    def test_stale_incomplete_or_unsupported_results_fail(self):
        for key, value in (("status", "skipped"), ("phase", "running"), ("runId", "previous"),
                           ("capabilities", 1), ("sourceSha256AfterFinalClose", "0" * 64),
                           ("reopenedPreview", result()["exposurePreview"]),
                           ("exposurePreview", result()["baselinePreview"]),
                           ("exposurePreview", {**result()["exposurePreview"], "sha256": ""})):
            with self.subTest(key=key), self.assertRaises(ValueError):
                smoke.check_report({**result(), key: value}, "current", True)

    def test_rejects_bad_export_dimensions_or_missing_hash(self):
        for raw in (False, True):
            for key in ("export", "jpegExport"):
                for field, value in (("height", 0), ("sha256", "")):
                    data = result(raw)
                    data[key][field] = value
                    with self.subTest(raw=raw, key=key, field=field), self.assertRaises(ValueError):
                        smoke.check_report(data, "current", raw)


class PhysicalUiReportTest(unittest.TestCase):
    def test_release_hash_checked_before_any_device_access(self):
        with patch.object(smoke, "command") as command, self.assertRaisesRegex(ValueError, "release APK hash"):
            smoke.audit_release(path, "a" * 40, "0" * 64)
        command.assert_not_called()

    def test_failed_stage_verification_stops_before_device_access(self):
        with tempfile.TemporaryDirectory() as directory:
            report = Path(directory) / "result.json"
            argv = ["runner", "--ui-release", "b" * 40, "a" * 64, "--apk", "release.apk", "--stage", "stage",
                    "--gpr", "fixture.GPR", "--report", str(report)]
            with patch("sys.argv", argv), patch.object(smoke, "audit_release", return_value={}), \
                    patch.object(smoke, "verify_runtime", side_effect=ValueError("verifier failed: private")), \
                    patch.object(smoke, "run_physical_ui") as run_ui, patch("builtins.print"):
                self.assertEqual(smoke.main(), 1)
            run_ui.assert_not_called()
            saved = json.loads(report.read_text())
            self.assertEqual(saved["package"], "FAIL")
            self.assertEqual(saved["stageVerification"], "FAIL")
            self.assertEqual(saved["androidExecution"], "NOT RUN")
            self.assertNotIn("private", report.read_text())

    def test_wrong_device_or_apk_stops_before_writing_files(self):
        args = SimpleNamespace(gpr=None, serial="private")
        for properties, error in (
            (["1", "28", "arm64-v8a", "aarch64", "1", "4096", "AVD"], "Physical"),
            (["1", "35", "arm64-v8a", "aarch64", "", "", "16384", "AVD", "ranchu"], "Physical"),
            (["1", "35", "arm64-v8a", "aarch64", "", "", "4096", "Phone", "soc",
              "package:/data/app/test/base.apk", "b" * 64], "Installed APK differs"),
        ):
            with patch.object(smoke, "sha256", return_value=smoke.GPR), patch.object(
                smoke, "command", side_effect=properties
            ) as command, self.assertRaisesRegex(ValueError, error):
                smoke.run_physical_ui(args, {"apkSha256": "a" * 64})
            self.assertFalse(any("mkdir" in call.args or "push" in call.args for call in command.call_args_list))

    def test_png_requires_complete_transfer_and_decoded_dimensions(self):
        def adb(op, *args):
            if op == "pull":
                args[1].write_bytes(path.read_bytes())
            else:
                return smoke.sha256(path)

        for size, cropped, valid in (("3104 3000", False, True), ("2328 2250", True, True),
                                     ("3104 3000", True, False), ("192 185", False, False)):
            with patch.object(smoke, "command", return_value=f"PNG {size} {'a' * 64} 1"):
                if valid:
                    self.assertEqual(smoke.inspect_png(adb, "photo.png", cropped)["sha256"], smoke.sha256(path))
                else:
                    with self.assertRaisesRegex(ValueError, "Expected"):
                        smoke.inspect_png(adb, "photo.png", cropped)
        with patch.object(smoke, "device_hash", return_value="0" * 64), self.assertRaisesRegex(ValueError, "transfer"):
            smoke.inspect_png(adb, "photo.png", False)

    def run_ui(self, answers=None, events="", identical=False, source_changed=False):
        # synthetic ADB responses exercise the report contract without installing an app
        digest = "a" * 64
        source_reads = 0

        def command(tool, selector, serial, op, *args):
            nonlocal source_reads
            self.assertEqual((tool, selector, serial), ("adb", "-s", "private"))
            if op == "push":
                return ""
            self.assertEqual(op, "shell")
            if args[0] == "getprop":
                return {"sys.boot_completed": "1", "ro.build.version.sdk": "35", "ro.product.cpu.abi": "arm64-v8a",
                        "ro.product.model": "test model"}.get(args[1], "")
            if args[0] == "sha256sum":
                if args[1].endswith("base.apk"):
                    return digest
                if args[1].endswith(".png"):
                    return "c" * 64
                source_reads += 1
                return "0" * 64 if source_changed and source_reads > 2 else smoke.GPR
            return {"uname": "aarch64", "getconf": "16384", "pm": "package:/data/app/test/base.apk",
                    "am": "Status: ok", "date": "1234", "logcat": events, "test": "empty",
                    "cp": "", "mkdir": "", "head": ""}[args[0].split()[0]]

        def png(adb, remote, cropped):
            return {"sha256": "c" * 64, "pixelSignature": "a" if identical else remote.split("/")[-1]}

        def observe(report, step, instruction):
            report["phase"] = step
            answer = (answers or {}).get(step, "PASS")
            if isinstance(answer, BaseException):
                raise answer
            report["observations"][step] = answer
            return answer

        with tempfile.TemporaryDirectory() as directory:
            report = Path(directory) / "result.json"
            argv = ["runner", "--ui-release", "b" * 40, digest, "--apk", "release.apk", "--serial", "private",
                    "--gpr", "fixture.GPR", "--report", str(report)]
            with patch("sys.argv", argv), patch.object(smoke, "command", side_effect=command), \
                    patch.object(smoke, "audit_release", return_value={"apkSha256": digest}), \
                    patch.object(smoke, "sha256", return_value=smoke.GPR), patch.object(smoke, "observe", observe), \
                    patch.object(smoke, "inspect_png", png), patch.object(smoke.shutil, "which", return_value="magick"), \
                    patch("builtins.print"):
                status = smoke.main()
            saved = json.loads(report.read_text())
            self.assertEqual(status == 0, saved["androidExecution"] == "PASS")
            self.assertNotIn("private", report.read_text())
            return saved

    def test_complete_ui_report_separates_observations_and_evidence(self):
        report = self.run_ui(events=f"am_anr: [0,1,{smoke.APP}.other,private]")
        self.assertEqual(report["androidExecution"], "PASS")
        self.assertEqual(report["device"]["pageSize"], 16384)
        self.assertEqual(report["observations"]["redo"], "PASS")
        self.assertEqual(report["observations"]["noNativeException"], "PASS")
        self.assertEqual(report["eventCounts"], {"am_crash": 0, "am_anr": 0})
        self.assertEqual(set(report["exports"]), {"baseline", "edited", "cropped"})
        self.assertEqual(report["sourceSha256After"], smoke.GPR)

    def test_only_the_event_tag_and_process_field_determine_counts(self):
        unrelated = f"I/am_anr  : [0,11,other.app,0,{smoke.APP},private]"
        self.assertEqual(self.run_ui(events=unrelated)["androidExecution"], "PASS")
        crash = f"I/am_crash: [0,12,{smoke.APP}:worker,0,am_anr,private]"
        report = self.run_ui(events=unrelated + "\n" + crash)
        self.assertEqual(report["eventCounts"], {"am_crash": 1, "am_anr": 0})
        self.assertEqual(report["androidExecution"], "FAIL")

    def test_interruption_preserves_an_earlier_failed_observation(self):
        for error in (EOFError(), KeyboardInterrupt()):
            with self.subTest(error=type(error).__name__):
                incomplete = self.run_ui(answers={"close": error})
                self.assertIn("BLOCKED", incomplete["androidExecution"])
                failed = self.run_ui(answers={"cancel": "FAIL", "close": error})
                self.assertEqual(failed["androidExecution"], "FAIL")
                self.assertEqual(failed["observations"]["cancel"], "FAIL")
                self.assertEqual(failed["sourceSha256After"], smoke.GPR)

    def test_missing_phone_checks_remain_blocked_and_never_hide_failures(self):
        for step in ("picker", "lowStorage"):
            report = self.run_ui(answers={step: "BLOCKED"})
            self.assertIn("BLOCKED", report["androidExecution"])
            self.assertEqual(report["sourceSha256After"], smoke.GPR)
        for options in (dict(answers={"cancel": "FAIL", "lowStorage": "BLOCKED"}), dict(identical=True),
                        dict(answers={"picker": "BLOCKED"}, source_changed=True),
                        dict(answers={"noNativeException": "FAIL"}),
                        dict(events=f"am_anr: [0, 1, {smoke.APP}, private]"),
                        dict(events=f"am_crash: [0,1,{smoke.APP}:worker,private]")):
            with self.subTest(options=options):
                self.assertEqual(self.run_ui(**options)["androidExecution"], "FAIL")


class BenchmarkKitTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        root = self.root = Path(folder.name)
        self.kit = root / "b1.pyz"
        self.raf = root / "input.raf"
        self.raf.write_bytes(b"raf")
        self.main = root / "main.apk"
        self.main.write_bytes(b"main")
        self.test_apk = test = root / "test.apk"
        with zipfile.ZipFile(test, "w") as apk:
            apk.writestr("classes2.dex", b"Lorg/example/darktableandroid/EditorBenchmarkTest;")
        self.package = dict(variant="devDebug", abi="arm64-v8a", runtime={"apkSha256": smoke.sha256(self.main)},
                            testApkSha256=smoke.sha256(test), sourceCommit="a" * 40)
        self.cache = root / "CMakeCache.txt"
        self.cache.write_text("CMAKE_BUILD_TYPE:STRING=Release\nUSE_OPENCL:BOOL=OFF\n")
        sdk = root / "_deps/dt_gpr_source-src"
        fusion = sdk / "data/samples/Fusion/GPBK7066.GPR"
        fusion.parent.mkdir(parents=True)
        fusion.write_bytes(b"gpr")
        (sdk / "LICENSE-MIT").write_text("GoPro")
        fixtures = {key: (w, h, hashlib.sha256(key.encode()).hexdigest())
                    for key, (w, h, _) in smoke.BENCHMARK_FIXTURES.items()}
        for change in (patch.dict(smoke.BENCHMARK_FIXTURES, fixtures), patch.object(smoke, "GPR", smoke.sha256(fusion)),
                       patch.object(smoke, "hero7_dng", return_value=b"dng"), patch("builtins.print")):
            change.start()
            self.addCleanup(change.stop)
        self.argv = ["runner", "--stage", "stage", "--native-build", folder.name, "--apk", str(self.main),
                     "--test-apk", str(test), "--report", str(root / "audit.json"),
                     "--pack-benchmark", folder.name, str(self.kit)]

    def pack(self, manifest=f'android:authorities(0x01010018)="{smoke.APP}.benchmark"'):
        with patch("sys.argv", self.argv), patch.object(smoke, "audit", return_value=self.package), \
                patch.object(smoke, "command", return_value=manifest):
            return smoke.main()

    def check(self, *extra):
        report = self.root / "results.json"
        argv = [str(self.kit), "--raf", str(self.raf), "--report", str(report), *extra]
        with patch("sys.argv", argv), patch.object(smoke, "command") as command:
            status = smoke.kit_main()
            command.assert_not_called()
        saved = json.loads(report.read_text())
        self.assertEqual(saved["androidExecution"], "NOT RUN")
        self.assertNotIn(str(self.root), report.read_text())
        return status, saved

    def test_kit_runs_without_build_tree_or_device(self):
        self.assertEqual(self.pack(), 0)
        self.main.unlink()
        self.cache.unlink()
        subprocess.run([sys.executable, "-I", str(self.kit), "--help"], check=True, capture_output=True)
        status, report = self.check()
        self.assertEqual(status, 0)
        self.assertEqual(report["benchmarkKitSha256"], smoke.sha256(self.kit))
        self.assertEqual(report["sourceCommit"], self.package["sourceCommit"])
        self.assertEqual(report["phase"], "complete")
        self.assertEqual(list(report["benchmarks"]), ["gpr", "dng", "raf"])
        self.assertNotIn("summary", report["benchmarks"]["gpr"])
        with self.assertRaisesRegex(smoke.InvalidMeasurement, "Incomplete benchmark suite"):
            smoke.checked_suite(self.root / "results.json")
        with patch("sys.stderr"), self.assertRaises(SystemExit):
            self.check()

    def test_kit_never_overwrites_previous_build(self):
        self.kit.write_bytes(b"existing")
        with patch("sys.stderr"), self.assertRaises(SystemExit):
            self.pack()
        self.assertEqual(self.kit.read_bytes(), b"existing")

    def test_kit_requires_benchmark_provider_and_test(self):
        self.assertEqual(self.pack(manifest=f'android:name="{smoke.APP}.benchmark"'), 1)
        self.assertFalse(self.kit.exists())
        with zipfile.ZipFile(self.test_apk, "w") as apk:
            apk.writestr("classes.dex", b"other")
        self.argv[self.argv.index("--report") + 1] = str(self.root / "second.json")
        self.assertEqual(self.pack(), 1)
        self.assertFalse(self.kit.exists())

    def test_kit_cannot_supply_device_results_in_the_build_audit(self):
        self.package["androidExecution"] = "PASS"
        self.assertEqual(self.pack(), 0)
        status, report = self.check()
        self.assertEqual(status, 1)
        self.assertEqual(report["package"], "FAIL")

    def test_kit_requires_the_cpu_build_before_packaging(self):
        self.cache.write_text("CMAKE_BUILD_TYPE:STRING=Release\nUSE_OPENCL:BOOL=ON\n")
        self.assertEqual(self.pack(), 1)
        self.assertFalse(self.kit.exists())

    def test_kit_rejects_changed_apk_before_device_access(self):
        self.assertEqual(self.pack(), 0)
        with zipfile.ZipFile(self.kit) as original:
            files = {name: original.read(name) for name in original.namelist()}
        with zipfile.ZipFile(self.kit, "w") as changed:
            for name, data in files.items():
                changed.writestr(name, b"other" if name == "test.apk" else data)
        status, report = self.check("--serial", "private", "--battery-range", "280", "300")
        self.assertEqual(status, 1)
        self.assertEqual(report["package"], "FAIL")
        self.assertIn("APK pair", report["error"])

    def test_kit_rejects_wrong_raf_before_install(self):
        self.assertEqual(self.pack(), 0)
        self.raf.write_bytes(b"wrong")
        status, report = self.check("--serial", "private", "--battery-range", "280", "300")
        self.assertEqual(status, 1)
        self.assertEqual(report["activeFixture"], "raf")


class BenchmarkReportTest(unittest.TestCase):
    power = """Current Battery Service state:
  AC powered: false
  USB powered: true
  Wireless powered: false
  temperature: 295"""

    def test_power_temperature_and_simulated_readings(self):
        report = {"batteryRangeDeciC": [280, 300]}
        self.assertEqual(smoke.battery(Mock(return_value=self.power), report), 295)
        for value in (self.power.replace("true", "false"), self.power.replace("true", "0"),
                      self.power + "\nUPDATES STOPPED"):
            with self.assertRaises(ValueError):
                smoke.battery(Mock(return_value=value), report)
        with self.assertRaises(smoke.Blocked):
            smoke.battery(Mock(return_value=self.power.replace("295", "301")), report)

    def test_nearest_ranks_require_enough_observations(self):
        data = [{"ns": i} for i in range(20, 0, -1)]
        self.assertEqual(smoke.percentiles(data, ["ns"]), {"ns": {"p50": 10, "p95": 19}})
        with self.assertRaises(ValueError):
            smoke.percentiles(data[:-1], ["ns"])

    def run_phone(self, diagnostics=True, fault=None, suite=False, portable=False):
        digest = hashlib.sha256(b"apk").hexdigest()
        calls = []
        modes = []
        launches = 0
        with tempfile.TemporaryDirectory() as directory:
            build = Path(directory)
            raw = build / "private.GPR"
            raw.write_bytes(b"test raw")
            source = smoke.sha256(raw)
            (build / "CMakeCache.txt").write_text("CMAKE_BUILD_TYPE:STRING=Release\nUSE_OPENCL:BOOL=OFF\n")
            output = build / "results.json"
            argv = ["runner", "--stage", "stage", "--native-build", directory, "--apk", "main.apk", "--test-apk",
                    "test.apk", "--serial", "private", "--report", str(output), "--battery-range", "280", "300"]
            fixtures = {}
            if suite:
                argv.append("--benchmark-suite")
                for extension, (width, height, _) in smoke.BENCHMARK_FIXTURES.items():
                    sample = raw.with_suffix("." + extension)
                    sample.write_bytes(extension.encode())
                    fixtures[extension] = width, height, smoke.sha256(sample)
                    argv.append(str(sample))
            else:
                argv.extend(["--benchmark", str(raw), "3104", "3000", source])
                if diagnostics:
                    argv.append("--diagnostics")

            def command(tool, selector, serial, op=None, *args, **kwargs):
                nonlocal launches, source
                if suite and selector == "devices":
                    self.assertEqual((tool, serial), ("adb", "-l"))
                    return "other device transport_id:5\nprivate device model:phone transport_id:7"
                selection = ("-t", "7") if suite else ("-s", "private")
                self.assertEqual((tool, selector, serial), ("adb", *selection))
                calls.append((op, *args))
                if op == "get-serialno":
                    return "other" if fault == "changed serial" and modes else "private"
                if op == "install":
                    return "Success"
                self.assertEqual(op, "shell")
                if args[0] == "getprop":
                    if fault == "changed phone" and modes and args[1] == "ro.product.model":
                        return "other phone"
                    return {"sys.boot_completed": "1", "ro.build.version.sdk": "35", "ro.product.cpu.abi": "arm64-v8a",
                            "ro.kernel.qemu": "1" if fault == "emulator" else "0", "ro.product.model": "phone"}.get(args[1], "")
                if suite and args[0] == "-T":
                    if modes:
                        partial = json.loads(output.read_text())
                        self.assertEqual(partial["androidExecution"], "IN PROGRESS")
                        self.assertEqual(partial["phase"], "between-fixtures")
                        self.assertEqual(partial["benchmarks"]["gpr"]["summary"]["n"], 20)
                    source = smoke.sha256(Path(kwargs["stdin"].name))
                if args[0] == "run-as":
                    return source if args[2] == "sha256sum" else ""
                if args[0] == "logcat":
                    return f"I/am_anr: [0, 1, {smoke.APP}, private]" if fault == "anr" else ""
                if fault == "replaced" and args[0] == "sha256sum" and len(modes) > 1:
                    return "0" * 64
                if args[0] == "dumpsys" and ((fault == "power" and modes)
                                              or (fault == "changed power" and len(modes) == 42)):
                    return self.power.replace("true", "false")
                if args[:2] == ("am", "start"):
                    launches += 1
                    state = "COLD" if "-S" in args else "WARM"
                    if fault == "hot":
                        state = "HOT"
                    return (f"Status: ok\nLaunchState: {state}\nActivity: {smoke.APP}/{smoke.NAMESPACE}.MainActivity"
                            f"\nTotalTime: {launches}\nWaitTime: 200")
                if args[:2] == ("am", "instrument"):
                    enabled = args[args.index("diagnostics") + 1] == "true"
                    modes.append(enabled)
                    timing = {key: (60 if key.startswith("workflow") else 10) + 2 * enabled for key in smoke.TIMINGS}
                    if enabled:
                        timing.update(dict.fromkeys(smoke.RESOURCES, 12))
                    data = dict(runId=args[args.index("runId") + 1], diagnostics=enabled, sourceSha256=source,
                                width=3104, height=3000, previewWidth=2048, previewHeight=1979, baseline="a" * 64,
                                edited="b" * 64, modules="c" * 64, exposure=0.4, metrics=timing, filename="private")
                    if suite:
                        extension = args[args.index("benchmarkInput") + 1].split(".")[-1]
                        width, height, expected = fixtures[extension]
                        self.assertEqual(args[args.index("expectedSha256") + 1], expected)
                        data.update(width=width, height=height, previewHeight=round(2048 * height / width))
                        if fault == "lost connection" and len(modes) == 83:
                            raise ValueError("adb failed: private disconnected")
                    if len(modes) == 2:
                        if fault == "interrupted":
                            raise KeyboardInterrupt
                        if fault == "failure":
                            raise ValueError("adb failed: private.GPR")
                        if fault == "extra":
                            timing["private"] = 123
                        if fault == "incomplete":
                            del timing["exportNs"]
                        if fault == "boolean":
                            timing["undoNs"] = True
                        if fault == "too short":
                            timing["workflowNs"] = 1
                        if isinstance(fault, dict):
                            data.update(fault)
                    return ("INSTRUMENTATION_STATUS: darktableBenchmark=" + json.dumps(data)
                            + "\nINSTRUMENTATION_STATUS_CODE: 2\nOK (1 test)\nINSTRUMENTATION_CODE: -1")
                return {"uname": "aarch64", "getconf": "16384", "pm": "package:/data/app/test/base.apk",
                        "sha256sum": digest, "-T": "", "date": "1234", "pidof": "1234",
                        "dumpsys": self.power}[args[0].split()[0]]

            package = {"variant": "devDebug", "runtime": {"apkSha256": digest}, "testApkSha256": digest,
                       "stageManifestSha256": "1" * 64, "upstream": "2" * 40, "sourceCommit": "3" * 40}
            if portable:
                bundle = build / "b1.pyz"
                with zipfile.ZipFile(bundle, "w") as kit:
                    kit.writestr("audit.json", json.dumps(dict(package, abi="arm64-v8a", backend="CPU",
                                                              openCL=False, buildType="Release")))
                    for name in ("main.apk", "test.apk"):
                        kit.writestr(name, b"apk")
                    kit.writestr("fusion.gpr", b"gpr")
                    kit.writestr("hero7.dng", b"dng")
                argv = [str(bundle), "--raf", str(raw.with_suffix(".raf")), "--serial", "private",
                        "--report", str(output), "--battery-range", "280", "300"]
                (build / "CMakeCache.txt").unlink()
            with patch.dict(smoke.BENCHMARK_FIXTURES, fixtures), patch("sys.argv", argv), patch("builtins.input"), \
                    patch.object(smoke, "command", side_effect=command), \
                    patch.object(smoke, "audit", return_value=package) as audit, patch("builtins.print"):
                status = smoke.kit_main() if portable else smoke.main()
                if portable:
                    audit.assert_not_called()
            report = json.loads(output.read_text())
            self.assertEqual(status == 0, report["androidExecution"] == "PASS")
            self.assertNotIn("private", output.read_text())
            self.assertNotIn(directory, output.read_text())
            if fault == "emulator":
                self.assertFalse(any(call[0] == "install" for call in calls))
            elif suite:
                self.assertEqual(sum(call[0] == "install" for call in calls), 2)
                copied = sum(call[:2] == ("shell", "-T") for call in calls)
                self.assertEqual(sum(call[:5] == ("shell", "run-as", smoke.APP, "rm", "-f") for call in calls), copied)
            else:
                self.assertEqual(calls[-1][:5], ("shell", "run-as", smoke.APP, "rm", "-f"))
            return report, modes

    def test_suite_uses_one_transport_and_pairs_each_fixture_independently(self):
        report, modes = self.run_phone(suite=True)
        self.assertEqual(report["androidExecution"], "PASS", report.get("error"))
        self.assertEqual(modes, ([False] + [False, True, True, False] * 10) * 3)
        self.assertNotIn("activeFixture", report)
        self.assertEqual(list(report["benchmarks"]), ["gpr", "dng", "raf"])
        for extension, case in report["benchmarks"].items():
            self.assertEqual(case["fullSize"], list(smoke.BENCHMARK_FIXTURES[extension][:2]))
            self.assertEqual(case["fixtureSha256"], hashlib.sha256(extension.encode()).hexdigest())
            self.assertEqual(case["summary"]["n"], 20)
            self.assertIn("pairedOverhead", case["summary"])

    def test_kit_uses_the_same_phone_checks_and_measurements_as_the_local_build(self):
        for fault in (None, "emulator", "lost connection"):
            with self.subTest(fault=fault):
                local, modes = self.run_phone(suite=True, fault=fault)
                kit, kit_modes = self.run_phone(suite=True, portable=True, fault=fault)
                self.assertEqual(kit_modes, modes)
                self.assertEqual(kit["benchmarks"], local["benchmarks"])
                self.assertEqual(kit["androidExecution"], local["androidExecution"])
                self.assertEqual(kit["phase"], local["phase"])

    def test_suite_keeps_prior_results_but_stops_on_device_power_or_connection_change(self):
        for fault, active in (("changed phone", "dng"), ("changed serial", "dng"),
                              ("changed power", "dng"), ("lost connection", "raf")):
            with self.subTest(fault=fault):
                report, _ = self.run_phone(suite=True, fault=fault)
                self.assertNotEqual(report["androidExecution"], "PASS")
                self.assertEqual(report["activeFixture"], active)
                self.assertIn("summary", report["benchmarks"]["gpr"])
                self.assertNotIn("summary", report["benchmarks"][active])
                self.assertNotIn("summary", report["benchmarks"]["raf"])

    def test_suite_checks_every_input_before_contacting_adb(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(smoke, "command") as command:
            samples = [Path(directory) / ("input." + ext) for ext in smoke.BENCHMARK_FIXTURES]
            for sample in samples:
                sample.write_bytes(b"sample")
            fixtures = {ext: (w, h, smoke.sha256(sample)) for (ext, (w, h, _)), sample in
                        zip(smoke.BENCHMARK_FIXTURES.items(), samples)}
            samples[-1].write_bytes(b"truncated")
            args = SimpleNamespace(benchmark=None, benchmark_suite=samples)
            report = {}
            with patch.dict(smoke.BENCHMARK_FIXTURES, fixtures), self.assertRaisesRegex(ValueError, "hash"):
                smoke.run_benchmark(args, report)
            self.assertEqual(report["activeFixture"], "raf")
            command.assert_not_called()

    def test_suite_rejects_missing_unauthorized_and_ambiguous_transports(self):
        for devices in ("", "private unauthorized transport_id:1", "private device",
                        "private device transport_id:1\nprivate device transport_id:2"):
            with patch.object(smoke, "command", return_value=devices), self.assertRaises(smoke.Blocked):
                smoke.phone_transport("private")

    def suite_report(self):
        report, _ = self.run_phone(suite=True)
        for name, case in report["benchmarks"].items():
            case["fixtureSha256"] = smoke.BENCHMARK_FIXTURES[name][2]
        return report

    def test_offline_comparison_recomputes_paired_statistics_without_a_device(self):
        before = self.suite_report()
        after = deepcopy(before)
        after["runtime"]["apkSha256"] = "3" * 64
        raf = after["benchmarks"]["raf"]
        for trial in raf["trials"]:
            trial["control"]["exposureNs"] -= 2
            trial["diagnostics"]["peakRssKiB"] += 8
        raf["summary"] = smoke.summarize(raf["trials"], True)
        with tempfile.TemporaryDirectory() as directory, patch.object(smoke, "command") as command:
            base, candidate, output = (Path(directory) / name for name in ("before", "after", "delta"))
            base.write_text(json.dumps(before))
            candidate.write_text(json.dumps(after))
            argv = ["runner", "--compare-benchmarks", str(base), str(candidate), "--report", str(output)]
            with patch("sys.argv", argv):
                self.assertEqual(smoke.main(), 0)
            command.assert_not_called()
            delta = json.loads(output.read_text())["afterMinusBefore"]
            self.assertEqual(delta["gpr"]["control"]["exposureNs"]["p95"], 0)
            self.assertEqual(delta["raf"]["control"]["exposureNs"], {"p50": -2, "p95": -2})
            self.assertEqual(delta["raf"]["diagnostics"]["peakRssKiB"]["p50"], 8)
            self.assertEqual(delta["raf"]["pairedOverhead"]["exposureNs"]["p95"], 2)

    def test_offline_comparison_rejects_partial_inconsistent_or_changed_workloads(self):
        before = self.suite_report()
        with tempfile.TemporaryDirectory() as directory, patch.object(smoke, "command") as command:
            base, candidate, output = (Path(directory) / name for name in ("before", "after", "delta"))
            base.write_text(json.dumps(before))
            argv = ["runner", "--compare-benchmarks", str(base), str(candidate), "--report", str(output)]
            for change in (lambda d: d.update(androidExecution="FAIL"),
                           lambda d: d["device"].update(emulator=True),
                           lambda d: d["device"].update(pageSize=4096),
                           lambda d: d.update(batteryRangeDeciC=[280, 310]),
                           lambda d: d["power"].update({"USB powered": False}),
                           lambda d: d["benchmarks"].pop("raf"),
                           lambda d: d["benchmarks"]["gpr"].update(fixtureSha256="b" * 64),
                           lambda d: d["benchmarks"]["dng"]["trials"].pop(),
                           lambda d: d["benchmarks"]["gpr"]["eventCounts"].update(am_crash=1),
                           lambda d: d["benchmarks"]["dng"]["trials"][2].update(batteryDeciC=[305] * 4),
                           lambda d: d["benchmarks"]["raf"]["trials"][0]["control"].update(exposureNs=True),
                           lambda d: d["benchmarks"]["raf"]["summary"]["control"]["exportNs"].update(p95=1),
                           lambda d: d["benchmarks"]["gpr"]["workload"].update(edited="c" * 64)):
                after = deepcopy(before)
                change(after)
                candidate.write_text(json.dumps(after))
                with self.subTest(line=change.__code__.co_firstlineno), patch("sys.argv", argv), \
                        patch("sys.stderr"), self.assertRaises(SystemExit):
                    smoke.main()
                self.assertFalse(output.exists())
            command.assert_not_called()

    def test_setup_excluded_and_memory_sampling_paired_or_off(self):
        for enabled in (True, False):
            report, modes = self.run_phone(enabled)
            self.assertEqual(report["androidExecution"], "PASS", report.get("phase"))
            self.assertEqual(modes, [False] + ([False, True, True, False] if enabled else [False, False]) * 10)
            self.assertEqual(report["pixels"], 9312000)
            summary = report["summary"]
            self.assertEqual(summary["n"], 20)
            self.assertEqual(summary["startup"]["coldMs"], {"p50": 19, "p95": 37})
            self.assertEqual("diagnostics" in summary, enabled)
            self.assertNotIn("sampledPeakPssKiB", summary["control"])
            if enabled:
                self.assertEqual(summary["pairedOverhead"]["workflowNs"], {"p50": 2, "p95": 2})

    def test_invalid_and_interrupted_runs_cannot_yield_percentiles(self):
        for fault in ("emulator", "hot", "interrupted", "failure", "anr", "incomplete", "extra", "boolean",
                      "replaced", "power", "too short",
                      {"runId": "stale"}, {"diagnostics": True}, {"sourceSha256": "0" * 64}, {"width": 1},
                      {"previewWidth": 200}, {"baseline": "b" * 64}, {"modules": "d" * 64}):
            with self.subTest(fault=fault):
                report, _ = self.run_phone(fault=fault)
                self.assertNotIn("summary", report)
                if fault in ("emulator", "interrupted"):
                    self.assertIn("BLOCKED", report["androidExecution"])
                else:
                    self.assertEqual(report["androidExecution"], "FAIL")
                if fault == "anr":
                    self.assertEqual(report["eventCounts"]["am_anr"], 1)

    def test_reject_input_before_install(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(smoke, "command") as command:
            build = Path(directory)
            raw = build / "test.dng"
            raw.write_bytes(b"fixture")
            args = SimpleNamespace(native_build=build, benchmark=[str(raw), "4000", "3000", "0" * 64])
            with self.assertRaisesRegex(ValueError, "hash"):
                smoke.run_benchmark(args, {})
            args.benchmark[3] = smoke.sha256(raw)
            for flags in ("USE_OPENCL:BOOL=ON\nCMAKE_BUILD_TYPE:STRING=Release",
                          "USE_OPENCL:BOOL=OFF\nCMAKE_BUILD_TYPE:STRING=Debug"):
                (build / "CMakeCache.txt").write_text(flags)
                with self.assertRaisesRegex(ValueError, "Release CPU"):
                    smoke.run_benchmark(args, {})
            command.assert_not_called()

    def test_older_android_launch_output_still_requires_a_new_activity(self):
        component = smoke.APP + "/" + smoke.NAMESPACE + ".MainActivity"
        output = f"Status: ok\nActivity: {component}\nTotalTime: 100"
        self.assertEqual(smoke.startup(Mock(return_value=output), False), 100)
        with self.assertRaises(ValueError):
            smoke.startup(Mock(return_value="Warning: Activity not started\n" + output), False)
