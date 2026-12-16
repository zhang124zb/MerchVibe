"""Check the classes a Java 21 VM can load from a Spring Boot executable JAR."""
import argparse
import io
import re
import struct
import sys
import zipfile
from collections import Counter
from pathlib import Path

JAVA_RELEASE = 21
MAX_MAJOR = JAVA_RELEASE + 44


class JavaCompatibilityError(ValueError):
    pass


def manifest_attributes(archive):
    try:
        text = archive.read("META-INF/MANIFEST.MF").decode("utf-8")
    except KeyError:
        return {}
    # Manifest continuation lines belong to the preceding attribute.
    text = text.replace("\r\n", "\n").replace("\n ", "")
    return {key.lower(): value.strip() for line in text.split("\n\n", 1)[0].splitlines()
            if ": " in line for key, value in [line.split(": ", 1)]}


def effective_classes(archive, multi_release=False):
    selected = {}
    seen = set()
    for entry in archive.infolist():
        if not entry.filename.endswith(".class") or entry.is_dir():
            continue
        if entry.filename in seen:
            raise JavaCompatibilityError(f"Duplicate class entry: {entry.filename}")
        seen.add(entry.filename)
        version = 0
        logical = entry.filename
        if logical.startswith("META-INF/versions/"):
            match = re.fullmatch(r"META-INF/versions/(\d+)/(.+\.class)", logical)
            if not match or not multi_release:
                continue
            version = int(match.group(1))
            if version < 9 or version > JAVA_RELEASE:
                continue  # A Java 21 VM never selects these entries.
            logical = match.group(2)
        previous = selected.get(logical)
        if previous is None or version > previous[0]:
            selected[logical] = (version, entry)
    return [entry for _, entry in selected.values()]


def check_classes(archive, entries, label, counts, failures):
    for entry in entries:
        with archive.open(entry) as stream:
            header = stream.read(8)
        location = f"{label}!/{entry.filename}"
        if len(header) != 8 or header[:4] != b"\xca\xfe\xba\xbe":
            failures.append(f"{location}: invalid class header")
            continue
        _, minor, major = struct.unpack(">IHH", header)
        counts[major] += 1
        if major > MAX_MAJOR or minor == 65535:
            reason = "preview bytecode" if minor == 65535 else f"requires Java {major - 44}"
            failures.append(f"{location}: major={major}, minor={minor}; {reason}")


def validate_boot_jar(source, label=None):
    """Raise on incompatible application, launcher or effective dependency classes."""
    label = str(label if label is not None else source)
    counts = Counter()
    failures = []
    try:
        with zipfile.ZipFile(source) as archive:
            multi_release = manifest_attributes(archive).get("multi-release", "").lower() == "true"
            entries = effective_classes(archive, multi_release)
            app_classes = [entry for entry in entries if entry.filename.startswith("BOOT-INF/classes/")]
            if not app_classes:
                raise JavaCompatibilityError(f"{label}: no Spring Boot application classes")
            check_classes(archive, entries, label, counts, failures)
            libraries = [entry for entry in archive.infolist()
                         if entry.filename.startswith("BOOT-INF/lib/") and entry.filename.endswith(".jar")]
            for library in libraries:
                nested_label = f"{label}!/{library.filename}"
                with zipfile.ZipFile(io.BytesIO(archive.read(library))) as nested:
                    multi_release = manifest_attributes(nested).get("multi-release", "").lower() == "true"
                    check_classes(nested, effective_classes(nested, multi_release), nested_label, counts, failures)
    except (OSError, zipfile.BadZipFile, UnicodeError) as error:
        raise JavaCompatibilityError(f"{label}: cannot inspect JAR: {error}") from error
    if failures:
        sample = "\n".join(failures[:20])
        remaining = f"\n... and {len(failures) - 20} more" if len(failures) > 20 else ""
        raise JavaCompatibilityError(f"Java {JAVA_RELEASE} compatibility check failed ({len(failures)} classes):\n"
                                     f"{sample}{remaining}")
    return {"applicationClasses": len(app_classes), "dependencyJars": len(libraries),
            "checkedClasses": sum(counts.values()), "bytecodeMajors": dict(sorted(counts.items()))}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    args = parser.parse_args()
    try:
        result = validate_boot_jar(args.jar)
    except JavaCompatibilityError as error:
        print(error, file=sys.stderr)
        return 1
    print(f"Java {JAVA_RELEASE} compatible: {args.jar} ({result})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
