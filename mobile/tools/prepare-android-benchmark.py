#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Prepare the two GoPro resources for the Android development flavor."""
import ctypes as c
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys


def verify(path, expected):
    if hashlib.sha256(path.read_bytes()).hexdigest() != expected:
        raise ValueError(f"Unexpected sample digest for {path.name}")


def prepare(build, output):
    mobile = Path(__file__).resolve().parents[1]
    subprocess.run(["cmake", "-S", mobile, "-B", build, "-DCMAKE_BUILD_TYPE=Release",
                    "-DDT_MOBILE_WITH_GPR_SDK=ON"], check=True)
    subprocess.run(["cmake", "--build", build, "--target", "dt_mobile_gpr", "--parallel", "2"], check=True)
    sdk = build / "_deps/dt_gpr_source-src"
    fusion = sdk / "data/samples/Fusion/GPBK7066.GPR"
    hero = sdk / "data/samples/HERO7/GOPR9231.GPR"
    verify(fusion, "c03eccdc334dc5b35cf6385799b219f4c9a0bc18ccbe70fe433237d98f352247")
    verify(hero, "0c2003137feb0ca7c9a8adf6cd832bc8fba7ff1b89cf5d77822b22558b9a20fe")
    extension = "dylib" if sys.platform == "darwin" else "so"
    decoder = c.CDLL(str(build / f"libdt_mobile_gpr.{extension}"))
    decoder.dt_mobile_gpr_prepare.argtypes = [c.c_char_p, c.c_char_p, c.POINTER(c.c_char_p), c.c_char_p, c.c_size_t]
    decoder.dt_mobile_gpr_cleanup.argtypes = [c.c_char_p]
    decoder.dt_mobile_gpr_cleanup.restype = None
    temporary, error = c.c_char_p(), c.create_string_buffer(512)
    if decoder.dt_mobile_gpr_prepare(os.fsencode(hero), os.fsencode(build), c.byref(temporary), error, len(error)):
        raise ValueError(error.value)
    try:
        dng = Path(os.fsdecode(temporary.value))
        verify(dng, "d97c8abefea87ed522f9d5d723632685daf1708e5722ae92facbeab4f2032a51")
        raw = output / "raw"
        raw.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(dng, raw / "b1_hero7.dng")
        shutil.copyfile(fusion, raw / "b1_fusion.gpr")
        shutil.copyfile(sdk / "LICENSE-MIT", raw / "b1_gopro_license.txt")
    finally:
        decoder.dt_mobile_gpr_cleanup(temporary)


if __name__ == "__main__":
    build_dir, resources = map(Path, sys.argv[1:])
    prepare(build_dir.resolve(), resources)
