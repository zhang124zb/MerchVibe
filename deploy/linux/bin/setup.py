#!/usr/bin/env python3
"""Prepare a dedicated native Linux database and per-install application accounts."""
from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path, PureWindowsPath
import re
import secrets
import shutil
import socket
import subprocess
import sys
import uuid
import zipfile

from access import frontend_access

ROOT = Path(__file__).resolve().parents[3]
ROLE_NAMES = {
    "migration": "studio_migrator", "user-api": "studio_user_api",
    "admin-api": "studio_admin_api", "worker": "studio_worker",
    "provision-user": "studio_provision_user", "provision-admin": "studio_provision_admin",
}
ACCOUNT_DEFINITIONS = {
    "user": ("test@guangxu.local", "测试用户", "USER"),
    "free": ("free-tester@guangxu.local", "免费测试用户", "USER"),
    "admin": ("admin@guangxu.local", "本机管理员", "ADMIN"),
    "publisher": ("publisher@guangxu.local", "发布员", "PUBLISHER"),
    "support": ("support@guangxu.local", "客服", "SUPPORT"),
}
PORTABLE_PROVIDER_FILE = "test-config/providers.json"
SHARED_SERVICE_SETTINGS = {
    "STUDIO_PROVIDER_ALLOWED_HOSTS", "STUDIO_PROVIDER_DOWNLOAD_HOSTS", "STUDIO_COMMERCE_CAPTIONS_POINTS",
    "STUDIO_COMMERCE_ADVANCED_STYLE_POINTS", "STUDIO_COMMERCE_LOGO_POINTS", "STUDIO_COMMERCE_MUSIC_POINTS",
}
USER_SERVICE_SETTINGS = {
    "STUDIO_REGISTRATION_ENABLED", "STUDIO_PASSWORD_RESET_ENABLED", "STUDIO_MAIL_HOST", "STUDIO_MAIL_PORT",
    "STUDIO_MAIL_SECURITY", "STUDIO_MAIL_FROM", "STUDIO_MAIL_USERNAME", "STUDIO_MAIL_PASSWORD",
    "STUDIO_AUDIO_SPEECH_PROVIDER", "STUDIO_VOICE_DRAFT_MODEL", "STUDIO_COSYVOICE_WORKSPACE_ID",
    "STUDIO_COSYVOICE_API_KEY", "DEEPSEEK_API_KEY",
}
WORKER_SERVICE_SETTINGS = {
    "STUDIO_" + provider + "_DOWNLOAD_HOSTS"
    for provider in ("ARK", "TOKEN_PLAN", "QWEN_METERED", "MINIMAX", "KLING", "ZHIPU", "TOKENDANCE")
}


class SetupError(RuntimeError):
    pass


def write_json(path: Path, value: object) -> None:
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    temporary = path.with_name(path.name + "." + str(os.getpid()) + ".tmp")
    try:
        fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as stream:
            json.dump(value, stream, ensure_ascii=False, indent=2)
            stream.write("\n")
        os.replace(temporary, path)
        os.chmod(path, 0o600)
    finally:
        if temporary.exists():
            temporary.unlink()


def read_json(path: Path) -> dict:
    with path.open(encoding="utf-8-sig") as stream:
        result = json.load(stream)
    if not isinstance(result, dict):
        raise SetupError("Expected a JSON object in local configuration")
    return result


def contained(root: Path, relative: str) -> Path:
    if not relative or Path(relative).is_absolute() or PureWindowsPath(relative).drive or "\\" in relative:
        raise SetupError("Runtime data paths must be relative to the unpacked application")
    path = (root / relative).resolve()
    try:
        path.relative_to(root.resolve())
    except ValueError as error:
        raise SetupError("Runtime data path escapes the application directory") from error
    return path


def state_path(root: Path, relative: str) -> Path:
    path = contained(root, relative)
    if path == root / "state" or not path.is_relative_to(root / "state"):
        raise SetupError("Runtime data paths must be inside this application's state directory")
    return path


