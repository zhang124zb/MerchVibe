#!/usr/bin/env python3
"""Own and operate this extracted native Linux application's processes."""
import argparse
import contextlib
import json
import os
import re
import shutil
import signal
import socket
import subprocess
import sys
import time
from pathlib import Path
from urllib.request import ProxyHandler, build_opener

from access import frontend_access
from setup import (SHARED_SERVICE_SETTINGS, USER_SERVICE_SETTINGS, WORKER_SERVICE_SETTINGS,
                   discover_pg_bin, read_json, state_path)

ROOT = Path(__file__).resolve().parents[3]
STATE = ROOT / "state"
ROLES = ("user-api", "admin-api", "worker", "web", "admin-web")
PORTS = {"user-api": "userPort", "admin-api": "adminPort", "worker": "workerPort", "web": "webPort", "admin-web": "adminWebPort"}
LOCAL_HTTP = build_opener(ProxyHandler({}))


def private_dir(path):
    if path.is_symlink() or not path.resolve().is_relative_to(ROOT):
        raise RuntimeError("Private application directories must stay inside this extracted folder.")
    path.mkdir(mode=0o700, parents=True, exist_ok=True)
    os.chmod(path, 0o700)


def write_json(path, value):
    private_dir(path.parent)
    temporary = path.with_name(path.name + "." + str(os.getpid()) + ".tmp")
    fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as output:
            json.dump(value, output, ensure_ascii=False, indent=2)
            output.write("\n")
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)


def local_path(value):
    if STATE.is_symlink():
        raise RuntimeError("The state directory cannot be a symbolic link.")
    return state_path(ROOT, value)


def runtime(require_initialized=True):
    path = STATE / "runtime.json"
    if not path.is_file():
        raise RuntimeError("Run bash start.sh first to initialize this machine.")
    data = json.loads(path.read_text(encoding="utf-8"))
    if (data.get("version") != 1 or (require_initialized and not data.get("initialized"))
            or data.get("postgres", {}).get("host") != "127.0.0.1"):
        raise RuntimeError("Runtime initialization has not completed.")
    ports = [int(data["postgres"]["port"])] + [int(data["app"][key]) for key in PORTS.values()]
    if len(set(ports)) != len(ports) or any(not 1024 <= port <= 65535 for port in ports):
        raise RuntimeError("Runtime ports are invalid or duplicated.")
    for key in ("dataDirectory", "mediaDirectory", "providerSecretDirectory"):
        local_path(data[key])
    return data


def java():
    home = os.environ.get("JAVA_HOME")
    binary = str(Path(home) / "bin/java") if home else shutil.which("java")
    if not binary or not Path(binary).is_file():
        raise RuntimeError("Java 21 or newer is required; run the dependency installer first.")
    return str(Path(binary).resolve())


def env_file(path):
    result = {}
    if not path.is_file():
        return result
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        match = re.fullmatch(r"\s*(STUDIO_[A-Z0-9_]+)\s*=(.*)", line)
        if not match:
            raise RuntimeError("Invalid configuration line in .env.local.")
        key, value = match.groups()
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in {"\"", "'"}:
            value = value[1:-1]
        if key in result:
            raise RuntimeError("Duplicate configuration name in .env.local.")
        result[key] = value
    return result


def web_access(config):
    return frontend_access(config["app"]["webPort"], config.get("publicUrl", ""))


def backend_profile(name, config):
    if name == "user-api" and web_access(config).public_origin.startswith("https://"):
        return "--spring.profiles.active=release,user-api"
    return "--spring.profiles.active=release,local," + name


