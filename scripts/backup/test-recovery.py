#!/usr/bin/env python3
"""End-to-end test. Only randomly named Compose projects and disposable data are used."""
import hashlib
import http.client
import http.cookiejar
import fcntl
import json
import os
from pathlib import Path
import runpy
import secrets
import shutil
import subprocess
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request

ROOT = Path(__file__).resolve().parents[2]
CLI = Path(__file__).with_name("cloud-backup.py")
helpers = runpy.run_path(str(ROOT / "backend/src/test/browser/run-account-forms.py"))
free_port = helpers["free_port"]


def command(args, env, expect=0):
    result = subprocess.run(args, cwd=ROOT, env=env, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    if result.returncode != expect:
        print(result.stdout, file=sys.stderr)
        raise AssertionError(f"Unexpected process exit code {result.returncode}; expected {expect}")
    return result.stdout


def backup_during_upload(owner, maintenance, directory, env):
    """Leave a multipart request outstanding until the Compose stop is issued."""
    shim = directory / "stop-probe"
    shim.mkdir()
    marker = shim / "stopping"
    docker = shutil.which("docker", path=env["PATH"])
    wrapper = shim / "docker"
    wrapper.write_text(f"""#!/bin/sh
case "$*" in *" stop app") touch "{marker}";; esac
exec "{docker}" "$@"
""")
    wrapper.chmod(0o700)
    token, _ = owner.request("/api/auth/csrf")
    cookie_request = urllib.request.Request(owner.origin)
    cookie_processor = next(item for item in owner.session.handlers
                            if isinstance(item, urllib.request.HTTPCookieProcessor))
    cookie_processor.cookiejar.add_cookie_header(cookie_request)
    port = urllib.parse.urlparse(owner.origin).port
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
    fixture = secrets.token_bytes(96 * 1024)
    boundary = secrets.token_hex(16)
    head = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="in-flight.bin"\r\n'
            'Content-Type: application/octet-stream\r\n\r\n').encode()
    tail = fixture + f"\r\n--{boundary}--\r\n".encode()
    conn.putrequest("POST", "/api/files")
    conn.putheader("Content-Type", f"multipart/form-data; boundary={boundary}")
    conn.putheader("Content-Length", str(len(head) + len(tail)))
    conn.putheader(token["headerName"], token["token"])
    conn.putheader("Cookie", cookie_request.get_header("Cookie"))
    conn.endheaders(head)
    process = subprocess.Popen(maintenance + ["create"], cwd=ROOT, text=True, stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT, env=dict(env, PATH=f"{shim}:{env['PATH']}"))
    file_id = None
    try:
        helpers["wait"](marker.is_file, "Backup did not reach application stop", 35)
        try:
            conn.send(tail)
            response = conn.getresponse()
            if response.status == 201:
                file_id = json.load(response)["id"]
            else:
                assert response.status in (400, 503), response.status
        except (OSError, http.client.RemoteDisconnected):
            pass
    finally:
        conn.close()
        output, _ = process.communicate(timeout=150)
    print(output, end="", flush=True)
    assert process.returncode == 0
    print(f"PASS: maintenance with an outstanding multipart request (completed={bool(file_id)})", flush=True)
    return (file_id, hashlib.sha256(fixture).hexdigest()) if file_id else None


