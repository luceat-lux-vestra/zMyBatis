"""Negative controls for the local-distribution boundary, without mount privileges."""
import json
import struct
import subprocess
import tempfile
import unittest
from pathlib import Path

from validate_local_ide import validate, verify_records


class LocalIdeValidationTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.home = Path(self.temp.name) / "gradle"
        self.root = self.home / "caches" / "resolved" / "ide"
        self.root.mkdir(parents=True)
        self.info = {"productCode": "IU", "buildNumber": "263.7307.353",
                     "version": "2026.3.0.1", "launch": [{"os": "Linux", "arch": "aarch64"}]}
        self.write_info()
        (self.root / "build.txt").write_text("IU-263.7307.353\n")
        for name in ("bin/idea", "jbr/bin/java"):
            file = self.root / name
            file.parent.mkdir(parents=True)
            ident = b"\x7fELF\x02\x01\x01" + bytes(9)
            header = struct.pack("<HHIQQQIHHHHHH", 3, 183, 1, 0, 64, 0, 0, 64, 56, 1, 0, 0, 0)
            segment = struct.pack("<IIQQQQQQ", 1, 5, 0, 0, 0, 120, 120, 4096)
            file.write_bytes(ident + header + segment)
            file.chmod(0o755)

    def write_info(self):
        (self.root / "product-info.json").write_text(json.dumps(self.info))

    def check(self):
        return validate(self.root, self.home, "IU", "2026.3.0.1")

    def test_valid_and_contained_symlink(self):
        (self.root / "relative-link").symlink_to("bin/idea")
        self.assertEqual(self.check(), "263.7307.353")

    def test_wrong_identity(self):
        for key, value in (("productCode", "DB"), ("version", "2025.3"), ("buildNumber", "263.1")):
            with self.subTest(key=key):
                original = self.info[key]
                self.info[key] = value
                self.write_info()
                with self.assertRaises(ValueError):
                    self.check()
                self.info[key] = original
                self.write_info()

    def test_wrong_architecture(self):
        launcher = self.root / "bin/idea"
        data = bytearray(launcher.read_bytes())
        data[18:20] = b"\x3e\x00"
        launcher.write_bytes(data)
        with self.assertRaises(ValueError):
            self.check()

    def test_symlink_escape_and_absolute(self):
        link = self.root / "link"
        for target in ("../../../", str(self.root / "bin/idea")):
            with self.subTest(target=target):
                link.symlink_to(target)
                with self.assertRaises(ValueError):
                    self.check()
                link.unlink()

    def test_truncated_launcher(self):
        launcher = self.root / "bin/idea"
        launcher.write_bytes(launcher.read_bytes()[:20])
        with self.assertRaises(ValueError):
            self.check()

    def test_relocation_and_link_chains(self):
        (self.root / "bin/valid").symlink_to("../jbr/bin/java")
        self.assertEqual(self.check(), "263.7307.353")
        link = self.root / "link"
        for target in ("../ide/bin/idea", "missing", "link"):
            with self.subTest(target=target):
                link.symlink_to(target)
                with self.assertRaises((ValueError, OSError)):
                    self.check()
                link.unlink()

    def test_cli_static_diagnostics(self):
        script = Path(__file__).with_name("validate_local_ide.py")
        for product, release, message in (
            ("DB", "2026.3.0.1", "wrong product or release"),
            ("IU", "bad", "invalid release"),
        ):
            result = subprocess.run(
                ["python3", str(script), str(self.root), str(self.home), product, release],
                capture_output=True, text=True, check=False,
            )
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(message, result.stderr)
            self.assertNotIn(str(self.root), result.stderr)

    def test_malformed_launch(self):
        for launch in ("Linux", [1], {}):
            self.info["launch"] = launch
            self.write_info()
            with self.assertRaisesRegex(ValueError, "invalid launch metadata"):
                self.check()

    def test_outside_cache(self):
        with self.assertRaises(ValueError):
            validate(self.home, self.home, "IU", "2026.3.0.1")


