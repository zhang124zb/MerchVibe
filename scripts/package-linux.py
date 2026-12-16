"""Assemble a native Linux test deployment from built artifacts and a portable API export."""
import argparse
import hashlib
import io
import json
import os
import re
import shutil
import stat
import tarfile
import tempfile
import zipfile
from pathlib import Path

from java_compat import JavaCompatibilityError, validate_boot_jar

ROOT = Path(__file__).resolve().parents[1]
LINUX_SCRIPTS = (
    "access.py", "import-config.py", "install-deps.sh", "services.py", "setup.py",
    "start.sh", "status.sh", "stop.sh", "web-server.py",
)
WEB_ASSET_TYPES = {
    ".avif", ".css", ".gif", ".html", ".ico", ".jpeg", ".jpg", ".js", ".json", ".md",
    ".mjs", ".mp3", ".mp4", ".ogg", ".otf", ".png", ".svg", ".ttf", ".txt",
    ".wasm", ".wav", ".webm", ".webmanifest", ".webp", ".woff", ".woff2",
}


def digest(path):
    sha = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            sha.update(chunk)
    return sha.hexdigest()


def require_file(path):
    if not path.is_file() or path.is_symlink():
        raise SystemExit(f"Missing release file: {path}")
    return path


def asset_files(folder, destination):
    if folder.is_symlink():
        raise SystemExit(f"Release assets cannot be symbolic links: {folder}")
    require_file(folder / "index.html")
    for path in sorted(folder.rglob("*")):
        if path.is_symlink():
            raise SystemExit(f"Release assets cannot be symbolic links: {path}")
        if path.is_file():
            subpath = path.relative_to(folder)
            if (any(part.startswith(".") for part in subpath.parts)
                    or path.name.lower() in {"runtime.json", "providers.json"}
                    or path.suffix.lower() not in WEB_ASSET_TYPES):
                raise SystemExit(f"Unexpected release asset: {path}")
            yield path, f"{destination}/{subpath.as_posix()}", 0o644


def check_portable_config(path):
    require_file(path)
    if any(part.lower() == ".private" for part in path.resolve().parts):
        raise SystemExit("Supply a portable provider export outside .private.")
    try:
        with path.open(encoding="utf-8-sig") as content:
            export = json.load(content)
    except (OSError, UnicodeError, ValueError):
        raise SystemExit("The portable provider export could not be read.") from None
    if (not isinstance(export, dict) or export.get("version") not in (2, 3)
            or not isinstance(export.get("providers"), list) or not export["providers"]
            or not all(isinstance(provider, dict) for provider in export["providers"])):
        raise SystemExit("The portable provider export is missing a supported providers list.")


def files(artifacts, portable_config):
    for source, destination in (
        ("deploy/release/database-grants.sql", "deploy/release/database-grants.sql"),
        ("deploy/linux/README.md", "README.md"),
        ("docs/缺陷修复说明-20261209.md", "docs/缺陷修复说明-20261209.md"),
        ("docs/测试部署包交付说明-20261209.md", "docs/测试部署包交付说明-20261209.md"),
        ("frontend/web/src/content/user-agreement.txt", "docs/用户服务协议与隐私政策.txt"),
        ("scripts/java/LocalDatabase.java", "scripts/java/LocalDatabase.java"),
    ):
        yield require_file(ROOT / source), destination, 0o644
    yield require_file(artifacts / "backend/studio-backend.jar"), "artifacts/backend/studio-backend.jar", 0o644
    for app in ("web", "admin"):
        yield from asset_files(artifacts / app, f"artifacts/{app}")
    for name in LINUX_SCRIPTS:
        target = f"deploy/linux/bin/{name}"
        yield require_file(ROOT / target), target, 0o755
    yield portable_config, "test-config/providers.json", 0o600


def zip_entry(name, mode):
    entry = zipfile.ZipInfo(name)
    entry.create_system = 3
    entry.external_attr = (stat.S_IFREG | mode) << 16
    entry.compress_type = zipfile.ZIP_DEFLATED
    return entry


def write_zip(output, root, items, checksums):
    with zipfile.ZipFile(output, "w", allowZip64=True) as archive:
        for source, destination, mode in items:
            entry = zip_entry(f"{root}/{destination}", mode)
            entry.file_size = source.stat().st_size
            with source.open("rb") as content, archive.open(entry, "w") as target:
                shutil.copyfileobj(content, target)
        archive.writestr(zip_entry(f"{root}/SHA256SUMS", 0o644), checksums)


def write_tar(output, root, items, checksums):
    with tarfile.open(output, "w:gz", format=tarfile.PAX_FORMAT) as archive:
        for source, destination, mode in items:
            info = tarfile.TarInfo(f"{root}/{destination}")
            info.mode = mode
            info.size = source.stat().st_size
            with source.open("rb") as content:
                archive.addfile(info, content)
        info = tarfile.TarInfo(f"{root}/SHA256SUMS")
        info.mode = 0o644
        info.size = len(checksums)
        archive.addfile(info, io.BytesIO(checksums))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="Output .zip or .tar.gz path")
    parser.add_argument("--name", default="MerchVibe-linux-x64", help="Top-level release directory")
    parser.add_argument("--artifacts-dir", type=Path, default=ROOT / "artifacts", help="Built backend and frontend artifacts")
    parser.add_argument("--portable-config", type=Path, required=True, help="Portable API configuration JSON for this delivery")
    args = parser.parse_args()
    output = args.output.resolve()
    if not output.name.endswith((".zip", ".tar.gz")) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", args.name):
        parser.error("Use a .zip or .tar.gz output and a simple release directory name")
    if output.exists():
        parser.error("The output archive already exists")
    try:
        validate_boot_jar(require_file(args.artifacts_dir / "backend/studio-backend.jar"))
    except JavaCompatibilityError as error:
        parser.exit(1, f"{error}\n")
    check_portable_config(args.portable_config)
    items = list(files(args.artifacts_dir, args.portable_config))
    checksums = "".join(f"{digest(source)}  {destination}\n" for source, destination, _ in items).encode("utf-8")
    output.parent.mkdir(parents=True, exist_ok=True)
    # On Windows, a file staged directly in the delivery directory inherits its ACL.
    # Renaming out of a private temporary directory would retain the restricted ACL.
    descriptor, staged_path = tempfile.mkstemp(prefix=".linux-release-", suffix=".tmp", dir=output.parent)
    os.close(descriptor)
    staged = Path(staged_path)
    try:
        writer = write_zip if output.name.endswith(".zip") else write_tar
        writer(staged, args.name, items, checksums)
        try:
            if os.name == "nt":
                staged.rename(output)
            else:
                staged.chmod(0o600)
                os.link(staged, output)
        except FileExistsError:
            parser.error("The output archive already exists")
    finally:
        staged.unlink(missing_ok=True)
    print(f"{digest(output)}  {output.name}")


if __name__ == "__main__":
    main()