def portable_service_environment(provider_config: dict) -> dict[str, str]:
    values = provider_config.get("serviceEnv", {})
    if not isinstance(values, dict):
        raise SetupError("Invalid portable service configuration")
    selected = {}
    for key in SHARED_SERVICE_SETTINGS | USER_SERVICE_SETTINGS | WORKER_SERVICE_SETTINGS:
        if key in values:
            value = values[key]
            if not isinstance(value, str) or "\x00" in value:
                raise SetupError("Invalid portable service setting: " + key)
            selected[key] = value
    if selected.get("STUDIO_MAIL_HOST"):
        selected["STUDIO_EMAIL_VERIFICATION_KEY"] = base64.b64encode(secrets.token_bytes(32)).decode("ascii")
    return selected


def discover_pg_bin() -> Path:
    candidates: list[Path] = []
    configured = os.environ.get("MERCHVIBE_PG_BIN")
    if configured:
        candidates.append(Path(configured))
    for name in ("pg_config", "postgres", "initdb"):
        executable = shutil.which(name)
        if not executable:
            continue
        if name == "pg_config":
            output = subprocess.run([executable, "--bindir"], capture_output=True, text=True, check=False)
            if output.returncode == 0:
                candidates.append(Path(output.stdout.strip()))
        else:
            candidates.append(Path(executable).resolve().parent)
    directory = Path("/usr/lib/postgresql")
    if directory.is_dir():
        candidates.extend(sorted((entry / "bin" for entry in directory.iterdir()),
            key=lambda item: int(item.parent.name) if item.parent.name.isdigit() else 0, reverse=True))
    for candidate in candidates:
        if all((candidate / tool).is_file() for tool in ("postgres", "pg_ctl", "initdb", "pg_isready")):
            return candidate.resolve()
    raise SetupError("PostgreSQL server tools are missing; run install-deps.sh or set MERCHVIBE_PG_BIN")


def java_tools() -> tuple[str, str]:
    home = os.environ.get("JAVA_HOME")
    java = str(Path(home) / "bin/java") if home else shutil.which("java")
    javac = str(Path(home) / "bin/javac") if home else shutil.which("javac")
    if not java or not javac or not Path(java).is_file() or not Path(javac).is_file():
        raise SetupError("A Java 21 or newer JDK is required; run install-deps.sh")
    output = subprocess.run([java, "-version"], capture_output=True, text=True, check=False)
    match = re.search(r'version "(\d+)', output.stderr + output.stdout)
    if output.returncode != 0 or not match or int(match.group(1)) < 21:
        raise SetupError("Java 21 or newer is required")
    return java, javac


def run(command: list[str], log: Path, env: dict | None = None, timeout: int = 120,
        capture: bool = False) -> str:
    environment = os.environ.copy()
    if env:
        environment.update({key: str(value) for key, value in env.items()})
    if capture:
        completed = subprocess.run(command, env=environment, capture_output=True, text=True, timeout=timeout)
        if completed.returncode:
            raise SetupError("Local setup helper failed; inspect state/logs/setup.log")
        return completed.stdout.strip()
    log.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    with log.open("a", encoding="utf-8") as output:
        os.chmod(log, 0o600)
        completed = subprocess.run(command, env=environment, stdout=output, stderr=subprocess.STDOUT, timeout=timeout)
    if completed.returncode:
        raise SetupError("Local setup command failed; inspect state/logs/setup.log")
    return ""