class InstallerRecordTest(unittest.TestCase):
    def test_exact_records(self):
        line = "    ZMYBATIS_E2E_LOCAL_DISTRIBUTION product=IU build=263.7307.353 elapsed_ms=9"
        verify_records(line + "\n" + line, "IU", "263.7307.353", 2)
        for bad in (line.replace("263.7307.353", "263x7307x353"),
                    line.split(" elapsed_ms=")[0], line + "\n" + line):
            with self.assertRaises(ValueError):
                verify_records(line + "\n" + bad, "IU", "263.7307.353", 2)


class LocalIdeCleanupTest(unittest.TestCase):
    def cleanup(self, root):
        script = Path(__file__).resolve().parents[1] / "scripts/mount-e2e-ide.sh"
        return subprocess.run(
            ["bash", "-c", 'set -euo pipefail; source "$1"; '
             'ZMYBATIS_LOCAL_IDE_ROOT="$2"; ZMYBATIS_LOCAL_IDE_DEST="$2/ide"; '
             'cleanup_e2e_distribution; cleanup_e2e_distribution', "test", str(script), str(root)],
            capture_output=True, text=True, check=False,
        )

    def test_known_starter_sidecar_removed_without_touching_other_paths(self):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            root = base / "native-ide-distribution"
            (root / "ide").mkdir(parents=True)
            (root / "ide.vmoptions").write_text("-Xmx2g\n")
            sentinel = base / "sentinel"
            sentinel.write_text("preserve")
            result = self.cleanup(root)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("E2E_LOCAL_DISTRIBUTION_CLEANUP_PASS", result.stdout)
            self.assertFalse(root.exists())
            self.assertEqual(sentinel.read_text(), "preserve")

    def test_conditional_failure_and_existing_trap_preserved(self):
        script = Path(__file__).resolve().parents[1] / "scripts/mount-e2e-ide.sh"
        result = subprocess.run(
            ["bash", "-c", 'set -euo pipefail; source "$1"; '
             'uname() { echo aarch64; }; export GITHUB_EVENT_NAME=pull_request BUILD_CANDIDATE=true; '
             'trap "echo ORIGINAL_TRAP" EXIT; '
             'if mount_e2e_distribution integrationTest; then exit 99; fi; '
             'test -z "${ZMYBATIS_E2E_LOCAL_IDE:-}"', "test", str(script)],
            capture_output=True, text=True, check=False,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("Mount step already owns an EXIT trap", result.stdout)
        self.assertIn("ORIGINAL_TRAP", result.stdout)
        self.assertNotIn("E2E_LOCAL_DISTRIBUTION_MOUNT_PASS", result.stdout)

    def test_readonly_failure_never_logs_pass(self):
        script = Path(__file__).resolve().parents[1] / "scripts/mount-e2e-ide.sh"
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / "native-ide-distribution"
            (root / "ide").mkdir(parents=True)
            work = Path(directory) / "work"
            work.mkdir()
            (work / "resolved.txt").write_text("dummy")
            result = subprocess.run(
                ["bash", "-c", 'set -euo pipefail; source "$1"; '
                 'ZMYBATIS_LOCAL_IDE_ROOT="$2"; ZMYBATIS_LOCAL_IDE_DEST="$2/ide"; ZMYBATIS_LOCAL_IDE_WORK="$3"; '
                 'mounted=1; mountpoint() { test "$mounted" = 1; }; '
                 'findmnt() { echo rw; }; sudo() { mounted=0; }; '
                 'cleanup_e2e_distribution', "test", str(script), str(root), str(work)],
                capture_output=True, text=True, check=False,
            )
            self.assertNotEqual(result.returncode, 0)
            self.assertNotIn("E2E_LOCAL_DISTRIBUTION_CLEANUP_PASS", result.stdout)
            self.assertFalse(root.exists())
            self.assertFalse(work.exists())

    def test_unknown_sidecar_fails_closed_and_is_retained(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / "native-ide-distribution"
            (root / "ide").mkdir(parents=True)
            (root / "ide.vmoptions").write_text("-Xmx2g\n")
            unknown = root / "unexpected.txt"
            unknown.write_text("retain")
            result = self.cleanup(root)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(unknown.read_text(), "retain")


if __name__ == "__main__":
    unittest.main()
