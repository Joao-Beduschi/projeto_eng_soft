"""Offline checks for backup artifact and retention safeguards."""
from datetime import datetime, timedelta, timezone
import gzip
import io
import json
from pathlib import Path
import runpy
import tarfile
import tempfile
import unittest
from unittest.mock import patch
from unittest.mock import Mock

backup = runpy.run_path(str(Path(__file__).with_name("cloud-backup.py")))
BackupError = backup["BackupError"]


class BackupSafetyTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)

    def make_archive(self, archive, name="./object", kind=tarfile.REGTYPE):
        with tarfile.open(archive, "w:gz") as tar:
            member = tarfile.TarInfo(name)
            member.type = kind
            member.linkname = "../../sentinel" if kind != tarfile.REGTYPE else ""
            member.size = 3 if kind == tarfile.REGTYPE else 0
            tar.addfile(member, io.BytesIO(b"abc") if member.size else None)

    def make_backup(self, days, number):
        now = (datetime.now(timezone.utc) - timedelta(days=days)).replace(microsecond=0)
        name = now.strftime("%Y%m%dT%H%M%SZ") + f"-{number:08x}"
        directory = self.root / name
        directory.mkdir()
        (directory / "database.dump").write_bytes(b"fixture")
        self.make_archive(directory / "file-storage.tar.gz")
        manifest = {
            "backupFormatVersion": 1, "backupId": name, "status": "COMPLETE", "createdAt": now.isoformat(),
            "application": {"imageIdentifier": "sha256:" + "a" * 64},
            "database": {"engine": "PostgreSQL", "serverVersionNumber": "160015", "estimatedBytes": 1024},
            "artifacts": {name: backup["artifact"](directory / name) for name in backup["ARTIFACTS"][:2]},
        }
        (directory / "manifest.json").write_text(json.dumps(manifest))
        self.regenerate_checksums(directory)
        (directory / "backup-complete").write_text("COMPLETE\n")
        return directory

    def regenerate_checksums(self, directory):
        actual = {name: backup["artifact"](directory / name) for name in backup["ARTIFACTS"]}
        (directory / "SHA256SUMS").write_text(backup["checksum_text"](actual))

    def test_rejects_archive_paths_and_links(self):
        archive = self.root / "fixture.tar.gz"
        for name, kind in (("../escape", tarfile.REGTYPE), ("/escape", tarfile.REGTYPE),
                           ("./symlink", tarfile.SYMTYPE), ("./hardlink", tarfile.LNKTYPE),
                           ("./fifo", tarfile.FIFOTYPE)):
            with self.subTest(name=name):
                self.make_archive(archive, name, kind)
                with self.assertRaises(BackupError):
                    backup["inspect_archive"](archive)

    def test_rejects_truncated_storage(self):
        archive = self.root / "fixture.tar.gz"
        self.make_archive(archive)
        archive.write_bytes(archive.read_bytes()[:-8])
        with self.assertRaises((EOFError, gzip.BadGzipFile, tarfile.TarError)):
            backup["inspect_archive"](archive)

    def test_rejects_bad_manifest_and_incomplete_backup(self):
        published = self.make_backup(0, 1)
        old_manifest = json.loads((published / "manifest.json").read_text())
        for value in ("{", json.dumps(dict(old_manifest, backupFormatVersion=999))):
            (published / "manifest.json").write_text(value)
            self.regenerate_checksums(published)
            with self.assertRaises((BackupError, ValueError)):
                backup["metadata"](published)
        (published / "manifest.json").write_text(json.dumps(old_manifest))
        self.regenerate_checksums(published)
        incomplete = self.root / (published.name + ".incomplete")
        published.rename(incomplete)
        with self.assertRaises(BackupError):
            backup["metadata"](incomplete)

    def test_rejects_missing_file_and_corrupt_checksum(self):
        published = self.make_backup(0, 2)
        (published / "SHA256SUMS").write_text("corrupt\n")
        with self.assertRaisesRegex(BackupError, "checksum"):
            backup["metadata"](published)
        self.regenerate_checksums(published)
        (published / "file-storage.tar.gz").unlink()
        with self.assertRaisesRegex(BackupError, "Missing"):
            backup["metadata"](published)

    def test_non_object_manifest_is_skipped_without_hiding_valid_backups(self):
        valid = self.make_backup(0, 1)
        invalid = self.make_backup(1, 2)
        (invalid / "manifest.json").write_text("[]")
        self.regenerate_checksums(invalid)

        with self.assertRaisesRegex(BackupError, "invalid backup manifest"):
            backup["metadata"](invalid)
        self.assertEqual([path for _, path in backup["recovery_points"](self.root)], [valid])
        backup["prune"](self.root, 1, 1, dry_run=False)
        self.assertTrue(invalid.is_dir())
        self.assertTrue(valid.is_dir())

    def test_retention_preview_and_minimum_preserve_usable_recovery_points(self):
        recent = self.make_backup(1, 1)
        retained = self.make_backup(31, 2)
        expired = self.make_backup(50, 3)
        unrelated = self.root / "notes"
        unrelated.mkdir()
        incomplete = self.root / (expired.name + ".incomplete")
        incomplete.mkdir()
        invalid = self.make_backup(45, 4)
        (invalid / "backup-complete").unlink()
        backup["prune"](self.root, 30, 2, dry_run=True)
        self.assertTrue(expired.is_dir())
        backup["prune"](self.root, 30, 2, dry_run=False)
        self.assertFalse(expired.exists())
        for directory in (recent, retained, unrelated, incomplete, invalid):
            self.assertTrue(directory.is_dir())
        backup["prune"](self.root, 30, 1, dry_run=False)
        self.assertTrue(recent.is_dir())

    def test_low_space_raises_before_writing(self):
        with patch("shutil.disk_usage", return_value=type("Space", (), {"free": 0})()):
            with self.assertRaisesRegex(BackupError, "Insufficient"):
                backup["ensure_space"](self.root, 1)
        self.assertEqual(list(self.root.iterdir()), [])

    def test_update_aborts_when_backup_creation_fails(self):
        stack = Mock()
        create = Mock(side_effect=BackupError("simulated capture failure"))
        with patch("sys.argv", ["cloud-backup.py", "--project", "disposable",
                                "--directory", str(self.root), "update"]), patch.dict(
                backup["main"].__globals__, {
                    "maintenance_lock": lambda: patch.dict("os.environ", {"BACKUP_SECONDARY_DIRECTORY": ""}),
                    "Compose": Mock(return_value=stack),
                    "storage_mount": lambda _app: self.root / "live",
                    "check_destination": Mock(),
                    "create": create,
                }):
            with self.assertRaisesRegex(BackupError, "simulated capture failure"):
                backup["main"]()
        create.assert_called_once_with(self.root, stack)
        stack.call.assert_not_called()

    def test_interruption_during_dump_resumes_the_source_without_publication(self):
        stack = Mock()
        stack.container.side_effect = lambda service: service
        stack.sql.side_effect = lambda sql: "100" if "pg_database_size" in sql else "0" if "count(*)" in sql else ""
        stack.pg.side_effect = KeyboardInterrupt
        def inspected(container, expression):
            if expression == ".State":
                return {"Running": container == "postgres" or not stack.call.called, "OOMKilled": False,
                        "ExitCode": 143}
            return "sha256:" + "b" * 64 if expression == ".Image" else {}
        with patch.dict(backup["create"].__globals__, {
            "inspect": inspected,
            "storage_mount": lambda _app: self.root / "live",
            "check_destination": Mock(),
            "check_other_writers": Mock(),
            "helper": Mock(return_value="1 /app/storage"),
        }):
            with self.assertRaises(KeyboardInterrupt):
                backup["create"](self.root, stack)
        stack.call.assert_any_call("stop", "app")
        stack.call.assert_any_call("start", "--wait", "--wait-timeout", "120", "app")
        self.assertEqual(len(list(self.root.glob("*.incomplete"))), 1)
        self.assertEqual(list(backup["recovery_points"](self.root)), [])


if __name__ == "__main__":
    unittest.main()
