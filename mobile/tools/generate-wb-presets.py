#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Index the bundled darktable white balance catalog in its original order."""
import hashlib
import json
import math
from pathlib import Path
import sys


def generate(source: Path, header: Path) -> None:
    data = source.read_bytes()
    catalog = json.loads(data)
    if catalog["version"] != 1:
        raise ValueError("unsupported white balance catalog version")
    strings = {}
    rows = []

    def index(text):
        if not isinstance(text, str) or "\0" in text:
            raise ValueError("invalid preset string")
        return strings.setdefault(text, len(strings))

    for maker in catalog["wb_presets"]:
        make = index(maker["maker"])
        for camera in maker["models"]:
            model = index(camera["model"])
            for preset in camera["presets"]:
                name = index(preset["name"])
                tuning = preset.get("tuning", 0)
                values = preset["channels"]
                if not isinstance(tuning, int) or not -32768 <= tuning <= 32767:
                    raise ValueError("invalid tuning")
                if len(values) != 4 or not all(map(math.isfinite, values)):
                    raise ValueError("invalid channels")
                channels = ", ".join(float(channel).hex() for channel in values)
                rows.append(f"  {{ {make}, {model}, {name}, {tuning}, {{ {channels} }} }},\n")
    if not rows or len(strings) > 65536:
        raise ValueError("invalid catalog size")

    with header.open("w", encoding="utf-8") as out:
        out.write(f'static const char _wb_digest[] = "{hashlib.sha256(data).hexdigest()}";\n')
        out.write("static const char *const _wb_strings[] = {\n")
        for text in strings:
            out.write(f"  {json.dumps(text, ensure_ascii=False)},\n")
        out.write("};\nstatic const dt_mobile_wb_row_t _wb_rows[] = {\n")
        out.writelines(rows)
        out.write("};\n")


if __name__ == "__main__":
    generate(Path(sys.argv[1]), Path(sys.argv[2]))