def role_environment(name, config):
    environment = {key: value for key, value in os.environ.items() if not key.startswith("STUDIO_") and key != "DEEPSEEK_API_KEY"}
    credentials = config["roles"][name]
    environment.update({
        "STUDIO_JDBC_URL": "jdbc:postgresql://127.0.0.1:" + str(config["postgres"]["port"]) + "/" + config["postgres"]["database"],
        "STUDIO_DB_USER": credentials["username"], "STUDIO_DB_PASSWORD": credentials["password"],
        "STUDIO_USER_ORIGIN": "http://127.0.0.1:" + str(config["app"]["webPort"]),
        "STUDIO_ADMIN_ORIGIN": "http://127.0.0.1:" + str(config["app"]["adminWebPort"]),
        "STUDIO_MEDIA_DIR": str(local_path(config["mediaDirectory"])),
        "STUDIO_PROVIDER_SECRET_DIR": str(local_path(config["providerSecretDirectory"])),
        "STUDIO_PROVIDER_MASTER_KEY": (STATE / "provider-master.key").read_text(encoding="utf-8").strip(),
        "STUDIO_ADMIN_REF_KEY": config["adminRefKey"],
        "STUDIO_LOCAL_ADMIN_EMAIL": config["localAdminEmail"],
        "STUDIO_LOCAL_ADMIN_EMAILS": ",".join(config.get("localAdminEmails", [config["localAdminEmail"]])),
        "STUDIO_DB_POOL_SIZE": "4", "STUDIO_BIND_ADDRESS": "127.0.0.1",
        "STUDIO_PROVIDER_ALIASES": "", "STUDIO_ARK_ALIASES": "",
    })
    for field, setting in {
        "providerAllowedHosts": "STUDIO_PROVIDER_ALLOWED_HOSTS", "providerDownloadHosts": "STUDIO_PROVIDER_DOWNLOAD_HOSTS",
        "arkDownloadHosts": "STUDIO_ARK_DOWNLOAD_HOSTS", "tokenPlanDownloadHosts": "STUDIO_TOKEN_PLAN_DOWNLOAD_HOSTS",
    }.items():
        if config.get(field):
            environment[setting] = str(config[field])
    # The package imports only operational settings, never foreign process/database/path values.
    settings = read_json(STATE / "service-env.json")
    settings.update(env_file(ROOT / ".env.local"))
    allowed = SHARED_SERVICE_SETTINGS
    if name == "user-api":
        allowed = allowed | USER_SERVICE_SETTINGS | {"STUDIO_EMAIL_VERIFICATION_KEY"}
        environment["STUDIO_REFERENCE_IMAGE_UPLOAD"] = "true"
        if not web_access(config).public_origin:
            environment["STUDIO_BILLING_SANDBOX_ENABLED"] = "true"
    elif name == "worker":
        allowed = allowed | WORKER_SERVICE_SETTINGS
    for key in allowed:
        if key in settings:
            environment[key] = settings[key]
    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg or not shutil.which("ffprobe"):
        raise RuntimeError("FFmpeg and ffprobe are required; run the dependency installer first.")
    environment["STUDIO_FFMPEG_BIN"] = ffmpeg
    environment["STUDIO_VIDEO_EDIT_FFMPEG_BIN"] = ffmpeg
    return environment


def specification(name, config):
    if name in {"user-api", "admin-api", "worker"}:
        jar = str((ROOT / "artifacts/backend/studio-backend.jar").resolve())
        profile = backend_profile(name, config)
        args = [java(), "-jar", jar, profile, "--server.address=127.0.0.1", "--server.port=" + str(config["app"][PORTS[name]])]
        if name == "user-api" and web_access(config).public_origin:
            args.append("--server.forward-headers-strategy=native")
        if name == "worker":
            args.append("--spring.main.web-application-type=servlet")
        return args, [jar, profile, "--server.address=127.0.0.1"], role_environment(name, config)
    app = "web" if name == "web" else "admin"
    script = str((ROOT / "deploy/linux/bin/web-server.py").resolve())
    args = [sys.executable, script, "--root", str(ROOT), "--app", app, "--port", str(config["app"][PORTS[name]]),
        "--api-port", str(config["app"]["userPort" if app == "web" else "adminPort"])]
    if app == "web" and web_access(config).public_origin:
        args.extend(("--public-url", web_access(config).public_origin))
    return args, [script, str(ROOT), "--app", app], os.environ.copy()


def ownership_markers(name, config):
    if name in {"user-api", "admin-api", "worker"}:
        return [str((ROOT / "artifacts/backend/studio-backend.jar").resolve()),
            backend_profile(name, config), "--server.address=127.0.0.1"]
    return [str((ROOT / "deploy/linux/bin/web-server.py").resolve()), str(ROOT), "--app", "web" if name == "web" else "admin"]