class Client:
    def __init__(self, origin):
        self.origin = origin
        self.session = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))

    def request(self, path, status=200, method="GET", body=None, content_type="application/json", etag=None):
        headers = {"Accept": "application/json"}
        if method != "GET":
            token, _ = self.request("/api/auth/csrf")
            headers["X-CSRF-TOKEN"] = token["token"]
        if body is not None:
            headers["Content-Type"] = content_type
        if isinstance(body, dict):
            body = json.dumps(body).encode()
        if etag is not None:
            headers["If-Match"] = etag
        try:
            result = self.session.open(urllib.request.Request(self.origin + path, data=body,
                                                              headers=headers, method=method), timeout=25)
        except urllib.error.HTTPError as error:
            result = error
        with result:
            assert result.status == status, (method, path.split("?")[0], result.status, status)
            data = result.read()
            content = result.headers.get("Content-Type", "")
            return (json.loads(data) if data and "application/json" in content else data,
                    result.headers.get("ETag"))

    def login(self, email, password, register=False):
        body = {"email": email, "password": password}
        if register:
            self.request("/api/auth/register", 201, "POST", body)
        return self.request("/api/auth/login", 200, "POST", body)[0]["id"]

    def upload(self, path, name, data, folder=None, etag=None):
        boundary = secrets.token_hex(16)
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{name}"\r\n'
                'Content-Type: application/octet-stream\r\n\r\n').encode() + data + b"\r\n"
        if folder:
            body += f'--{boundary}\r\nContent-Disposition: form-data; name="folderId"\r\n\r\n{folder}\r\n'.encode()
        body += f"--{boundary}--\r\n".encode()
        return self.request(path, 201, "POST", body, f"multipart/form-data; boundary={boundary}", etag)


