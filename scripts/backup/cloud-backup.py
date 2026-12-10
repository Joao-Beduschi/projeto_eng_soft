#!/usr/bin/env python3
"""Coordinate, verify, and recover a Cloud Storage Compose installation."""
import argparse
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
import fcntl
import gzip
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import secrets
import shutil
import signal
import stat
import subprocess
import sys
import tarfile
import time

ROOT = Path(__file__).resolve().parents[2]
ARTIFACTS = ("database.dump", "file-storage.tar.gz", "manifest.json")
ID_PATTERN = re.compile(r"[0-9]{8}T[0-9]{6}Z-[0-9a-f]{8}")
READY = ("SELECT storage_key, sha256, size_bytes FROM files WHERE status='ready' UNION "
         "SELECT storage_key, sha256, size_bytes FROM file_versions WHERE status='ready'")
PG = ' -U "$POSTGRES_USER" -d "$POSTGRES_DB"'
OTHER_CLIENTS = ("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() "
                 "AND backend_type='client backend' AND pid <> pg_backend_pid()")


class BackupError(Exception):
    pass


def run(command, *, env=None, label, capture=False, stdin=None, stdout=None):
    result = subprocess.run(command, cwd=ROOT, env=env, stdin=stdin,
                            stdout=subprocess.PIPE if capture else stdout, stderr=subprocess.DEVNULL)
    if result.returncode:
        raise BackupError(f"{label} failed (exit {result.returncode})")
    return result.stdout.decode().strip() if capture else None


class Compose:
    def __init__(self, project, env_file, mailpit=False, override=None, env=None):
        self.project = project
        self.command = ["docker", "compose", "-p", project, "--env-file", str(env_file), "-f", str(ROOT / "compose.yaml")]
        if mailpit:
            self.command += ["-f", str(ROOT / "compose.mailpit.yaml")]
        if override:
            self.command += ["-f", str(override)]
        self.env = env

    def call(self, *args, **kwargs):
        return run(self.command + list(args), env=self.env, label="Compose " + " ".join(args[:2]), **kwargs)

    def container(self, service):
        instances = self.call("ps", "-a", "-q", service, capture=True).splitlines()
        if len(instances) != 1:
            raise BackupError(f"Expected one existing {service} container in {self.project}")
        return instances[0]

    def pg(self, command, **kwargs):
        return self.call("exec", "-T", "postgres", "sh", "-ec", command, **kwargs)

    def sql(self, sql):
        return self.call("exec", "-T", "postgres", "sh", "-ec",
                         'exec psql -XAt -v ON_ERROR_STOP=1' + PG + ' -c "$1"', "backup", sql, capture=True)


def inspect(container, expression):
    return json.loads(run(["docker", "inspect", "--format", "{{json " + expression + "}}", container],
                          label="Container inspection", capture=True))


def private_dir(path):
    path.mkdir(mode=0o700, parents=True, exist_ok=True)
    actual = path.stat()
    if not stat.S_ISDIR(actual.st_mode) or actual.st_uid != os.getuid() or actual.st_mode & 0o077:
        raise BackupError(f"Directory must be owner-only and owned by the operator: {path}")
    return path