def new_runtime(root: Path, provider_config: dict) -> dict:
    value = os.environ.get("MERCHVIBE_PORT_OFFSET", "0")
    try:
        offset = int(value)
    except ValueError as error:
        raise SetupError("MERCHVIBE_PORT_OFFSET must be an integer from 0 to 45000") from error
    if offset < 0 or offset > 45000:
        raise SetupError("MERCHVIBE_PORT_OFFSET must be an integer from 0 to 45000")
    defaults = {"userPort": 8080, "adminPort": 8081, "workerPort": 8082, "webPort": 5173, "adminWebPort": 5174}
    ports = [15433 + offset] + [port + offset for port in defaults.values()]
    for port in ports:
        with socket.socket() as check:
            try:
                check.bind(("127.0.0.1", port))
            except OSError as error:
                raise SetupError("A required local port is occupied; stop the other instance or choose MERCHVIBE_PORT_OFFSET") from error
    runtime = {
        "version": 1, "initialized": False, "ownerId": str(uuid.uuid4()),
        "postgresBin": "system", "dataDirectory": "state/postgres/data",
        "mediaDirectory": "state/media", "providerSecretDirectory": "state/providers",
        "postgres": {"host": "127.0.0.1", "port": 15433 + offset, "database": "merchvibe",
                     "username": "merchvibe_owner", "password": secrets.token_hex(32)},
        "roles": {role: {"username": username, "password": secrets.token_hex(32)} for role, username in ROLE_NAMES.items()},
        "app": {name: port + offset for name, port in defaults.items()},
        "localAdminEmail": ACCOUNT_DEFINITIONS["admin"][0],
        "localAdminEmails": [ACCOUNT_DEFINITIONS[kind][0] for kind in ("admin", "publisher", "support")],
        "adminRefKey": base64.b64encode(secrets.token_bytes(32)).decode("ascii"),
        "providerMasterConfigured": True,
    }
    for field in ("providerAllowedHosts", "providerDownloadHosts", "arkDownloadHosts", "tokenPlanDownloadHosts"):
        if provider_config.get("runtime", {}).get(field):
            configured = provider_config["runtime"][field]
            runtime[field] = ",".join(configured) if isinstance(configured, list) else str(configured)
    return runtime


def validate_runtime(root: Path, runtime: dict) -> None:
    if runtime.get("version") != 1 or runtime.get("postgres", {}).get("host") != "127.0.0.1":
        raise SetupError("Unsupported native runtime configuration")
    uuid.UUID(runtime["ownerId"])
    ports = [runtime["postgres"]["port"]] + list(runtime["app"].values())
    if len(set(ports)) != 6 or any(not isinstance(port, int) or not 1024 <= port <= 65535 for port in ports):
        raise SetupError("All six native service ports must be distinct and between 1024 and 65535")
    for field in ("dataDirectory", "mediaDirectory", "providerSecretDirectory"):
        state_path(root, runtime[field])
    for key, expected in ROLE_NAMES.items():
        role = runtime["roles"][key]
        if role.get("username") != expected or not re.fullmatch(r"[a-f0-9]{64}", role.get("password", "")):
            raise SetupError("Local database roles are invalid; existing state was preserved")