def process_identity(pid):
    try:
        folder = Path("/proc") / str(pid)
        if folder.stat().st_uid != os.getuid():
            return None
        stat = (folder / "stat").read_text()
        fields = stat[stat.rfind(")") + 2:].split()
        if fields[0] == "Z":
            return None
        command = (folder / "cmdline").read_bytes().split(b"\0")
        return {"ticks": fields[19], "command": [part.decode(errors="replace") for part in command if part],
            "executable": str((folder / "exe").resolve()),
            "bootId": Path("/proc/sys/kernel/random/boot_id").read_text().strip()}
    except (OSError, IndexError, ValueError):
        return None


def manifest_path(name):
    return STATE / "services" / (name + ".json")


def owned(name, config):
    path = manifest_path(name)
    if not path.is_file():
        return None
    saved = json.loads(path.read_text(encoding="utf-8"))
    if saved.get("version") != 1 or saved.get("name") != name or saved.get("root") != str(ROOT) or saved.get("ownerId") != config["ownerId"] or not isinstance(saved.get("pid"), int):
        return None
    actual = process_identity(saved["pid"])
    if not actual or any(actual.get(key) != saved.get(key) for key in ("ticks", "bootId", "executable")):
        return None
    markers = ownership_markers(name, config)
    if not all(marker in actual["command"] for marker in markers):
        return None
    return saved["pid"]


def port_free(port, host="127.0.0.1"):
    with socket.socket(socket.AF_INET6 if host == "::" else socket.AF_INET) as test:
        try:
            test.bind((host, port))
        except OSError:
            raise RuntimeError("Port " + str(port) + " is already used by another instance.") from None


