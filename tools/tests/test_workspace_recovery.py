"""Synthetic archive validation; no real recovery key, encrypted backup or signing input is read."""
import contextlib
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import shutil
import stat
import tarfile
import tempfile
import unittest
from unittest.mock import patch


SCRIPT = Path(__file__).resolve().parents[1] / "restore_workspace.py"
spec = importlib.util.spec_from_file_location("haloplay_workspace_restore_test", SCRIPT)
restore = importlib.util.module_from_spec(spec)
spec.loader.exec_module(restore)


class WorkspaceRestoreTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="haloplay-synthetic-restore-")
        self.base = Path(self.temporary.name).resolve()
        self.repo = self.base / "repository"
        self.folder = self.repo / "recovery/workspace"
        self.folder.mkdir(parents=True)
        self.key = self.base / "synthetic-key.txt"
        self.key.write_text("SYNTHETIC-TEST-KEY-NOT-A-REAL-AGE-IDENTITY")
        self.destination = self.base / "restored"
        self.root_patch = patch.object(restore, "ROOT", self.repo)
        self.root_patch.start()
        self.files = {"work/project/gradlew": b"#!/bin/sh\nexit 0\n", "outputs/example.txt": b"synthetic output\n"}
        self.decrypted = self.base / "synthetic.tar.gz"
        self.output = io.StringIO()
        self.decrypt_calls = 0

    def tearDown(self):
        self.root_patch.stop()
        self.temporary.cleanup()

    def fixture(self, *, extra_members=(), inventory_change=None, manifest_change=None):
        inventory = {"format": 1, "files": [
            {"path": name, "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest(),
             "mode": 0o755 if name.endswith("gradlew") else 0o600, "mtime": 0}
            for name, data in self.files.items()
        ]}
        if inventory_change:
            inventory_change(inventory)
        with tarfile.open(self.decrypted, "w:gz") as archive:
            for name, data in self.files.items():
                member = tarfile.TarInfo(name); member.size = len(data)
                member.mode = 0o755 if name.endswith("gradlew") else 0o600
                archive.addfile(member, io.BytesIO(data))
            for member, data in extra_members:
                archive.addfile(member, io.BytesIO(data) if member.isfile() else None)
            data = json.dumps(inventory).encode()
            member = tarfile.TarInfo("SNAPSHOT-INVENTORY.json"); member.size = len(data)
            archive.addfile(member, io.BytesIO(data))
        # The decrypt process is mocked. These bytes exercise part ordering and integrity checks only.
        encrypted = b"SYNTHETIC-CIPHERTEXT-ONE-" + b"SYNTHETIC-CIPHERTEXT-TWO"
        chunks = [encrypted[:23], encrypted[23:]]
        parts = []
        for number, data in enumerate(chunks):
            name = f"workspace.tar.gz.age.part-{number:04d}"
            (self.folder / name).write_bytes(data)
            parts.append({"file": name, "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()})
        manifest = {"format": 1, "archive": "workspace.tar.gz.age", "archiveBytes": len(encrypted),
                    "archiveSha256": hashlib.sha256(encrypted).hexdigest(), "parts": parts,
                    "originalFileCount": len(self.files), "originalFileBytes": sum(map(len, self.files.values()))}
        if manifest_change:
            manifest_change(manifest)
        (self.folder / "manifest.json").write_text(json.dumps(manifest))

    def run_restore(self):
        def fake_decrypt(command, check):
            self.decrypt_calls += 1
            self.assertTrue(check)
            self.assertEqual(command[command.index("-i") + 1], str(self.key))
            shutil.copyfile(self.decrypted, command[command.index("-o") + 1])
        args = [str(SCRIPT), "--key", str(self.key), "--destination", str(self.destination), "--age", "synthetic-age"]
        with patch("sys.argv", args), patch.object(restore.subprocess, "run", side_effect=fake_decrypt), contextlib.redirect_stdout(self.output):
            restore.main()

    def rejected(self):
        with self.assertRaises((ValueError, OSError, tarfile.TarError)):
            self.run_restore()
        self.assertFalse(self.destination.exists())
        self.assertEqual([], list(self.base.glob(".haloplay-workspace-*")))

    def test_valid_archive_restores_bytes_with_private_permissions(self):
        self.fixture(); self.run_restore()
        for name, data in self.files.items():
            path = self.destination / name
            self.assertEqual(data, path.read_bytes())
            self.assertEqual(0o700 if name.endswith("gradlew") else 0o600, stat.S_IMODE(path.stat().st_mode))
        self.assertEqual(0o700, stat.S_IMODE(self.destination.stat().st_mode))
        self.assertNotIn("SYNTHETIC-TEST-KEY", self.output.getvalue())

    def test_existing_destination_is_never_overwritten(self):
        self.fixture(); self.destination.mkdir()
        sentinel = self.destination / "keep"; sentinel.write_bytes(b"keep")
        with self.assertRaises(ValueError): self.run_restore()
        self.assertEqual(b"keep", sentinel.read_bytes())
        self.assertEqual(0, self.decrypt_calls)

    def test_part_corruption_is_rejected_before_decryption(self):
        self.fixture(); (self.folder / "workspace.tar.gz.age.part-0000").write_bytes(b"changed")
        self.rejected(); self.assertEqual(0, self.decrypt_calls)

    def test_whole_hash_corruption_is_rejected(self):
        self.fixture(manifest_change=lambda m: m.update(archiveSha256="0" * 64)); self.rejected()

    def test_duplicate_parts_are_rejected(self):
        self.fixture(manifest_change=lambda m: m["parts"].append(m["parts"][0])); self.rejected()

    def test_part_symlink_is_rejected(self):
        self.fixture(); part = self.folder / "workspace.tar.gz.age.part-0000"
        target = self.base / "part"; part.rename(target); part.symlink_to(target)
        self.rejected()

    def test_path_traversal_and_links_are_rejected(self):
        for name, kind in (("../outside", tarfile.REGTYPE), ("/absolute", tarfile.REGTYPE),
                           ("work/link", tarfile.SYMTYPE), ("outputs/link", tarfile.LNKTYPE)):
            with self.subTest(name=name):
                member = tarfile.TarInfo(name); member.type = kind; member.linkname = "../outside"
                member.size = 1 if kind == tarfile.REGTYPE else 0
                self.fixture(extra_members=[(member, b"x")]); self.rejected()

    def test_uninventoried_extra_file_is_rejected(self):
        member = tarfile.TarInfo("work/unlisted.sh"); member.size = 1
        self.fixture(extra_members=[(member, b"x")]); self.rejected()

    def test_omitted_inventory_entry_is_rejected(self):
        self.fixture(inventory_change=lambda inventory: inventory["files"].pop()); self.rejected()

    def test_duplicate_inventory_entry_is_rejected(self):
        self.fixture(inventory_change=lambda inventory: inventory["files"].append(inventory["files"][0])); self.rejected()

    def test_wrong_inventory_hash_is_rejected(self):
        self.fixture(inventory_change=lambda inventory: inventory["files"][0].update(sha256="0" * 64)); self.rejected()

    def test_wrong_recorded_file_count_and_byte_total_are_rejected(self):
        for field in ("originalFileCount", "originalFileBytes", "archiveBytes"):
            with self.subTest(field=field):
                self.fixture(manifest_change=lambda m: m.update({field: m[field] + 1})); self.rejected()

    def test_unknown_manifest_and_inventory_formats_are_rejected(self):
        self.fixture(manifest_change=lambda m: m.update(format=999)); self.rejected()
        self.fixture(inventory_change=lambda inventory: inventory.update(format=999)); self.rejected()

    def test_recovery_key_and_destination_must_stay_outside_checkout(self):
        self.fixture(); self.destination = self.repo / "not-allowed"
        self.rejected(); self.assertEqual(0, self.decrypt_calls)


if __name__ == "__main__":
    unittest.main()