def start_postgres(root: Path, runtime: dict, pg: Path, log: Path) -> None:
    data = state_path(root, runtime["dataDirectory"])
    data.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    if not (data / "PG_VERSION").is_file():
        password_file = root / "state/initdb-password.tmp"
        try:
            fd = os.open(password_file, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(fd, "w", encoding="utf-8") as stream:
                stream.write(runtime["postgres"]["password"])
            run([str(pg / "initdb"), "-D", str(data), "-U", runtime["postgres"]["username"],
                 "--encoding=UTF8", "--locale=C", "--auth=scram-sha-256", "--pwfile=" + str(password_file)], log)
        finally:
            password_file.unlink(missing_ok=True)
    status = subprocess.run([str(pg / "pg_ctl"), "-D", str(data), "status"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    if status.returncode:
        with socket.socket() as check:
            try:
                check.bind(("127.0.0.1", runtime["postgres"]["port"]))
            except OSError as error:
                raise SetupError("The native database port belongs to another process") from error
        pg_log = root / "state/logs/postgres.log"
        pg_log.touch(mode=0o600, exist_ok=True)
        run([str(pg / "pg_ctl"), "-D", str(data), "-l", str(pg_log), "-w", "-t", "60",
             "-o", "-h 127.0.0.1 -p " + str(runtime["postgres"]["port"]) + " -k ''", "start"], log, timeout=75)
    ready = subprocess.run([str(pg / "pg_isready"), "-h", "127.0.0.1", "-p", str(runtime["postgres"]["port"]),
                            "-d", "postgres"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    if ready.returncode:
        raise SetupError("The dedicated native database is not ready")


def helper_classpath(root: Path, java: str, javac: str, log: Path) -> str:
    jar = root / "artifacts/backend/studio-backend.jar"
    if not jar.is_file():
        raise SetupError("The compiled backend JAR is missing")
    work = root / "state/setup"
    work.mkdir(parents=True, exist_ok=True, mode=0o700)
    checksum = hashlib.sha256(jar.read_bytes()).hexdigest()
    stamp = work / "backend.sha256"
    if not stamp.is_file() or stamp.read_text(encoding="ascii").strip() != checksum:
        for child in (work / "BOOT-INF/classes", work / "BOOT-INF/lib"):
            if child.exists():
                shutil.rmtree(child)
        with zipfile.ZipFile(jar) as archive:
            for entry in archive.infolist():
                if not entry.filename.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/")) or entry.is_dir():
                    continue
                target = contained(work, entry.filename)
                target.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
                with archive.open(entry) as source, target.open("wb") as destination:
                    shutil.copyfileobj(source, destination)
        stamp.write_text(checksum + "\n", encoding="ascii")
        os.chmod(stamp, 0o600)
    classpath = os.pathsep.join((str(work), str(work / "BOOT-INF/classes"), str(work / "BOOT-INF/lib/*")))
    source = root / "scripts/java/LocalDatabase.java"
    if not source.is_file():
        raise SetupError("LocalDatabase.java bootstrap helper is missing")
    run([javac, "--release", "21", "-encoding", "UTF-8", "-cp", classpath, "-d", str(work), str(source)], log)
    return classpath


def role_env(runtime: dict, role: str) -> dict:
    return {"STUDIO_JDBC_URL": "jdbc:postgresql://127.0.0.1:" + str(runtime["postgres"]["port"]) + "/" + runtime["postgres"]["database"],
            "STUDIO_DB_USER": runtime["roles"][role]["username"], "STUDIO_DB_PASSWORD": runtime["roles"][role]["password"]}


def account_guide(root: Path, runtime: dict, accounts: dict, user_url: str) -> None:
    lines = ["# MerchVibe Linux 测试账号", "", "账号由当前 Linux 实例首次启动时生成，重启不会重置。", "",
             "- 用户端：" + user_url + "/",
             "- 管理端：http://127.0.0.1:" + str(runtime["app"]["adminWebPort"]) + "/", "",
             "| 角色 | 账号 | 初始密码 |", "|---|---|---|"]
    for kind, account in accounts.items():
        lines.append("| " + account["name"] + " | " + account["email"] + " | " + account["password"] + " |")
    path = root / "state/测试账号.md"
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as stream:
        stream.write("\n".join(lines) + "\n")
    os.chmod(path, 0o600)


def prepare(root: Path) -> dict:
    if sys.platform != "linux":
        raise SetupError("Native startup requires Linux")
    if os.geteuid() == 0:
        raise SetupError("Start as the application user, not root; dependency installation uses sudo separately")
    root = root.resolve()
    state = root / "state"
    if state.is_symlink():
        raise SetupError("The native state directory must not be a symbolic link")
    state.mkdir(mode=0o700, exist_ok=True)
    os.chmod(state, 0o700)
    os.umask(0o077)
    (state / "logs").mkdir(mode=0o700, exist_ok=True)
    runtime_path = state / "runtime.json"
    master_path = state / "provider-master.key"
    settings_path = state / "service-env.json"
    provider_path = root / PORTABLE_PROVIDER_FILE
    if provider_path.is_symlink():
        raise SetupError("The packaged provider configuration must be a local file")
    if provider_path.is_file():
        os.chmod(provider_path, 0o600)
    if not runtime_path.exists() or not settings_path.is_file():
        provider_config = read_json(provider_path)
        if provider_config.get("version") not in (2, 3) or not provider_config.get("providers"):
            raise SetupError("The portable provider configuration is invalid")
        if not settings_path.is_file():
            write_json(settings_path, portable_service_environment(provider_config))
    if runtime_path.exists():
        runtime = read_json(runtime_path)
        validate_runtime(root, runtime)
        if not master_path.is_file():
            raise SetupError("The native master key is missing; existing encrypted configuration was preserved")
    else:
        runtime = new_runtime(root, provider_config)
        validate_runtime(root, runtime)
        if master_path.exists():
            raise SetupError("Unexpected state was found; use a fresh extraction directory")
        fd = os.open(master_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w", encoding="ascii") as stream:
            stream.write(base64.b64encode(secrets.token_bytes(32)).decode("ascii") + "\n")
        write_json(runtime_path, runtime)
    access = frontend_access(runtime["app"]["webPort"], os.environ.get("MERCHVIBE_PUBLIC_URL", runtime.get("publicUrl", "")))
    for field in ("mediaDirectory", "providerSecretDirectory"):
        state_path(root, runtime[field]).mkdir(parents=True, mode=0o700, exist_ok=True)
    java, javac = java_tools()
    pg = discover_pg_bin()
    log = state / "logs/setup.log"
    start_postgres(root, runtime, pg, log)
    classpath = helper_classpath(root, java, javac, log)
    setup_env = {"STUDIO_SETUP_CONFIG_FILE": str(runtime_path), "STUDIO_SETUP_GRANTS_FILE": str(root / "deploy/release/database-grants.sql"),
                 "STUDIO_SETUP_PROVIDER_MASTER_KEY": master_path.read_text(encoding="ascii").strip()}
    run([java, "-cp", classpath, "LocalDatabase", "infrastructure"], log, setup_env)
    run([java, "-jar", str(root / "artifacts/backend/studio-backend.jar"), "--spring.profiles.active=release,migrate"],
        log, role_env(runtime, "migration"))
    run([java, "-cp", classpath, "LocalDatabase", "grants"], log, setup_env)
    account_path = state / "accounts.json"
    accounts = read_json(account_path) if account_path.exists() else {}
    for kind, (email, name, scope) in ACCOUNT_DEFINITIONS.items():
        if kind not in accounts:
            password = secrets.token_urlsafe(24) + "!Mv7"
            password_hash = run([java, "-cp", classpath, "LocalDatabase", "hash"], log,
                                {"STUDIO_SETUP_PASSWORD": password}, capture=True)
            if not re.fullmatch(r"\$2[aby]\$12\$[./A-Za-z0-9]{53}", password_hash):
                raise SetupError("Could not prepare a local account password hash")
            accounts[kind] = {"email": email, "name": name, "password": password, "passwordHash": password_hash}
            write_json(account_path, accounts)
        account = accounts[kind]
        if account.get("email") != email or account.get("name") != name:
            raise SetupError("Existing local account settings differ; no passwords were reset")
        if not runtime.get("initialized"):
            provisioning = "provision-user" if scope == "USER" else "provision-admin"
            env = role_env(runtime, provisioning)
            prefix = "USER" if scope == "USER" else "ADMIN"
            env.update({"STUDIO_BOOTSTRAP_" + prefix + "_EMAIL": email, "STUDIO_BOOTSTRAP_" + prefix + "_NAME": name,
                        "STUDIO_BOOTSTRAP_" + prefix + "_PASSWORD_HASH": account["passwordHash"]})
            if prefix == "ADMIN":
                env["STUDIO_BOOTSTRAP_ADMIN_ROLE"] = scope
            run([java, "-jar", str(root / "artifacts/backend/studio-backend.jar"),
                 "--spring.profiles.active=release," + provisioning], log, env)
    runtime["initialized"] = True
    write_json(runtime_path, runtime)
    account_guide(root, runtime, accounts, access.display_origin)
    print("Native database and application accounts are ready. Account guide: state/测试账号.md")
    return runtime


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=ROOT)
    arguments = parser.parse_args()
    try:
        prepare(arguments.root)
    except (SetupError, OSError, ValueError, subprocess.TimeoutExpired) as error:
        if isinstance(error, SetupError):
            print("Setup failed: " + str(error), file=sys.stderr)
        else:
            print("Setup failed; inspect state/logs/setup.log. Existing state was preserved.", file=sys.stderr)
        raise SystemExit(1) from None


if __name__ == "__main__":
    main()
