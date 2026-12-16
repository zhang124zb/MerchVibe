"""Compile this checkout using the pinned dependency payload in the v1.6 test bundle."""
import argparse
import hashlib
import json
import os
import shutil
import subprocess
import tempfile
import zipfile
from datetime import datetime, timezone
from pathlib import Path

from java_compat import validate_boot_jar

ROOT = Path(__file__).resolve().parents[1]


def file_hash(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def run(*command, cwd=ROOT):
    subprocess.run([str(arg) for arg in command], cwd=cwd, check=True)


def require_unchanged_dependencies(baseline, paths):
    for path in paths:
        if file_hash(ROOT / path) != file_hash(baseline / path):
            raise SystemExit(f"Dependency specification changed: {path}. Use the normal build instead.")


def compile_backend(baseline, scratch, manifest):
    relative_jar = "artifacts/backend/studio-backend.jar"
    base_jar = baseline / relative_jar
    if file_hash(base_jar) != manifest[relative_jar]["sha256"].lower():
        raise SystemExit("The reference backend JAR does not match its package manifest")
    return rebuild_backend(base_jar, baseline / "runtime/java/bin/javac.exe", scratch, ROOT / relative_jar)


def rebuild_backend(base_jar, javac, scratch, destination, project_root=ROOT):
    """Reuse only launcher/dependencies; compile every source and replace all app resources."""
    lib = scratch / "lib"
    classes = scratch / "classes"
    lib.mkdir()
    classes.mkdir()
    sources = sorted((project_root / "backend/src/main/java").rglob("*.java"))
    if not sources:
        raise SystemExit("No backend Java source files were found")
    args_file = scratch / "sources.args"
    args_file.write_text("\n".join(f'"{source.as_posix()}"' for source in sources), encoding="utf-8")
    temporary_jar = scratch / "rebuilt.jar"
    with zipfile.ZipFile(base_jar) as reference:
        libraries = [entry for entry in reference.infolist()
                     if entry.filename.startswith("BOOT-INF/lib/") and entry.filename.endswith(".jar")]
        if not libraries or any(entry.compress_type != zipfile.ZIP_STORED for entry in libraries):
            raise SystemExit("The reference JAR does not have the expected Spring Boot directory layout")
        for entry in libraries:
            with reference.open(entry) as source, (lib / Path(entry.filename).name).open("xb") as target:
                shutil.copyfileobj(source, target)
        run(javac, "-encoding", "UTF-8", "--release", "21", "-parameters",
            "-cp", str(lib / "*"), "-d", classes, f"@{args_file}")
        with zipfile.ZipFile(temporary_jar, "w", zipfile.ZIP_DEFLATED) as archive:
            for entry in reference.infolist():
                if entry.filename == "BOOT-INF/classes/" or not entry.filename.startswith("BOOT-INF/classes/"):
                    archive.writestr(entry, reference.read(entry))
            if "BOOT-INF/classes/" not in archive.namelist():
                archive.writestr("BOOT-INF/classes/", b"")
            resources = project_root / "backend/src/main/resources"
            written_directories = {"BOOT-INF/classes/"}
            for folder in (classes, resources):
                for path in sorted(folder.rglob("*")):
                    if path.is_file():
                        relative = path.relative_to(folder)
                        for parent in reversed(relative.parents):
                            directory = "BOOT-INF/classes/" + parent.as_posix() + "/"
                            if parent != Path(".") and directory not in written_directories:
                                archive.writestr(directory, b"")
                                written_directories.add(directory)
                        archive.write(path, "BOOT-INF/classes/" + relative.as_posix())
    validate_boot_jar(temporary_jar)
    destination.parent.mkdir(parents=True, exist_ok=True)
    descriptor, staged_path = tempfile.mkstemp(prefix=".java21-rebuild-", suffix=".jar", dir=destination.parent)
    os.close(descriptor)
    staged = Path(staged_path)
    try:
        shutil.copyfile(temporary_jar, staged)
        os.replace(staged, destination)
    finally:
        staged.unlink(missing_ok=True)
    return file_hash(destination)


def build_frontend(baseline, name):
    package = ROOT / "frontend" / name
    dependencies = package / "node_modules"
    if not dependencies.exists():
        shutil.copytree(baseline / "frontend" / name / "node_modules", dependencies,
                        ignore=shutil.ignore_patterns(".vite", ".vite-temp"))
    node = baseline / "runtime/node/node.exe"
    run(node, dependencies / "vite/bin/vite.js", "build", "--outDir",
        ROOT / "artifacts" / name, "--emptyOutDir", cwd=package)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", type=Path, help="Extracted MerchVibe v1.6 test bundle")
    parser.add_argument("--backend-only", action="store_true", help="Recompile backend only using existing JAR dependencies")
    parser.add_argument("--reference-jar", type=Path, help="Spring Boot JAR supplying the existing dependency payload")
    parser.add_argument("--javac", type=Path, help="JDK 21+ compiler used with --release 21")
    args = parser.parse_args()
    if args.backend_only:
        if not args.javac or args.baseline:
            parser.error("--backend-only requires --javac and cannot be combined with --baseline")
        destination = ROOT / "artifacts/backend/studio-backend.jar"
        reference_jar = (args.reference_jar or destination).resolve()
        scratch_root = ROOT / ".work"
        scratch_root.mkdir(exist_ok=True)
        info_path = ROOT / "artifacts/build-info.json"
        info = json.loads(info_path.read_text(encoding="utf-8-sig")) if info_path.exists() else {}
        with tempfile.TemporaryDirectory(prefix="java21-build-", dir=scratch_root) as directory:
            backend_hash = rebuild_backend(reference_jar, args.javac.resolve(), Path(directory), destination)
        info.update(builtAt=datetime.now(timezone.utc).isoformat(), targetJavaVersion=21,
                    javaHome=str(args.javac.resolve().parent.parent),
                    method="Full backend javac --release 21 using existing JAR dependency payload",
                    backendSha256=backend_hash)
        info_path.write_text(json.dumps(info, indent=2) + "\n", encoding="utf-8")
        print(f"Backend rebuilt for Java 21: {backend_hash}")
        return
    if not args.baseline or args.reference_jar or args.javac:
        parser.error("Use --baseline, or --backend-only --javac with an optional --reference-jar")
    baseline = args.baseline.resolve()
    pinned_files = ["backend/pom.xml"]
    for app in ("web", "admin"):
        pinned_files.extend(f"frontend/{app}/{name}" for name in ("package.json", "package-lock.json"))
    require_unchanged_dependencies(baseline, pinned_files)
    manifest = json.loads((baseline / "package-manifest.json").read_text(encoding="utf-8-sig"))
    reference = {entry["path"]: entry for entry in manifest["files"]}
    scratch_root = ROOT / ".work"
    scratch_root.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="offline-build-", dir=scratch_root) as directory:
        backend_hash = compile_backend(baseline, Path(directory), reference)
    for name in ("web", "admin"):
        build_frontend(baseline, name)
    build_info = {
        "builtAt": datetime.now(timezone.utc).isoformat(),
        "method": "javac --release 21 and Vite using pinned v1.6 dependency payload",
        "backendSha256": backend_hash,
    }
    (ROOT / "artifacts/build-info.json").write_text(json.dumps(build_info, indent=2) + "\n", encoding="utf-8")
    print("Backend and both frontend artifacts were rebuilt from the checkout.")


if __name__ == "__main__":
    main()

