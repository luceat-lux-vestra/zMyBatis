#!/usr/bin/env python3
"""Validate the resolved Gradle IDE before exposing a read-only bind mount."""
from __future__ import annotations

import json
import os
import re
import stat
import struct
import sys
from pathlib import Path


def require(condition: bool, reason: str) -> None:
    if not condition:
        raise ValueError(reason)


def validate(source: Path, gradle_home: Path, product: str, release: str) -> str:
    cache = gradle_home.resolve(strict=True) / "caches"
    root = source.resolve(strict=True)
    require(cache.is_dir() and not cache.is_symlink(), "invalid Gradle cache")
    require(root.is_dir() and root.is_relative_to(cache) and root != cache, "distribution outside Gradle cache")
    require(product in ("IU", "DB"), "unsupported product")
    require(bool(re.fullmatch(r"[0-9]+(?:\.[0-9]+)+", release)), "invalid release")
    for path in root.rglob("*"):
        mode = path.lstat().st_mode
        if stat.S_ISLNK(mode):
            require(not Path(os.readlink(path)).is_absolute(), "absolute distribution symlink")
            require(path.resolve(strict=True).is_relative_to(root), "escaping distribution symlink")
        else:
            require(stat.S_ISREG(mode) or stat.S_ISDIR(mode), "special distribution file")
    info = json.loads((root / "product-info.json").read_text(encoding="utf-8"))
    build = info["buildNumber"]
    require(isinstance(build, str) and bool(re.fullmatch(r"[0-9]+(?:\.[0-9]+)+", build)), "invalid build")
    require(info["productCode"] == product and info["version"] == release, "wrong product or release")
    require((root / "build.txt").read_text(encoding="utf-8").strip() == f"{product}-{build}", "build mismatch")
    require(any(item.get("os") == "Linux" and item.get("arch") in ("aarch64", "arm64") for item in info["launch"]),
            "missing Linux ARM64 launch")
    for relative in ("bin/idea" if product == "IU" else "bin/datagrip", "jbr/bin/java"):
        launcher = root / relative
        require(launcher.is_file() and os.access(launcher, os.X_OK), "invalid launcher")
        with launcher.open("rb") as stream:
            head = stream.read(20)
        require(len(head) == 20 and head[:6] == b"\x7fELF\x02\x01"
                and struct.unpack_from("<H", head, 18)[0] == 183, "launcher is not ARM64 ELF")
    return build


if __name__ == "__main__":
    try:
        if len(sys.argv) != 5:
            raise ValueError("invalid argument count")
        print(validate(Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3], sys.argv[4]))
    except (ValueError, OSError, KeyError, TypeError, RuntimeError) as exc:
        # Do not echo paths or arbitrary values supplied by a candidate distribution.
        raise SystemExit(f"Local IDE distribution rejected ({type(exc).__name__})") from None
