# SPDX-License-Identifier: GPL-3.0-or-later
"""test report parsing with synthetic fixtures without running Android"""
import importlib.util
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch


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

    def run_phone(self, diagnostics=True, fault=None):
        digest = "f" * 64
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
                    "test.apk", "--serial", "private", "--report", str(output), "--battery-range", "280", "300",
                    "--benchmark", str(raw), "3104", "3000", source]
            if diagnostics:
                argv.append("--diagnostics")

            def command(tool, selector, serial, op, *args, **kwargs):
                nonlocal launches
                self.assertEqual((tool, selector, serial), ("adb", "-s", "private"))
                calls.append((op, *args))
                if op == "install":
                    return "Success"
                self.assertEqual(op, "shell")
                if args[0] == "getprop":
                    return {"sys.boot_completed": "1", "ro.build.version.sdk": "35", "ro.product.cpu.abi": "arm64-v8a",
                            "ro.kernel.qemu": "1" if fault == "emulator" else "0", "ro.product.model": "phone"}.get(args[1], "")
                if args[0] == "run-as":
                    return source if args[2] == "sha256sum" else ""
                if args[0] == "logcat":
                    return f"I/am_anr: [0, 1, {smoke.APP}, private]" if fault == "anr" else ""
                if fault == "replaced" and args[0] == "sha256sum" and len(modes) > 1:
                    return "0" * 64
                if fault == "power" and args[0] == "dumpsys" and modes:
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

            package = {"runtime": {"apkSha256": digest}, "testApkSha256": digest}
            with patch("sys.argv", argv), patch.object(smoke, "command", side_effect=command), \
                    patch.object(smoke, "audit", return_value=package), patch("builtins.print"):
                status = smoke.main()
            report = json.loads(output.read_text())
            self.assertEqual(status == 0, report["androidExecution"] == "PASS")
            self.assertNotIn("private", output.read_text())
            self.assertNotIn(directory, output.read_text())
            if fault == "emulator":
                self.assertFalse(any(call[0] == "install" for call in calls))
            else:
                self.assertEqual(calls[-1][:5], ("shell", "run-as", smoke.APP, "rm", "-f"))
            return report, modes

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
