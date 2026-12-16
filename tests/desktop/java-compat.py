"""Java 21 release gates and clean offline rebuild checks; no service or network calls."""
import importlib.util
import io
import json
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from java_compat import JavaCompatibilityError, validate_boot_jar

spec = importlib.util.spec_from_file_location("offline_build", ROOT / "scripts/build-offline.py")
build = importlib.util.module_from_spec(spec)
spec.loader.exec_module(build)


def bytecode(major=65, minor=0):
    return struct.pack(">IHH", 0xCAFEBABE, minor, major)


def jar_bytes(entries):
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w", zipfile.ZIP_STORED) as archive:
        for name, content in entries.items():
            archive.writestr(name, content)
    return output.getvalue()


def boot_bytes(app=None, dependency=None, launcher=None):
    entries = {"BOOT-INF/classes/com/example/App.class": app or bytecode(),
               "BOOT-INF/classes/old-resource.txt": b"obsolete",
               "org/springframework/boot/loader/Launcher.class": launcher or bytecode()}
    entries["BOOT-INF/lib/fixture.jar"] = dependency or jar_bytes({"lib/Dependency.class": bytecode()})
    return jar_bytes(entries)


class CompatibilityTests(unittest.TestCase):
    def check(self, content):
        return validate_boot_jar(io.BytesIO(content), "fixture.jar")

    def test_java21_passes_even_when_manifest_built_by_java23(self):
        dependency = jar_bytes({"META-INF/MANIFEST.MF": b"Build-Jdk-Spec: 23\n\n",
                                "lib/Dependency.class": bytecode()})
        self.assertEqual(self.check(boot_bytes(dependency=dependency))["applicationClasses"], 1)

    def test_application_java23_is_rejected_with_class_location(self):
        with self.assertRaisesRegex(JavaCompatibilityError, r"fixture.jar!/BOOT-INF/classes/com/example/App.class.*major=67"):
            self.check(boot_bytes(app=bytecode(67)))

    def test_launcher_and_nested_preview_are_rejected(self):
        with self.assertRaisesRegex(JavaCompatibilityError, "Launcher.class"):
            self.check(boot_bytes(launcher=bytecode(67)))
        dependency = jar_bytes({"lib/Preview.class": bytecode(65, 65535)})
        with self.assertRaisesRegex(JavaCompatibilityError, r"fixture.jar!/BOOT-INF/lib/fixture.jar!/lib/Preview.class.*preview"):
            self.check(boot_bytes(dependency=dependency))

    def test_multi_release_selects_only_java21_effective_class(self):
        entries = {"META-INF/MANIFEST.MF": b"Manifest-Version: 1.0\r\nMulti-Release: tr\r\n ue\r\n\r\n",
                   "lib/Dependency.class": bytecode(52),
                   "META-INF/versions/21/lib/Dependency.class": bytecode(65),
                   "META-INF/versions/23/lib/Dependency.class": bytecode(67, 65535)}
        self.check(boot_bytes(dependency=jar_bytes(entries)))
        entries["META-INF/versions/21/lib/Dependency.class"] = bytecode(67)
        with self.assertRaisesRegex(JavaCompatibilityError, "versions/21/lib/Dependency.class"):
            self.check(boot_bytes(dependency=jar_bytes(entries)))

    def test_non_multi_release_versioned_entries_are_not_loaded(self):
        dependency = jar_bytes({"lib/Dependency.class": bytecode(),
                                "META-INF/versions/21/lib/Dependency.class": bytecode(67)})
        self.check(boot_bytes(dependency=dependency))

    def test_invalid_header_and_missing_application_are_rejected(self):
        with self.assertRaisesRegex(JavaCompatibilityError, "invalid class header"):
            self.check(boot_bytes(app=b"not-a-class"))
        with self.assertRaisesRegex(JavaCompatibilityError, "no Spring Boot application classes"):
            self.check(jar_bytes({"README": b"no classes"}))


