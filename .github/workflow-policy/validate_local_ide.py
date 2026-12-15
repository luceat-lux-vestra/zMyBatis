#!/usr/bin/env python3
"""Validate the relocatable Gradle IDE and complete installer records."""
from __future__ import annotations

from collections import deque
import json
import os
import re
import stat
import struct
import sys
from pathlib import Path


class Rejected(ValueError):
    """Static diagnostic only; never interpolate candidate-controlled values."""


def require(condition: bool, reason: str) -> None:
    if not condition:
        raise Rejected(reason)


def contained_link(root: Path, path: Path) -> None:
    pending = deque(path.relative_to(root).parts)
    resolved = root
    hops = 0
    while pending:
        component = pending.popleft()
        if component == "..":
            require(resolved != root, "symlink crosses distribution root")
            resolved = resolved.parent
        elif component != ".":
            child = resolved / component
            mode = child.lstat().st_mode
            if stat.S_ISLNK(mode):
                hops += 1
                require(hops <= 40, "symlink cycle or excessive chain")
                target = Path(os.readlink(child))
                require(not target.is_absolute(), "absolute distribution symlink")
                pending.extendleft(reversed(target.parts))
            else:
                require(stat.S_ISREG(mode) or stat.S_ISDIR(mode), "special symlink target")
                require(not pending or stat.S_ISDIR(mode), "non-directory symlink component")
                resolved = child


def walk_tree(root: Path) -> None:
    def fail(error: OSError) -> None:
        raise error

    for directory, dirs, files in os.walk(root, followlinks=False, onerror=fail):
        for name in dirs + files:
            path = Path(directory) / name
            mode = path.lstat().st_mode
            if stat.S_ISLNK(mode):
                contained_link(root, path)
            else:
                require(stat.S_ISREG(mode) or stat.S_ISDIR(mode), "special distribution file")


def validate_elf(launcher: Path) -> None:
    require(launcher.is_file() and os.access(launcher, os.X_OK), "invalid launcher")
    size = launcher.stat().st_size
    with launcher.open("rb") as stream:
        head = stream.read(64)
        require(len(head) == 64 and head[:7] == b"\x7fELF\x02\x01\x01", "invalid ELF header")
        kind, machine, version, _, phoff, _, _, ehsize, phentsize, phnum, _, _, _ = struct.unpack_from(
            "<HHIQQQIHHHHHH", head, 16
        )
        require(kind in (2, 3) and machine == 183 and version == 1 and ehsize == 64,
                "launcher is not ARM64 executable ELF")
        require(phentsize == 56 and 0 < phnum < 65535 and phoff >= 64
                and phoff + phnum * phentsize <= size, "invalid ELF program headers")
        stream.seek(phoff)
        executable = False
        for _ in range(phnum):
            segment_type, flags, offset, _, _, filesz, memsz, _ = struct.unpack("<IIQQQQQQ", stream.read(56))
            if segment_type == 1:
                require(filesz <= memsz and offset + filesz <= size, "truncated ELF load segment")
                executable |= bool(flags & 1 and filesz)
        require(executable, "missing executable ELF load segment")


def validate_tree(root: Path, product: str, release: str) -> str:
    require(root.is_dir(), "invalid distribution root")
    require(product in ("IU", "DB"), "unsupported product")
    require(bool(re.fullmatch(r"[0-9]+(?:\.[0-9]+)+", release)), "invalid release")
    walk_tree(root)
    info = json.loads((root / "product-info.json").read_text(encoding="utf-8"))
    require(isinstance(info, dict), "invalid product metadata")
    build = info.get("buildNumber")
    require(isinstance(build, str) and bool(re.fullmatch(r"[0-9]+(?:\.[0-9]+)+", build)), "invalid build")
    require(info.get("productCode") == product and info.get("version") == release, "wrong product or release")
    require((root / "build.txt").read_text(encoding="utf-8").strip() == f"{product}-{build}", "build mismatch")
    launch = info.get("launch")
    require(isinstance(launch, list) and all(isinstance(item, dict) for item in launch), "invalid launch metadata")
    require(any(item.get("os") == "Linux" and item.get("arch") in ("aarch64", "arm64") for item in launch),
            "missing Linux ARM64 launch")
    for relative in ("bin/idea" if product == "IU" else "bin/datagrip", "jbr/bin/java"):
        validate_elf(root / relative)
    return build


def validate(source: Path, gradle_home: Path, product: str, release: str) -> str:
    cache = gradle_home.resolve(strict=True) / "caches"
    root = source.resolve(strict=True)
    require(cache.is_dir() and not cache.is_symlink(), "invalid Gradle cache")
    require(root.is_dir() and root.is_relative_to(cache) and root != cache, "distribution outside Gradle cache")
    return validate_tree(root, product, release)


def verify_records(log: str, product: str, build: str, count: int) -> None:
    prefix = "ZMYBATIS_E2E_LOCAL_DISTRIBUTION"
    records = [line.strip() for line in log.splitlines() if line.strip().startswith(prefix)]
    require(len(records) == count, "unexpected installer record count")
    for record in records:
        match = re.fullmatch(r"ZMYBATIS_E2E_LOCAL_DISTRIBUTION product=(IU|DB) build=([0-9.]+) elapsed_ms=([0-9]+)", record)
        require(match is not None and match.group(1, 2) == (product, build), "invalid installer record")


if __name__ == "__main__":
    try:
        if len(sys.argv) == 5:
            print(validate(Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3], sys.argv[4]))
        elif len(sys.argv) == 6 and sys.argv[1] == "mounted":
            require(validate_tree(Path(sys.argv[2]), sys.argv[3], sys.argv[4]) == sys.argv[5], "mounted build mismatch")
        elif len(sys.argv) == 6 and sys.argv[1] == "records":
            verify_records(Path(sys.argv[2]).read_text(encoding="utf-8"), sys.argv[3], sys.argv[4], int(sys.argv[5]))
        else:
            raise Rejected("invalid arguments")
    except Rejected as exc:
        raise SystemExit(f"Local IDE distribution rejected: {exc}") from None
    except (ValueError, OSError, KeyError, TypeError, RuntimeError, struct.error) as exc:
        raise SystemExit(f"Local IDE distribution rejected ({type(exc).__name__})") from None
