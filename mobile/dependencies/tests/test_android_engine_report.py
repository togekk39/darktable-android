# SPDX-License-Identifier: GPL-3.0-or-later
"""Parser checks only. These fixtures provide no Android execution evidence."""
import importlib.util
from pathlib import Path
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
        with self.assertRaisesRegex(ValueError, "Device GPR hash mismatch"):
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
        with self.assertRaises(ValueError):
            smoke.page_size("")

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
