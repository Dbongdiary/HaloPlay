"""Synthetic guard tests: no real APKs, credentials, Git, Gradle or devices."""
import argparse
from contextlib import redirect_stdout
import hashlib
import importlib.util
import io
from pathlib import Path
import shutil
import stat
import tarfile
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("haloplay", Path(__file__).parents[1] / "haloplay.py")
halo = importlib.util.module_from_spec(spec)
spec.loader.exec_module(halo)


def make_tar(path, names=None, extra=None):
    with tarfile.open(path, "w") as archive:
        for name in sorted(halo.PRIVATE_FILES if names is None else names):
            data = b"synthetic test fixture, not a private input"
            member = tarfile.TarInfo(name)
            member.size = len(data)
            archive.addfile(member, io.BytesIO(data))
        if extra is not None:
            archive.addfile(extra, io.BytesIO(b"x" * extra.size) if extra.isfile() else None)


class HelperTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.base = Path(self.temporary.name).resolve()
        self.root = self.base / "repo"
        self.root.mkdir()
        self.root_patch = patch.object(halo, "ROOT", self.root)
        self.root_patch.start()
        self.output = io.StringIO()
        self.stdout = redirect_stdout(self.output)
        self.stdout.__enter__()

    def tearDown(self):
        self.stdout.__exit__(None, None, None)
        self.root_patch.stop()
        self.temporary.cleanup()

    def fixture(self, relative="releases/HaloPlay-0.2.1-private.apk"):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(b"synthetic artifact")
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        (self.root / "SHA256SUMS").write_text(digest + "  " + relative + "\n")
        return path

    def install_args(self, **kwargs):
        defaults = dict(pull=False, dry_run=False, apk=None, checksums=None, adb=None, serial=None, launch=False)
        return argparse.Namespace(**dict(defaults, **kwargs))

    def test_checksum_valid(self):
        halo.verify_checksum(self.fixture())
        self.assertIn("Checksum verified", self.output.getvalue())

    def test_checksum_tampering_rejected(self):
        path = self.fixture()
        path.write_bytes(b"changed")
        with self.assertRaisesRegex(SystemExit, "Checksum mismatch"):
            halo.verify_checksum(path)

    def test_duplicate_checksum_rejected(self):
        path = self.fixture()
        checks = self.root / "SHA256SUMS"
        checks.write_text(checks.read_text() * 2)
        with self.assertRaisesRegex(SystemExit, "exactly one"):
            halo.verify_checksum(path)

    def test_release_directory_manifest_supported(self):
        path = self.fixture()
        (self.root / "SHA256SUMS").unlink()
        (path.parent / "SHA256SUMS").write_text(halo.sha256(path) + " *" + path.name + "\n")
        halo.verify_checksum(path)

    def test_latest_apk_uses_numeric_version(self):
        self.fixture("releases/HaloPlay-0.9.9-private.apk")
        self.fixture("releases/HaloPlay-0.10.0-private.apk")
        self.assertEqual(halo.newest_apk().name, "HaloPlay-0.10.0-private.apk")

    def test_external_path_guard_resolves_symlink(self):
        link = self.base / "looks-external"
        link.symlink_to(self.root, target_is_directory=True)
        with self.assertRaisesRegex(SystemExit, "outside"):
            halo.outside_checkout(link / "private", "Inputs")
        self.assertEqual(halo.outside_checkout(self.base / "private", "Inputs"), self.base / "private")

    def test_dry_run_verifies_without_git_or_android(self):
        self.fixture()
        with patch.object(halo, "refresh_checkout") as pull, patch.object(halo, "find_adb") as adb, patch.object(halo, "verify_signature") as signer:
            halo.install(self.install_args(pull=True, dry_run=True))
        pull.assert_not_called()
        adb.assert_not_called()
        signer.assert_not_called()

    def test_multiple_devices_require_explicit_selection(self):
        self.fixture()
        with patch.object(halo, "verify_signature"), patch.object(halo, "find_adb", return_value=Path("/fake/adb")), patch.object(halo, "run", return_value="List of devices attached\nONE\tdevice\nTWO\tdevice\n") as run:
            with self.assertRaisesRegex(SystemExit, "--serial"):
                halo.install(self.install_args())
        self.assertEqual(run.call_count, 1)
        self.assertEqual(run.call_args.args[0][-1], "devices")

    def test_install_only_updates_selected_ready_device(self):
        apk = self.fixture()
        with patch.object(halo, "verify_signature"), patch.object(halo, "find_adb", return_value=Path("/fake/adb")), patch.object(halo, "run", side_effect=["List of devices attached\nONE\tdevice\nTWO\tunauthorized\n", ""]) as run:
            halo.install(self.install_args())
        self.assertEqual(run.call_args_list[1].args[0], [Path("/fake/adb"), "-s", "ONE", "install", "-r", apk])

    def test_missing_java_is_optional_only_for_install_verification(self):
        with patch.object(halo, "apksigner", return_value=Path("/fake/apksigner")), patch.object(halo.subprocess, "run", side_effect=FileNotFoundError):
            halo.verify_signature(Path("fake.apk"), env={"JAVA_HOME": "/missing"})
            with self.assertRaisesRegex(SystemExit, "working JDK"):
                halo.verify_signature(Path("fake.apk"), env={"JAVA_HOME": "/missing"}, required=True)

    def test_tar_exact_files_accepted(self):
        path = self.base / "fixture.tar"
        make_tar(path)
        with tarfile.open(path) as archive:
            halo.validate_tar(archive)

    def test_tar_missing_file_rejected(self):
        path = self.base / "fixture.tar"
        make_tar(path, names=sorted(halo.PRIVATE_FILES)[:-1])
        with tarfile.open(path) as archive, self.assertRaisesRegex(SystemExit, "missing"):
            halo.validate_tar(archive)

    def test_tar_unsafe_members_rejected(self):
        for name, kind in [("../escape", tarfile.REGTYPE), ("/absolute", tarfile.REGTYPE), ("signing/link", tarfile.SYMTYPE), ("extra.txt", tarfile.REGTYPE), (sorted(halo.PRIVATE_FILES)[0], tarfile.REGTYPE)]:
            with self.subTest(name=name, kind=kind):
                member = tarfile.TarInfo(name)
                member.type = kind
                member.size = 1 if kind == tarfile.REGTYPE else 0
                member.linkname = "../../outside"
                path = self.base / "fixture.tar"
                make_tar(path, extra=member)
                with tarfile.open(path) as archive, self.assertRaises(SystemExit):
                    halo.validate_tar(archive)

    def test_recover_is_external_restricted_and_never_overwrites(self):
        archive = self.fixture("recovery/private-build.tar.age")
        source_tar = self.base / "fixture.tar"
        make_tar(source_tar)
        key = self.base / "synthetic-key.txt"
        key.write_text("synthetic fixture, not an age identity")
        destination = self.base / "private-inputs"
        args = argparse.Namespace(key=str(key), destination=str(destination), archive=str(archive), checksums=None, age="synthetic-age")
        def fake_decrypt(command):
            shutil.copyfile(source_tar, command[command.index("--output") + 1])
        with patch.object(halo, "run", side_effect=fake_decrypt) as run:
            halo.recover(args)
        self.assertEqual(run.call_count, 1)
        self.assertEqual({p.relative_to(destination).as_posix() for p in destination.rglob("*") if p.is_file()}, halo.PRIVATE_FILES)
        for path in destination.rglob("*"):
            self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600 if path.is_file() else 0o700)
        with self.assertRaisesRegex(SystemExit, "already exists"):
            halo.recover(args)
        self.assertNotIn("synthetic fixture", self.output.getvalue())


if __name__ == "__main__":
    unittest.main()