@contextmanager
def maintenance_lock():
    directory = private_dir(Path(os.getenv("BACKUP_LOCK_DIRECTORY", ROOT / "backend/.local/backup-lock")).resolve())
    with (directory / "maintenance.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as exc:
            raise BackupError("Another maintenance operation holds the lock") from exc
        yield


def ensure_space(path, needed):
    if shutil.disk_usage(path).free < needed:
        raise BackupError(f"Insufficient free space at {path} (estimated requirement {needed} bytes)")


def overlaps(first, second):
    return first == second or first in second.parents or second in first.parents


def storage_mount(app):
    matches = [mount for mount in inspect(app, ".Mounts") if mount["Destination"] == "/app/storage"]
    if len(matches) != 1 or matches[0]["Type"] not in ("bind", "volume"):
        raise BackupError("Expected the persistent /app/storage mount")
    return Path(matches[0]["Source"]).resolve()


def check_destination(path, storage):
    if overlaps(path, storage) or overlaps(path, (ROOT / "backend/src/main/resources/static").resolve()):
        raise BackupError("Backup destination overlaps live storage or public static files")


def check_other_writers(app, storage):
    containers = run(["docker", "ps", "-q", "--no-trunc"], capture=True, label="Enumerate storage writers")
    for container in containers.splitlines():
        if container == app:
            continue
        if any(mount["RW"] and overlaps(storage, Path(mount["Source"]).resolve())
               for mount in inspect(container, ".Mounts") if mount.get("Source")):
            raise BackupError("A different running container can write to application storage")


def helper(app, image, mode, script, *, stdin=None, stdout=None, capture=False):
    command = ["docker", "run", "--rm", "--network", "none", "--cap-drop", "ALL",
               "--volumes-from", f"{app}:{mode}", "--entrypoint", "sh"]
    if stdin is not None:
        command.append("-i")
    return run(command + [image, "-ec", script], label="Storage helper", stdin=stdin,
               stdout=stdout, capture=capture)


def digest(stream):
    return hashlib.file_digest(stream, "sha256").hexdigest()


def artifact(path):
    with path.open("rb") as stream:
        return {"bytes": path.stat().st_size, "sha256": digest(stream)}


def inspect_archive(path, expected=()):
    """Read regular files only. Never follow archive links or accept ambiguous paths."""
    entries = set()
    objects = {}
    expected_objects = {key: (checksum, int(size)) for key, checksum, size in expected}
    with gzip.open(path, "rb") as compressed:
        with tarfile.open(fileobj=compressed, mode="r|") as archive:
            for member in archive:
                raw = PurePosixPath(member.name)
                if raw.is_absolute() or ".." in raw.parts or "\\" in member.name:
                    raise BackupError("Unsafe storage archive path")
                name = raw.as_posix()
                if name in entries or (name == "." and not member.isdir()) or raw.parts[:1] == (".tmp",):
                    raise BackupError("Unexpected or duplicate storage archive entry")
                entries.add(name)
                if member.isdir():
                    continue
                if not member.isfile():
                    raise BackupError("Storage archive includes a link or special file")
                checksum = digest(archive.extractfile(member))
                objects[name] = (checksum, member.size)
        while compressed.read(1024 * 1024):
            pass
    if any(objects.get(name) != identity for name, identity in expected_objects.items()):
        raise BackupError("Ready file metadata does not match archived object bytes")
    return {"objectCount": len(objects), "totalBytes": sum(size for _, size in objects.values())}


def checksum_text(artifacts):
    return "".join(f"{artifacts[name]['sha256']}  {name}\n" for name in ARTIFACTS)


def safe_read(directory, name):
    path = directory / name
    if path.is_symlink() or not path.is_file():
        raise BackupError(f"Missing or unsafe artifact: {name}")
    return path


def metadata(directory):
    if directory.is_symlink() or not directory.is_dir() or not ID_PATTERN.fullmatch(directory.name):
        raise BackupError("Not a published backup directory")
    if safe_read(directory, "backup-complete").read_text() != "COMPLETE\n":
        raise BackupError("Backup completion marker is invalid")
    manifest = json.loads(safe_read(directory, "manifest.json").read_text())
    if (not isinstance(manifest, dict) or manifest.get("backupFormatVersion") != 1
            or manifest.get("backupId") != directory.name
            or manifest.get("status") != "COMPLETE"):
        raise BackupError("Unsupported or invalid backup manifest")
    expected_time = directory.name.split("-")[0]
    created = datetime.strptime(expected_time, "%Y%m%dT%H%M%SZ").replace(tzinfo=timezone.utc)
    if manifest.get("createdAt") != created.isoformat():
        raise BackupError("Backup timestamp does not match its identifier")
    if not re.fullmatch(r"sha256:[0-9a-f]{64}", manifest["application"]["imageIdentifier"]):
        raise BackupError("Invalid application image identifier")
    if not re.fullmatch(r"[0-9]{6}", manifest["database"]["serverVersionNumber"]):
        raise BackupError("Invalid PostgreSQL version identifier")
    if (manifest["database"]["engine"] != "PostgreSQL"
            or type(manifest["database"]["estimatedBytes"]) is not int
            or manifest["database"]["estimatedBytes"] < 1):
        raise BackupError("Invalid PostgreSQL manifest metadata")
    actual = {name: artifact(safe_read(directory, name)) for name in ARTIFACTS}
    if safe_read(directory, "SHA256SUMS").read_text() != checksum_text(actual):
        raise BackupError("Artifact checksum mismatch")
    for name in ARTIFACTS[:2]:
        if manifest["artifacts"][name] != actual[name]:
            raise BackupError(f"Manifest artifact metadata does not match {name}")
    return created, manifest


def verify(directory, postgres_image):
    _, manifest = metadata(directory)
    with (directory / "database.dump").open("rb") as dump:
        run(["docker", "run", "--rm", "-i", "--network", "none", "--entrypoint", "pg_restore",
             postgres_image, "--list"], stdin=dump, stdout=subprocess.DEVNULL, label="PostgreSQL archive inspection")
    if inspect_archive(directory / "file-storage.tar.gz") != manifest["storage"]:
        raise BackupError("Storage archive statistics do not match manifest")
    return manifest


def resume(stack):
    stack.call("start", "--wait", "--wait-timeout", "120", "app")


@contextmanager
def complete_service_transition():
    previous = signal.pthread_sigmask(signal.SIG_BLOCK, {signal.SIGINT, signal.SIGTERM})
    try:
        yield
    finally:
        signal.pthread_sigmask(signal.SIG_SETMASK, previous)


def create(root, stack):
    started = time.monotonic()
    app = stack.container("app")
    postgres = stack.container("postgres")
    if not inspect(postgres, ".State")["Running"]:
        raise BackupError("PostgreSQL must be running")
    if any(inspect(postgres, ".HostConfig.PortBindings") or {}):
        raise BackupError("Use the root Compose stack with unpublished PostgreSQL")
    image = inspect(app, ".Image")
    pg_image = inspect(postgres, ".Image")
    storage = storage_mount(app)
    check_destination(root, storage)
    check_other_writers(app, storage)
    database_bytes = int(stack.sql("SELECT pg_database_size(current_database())"))
    storage_kib = int(helper(app, image, "ro", "du -sk /app/storage", capture=True).split()[0])
    ensure_space(root, 2 * (database_bytes + storage_kib * 1024) + 16 * 1024 * 1024)

    now = datetime.now(timezone.utc).replace(microsecond=0)
    backup_id = now.strftime("%Y%m%dT%H%M%SZ") + "-" + secrets.token_hex(4)
    staging = root / (backup_id + ".incomplete")
    staging.mkdir()
    final = root / backup_id
    running = inspect(app, ".State")["Running"]
    window = time.monotonic()
    try:
        if running:
            with complete_service_transition():
                stack.call("stop", "app")
            state = inspect(app, ".State")
            if state["Running"] or state["OOMKilled"] or state["ExitCode"] not in (0, 143):
                raise BackupError("Application did not shut down gracefully")
        check_other_writers(app, storage)
        if inspect(app, ".State")["Running"]:
            raise BackupError("Application writer remains active")
        if int(stack.sql(OTHER_CLIENTS)):
            raise BackupError("Unexpected database client connected during maintenance")
        expected = [line.split("|") for line in stack.sql(READY).splitlines()]
        database = {
            "engine": "PostgreSQL",
            "name": stack.sql("SELECT current_database()"),
            "serverVersion": stack.sql("SHOW server_version"),
            "serverVersionNumber": stack.sql("SHOW server_version_num"),
            "migrationVersion": stack.sql("SELECT version FROM flyway_schema_history WHERE success "
                                          "ORDER BY installed_rank DESC LIMIT 1"),
            "estimatedBytes": database_bytes,
        }
        with (staging / "database.dump").open("wb") as dump:
            stack.pg("exec pg_dump --format=custom --no-owner --no-privileges" + PG, stdout=dump)
        with (staging / "file-storage.tar.gz").open("wb") as archive:
            helper(app, image, "ro", "cd /app/storage && tar --exclude=./.tmp -czf - .", stdout=archive)
        check_other_writers(app, storage)
        if inspect(app, ".State")["Running"] or int(stack.sql(OTHER_CLIENTS)):
            raise BackupError("Application or database writer became active during capture")
    finally:
        if running:
            try:
                with complete_service_transition():
                    resume(stack)
            except BackupError as exc:
                raise BackupError(f"Application resumption failed for {stack.project}; inspect Compose health") from exc
        print(f"Maintenance window: {time.monotonic() - window:.2f}s", flush=True)

    stats = inspect_archive(staging / "file-storage.tar.gz", expected)
    with (staging / "database.dump").open("rb") as dump:
        run(["docker", "run", "--rm", "-i", "--network", "none", "--entrypoint", "pg_restore",
             pg_image, "--list"], stdin=dump, stdout=subprocess.DEVNULL, label="PostgreSQL archive inspection")
    app_version = helper(app, image, "ro",
                         "unzip -p /app/application.jar META-INF/MANIFEST.MF | "
                         "sed -n 's/^Implementation-Version: //p'", capture=True)
    if not app_version:
        raise BackupError("Application JAR does not declare an implementation version")
    manifest = {
        "backupFormatVersion": 1, "backupId": backup_id, "createdAt": now.isoformat(), "status": "COMPLETE",
        "application": {"version": app_version, "imageIdentifier": image,
                        "imageReference": inspect(app, ".Config.Image")},
        "database": database, "storage": stats, "consistency": "single-writer maintenance shutdown",
        "artifacts": {name: artifact(staging / name) for name in ARTIFACTS[:2]},
    }
    (staging / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    (staging / "SHA256SUMS").write_text(checksum_text(
        {**manifest["artifacts"], "manifest.json": artifact(staging / "manifest.json")}))
    (staging / "backup-complete").write_text("COMPLETE\n")
    publish(staging, final)
    print(f"Published {backup_id} in {time.monotonic() - started:.2f}s")
    return final


def sync_directory(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def publish(staging, final):
    if final.exists() or final.is_symlink():
        raise BackupError("A completed backup with this identifier already exists")
    for file in staging.iterdir():
        with file.open("rb") as stream:
            os.fsync(stream.fileno())
    sync_directory(staging)
    staging.rename(final)
    sync_directory(final.parent)


def copy_secondary(source, target):
    staging = target / (source.name + ".incomplete")
    files = (*ARTIFACTS, "SHA256SUMS", "backup-complete")
    ensure_space(target, sum((source / name).stat().st_size for name in files))
    staging.mkdir()
    for name in files:
        shutil.copyfile(source / name, staging / name)
    if checksum_text({name: artifact(staging / name) for name in ARTIFACTS}) != (
            source / "SHA256SUMS").read_text():
        raise BackupError("Secondary copy checksum mismatch; local backup retained")
    publish(staging, target / source.name)
    print(f"Verified secondary copy of {source.name}")


def recovery_points(root):
    for path in sorted(root.iterdir(), reverse=True):
        if ID_PATTERN.fullmatch(path.name):
            try:
                created, _ = metadata(path)
            except (BackupError, OSError, ValueError, TypeError, KeyError):
                print(f"Skipping invalid backup {path.name}", file=sys.stderr)
                continue
            yield created, path


def prune(root, days, minimum, dry_run):
    cutoff = datetime.now(timezone.utc) - timedelta(days=days)
    for index, (created, path) in enumerate(recovery_points(root)):
        if index >= minimum and created < cutoff:
            print(f"{'Would remove' if dry_run else 'Removing'} {path.name}")
            if not dry_run:
                shutil.rmtree(path)


def restore(root, directory, port, postgres_image):
    started = time.monotonic()
    manifest = verify(directory, postgres_image)
    image = manifest["application"]["imageIdentifier"]
    run(["docker", "image", "inspect", image, "--format", "{{.Id}}"], label="Recorded application image",
        stdout=subprocess.DEVNULL)
    ensure_space(root, 2 * manifest["artifacts"]["database.dump"]["bytes"] + manifest["storage"]["totalBytes"])
    project = "cloudrestore-" + secrets.token_hex(8)
    recovery = private_dir(root / "restores" / project)
    origin = f"http://127.0.0.1:{port}"
    env_file = recovery / "compose.env"
    env_file.write_text(f"POSTGRES_PASSWORD={secrets.token_urlsafe(32)}\nSERVER_PORT={port}\nAPP_BASE_URL={origin}\n")
    override = recovery / "restore.json"
    override.write_text(json.dumps({"services": {
        "app": {"image": image, "environment": {"SMTP_HOST": "", "SMTP_FROM": ""}},
        "postgres": {"image": postgres_image},
    }}))
    # Explicit isolated settings. Do not inherit host database, mounts, or SMTP configuration.
    sandbox = {key: os.environ[key] for key in ("PATH", "HOME", "LANG", "DOCKER_HOST", "DOCKER_CONTEXT")
               if key in os.environ}
    stack = Compose(project, env_file, override=override, env=sandbox)
    print(f"Isolated project {project}; configuration {recovery}", flush=True)
    prefix = f"{' '.join(map(str, stack.command))}"
    (recovery / "operations.txt").write_text(f"{prefix} ps\n{prefix} down\n")
    stack.call("up", "-d", "--wait", "--no-build", "postgres")
    major = int(manifest["database"]["serverVersionNumber"]) // 10000
    if int(stack.sql("SHOW server_version_num")) // 10000 != major:
        raise BackupError("Restore PostgreSQL major version differs from the backup")
    if int(stack.sql("SELECT count(*) FROM pg_tables WHERE schemaname NOT IN ('pg_catalog','information_schema')")):
        raise BackupError("Target database is not empty")
    available = stack.pg('df -Pk "$PGDATA" | tail -1', capture=True).split()[3]
    if int(available) * 1024 < 2 * manifest["database"]["estimatedBytes"]:
        raise BackupError("Insufficient space on restored PostgreSQL volume")
    step = time.monotonic()
    with (directory / "database.dump").open("rb") as dump:
        stack.pg("exec pg_restore --exit-on-error --single-transaction --no-owner --no-privileges" + PG, stdin=dump)
    print(f"Database restore: {time.monotonic() - step:.2f}s")
    stack.sql("TRUNCATE password_reset_tokens, email_change_tokens")
    expected = [line.split("|") for line in stack.sql(READY).splitlines()]
    inspect_archive(directory / "file-storage.tar.gz", expected)
    stack.call("create", "--no-build", "--pull", "never", "app")
    app = stack.container("app")
    available = helper(app, image, "ro", "df -Pk /app/storage | tail -1", capture=True).split()[3]
    if int(available) * 1024 < manifest["storage"]["totalBytes"] + 16 * 1024 * 1024:
        raise BackupError("Insufficient space on restored application volume")
    step = time.monotonic()
    with (directory / "file-storage.tar.gz").open("rb") as archive:
        helper(app, image, "rw", 'cd /app/storage; test -z "$(ls -A)"; umask 077; '
               'tar --no-same-permissions -xzf -', stdin=archive)
    print(f"Storage restore: {time.monotonic() - step:.2f}s")
    resume(stack)
    (recovery / "ready").write_text(origin + "\n")
    print(f"Restored {project} at {origin} in {time.monotonic() - started:.2f}s")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", type=Path, default=os.getenv("BACKUP_DIRECTORY", ROOT / "backups"))
    parser.add_argument("--project", help="Exact existing Compose project for create or update")
    parser.add_argument("--env-file", type=Path, default=ROOT / ".env")
    parser.add_argument("--mailpit", action="store_true", help="Source uses the explicit Mailpit override")
    parser.add_argument("--postgres-image", default=os.getenv("BACKUP_POSTGRES_IMAGE", "postgres:16-alpine"))
    actions = parser.add_subparsers(dest="task", required=True)
    for task in ("create", "list", "update", "verify", "restore", "prune"):
        arguments = actions.add_parser(task)
        if task in ("verify", "restore"):
            arguments.add_argument("backup_id")
        if task == "restore":
            arguments.add_argument("--port", type=int, required=True)
        if task == "prune":
            mode = arguments.add_mutually_exclusive_group()
            mode.add_argument("--apply", action="store_true", help="Remove eligible backups. Default is preview.")
            mode.add_argument("--dry-run", action="store_true", help="Preview eligible backups.")
    args = parser.parse_args()
    days = int(os.getenv("BACKUP_RETENTION_DAYS", "30"))
    minimum = int(os.getenv("BACKUP_MINIMUM_RETAINED", "7"))
    if days < 1 or minimum < 1:
        raise BackupError("Retention age and minimum must be positive")
    if args.task in ("create", "update") and not args.project:
        parser.error("--project is required for create and update")
    if args.task == "restore" and not 1024 <= args.port <= 65535:
        parser.error("--port must be between 1024 and 65535")
    root = args.directory.resolve()
    with maintenance_lock():
        if args.task in ("create", "update"):
            stack = Compose(args.project, args.env_file.resolve(), args.mailpit)
            storage = storage_mount(stack.container("app"))
            check_destination(root, storage)
            secondary_path = os.getenv("BACKUP_SECONDARY_DIRECTORY")
            secondary = Path(secondary_path).resolve() if secondary_path else None
            if secondary:
                if overlaps(root, secondary):
                    raise BackupError("Secondary and primary backup directories overlap")
                check_destination(secondary, storage)
                private_dir(secondary)
            private_dir(root)
            completed = create(root, stack)
            if secondary:
                copy_secondary(completed, secondary)
            prune(root, days, minimum, dry_run=False)
            if args.task == "update":
                stack.call("up", "-d", "--build", "--wait", "app")
        elif args.task == "list":
            for created, directory in recovery_points(private_dir(root)):
                print(f"{directory.name}  {created.isoformat()}")
        elif args.task == "prune":
            prune(private_dir(root), days, minimum, dry_run=not args.apply)
        else:
            if not ID_PATTERN.fullmatch(args.backup_id):
                raise BackupError("Invalid backup identifier")
            target = private_dir(root) / args.backup_id
            if args.task == "restore":
                restore(root, target, args.port, args.postgres_image)
            else:
                started = time.monotonic()
                verify(target, args.postgres_image)
                print(f"Verified {target.name} in {time.monotonic() - started:.2f}s")


def interrupted(_signal, _frame):
    raise KeyboardInterrupt


if __name__ == "__main__":
    os.umask(0o077)
    signal.signal(signal.SIGTERM, interrupted)
    try:
        main()
    except KeyboardInterrupt:
        print("Backup operation interrupted; unpublished or isolated state was retained", file=sys.stderr)
        sys.exit(130)
    except (BackupError, OSError, EOFError, ValueError, KeyError, TypeError, AttributeError, tarfile.TarError) as error:
        print(f"Backup operation failed: {error}", file=sys.stderr)
        sys.exit(1)
