"""Run after build.py. No connected device or root access required."""

import struct
import unittest
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


class ModulePackageTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        props = dict(line.split("=", 1) for line in
                     (ROOT / "module/module.prop").read_text(encoding="utf-8").splitlines()
                     if "=" in line)
        cls.version = props["version"]
        cls.zip = zipfile.ZipFile(ROOT / f"dist/wg-dns-guard-{cls.version}-arm64.zip")
        cls.addClassCleanup(cls.zip.close)

    def test_packaged_executable(self):
        entry = self.zip.getinfo("bin/wg-dnsproxyd")
        self.assertEqual(entry.create_system, 3)
        self.assertEqual(entry.external_attr >> 16, 0o100755)
        binary = self.zip.read(entry)
        self.assertEqual(binary[:5], b"\x7fELF\x02")
        self.assertEqual(struct.unpack_from("<H", binary, 18)[0], 183)  # EM_AARCH64
        self.assertIn(b"wg-dnsproxyd " + self.version[1:].encode(), binary)

    def test_installer_and_service_repair_modes(self):
        install = self.zip.read("customize.sh").decode()
        service = self.zip.read("service.sh").decode()
        self.assertIn('set_perm "$BIN" 0 0 0755', install)
        self.assertIn('chmod 0755 "$BIN"', service)
        self.assertIn('flock -n 9 9>&9', service)
        self.assertIn('guard_ready "$child"', service)
        self.assertNotIn('kill -TERM "$old_pid"', service)

    def test_payload_matches_sources(self):
        expected = {"service.sh", "action.sh", "guard-lib.sh", "uninstall.sh", "customize.sh",
                    "module.prop", "config.conf.example", "sepolicy.rule", "bin/wg-dnsproxyd"}
        self.assertEqual(set(self.zip.namelist()), expected)
        self.assertEqual(len(self.zip.namelist()), len(expected))
        for item in expected:
            src = (ROOT / "module" / item).read_bytes()
            if not item.startswith("bin/"):
                src = src.replace(b"\r\n", b"\n")
            self.assertEqual(self.zip.read(item), src, item)
            if item.endswith(".sh"):
                self.assertTrue(self.zip.getinfo(item).external_attr >> 16 & 0o111, item)
        self.assertIsNone(self.zip.testzip())
