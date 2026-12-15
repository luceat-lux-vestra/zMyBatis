"""Negative controls for the local-distribution boundary, without mount privileges."""
import json
import subprocess
import tempfile
import unittest
from pathlib import Path

from validate_local_ide import validate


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
            file.write_bytes(b"\x7fELF\x02\x01" + bytes(12) + b"\xb7\x00")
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
        (self.root / "bin/idea").write_bytes(b"\x7fELF\x02\x01" + bytes(12) + b"\x3e\x00")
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

    def test_outside_cache(self):
        with self.assertRaises(ValueError):
            validate(self.home, self.home, "IU", "2026.3.0.1")


class LocalIdeCleanupTest(unittest.TestCase):
    def cleanup(self, root):
        script = Path(__file__).resolve().parents[1] / "scripts/mount-e2e-ide.sh"
        return subprocess.run(
            ["bash", "-c", 'set -euo pipefail; source "$1"; '
             'ZMYBATIS_LOCAL_IDE_ROOT="$2"; ZMYBATIS_LOCAL_IDE_DEST="$2/ide"; '
             'cleanup_e2e_distribution', "test", str(script), str(root)],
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
