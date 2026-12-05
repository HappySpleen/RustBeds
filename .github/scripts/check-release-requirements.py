"""Check runtime requirements in the release checkout and its packaged JAR."""

import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from zipfile import BadZipFile, ZipFile


MAVEN = {"": "http://maven.apache.org/POM/4.0.0"}
SOURCE_DESCRIPTOR = Path("src/main/resources/plugin.yml")


def pom_value(pom, path):
    value = (pom.findtext(path, namespaces=MAVEN) or "").strip()
    property_ref = re.fullmatch(r"\$\{([\w.-]+)\}", value)
    if property_ref:
        value = (pom.findtext(f"properties/{property_ref[1]}", namespaces=MAVEN) or "").strip()
    if not value or "${" in value:
        raise ValueError(f"pom.xml must provide a value for {path}.")
    return value


def require_match(location, actual, expected):
    if actual != expected:
        raise ValueError(f"{location}: expected {expected!r}, found {actual!r}.")


def descriptor_value(descriptor, location, key):
    # These plugin.yml fields are single-line, top-level scalars.
    entries = re.findall(rf"(?m)^{key}:[ \t]*(.*)$", descriptor)
    if len(entries) != 1:
        raise ValueError(f"{location} must have exactly one top-level {key} field.")
    value = re.fullmatch(r"""(?:'([^']+)'|"([^"]+)"|([^\s#'\"]+))[ \t]*(?:#.*)?""", entries[0])
    if not value:
        raise ValueError(f"{location} has an invalid {key} field.")
    return next(group for group in value.groups() if group is not None)


def verify(jar, check_readme=True):
    pom = ET.parse("pom.xml").getroot()
    version = pom_value(pom, "version")
    paper_dependency = pom_value(
        pom, "dependencies/dependency[groupId='io.papermc.paper'][artifactId='paper-api']/version"
    )
    paper = re.fullmatch(r"(\d+(?:\.\d+)+)(?:\.build\..+|-R.+)?", paper_dependency)
    if not paper:
        raise ValueError(f"Unrecognized Paper API version in pom.xml: {paper_dependency!r}.")
    java = pom_value(pom, "build/plugins/plugin[artifactId='maven-compiler-plugin']/configuration/release")
    if not re.fullmatch(r"[1-9]\d*", java):
        raise ValueError(f"Invalid Java compiler release in pom.xml: {java!r}.")

    if check_readme:
        readme = Path("README.md").read_text(encoding="utf-8")
        requirements = re.search(r"(?ms)^## Requirements[ \t]*\n(.*?)(?=^## |\Z)", readme)
        if not requirements:
            raise ValueError("README.md is missing its Requirements section.")
        for name, expected in (("Paper", f"`{paper[1]}`"), ("Java", f"`{java}` or newer")):
            entries = re.findall(rf"(?m)^- {name}\b[ \t]+(.+)$", requirements[1])
            require_match(
                f"README.md Requirements entry for {name}", [entry.rstrip() for entry in entries], [expected]
            )

    source = SOURCE_DESCRIPTOR.read_text(encoding="utf-8")
    source_api = descriptor_value(source, SOURCE_DESCRIPTOR, "api-version")
    require_match(f"{SOURCE_DESCRIPTOR} api-version", source_api, paper[1])
    source_version = descriptor_value(source, SOURCE_DESCRIPTOR, "version")
    require_match(f"{SOURCE_DESCRIPTOR} version", source_version.replace("${project.version}", version), version)
    main_class = descriptor_value(source, SOURCE_DESCRIPTOR, "main")

    require_match("JAR filename", jar.name, f"RustBeds-{version}.jar")
    with ZipFile(jar) as archive:
        require_match(f"{jar} root plugin.yml count", archive.namelist().count("plugin.yml"), 1)
        packaged = archive.read("plugin.yml").decode("utf-8").replace("\r\n", "\n")
        location = f"{jar} plugin.yml"
        for key, expected in (("api-version", source_api), ("version", version), ("main", main_class)):
            require_match(f"{location} {key}", descriptor_value(packaged, location, key), expected)

        with archive.open(main_class.replace(".", "/") + ".class") as compiled:
            header = compiled.read(8)
        require_match(f"{jar} entry-point class header", header[:4], b"\xca\xfe\xba\xbe")
        require_match(f"{jar} entry-point class major version", int.from_bytes(header[6:8], "big"), int(java) + 44)

    print(f"Verified RustBeds {version} for Paper {paper[1]} and Java {java}.")


if __name__ == "__main__":
    if len(sys.argv) not in (2, 3) or (len(sys.argv) == 3 and sys.argv[2] != "--historical"):
        raise SystemExit("Usage: check-release-requirements.py <release-jar> [--historical]")
    try:
        verify(Path(sys.argv[1]), check_readme=len(sys.argv) == 2)
    except (BadZipFile, ET.ParseError, KeyError, OSError, ValueError) as error:
        raise SystemExit(f"Release requirements check failed: {error}") from None