class RebuildTests(unittest.TestCase):
    def test_full_rebuild_removes_stale_classes_and_resources_and_failure_preserves_output(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "backend/src/main/java/com/example/New.java"
            source.parent.mkdir(parents=True)
            source.write_text("package com.example; class New {}", encoding="utf-8")
            resource = root / "backend/src/main/resources/db/migration/V59__fixture.sql"
            resource.parent.mkdir(parents=True)
            resource.write_text("select 1;", encoding="utf-8")
            original = boot_bytes(app=bytecode(67))
            destination = root / "backend.jar"
            destination.write_bytes(original)

            def compiler(*args):
                self.assertEqual(args[args.index("--release") + 1], "21")
                classes = Path(args[args.index("-d") + 1])
                self.assertFalse(list(classes.rglob("*.class")))
                compiled = classes / "com/example/New.class"
                compiled.parent.mkdir(parents=True)
                compiled.write_bytes(bytecode())

            scratch = root / "scratch"
            scratch.mkdir()
            with patch.object(build, "run", compiler):
                build.rebuild_backend(destination, Path("javac"), scratch, destination, root)
            rebuilt = destination.read_bytes()
            with zipfile.ZipFile(io.BytesIO(rebuilt)) as archive:
                self.assertNotIn("BOOT-INF/classes/com/example/App.class", archive.namelist())
                self.assertNotIn("BOOT-INF/classes/old-resource.txt", archive.namelist())
                self.assertEqual(archive.read("BOOT-INF/classes/db/migration/V59__fixture.sql"), b"select 1;")
                self.assertEqual(archive.read("BOOT-INF/classes/com/example/New.class"), bytecode())
            scratch2 = root / "scratch2"
            scratch2.mkdir()
            with patch.object(build, "run", side_effect=subprocess.CalledProcessError(1, "javac")):
                with self.assertRaises(subprocess.CalledProcessError):
                    build.rebuild_backend(destination, Path("javac"), scratch2, destination, root)
            self.assertEqual(destination.read_bytes(), rebuilt)
            scratch3 = root / "scratch3"
            scratch3.mkdir()

            def incompatible_compiler(*args):
                compiler(*args)
                classes = Path(args[args.index("-d") + 1])
                (classes / "com/example/New.class").write_bytes(bytecode(67))

            with patch.object(build, "run", incompatible_compiler):
                with self.assertRaises(JavaCompatibilityError):
                    build.rebuild_backend(destination, Path("javac"), scratch3, destination, root)
            self.assertEqual(destination.read_bytes(), rebuilt)
            self.assertFalse(list(root.glob(".java21-rebuild-*")))

    def test_linux_packager_fails_before_reading_config_or_creating_archive(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            artifacts = root / "artifacts"
            backend = artifacts / "backend/studio-backend.jar"
            backend.parent.mkdir(parents=True)
            backend.write_bytes(boot_bytes(app=bytecode(67)))
            output = root / "release.zip"
            command = [sys.executable, str(ROOT / "scripts/package-linux.py"), str(output),
                       "--artifacts-dir", str(artifacts), "--portable-config", str(root / "missing.json")]
            failure = subprocess.run(command, text=True, capture_output=True)
            self.assertEqual(failure.returncode, 1)
            self.assertIn("major=67", failure.stderr)
            self.assertNotIn("missing.json", failure.stderr)
            self.assertFalse(output.exists())
            # Valid Java 21 inputs still package successfully.
            backend.write_bytes(boot_bytes())
            for app in ("web", "admin"):
                (artifacts / app).mkdir()
                (artifacts / app / "index.html").write_text("<html></html>", encoding="utf-8")
            config = root / "missing.json"
            config.write_text(json.dumps({"version": 3, "providers": [{"name": "fixture"}]}), encoding="utf-8")
            success = subprocess.run(command, text=True, capture_output=True)
            self.assertEqual(success.returncode, 0, success.stderr)
            self.assertTrue(output.exists())


if __name__ == "__main__":
    unittest.main()