def start_one(name, config):
    if owned(name, config):
        print("Reusing " + name + ".", flush=True)
        return False
    host = web_access(config).bind if name == "web" else "127.0.0.1"
    port_free(int(config["app"][PORTS[name]]), host)
    args, markers, environment = specification(name, config)
    private_dir(STATE / "logs")
    log = STATE / "logs" / (name + ".log")
    fd = os.open(log, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
    with os.fdopen(fd, "ab", buffering=0) as output:
        process = subprocess.Popen(args, cwd=ROOT, env=environment, stdin=subprocess.DEVNULL,
            stdout=output, stderr=output, start_new_session=True, close_fds=True)
    actual = None
    for _ in range(40):
        actual = process_identity(process.pid)
        if actual and all(marker in actual["command"] for marker in markers):
            break
        time.sleep(.025)
    if not actual or not all(marker in actual["command"] for marker in markers):
        if process.poll() is None:
            process.terminate()
            process.wait(timeout=10)
        raise RuntimeError(name + " exited before process identity could be recorded.")
    write_json(manifest_path(name), {"version": 1, "name": name, "root": str(ROOT), "ownerId": config["ownerId"],
        "pid": process.pid, "ticks": actual["ticks"], "bootId": actual["bootId"], "executable": actual["executable"]})
    print("Starting " + name + ".", flush=True)
    return True


def wait_ready(name, config, seconds=120):
    endpoint = "/actuator/health" if name in {"user-api", "admin-api", "worker"} else "/"
    url = "http://127.0.0.1:" + str(config["app"][PORTS[name]]) + endpoint
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if not owned(name, config):
            raise RuntimeError(name + " exited. Inspect state/logs/" + name + ".log.")
        try:
            with LOCAL_HTTP.open(url, timeout=2) as response:
                if response.status == 200:
                    return
        except OSError:
            pass
        time.sleep(.25)
    raise RuntimeError(name + " was not ready in time. Inspect its log.")


def stop_one(name, config):
    pid = owned(name, config)
    if not pid:
        manifest_path(name).unlink(missing_ok=True)
        return
    os.kill(pid, signal.SIGTERM)
    deadline = time.monotonic() + 20
    while time.monotonic() < deadline and owned(name, config):
        time.sleep(.2)
    if owned(name, config) == pid:
        os.kill(pid, signal.SIGKILL)
    manifest_path(name).unlink(missing_ok=True)
    print("Stopped " + name + ".", flush=True)


def stop_postgres(config):
    data = local_path(config["dataDirectory"])
    pid_file = data / "postmaster.pid"
    if not pid_file.is_file():
        return
    lines = pid_file.read_text().splitlines()
    if len(lines) < 4 or Path(lines[1]).resolve() != data or int(lines[3]) != int(config["postgres"]["port"]):
        raise RuntimeError("PostgreSQL ownership cannot be verified; it was not stopped.")
    actual = process_identity(int(lines[0]))
    if not actual:
        return
    if str(data) not in actual["command"] or "-D" not in actual["command"]:
        raise RuntimeError("PostgreSQL command does not belong to this data directory.")
    pg_ctl = Path(actual["executable"]).parent / "pg_ctl"
    if not pg_ctl.is_file():
        pg_ctl = discover_pg_bin() / "pg_ctl"
    result = subprocess.run([str(pg_ctl), "-D", str(data), "-m", "fast", "-w", "stop"],
        stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    if result.returncode:
        raise RuntimeError("PostgreSQL could not stop cleanly; data was retained.")
    print("Stopped postgres.", flush=True)


def run_helper(script, log_name):
    private_dir(STATE / "logs")
    path = STATE / "logs" / log_name
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
    with os.fdopen(fd, "ab", buffering=0) as output:
        result = subprocess.run([sys.executable, str(ROOT / "deploy/linux/bin" / script), "--root", str(ROOT)],
            cwd=ROOT, stdin=subprocess.DEVNULL, stdout=output, stderr=output)
    if result.returncode:
        raise RuntimeError(script + " failed. Inspect state/logs/" + log_name + ".")


@contextlib.contextmanager
def locked():
    import fcntl
    private_dir(STATE)
    fd = os.open(STATE / "services.lock", os.O_RDWR | os.O_CREAT, 0o600)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX)
        yield
    finally:
        os.close(fd)


def start():
    print("Preparing this machine's database and accounts...", flush=True)
    run_helper("setup.py", "setup.log")
    config = runtime()
    public_url = os.environ.get("MERCHVIBE_PUBLIC_URL", config.get("publicUrl", ""))
    access = frontend_access(config["app"]["webPort"], public_url)
    if access.public_origin != config.get("publicUrl", ""):
        if any(owned(name, config) for name in ROLES):
            raise RuntimeError("Stop the running instance before changing MERCHVIBE_PUBLIC_URL.")
        config["publicUrl"] = access.public_origin
        write_json(STATE / "runtime.json", config)
    started = []
    try:
        for name in ROLES:
            if start_one(name, config):
                started.append(name)
        for name in ROLES:
            wait_ready(name, config)
        print("Restoring the packaged provider settings...", flush=True)
        run_helper("import-config.py", "import.log")
        print("Client ready: " + access.display_origin, flush=True)
        print("Admin ready: http://127.0.0.1:" + str(config["app"]["adminWebPort"]), flush=True)
        print("Account details: state/测试账号.md", flush=True)
        print("For remote administration, forward the loopback admin port over SSH.", flush=True)
    except BaseException:
        for name in reversed(started):
            stop_one(name, config)
        raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["start", "stop", "status"])
    args = parser.parse_args()
    if sys.platform != "linux" or os.geteuid() == 0:
        parser.error("Run this application as a normal Linux user, not root.")
    os.umask(0o077)
    with locked():
        if args.action == "start":
            start()
        elif args.action == "stop":
            config = runtime(require_initialized=False)
            for name in reversed(ROLES):
                stop_one(name, config)
            stop_postgres(config)
            print("Services stopped. Database, accounts, media and settings were retained.")
        else:
            config = runtime()
            running = True
            for name in ROLES:
                pid = owned(name, config)
                print(name + ": " + ("running pid=" + str(pid) if pid else "stopped"))
                running = running and bool(pid)
            if not running:
                return 1
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (RuntimeError, OSError, ValueError, KeyError, json.JSONDecodeError) as failure:
        print("Native service operation failed: " + str(failure), file=sys.stderr)
        raise SystemExit(1)
