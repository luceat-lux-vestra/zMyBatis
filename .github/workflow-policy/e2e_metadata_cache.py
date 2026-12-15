"""Optional public dependency metadata, only from successful main E2E prime."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time

LIMIT = 16 * 1024 * 1024
MAX_FILES = 20000
METADATA = re.compile(r"metadata-\d+(?:\.\d+)+\Z")
REPO = "luceat-lux-vestra/zMyBatis"
WORKFLOW = ".github/workflows/e2e-main.yml"


class BundleTooLarge(ValueError):
    """Optional seed exceeds the publication budget."""


class UnsupportedSeed(ValueError):
    """Local cache contains unsupported source entries; do not publish."""


def is_gradle_input(p):
    # Match the main push filters for conventional Gradle inputs. The candidate
    # archive init scripts are not loaded by the trusted metadata producer.
    if p.parts[0] == ".github":
        return p.as_posix() in (".github/scripts/e2e-metadata.init.gradle",
                                ".github/workflow-policy/e2e_metadata_cache.py",
                                ".github/workflows/java-lts.yml")
    return (p.name in ("build.gradle", "settings.gradle", "build.gradle.kts",
                       "settings.gradle.kts", "gradle.properties", "gradlew", "gradlew.bat")
            or p.suffix == ".lockfile"
            or p.parts[0] in ("gradle", "buildSrc", "build-logic"))


def command(args, timeout=30):
    return subprocess.check_output(args, timeout=timeout)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def input_key(root, home):
    h = hashlib.sha256()
    def add(data):
        h.update(len(data).to_bytes(8, "big"))
        h.update(data)
    for value in ("v1", str(root), str(home), os.uname().sysname, os.uname().machine):
        add(value.encode())
    add(subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT, timeout=15))
    add(Path(__file__).read_bytes())
    for name in sorted(command(["git", "ls-files", "-z"], timeout=15).split(b"\0")):
        if not name:
            continue
        p = Path(os.fsdecode(name))
        if is_gradle_input(p):
            f = root / p
            if not f.is_file() or f.is_symlink():
                raise ValueError("unsupported Gradle input")
            add(name)
            add(f.read_bytes())
    return "e2e-metadata-v1-" + h.hexdigest()


def files(bundle):
    rows = {}
    total = 0
    for p in sorted(bundle.rglob("*")):
        rel = p.relative_to(bundle)
        if p.is_symlink():
            raise ValueError("symlink in bundle")
        if rel.parts == ("manifest.json",):
            if not p.is_file() or p.stat().st_size > LIMIT:
                raise ValueError("invalid manifest")
            continue
        if rel.parts[0] not in ("metadata", "layoutIndex"):
            raise ValueError("unexpected bundle root")
        if rel.parts[0] == "metadata" and len(rel.parts) > 1 and not METADATA.fullmatch(rel.parts[1]):
            raise ValueError("unexpected metadata directory")
        if p.is_dir():
            continue
        if not p.is_file() or len(rel.parts) < 2:
            raise ValueError("unexpected bundle entry")
        if p.name.endswith(".lock") or p.name == "gc.properties":
            raise ValueError("mutable Gradle bookkeeping")
        if rel.parts[0] == "layoutIndex" and (len(rel.parts) != 2 or p.suffix != ".json"):
            raise ValueError("unexpected layout index")
        if rel.parts[0] == "metadata" and len(rel.parts) < 3:
            raise ValueError("invalid metadata file")
        total += p.stat().st_size
        if total > LIMIT or len(rows) >= MAX_FILES:
            raise BundleTooLarge("oversized bundle")
        rows[rel.as_posix()] = digest(p)
    if not any(x.startswith("metadata/") for x in rows) or not any(x.startswith("layoutIndex/") for x in rows):
        raise ValueError("incomplete bundle")
    return rows


def validate(bundle, key, head):
    manifest_path = bundle / "manifest.json"
    if manifest_path.is_symlink() or not manifest_path.is_file() or manifest_path.stat().st_size > LIMIT:
        raise ValueError("invalid manifest")
    manifest = json.loads(manifest_path.read_text())
    if manifest != {"key": key, "head": head, "files": files(bundle)}:
        raise ValueError("manifest or input mismatch")


def pack(root, home, bundle, key, head):
    total = count = entries = 0

    def source_entries(directory, names, ignore_bookkeeping=False, layout_only=False):
        nonlocal entries
        ignored = set(shutil.ignore_patterns("*.lock", "gc.properties")(directory, names)) if ignore_bookkeeping else set()
        for name in names:
            if name in ignored:
                continue
            entry = Path(directory) / name
            if entry.is_symlink() or not (entry.is_dir() or entry.is_file()):
                raise UnsupportedSeed("unsupported source entry")
            if layout_only and (not entry.is_file() or entry.suffix != ".json"):
                raise UnsupportedSeed("unsupported layout entry")
            entries += 1
            if entries > 2 * MAX_FILES:
                raise BundleTooLarge("too many source entries")
        return ignored

    def bounded_copy(src, dst):
        nonlocal total, count
        size = Path(src).stat().st_size
        if total + size > LIMIT or count >= MAX_FILES:
            raise BundleTooLarge("oversized bundle")
        total += size
        count += 1
        return shutil.copy2(src, dst)

    # copytree wraps OSError, not BundleTooLarge (ValueError); budget excess
    # remains a distinct optional skip. Final inventory independently validates.
    bundle.mkdir()
    (bundle / "metadata").mkdir()
    modules = home / "caches/modules-2"
    layout = root / ".intellijPlatform/ides/layoutIndex"
    if home.resolve() != home or any(p.is_symlink() or not p.is_dir()
                                    for p in (home, modules.parent, modules)):
        raise UnsupportedSeed("invalid Gradle source path")
    if any(p.is_symlink() or not p.is_dir()
           for p in (layout, layout.parent, layout.parent.parent)):
        raise UnsupportedSeed("invalid source layout")
    for p in sorted(modules.iterdir()):
        if METADATA.fullmatch(p.name):
            if p.is_symlink() or not p.is_dir():
                raise UnsupportedSeed("invalid source metadata")
            shutil.copytree(p, bundle / "metadata" / p.name,
                            symlinks=True, copy_function=bounded_copy,
                            ignore=lambda directory, names: source_entries(directory, names, True))
    if count == 0:
        raise UnsupportedSeed("empty metadata source")
    metadata_count = count
    shutil.copytree(layout, bundle / "layoutIndex", symlinks=True,
                    copy_function=bounded_copy,
                    ignore=lambda directory, names: source_entries(directory, names, layout_only=True))
    if count == metadata_count:
        raise UnsupportedSeed("empty layout source")
    (bundle / "manifest.json").write_text(json.dumps({"key": key, "head": head, "files": files(bundle)}, sort_keys=True))
    validate(bundle, key, head)


def eligible(run):
    return (run.get("event") == "push" and run.get("head_branch") == "main"
            and run.get("status") == "completed" and run.get("conclusion") == "success"
            and run.get("path") in (WORKFLOW, WORKFLOW + "@main", WORKFLOW + "@refs/heads/main")
            and (run.get("head_repository") or {}).get("full_name") == REPO
            and (run.get("repository") or {}).get("full_name") == REPO
            and isinstance(run.get("id"), int) and run["id"] > 0
            and re.fullmatch(r"[0-9a-f]{40}", run.get("head_sha") or "") is not None)


def api(path, deadline):
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TimeoutError("metadata lookup budget exhausted")
    return json.loads(command(["gh", "api", path], timeout=min(5, remaining)))


def find_bundle(key, temp):
    deadline = time.monotonic() + 12
    runs = api(f"repos/{REPO}/actions/workflows/e2e-main.yml/runs?branch=main&event=push&status=success&per_page=5", deadline)
    for run in runs["workflow_runs"]:
        if not eligible(run):
            continue
        artifacts = api(f"repos/{REPO}/actions/runs/{run['id']}/artifacts?per_page=100", deadline)["artifacts"]
        matches = [a for a in artifacts if a.get("name") == key and a.get("expired") is False
                   and isinstance(a.get("size_in_bytes"), int) and 0 < a["size_in_bytes"] <= LIMIT]
        if len(matches) != 1:
            continue
        bundle = temp / "bundle"
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("metadata transfer budget exhausted")
        command(["gh", "run", "download", str(run["id"]), "--repo", REPO,
                 "--name", key, "--dir", str(bundle)], timeout=remaining)
        validate(bundle, key, run["head_sha"])
        return bundle, run["id"]
    return None, None


def install(root, home, bundle):
    modules = home / "caches/modules-2"
    layout = root / ".intellijPlatform/ides/layoutIndex"
    if layout.exists() or layout.is_symlink():
        return False
    if any(p.is_symlink() or (p.exists() and not p.is_dir())
           for p in (layout.parent, layout.parent.parent)):
        return False
    if home.resolve() != home:
        return False
    if any(p.is_symlink() or (p.exists() and not p.is_dir())
           for p in (home, modules.parent, modules)):
        return False
    existing = [p for p in modules.iterdir() if METADATA.fullmatch(p.name)] if modules.exists() else []
    if any(p.is_symlink() or not p.is_dir() for p in existing):
        return False
    # No Gradle invocation/daemon before this step. Copy only validated metadata,
    # never downloaded jars, transforms, init scripts or IDE system state.
    # An install I/O failure is fatal, not a partial-cache fallback.
    modules.mkdir(parents=True, exist_ok=True)
    for p in existing:
        shutil.rmtree(p)
    for p in (bundle / "metadata").iterdir():
        shutil.copytree(p, modules / p.name)
    layout.parent.mkdir(parents=True, exist_ok=True)
    shutil.copytree(bundle / "layoutIndex", layout)
    return True


def self_test():
    with tempfile.TemporaryDirectory() as tmp:
        t = Path(tmp)
        root, home, bundle = t / "root", t / "home", t / "bundle"
        m = home / "caches/modules-2/metadata-2.107"
        m.mkdir(parents=True)
        (m / "test.bin").write_bytes(b"metadata")
        (m / "test.lock").touch()
        layout = root / ".intellijPlatform/ides/layoutIndex"
        layout.mkdir(parents=True)
        (layout / "IU.json").write_text("{}")
        key, head = "test", "a" * 40
        pack(root, home, bundle, key, head)
        assert not (bundle / "metadata/metadata-2.107/test.lock").exists()
        validate(bundle, key, head)
        for k, sha in (("wrong", head), (key, "b" * 40)):
            try:
                validate(bundle, k, sha)
            except ValueError:
                pass
            else:
                raise AssertionError("invalid identity accepted")
        (bundle / "metadata/metadata-2.107/test.bin").write_bytes(b"tampered")
        try:
            validate(bundle, key, head)
        except ValueError:
            pass
        else:
            raise AssertionError("tampered file accepted")
        (bundle / "metadata/metadata-2.107/test.bin").write_bytes(b"metadata")
        validate(bundle, key, head)
        assert not install(root, home, bundle)
        shutil.rmtree(layout)
        (m / "test.bin").write_bytes(b"old")
        assert install(root, home, bundle)
        assert (m / "test.bin").read_bytes() == b"metadata"
        assert (layout / "IU.json").read_text() == "{}"
        run = {"id": 1, "event": "push", "head_branch": "main", "status": "completed",
               "conclusion": "success", "path": WORKFLOW, "head_sha": head,
               "repository": {"full_name": REPO}, "head_repository": {"full_name": REPO}}
        assert eligible(run)
        assert eligible(dict(run, path=WORKFLOW + "@main"))
        assert eligible(dict(run, path=WORKFLOW + "@refs/heads/main"))
        for suffix in ("@other", "@refs/tags/main", "@refs/heads/other"):
            assert not eligible(dict(run, path=WORKFLOW + suffix))
        cold_root, cold_home = t / "cold-root", t / "cold-home"
        cold_root.mkdir()
        assert install(cold_root, cold_home, bundle)
        assert (cold_home / "caches/modules-2/metadata-2.107/test.bin").read_bytes() == b"metadata"
        blocked_home = t / "blocked-home"
        blocked_home.mkdir()
        (blocked_home / "caches").symlink_to(cold_home / "caches", target_is_directory=True)
        blocked_root = t / "blocked-root"
        blocked_root.mkdir()
        assert not install(blocked_root, blocked_home, bundle)
        assert not (blocked_root / ".intellijPlatform").exists()
        linked_home = t / "linked-home"
        linked_home.symlink_to(cold_home, target_is_directory=True)
        assert not install(blocked_root, linked_home, bundle)
        for parent in (Path(".intellijPlatform"), Path(".intellijPlatform/ides")):
            bad_root = t / ("bad-layout-" + parent.name)
            bad_root.mkdir()
            bad = bad_root / parent
            bad.parent.mkdir(parents=True, exist_ok=True)
            bad.write_text("not a directory")
            unused_home = t / ("unused-home-" + parent.name)
            assert not install(bad_root, unused_home, bundle)
            assert not unused_home.exists()
        from unittest.mock import patch
        # A miss never invokes install. Only the exact eligible run and name may download.
        import sys
        module = sys.modules[__name__]
        with patch.object(module, "api", return_value={"workflow_runs": [dict(run, event="pull_request")]}), patch.object(module, "command") as download:
            assert find_bundle(key, t) == (None, None)
            download.assert_not_called()
        artifact = {"name": key, "expired": False, "size_in_bytes": 100}
        with patch.object(module, "api", side_effect=[{"workflow_runs": [run]}, {"artifacts": [artifact]}]), patch.object(module, "command") as download:
            assert find_bundle(key, t) == (bundle, 1)
            args = download.call_args.args[0]
            assert args == ["gh", "run", "download", "1", "--repo", REPO, "--name", key, "--dir", str(bundle)]
        for name, value in (("event", "pull_request"), ("head_branch", "test"),
                            ("conclusion", "failure"), ("path", "other"), ("head_repository", {})):
            assert not eligible(dict(run, **{name: value}))
        # Budget exhaustion is distinguishable from invalid/tampered bundles.
        for field, value in (("LIMIT", 1), ("MAX_FILES", 1)):
            with patch.object(module, field, value):
                try:
                    pack(root, home, t / ("oversized-" + field), key, head)
                except BundleTooLarge:
                    pass
                else:
                    raise AssertionError("over-budget bundle accepted")
        for directory in (m, layout):
            link = directory / "unsupported-link"
            link.symlink_to(t / "nonexistent")
            staged = t / ("linked-source-" + directory.name)
            try:
                pack(root, home, staged, key, head)
            except UnsupportedSeed:
                assert not any(p.is_symlink() for p in staged.rglob("*"))
            else:
                raise AssertionError("symlink source accepted")
            finally:
                link.unlink()
        for source_home in (linked_home, blocked_home, t / "absent-home"):
            try:
                pack(root, source_home, t / ("source-" + source_home.name), key, head)
            except UnsupportedSeed:
                pass
            else:
                raise AssertionError("incompatible source home accepted")
        for entry in (layout / "unexpected.txt", layout / "nested"):
            if entry.suffix:
                entry.write_text("unexpected")
            else:
                entry.mkdir()
            try:
                pack(root, home, t / ("source-" + entry.name), key, head)
            except UnsupportedSeed:
                pass
            else:
                raise AssertionError("unsupported layout accepted")
            finally:
                entry.rmdir() if entry.is_dir() else entry.unlink()
        (layout / "IU.json").unlink()
        try:
            pack(root, home, t / "empty-layout", key, head)
        except UnsupportedSeed:
            pass
        else:
            raise AssertionError("empty layout accepted")
        (layout / "IU.json").write_text("{}")
        for path in ("gradle/libs.versions.toml", "buildSrc/src/main/Foo.kt",
                     "build-logic/build.gradle.kts", "sub/build.gradle", "sub/gradle.lockfile",
                     "gradlew", ".github/scripts/e2e-metadata.init.gradle",
                     ".github/workflow-policy/e2e_metadata_cache.py", ".github/workflows/java-lts.yml"):
            assert is_gradle_input(Path(path)), path
        for path in (".github/scripts/verify-candidate-archive.init.gradle",
                     ".github/scripts/e2e-candidate-archive.init.gradle", "src/Foo.kt"):
            assert not is_gradle_input(Path(path)), path
    print("E2E_METADATA_SELF_TEST=PASS")


def main():
    mode = sys.argv[1]
    if mode == "self-test":
        self_test()
        return
    root = Path.cwd().resolve()
    # Keep the lexical path until destination validation; resolving here would
    # hide a symlink before install can reject it.
    home = Path(os.environ.get("GRADLE_USER_HOME", str(Path.home() / ".gradle"))).absolute()
    if mode == "pack":
        if os.environ["GITHUB_REPOSITORY"] != REPO or os.environ["GITHUB_REF"] != "refs/heads/main" or os.environ["GITHUB_EVENT_NAME"] != "push":
            raise ValueError("untrusted producer")
        head = command(["git", "rev-parse", "HEAD"]).decode().strip()
        if head != os.environ["GITHUB_SHA"]:
            raise ValueError("producer identity mismatch")
        key = input_key(root, home)
        bundle = Path(sys.argv[2])
        try:
            pack(root, home, bundle, key, head)
        except BundleTooLarge:
            shutil.rmtree(bundle)
            print("E2E_METADATA_PACK=SKIP_BUDGET")
            return
        except UnsupportedSeed:
            shutil.rmtree(bundle)
            print("E2E_METADATA_PACK=SKIP_UNSUPPORTED_SOURCE")
            return
        with open(os.environ["GITHUB_OUTPUT"], "a") as out:
            out.write(f"name={key}\n")
        print("E2E_METADATA_PACK=PASS")
    elif mode == "restore":
        if os.environ.get("GITHUB_REPOSITORY") != REPO or os.environ.get("GITHUB_EVENT_NAME") != "pull_request":
            print("E2E_METADATA_MISS=scope")
            return
        with tempfile.TemporaryDirectory(dir=os.environ["RUNNER_TEMP"]) as tmp:
            try:
                key = input_key(root, home)
                bundle, run = find_bundle(key, Path(tmp))
            except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError):
                print("E2E_METADATA_MISS=unavailable_or_invalid")
                return
            if bundle is None or not install(root, home, bundle):
                print("E2E_METADATA_MISS=no_compatible_seed")
                return
            print(f"E2E_METADATA_HIT run={run} key={key}")
    else:
        raise ValueError("unknown mode")


if __name__ == "__main__":
    main()
