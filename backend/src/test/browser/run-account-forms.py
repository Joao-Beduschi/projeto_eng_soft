"""Run native Chrome regressions against an isolated packaged application."""
import email.policy
from email.parser import BytesParser
import os
from pathlib import Path
import re
import secrets
import shlex
import shutil
import socket
import socketserver
import subprocess
import tempfile
import threading
import time
import urllib.request

BACKEND = Path(__file__).resolve().parents[3]


class Mailbox(socketserver.StreamRequestHandler):
    def handle(self):
        self.connection.settimeout(5)
        self.wfile.write(b"220 loopback browser test\r\n")
        for line in self.rfile:
            command = line.split(maxsplit=1)[0].upper()
            if command == b"QUIT":
                self.wfile.write(b"221 closing\r\n")
                return
            if command == b"DATA":
                self.wfile.write(b"354 end with a dot\r\n")
                data = bytearray()
                for body_line in self.rfile:
                    if body_line == b".\r\n":
                        break
                    data.extend(body_line[1:] if body_line.startswith(b"..") else body_line)
                message = BytesParser(policy=email.policy.default).parsebytes(data)
                subject = message["Subject"]
                if subject in ("Confirm your Cloud Storage email change", "Redefina sua senha do Cloud Storage"):
                    body = message.get_body().get_content()
                    link = next(line.strip() for line in body.splitlines() if line.startswith("http://"))
                    target = self.server.directory / ("confirm" if subject.startswith("Confirm") else "reset")
                    staging = target.with_suffix(".partial")
                    staging.write_text(link, encoding="utf-8")
                    staging.replace(target)
            self.wfile.write(b"250 accepted\r\n")


def wait(predicate, label, seconds=25):
    for _ in range(seconds * 10):
        if predicate():
            return
        time.sleep(.1)
    raise RuntimeError(label)


def free_port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def stop(process):
    if process and process.poll() is None:
        process.terminate()
        try:
            process.wait(8)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def main():
    pg = Path(os.getenv("PG_BINDIR", "/usr/lib/postgresql/16/bin"))
    chrome = os.getenv("CHROME_BIN") or shutil.which("google-chrome") or shutil.which("chromium")
    jar = BACKEND / "target/cloud-storage-backend-1.0.0-SNAPSHOT.jar"
    if not chrome or not (pg / "initdb").is_file() or not jar.is_file():
        raise SystemExit("Required: Chrome, PostgreSQL binaries (PG_BINDIR), and the packaged backend JAR.")
    with (tempfile.TemporaryDirectory(prefix="account-browser-") as tmp,
          socketserver.TCPServer(("127.0.0.1", 0), Mailbox) as smtp):
        directory = Path(tmp)
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", directory / "cli",
                        BACKEND.parent / "DocsServer.java", BACKEND.parent / "DocsClient.java"], check=True)
        smtp.directory = directory
        smtp_thread = threading.Thread(target=smtp.serve_forever, daemon=True)
        smtp_thread.start()
        cluster = directory / "postgres"
        password = secrets.token_urlsafe(24)
        (directory / "pg-password").write_text(password + "\n")
        fixture = directory / "browser-fixture.bin"
        fixture.write_bytes(bytes(range(256)) * 1024)
        db_port = free_port()
        app = browser = None
        try:
            subprocess.run([pg / "initdb", "-D", cluster, "-U", "browser_fixture", "-A", "scram-sha-256",
                            "--pwfile", directory / "pg-password"], stdout=subprocess.DEVNULL, check=True)
            subprocess.run([pg / "pg_ctl", "-D", cluster, "-l", directory / "db.log", "-o",
                            f"-h 127.0.0.1 -p {db_port} -k {directory}", "-w", "start"],
                           stdout=subprocess.DEVNULL, check=True)
            app_port = free_port()
            origin = f"http://127.0.0.1:{app_port}"
            env = {key: os.environ[key] for key in ("PATH", "HOME", "LANG") if key in os.environ}
            env.update(DB_URL=f"jdbc:postgresql://127.0.0.1:{db_port}/postgres",
                       DB_USER="browser_fixture", DB_PASSWORD=password, STORAGE_ROOT=str(directory / "storage"),
                       APP_BASE_URL=origin, SMTP_HOST="127.0.0.1", SMTP_PORT=str(smtp.server_address[1]),
                       SMTP_FROM="noreply@example.test", SMTP_AUTH="false", SMTP_STARTTLS="false")
            def start_app(application_jar):
                started = time.monotonic()
                with (directory / "app.log").open("a") as log:
                    process = subprocess.Popen(["java", "-jar", application_jar, "--server.address=127.0.0.1",
                                                f"--server.port={app_port}"], env=env, stdout=log, stderr=log)

                def ready():
                    if process.poll() is not None:
                        raise RuntimeError("Isolated application exited during startup")
                    try:
                        with urllib.request.urlopen(origin + "/", timeout=1) as response:
                            return response.status == 200
                    except OSError:
                        return False

                try:
                    wait(ready, "Isolated application did not become ready", 40)
                except Exception:
                    stop(process)
                    raise
                print(f"Application startup to HTTP response: {time.monotonic() - started:.2f} s", flush=True)
                return process

            prior_jar = os.getenv("PRIOR_APP_JAR")
            app = start_app(prior_jar or jar)
            def start_browser(profile_name):
                profile = directory / profile_name
                process = subprocess.Popen([chrome, "--headless", "--remote-debugging-port=0",
                                            "--no-first-run", f"--user-data-dir={profile}",
                                            *shlex.split(os.getenv("CHROME_FLAGS", "")), "about:blank"],
                                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                port_file = profile / "DevToolsActivePort"
                try:
                    wait(port_file.is_file, "Chrome DevTools port did not appear")
                    return process, re.match(r"\d+", port_file.read_text()).group()
                except Exception:
                    stop(process)
                    raise

            browser, port = start_browser("chrome")
            command = ["node", Path(__file__).with_name("account-forms.mjs"), origin, port, directory]
            if prior_jar:
                subprocess.run([*command, "upgrade-seed"], check=True, timeout=120)
                stop(app)
                app = start_app(jar)
                stop(browser)
                browser, command[3] = start_browser("chrome-upgraded")
                subprocess.run([*command, "upgrade-check"], check=True, timeout=120)
            else:
                subprocess.run(command, check=True, timeout=120)
                stop(app)
                app = start_app(jar)
                subprocess.run([*command, "restart"], check=True, timeout=120)
        finally:
            stop(browser)
            stop(app)
            if (cluster / "postmaster.pid").exists():
                subprocess.run([pg / "pg_ctl", "-D", cluster, "-m", "fast", "-w", "stop"],
                               stdout=subprocess.DEVNULL, check=True)
            smtp.shutdown()
            smtp_thread.join()


if __name__ == "__main__":
    main()