def main():
    os.umask(0o077)
    scratch = ROOT / "backend/.local"
    scratch.mkdir(exist_ok=True)
    clean_env = {key: os.environ[key] for key in ("PATH", "HOME", "LANG", "DOCKER_HOST", "DOCKER_CONTEXT",
                                                  "XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS")
                 if key in os.environ}
    with tempfile.TemporaryDirectory(prefix="task16-", dir=scratch) as tmp:
        directory = Path(tmp)
        backup_root = directory / "backups"
        env = dict(clean_env, BACKUP_DIRECTORY=str(backup_root),
                   BACKUP_LOCK_DIRECTORY=str(directory / "lock"),
                   BACKUP_SECONDARY_DIRECTORY=str(directory / "secondary"))
        source = "cloudbackup-test-" + secrets.token_hex(6)
        source_port = free_port()
        origin = f"http://127.0.0.1:{source_port}"
        credentials = directory / "source.env"
        credentials.write_text(f"POSTGRES_PASSWORD={secrets.token_urlsafe(24)}\n"
                               f"SERVER_PORT={source_port}\nAPP_BASE_URL={origin}\n")
        compose = ["docker", "compose", "-p", source, "--env-file", str(credentials)]
        maintenance = [sys.executable, str(CLI), "--project", source, "--env-file", str(credentials)]
        recovery = None
        try:
            command(compose + ["up", "-d", "--build", "--wait"], env)
            print("Source healthy", flush=True)
            password = secrets.token_urlsafe(24)
            accounts = [f"backup-{suffix}@example.test" for suffix in ("a", "b", "c")]
            owner = Client(origin)
            ids = [owner.login(accounts[0], password, register=True)]
            for email in accounts[1:]:
                ids.append(Client(origin).login(email, password, register=True))
            profile_token, _ = owner.request("/api/auth/csrf")
            form = urllib.request.Request(origin + "/profile", data=b"displayName=Backup+Owner",
                                          headers={"X-CSRF-TOKEN": profile_token["token"],
                                                   "Content-Type": "application/x-www-form-urlencoded"})
            with owner.session.open(form) as result:
                assert result.status == 200
            root, _ = owner.request("/api/folders", 201, "POST", {"name": "Recovery"})
            nested, _ = owner.request("/api/folders", 201, "POST", {"name": "Nested", "parentId": root["id"]})
            fixtures = [secrets.token_bytes(128 * 1024), secrets.token_bytes(64 * 1024), secrets.token_bytes(32 * 1024)]
            first, _ = owner.upload("/api/files", "revisão.bin", fixtures[0], nested["id"])
            second, _ = owner.upload("/api/files", "archive.bin", fixtures[1], root["id"])
            file_path = "/api/files/" + first["id"]
            _, etag = owner.request(file_path + "/versions")
            _, etag = owner.upload(file_path + "/versions", "revisão.bin", fixtures[2], etag=etag)
            owner.request(file_path + "/versions/1/restore", 201, "POST", {}, etag=etag)
            original_history, _ = owner.request(file_path + "/versions")
            hashes = {file_path + "/download": hashlib.sha256(fixtures[0]).hexdigest(),
                      "/api/files/" + second["id"] + "/download": hashlib.sha256(fixtures[1]).hexdigest()}
            for number, data in enumerate((fixtures[0], fixtures[2], fixtures[0]), 1):
                hashes[f"{file_path}/versions/{number}/download"] = hashlib.sha256(data).hexdigest()
            pg = ["exec", "-T", "postgres", "sh", "-ec",
                  'exec psql -XAt -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "$1"', "test"]
            command(compose + pg + ["CREATE TABLE backup_future_probe (id integer PRIMARY KEY); "
                                    "INSERT INTO backup_future_probe VALUES (16)"], env)
            command(compose + pg + [
                f"INSERT INTO password_reset_tokens VALUES (gen_random_uuid(), '{ids[0]}', "
                "repeat('a',64), now(), now()+interval '1 hour', NULL); "
                f"INSERT INTO email_change_tokens VALUES (gen_random_uuid(), '{ids[0]}', "
                "'future@example.test', repeat('b',64), 0, now(), now()+interval '1 hour', NULL)"
            ], env)

            in_flight = backup_during_upload(owner, maintenance, directory, env)
            if in_flight:
                upload_id, checksum = in_flight
                hashes[f"/api/files/{upload_id}/download"] = checksum
            completed = next(path for path in backup_root.glob("*Z-*") if not path.name.endswith(".incomplete"))
            print(command(maintenance + ["verify", completed.name], env), end="", flush=True)
            command(maintenance + ["--directory", env["BACKUP_SECONDARY_DIRECTORY"], "verify", completed.name], env)
            print("PASS: verified copy to an independent destination directory", flush=True)
            manifest = json.loads((completed / "manifest.json").read_text())
            print("Artifact bytes:", {name: entry["bytes"] for name, entry in manifest["artifacts"].items()},
                  "Storage:", manifest["storage"], flush=True)

            bad_root = directory / "corruption"
            bad = bad_root / completed.name
            bad_root.mkdir()
            shutil.copytree(completed, bad)
            with (bad / "database.dump").open("ab") as stream:
                stream.write(b"corruption fixture")
            result = command(maintenance + ["--directory", str(bad_root), "verify", bad.name], env, expect=1)
            assert "checksum mismatch" in result
            shutil.copy2(completed / "database.dump", bad / "database.dump")
            (bad / "backup-complete").unlink()
            command(maintenance + ["--directory", str(bad_root), "verify", bad.name], env, expect=1)
            print("PASS: changed dump and absent completion marker rejected", flush=True)

            with (Path(env["BACKUP_LOCK_DIRECTORY"]) / "maintenance.lock").open("a") as held:
                fcntl.flock(held, fcntl.LOCK_EX)
                assert "holds the lock" in command(maintenance + ["create"], env, expect=1)
                assert "holds the lock" in command(maintenance + ["prune", "--apply"], env, expect=1)
            shim = directory / "shim"
            shim.mkdir()
            docker = shutil.which("docker", path=env["PATH"])
            failing = shim / "docker"
            failing.write_text(f'#!/bin/sh\ncase "$*" in *"pg_dump --format"*) exit 42;; esac\nexec "{docker}" "$@"\n')
            failing.chmod(0o700)
            result = command(maintenance + ["create"], dict(env, PATH=f"{shim}:{env['PATH']}"), expect=1)
            assert "exit 42" in result
            assert len(list(backup_root.glob("*.incomplete"))) == 1
            assert command(maintenance + ["list"], env).count(completed.name) == 1
            assert Client(origin).login(accounts[0], password) == ids[0]
            print("PASS: concurrent lock, failed dump, no failed publication, and app resumption", flush=True)

            if os.getenv("TEST_BACKUP_TIMER") == "1":
                unit = source + "-timer-check"
                command(["systemd-run", "--user", "--collect", "--on-active=1s", "--timer-property=AccuracySec=1s",
                         "--unit=" + unit, "--setenv=BACKUP_DIRECTORY=" + env["BACKUP_DIRECTORY"],
                         "--setenv=BACKUP_LOCK_DIRECTORY=" + env["BACKUP_LOCK_DIRECTORY"],
                         *maintenance, "create"], env)
                helpers["wait"](lambda: len([p for p in backup_root.glob("*Z-*")
                                             if (p / "backup-complete").is_file()
                                             and not p.name.endswith(".incomplete")]) == 2,
                                "Transient scheduled backup did not publish", 90)
                scheduled = next(p for p in backup_root.glob("*Z-*") if p != completed
                                 and (p / "backup-complete").is_file())
                command(maintenance + ["verify", scheduled.name], env)
                print("PASS: transient systemd timer published a verified backup of the disposable stack", flush=True)

            print(command(maintenance + ["update"], env), end="", flush=True)
            after_update = Client(origin)
            assert after_update.login(accounts[0], password) == ids[0]
            assert hashlib.sha256(after_update.request(file_path + "/download")[0]).hexdigest() == hashes[
                file_path + "/download"]
            print("PASS: verified backup before image build and update", flush=True)

            command(compose + ["stop", "app"], env)
            port = free_port()
            print(command(maintenance + ["restore", completed.name, "--port", str(port)], env), end="", flush=True)
            state = next((backup_root / "restores").iterdir())
            recovery = ["docker", "compose", "-p", state.name, "--env-file", str(state / "compose.env"),
                        "-f", str(ROOT / "compose.yaml"), "-f", str(state / "restore.json")]
            restored_origin = f"http://127.0.0.1:{port}"
            restored = Client(restored_origin)
            assert restored.login(accounts[0], password) == ids[0]
            assert b"Backup Owner" in restored.session.open(restored_origin + "/profile").read()
            assert restored.request("/api/folders/" + nested["id"])[0]["parentId"] == root["id"]
            assert restored.request(file_path + "/versions")[0] == original_history
            for path, expected in hashes.items():
                assert hashlib.sha256(restored.request(path)[0]).hexdigest() == expected
            for email, user_id in zip(accounts[1:], ids[1:]):
                outsider = Client(restored_origin)
                assert outsider.login(email, password) == user_id
                outsider.request(file_path + "/download", 404)
                outsider.request(file_path + "/versions/1/download", 404)
                outsider.request("/api/folders/" + nested["id"], 404)
            assert command(recovery + pg + ["SELECT id FROM backup_future_probe"], env).strip() == "16"
            counts = "SELECT (SELECT count(*) FROM password_reset_tokens)+(SELECT count(*) FROM email_change_tokens)"
            assert command(recovery + pg + [counts], env).strip() == "0"
            assert command(compose + pg + [counts], env).strip() == "2"
            extra, _ = restored.upload("/api/files", "post-restore.bin", fixtures[2])
            _, etag = restored.request(file_path + "/versions")
            restored.upload(file_path + "/versions", "revisão.bin", fixtures[1], etag=etag)
            command(recovery + ["restart", "app"], env)
            command(recovery + ["up", "-d", "--wait", "--no-build"], env)
            assert restored.login(accounts[0], password) == ids[0]
            assert restored.request("/api/files/" + extra["id"] + "/download")[0] == fixtures[2]
            assert restored.request(file_path + "/versions/4/download")[0] == fixtures[1]
            print(f"PASS: three restored accounts, nested ownership, {len(hashes)} SHA-256 checks and post-restore writes",
                  flush=True)
            print("Account IDs:", ids, "folder IDs:", root["id"], nested["id"], "file IDs:", first["id"], second["id"])
            print("Reference SHA-256:", hashes)
        finally:
            if recovery is None and (backup_root / "restores").exists():
                for state in (backup_root / "restores").iterdir():
                    recovery = ["docker", "compose", "-p", state.name, "--env-file", str(state / "compose.env"),
                                "-f", str(ROOT / "compose.yaml"), "-f", str(state / "restore.json")]
            if recovery:
                command(recovery + ["down", "--volumes"], env)
            command(compose + ["down", "--volumes"], env)


if __name__ == "__main__":
    main()
