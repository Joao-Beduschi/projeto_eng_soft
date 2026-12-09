"""Exercise the packaged image and preserve fixture data through Compose replacements."""
import json
import os
from pathlib import Path
import re
import runpy
import secrets
import shutil
import subprocess
import tempfile

helpers = runpy.run_path(str(Path(__file__).with_name("run-account-forms.py")))
free_port, wait, stop = (helpers[name] for name in ("free_port", "wait", "stop"))
ROOT = Path(__file__).resolve().parents[4]


def main():
    chrome = os.getenv("CHROME_BIN") or shutil.which("google-chrome") or shutil.which("chromium")
    if not chrome:
        raise SystemExit("Chrome or Chromium is required")

    scratch = ROOT / "backend" / ".local"
    scratch.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="cloud-compose-", dir=scratch) as temp:
        directory = Path(temp)
        project = "cloudtest" + secrets.token_hex(5)
        port, mail_port = free_port(), free_port()
        origin = f"http://127.0.0.1:{port}"
        # Use only disposable values. Avoid importing the repository .env or its SMTP settings.
        env = {key: os.environ[key] for key in ("PATH", "HOME", "LANG", "DOCKER_HOST", "DOCKER_CONTEXT")
               if key in os.environ}
        config = directory / "compose.env"
        config.write_text(f"POSTGRES_PASSWORD={secrets.token_urlsafe(32)}\nSERVER_PORT={port}\n"
                          f"MAILPIT_PORT={mail_port}\nAPP_BASE_URL={origin}\n"
                          "SMTP_HOST=example.invalid\nSMTP_USERNAME=fixture\n"
                          f"SMTP_PASSWORD={secrets.token_urlsafe(32)}\nSMTP_FROM=noreply@example.test\n")
        command = ["docker", "compose", "--env-file", config, "-p", project, "-f", ROOT / "compose.yaml"]
        with_mail = [*command, "-f", ROOT / "compose.mailpit.yaml"]
        (directory / "browser-fixture.bin").write_bytes(secrets.token_bytes(256 * 1024))
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", directory / "cli",
                        ROOT / "DocsClient.java", ROOT / "DocsServer.java"], check=True)

        def compose(*args, mail=True, capture=False):
            result = subprocess.run([*(with_mail if mail else command), *args], cwd=ROOT, env=env,
                                    check=True, text=True, stdout=subprocess.PIPE if capture else None)
            return result.stdout.strip() if capture else None

        def app_id():
            return compose("ps", "-q", "app", capture=True)

        def browser_check(label, phase=None):
            profile = directory / label
            browser = subprocess.Popen([chrome, "--headless", "--remote-debugging-port=0", "--no-first-run",
                                        f"--user-data-dir={profile}", "about:blank"],
                                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            try:
                port_file = profile / "DevToolsActivePort"
                wait(port_file.is_file, "Chrome DevTools unavailable")
                debug_port = re.match(r"\d+", port_file.read_text()).group()
                run_env = dict(env, TEST_MAILPIT_ORIGIN=f"http://127.0.0.1:{mail_port}",
                               TEST_STORAGE_CONTAINER_ID=app_id())
                subprocess.run(["node", Path(__file__).with_name("account-forms.mjs"),
                                origin, debug_port, directory, *([phase] if phase else [])],
                               env=run_env, check=True, timeout=180)
                print(f"PASS: {label}", flush=True)
            finally:
                stop(browser)

        try:
            compose("up", "-d", "--build", "--wait", mail=False)
            assert not compose("ps", "-q", "mailpit", capture=True)
            db_id = compose("ps", "-q", "postgres", capture=True)
            ports = subprocess.check_output(["docker", "inspect", "--format",
                                             "{{json .HostConfig.PortBindings}}", db_id], env=env, text=True)
            assert not json.loads(ports)
            assert compose("exec", "-T", "app", "id", "-u", capture=True) == "10001"
            compose("exec", "-T", "app", "sh", "-c", "test -w /app/storage && ! command -v mvn && ! command -v javac")
            print("PASS: ordinary stack ready, PostgreSQL unpublished, non-root Java-only runtime", flush=True)
            compose("up", "-d", "--wait")
            browser_check("fresh-Mailpit-stack")

            old_app = app_id()
            compose("up", "-d", "--wait", "--force-recreate", "--no-deps", "app")
            assert app_id() != old_app
            browser_check("application-recreated", "container-restart")

            compose("stop", "app")
            compose("up", "-d", "--wait", "--force-recreate", "--no-deps", "postgres")
            assert compose("ps", "-q", "postgres", capture=True) != db_id
            compose("up", "-d", "--wait")
            browser_check("postgres-recreated", "container-restart")

            compose("down")
            compose("up", "-d", "--wait")
            browser_check("stack-recreated", "container-restart")

            old_app = app_id()
            compose("build", "--no-cache", "app")
            compose("up", "-d", "--wait", "--force-recreate", "--no-deps", "app")
            assert app_id() != old_app
            browser_check("image-rebuilt", "container-restart")
            compose("images", "app")
        finally:
            # This random project owns only disposable fixtures. Never reuse an existing
            # project name or real volume in this test.
            compose("down", "--volumes")


if __name__ == "__main__":
    main()
