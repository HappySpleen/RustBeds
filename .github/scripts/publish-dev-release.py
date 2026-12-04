"""Publish verified Maven artifacts for one GitHub Actions commit."""

import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import xml.etree.ElementTree as ET
from zipfile import ZipFile


def command(*args, payload=None):
    return subprocess.run(
        args, input=payload, check=True, stdout=subprocess.PIPE, encoding="utf-8",
    ).stdout


def api(endpoint, *args, payload=None):
    return command("gh", "api", endpoint, *args, payload=payload)


def update_release(endpoint, method, **fields):
    return json.loads(api(endpoint, "--method", method, "--input", "-", payload=json.dumps(fields)))


def git_tag_target(tag_ref):
    # Accept an annotated tag only if its peeled commit also matches.
    peeled_ref = f"{tag_ref}^{{}}"
    output = command("git", "ls-remote", "--tags", "origin", tag_ref, peeled_ref)
    refs = {ref: sha for sha, ref in (line.split() for line in output.splitlines())}
    return refs.get(peeled_ref, refs.get(tag_ref))


def build_assets(version):
    jar = Path(f"target/RustBeds-{version}.jar")
    with ZipFile(jar) as archive:
        plugin = archive.read("plugin.yml").decode("utf-8")
    embedded_version = re.search(r"""(?m)^version:[ \t]*['"]?([^\s'"]+)['"]?[ \t\r]*$""", plugin)
    if embedded_version is None or embedded_version[1] != version:
        raise SystemExit(f"{jar} has a plugin.yml version other than {version}.")

    source = Path("src/main/bedrock-details-pack")
    pack = Path("target/RustBeds-Bedrock-Details.mcpack")
    if not source.is_dir() and not pack.exists():
        return [jar]
    with ZipFile(pack) as archive:
        files = {entry.filename: archive.read(entry) for entry in archive.infolist() if not entry.is_dir()}
    expected = {
        file.relative_to(source).as_posix(): file.read_bytes()
        for file in source.rglob("*") if file.is_file()
    }
    if not expected or files != expected:
        raise SystemExit(f"{pack} does not match the checked-out Bedrock pack sources.")
    return [jar, pack]


def list_all(endpoint):
    pages = json.loads(api(f"{endpoint}?per_page=100", "--paginate", "--slurp"))
    return [item for page in pages for item in page]


def release_notes(header, digests):
    checksums = "".join(f"- `{name}` — `{digest}`\n" for name, digest in sorted(digests.items()))
    return f"{header}\n### Downloads and SHA-256\n\n{checksums}"


def verify_release(release, assets, names, header):
    digests = {asset["name"]: asset["digest"] for asset in assets}
    if (len(assets) != len(names) or digests.keys() != names
            or any(asset["state"] != "uploaded"
                   or not re.fullmatch(r"sha256:[0-9a-f]{64}", asset["digest"] or "")
                   for asset in assets)):
        raise SystemExit(f"{release['tag_name']} has missing, stale, or unverified assets.")
    if (release["body"] or "").rstrip() != release_notes(header, digests).rstrip():
        raise SystemExit(f"{release['tag_name']} notes do not match the uploaded asset checksums.")
    return digests


def main():
    commit = os.environ["GITHUB_SHA"]
    tag = os.environ["DEV_RELEASE_TAG"]
    if tag != f"dev-{commit}" or command("git", "rev-parse", "HEAD").strip() != commit:
        raise SystemExit("Development release tag and checkout must match the event commit.")
    if command("git", "status", "--porcelain", "--untracked-files=no"):
        raise SystemExit("The build changed tracked files in the event checkout.")

    pom = ET.parse("pom.xml")
    version = pom.findtext("{http://maven.apache.org/POM/4.0.0}version") or ""
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+([-.][0-9A-Za-z.-]+)?", version):
        raise SystemExit(f"Invalid Maven release version: {version!r}")

    paths = build_assets(version)
    digests = {path.name: f"sha256:{hashlib.sha256(path.read_bytes()).hexdigest()}" for path in paths}
    title = f"RustBeds {version} dev ({commit[:12]})"
    header = f"Development prerelease for testing.\n\n- Commit: `{commit}`\n- Maven version: `{version}`\n"
    notes = release_notes(header, digests)
    tag_ref = f"refs/tags/{tag}"
    releases = f"repos/{os.environ['GITHUB_REPOSITORY']}/releases"

    # The by-tag REST endpoint skips drafts. Inspect both states and fail on API errors.
    existing = [release for release in list_all(releases) if release["tag_name"] == tag]
    if len(existing) > 1:
        raise SystemExit(f"More than one release uses {tag}. Resolve the duplicates before retrying.")
    target = git_tag_target(tag_ref)
    if target != commit and (target or existing):
        raise SystemExit(f"Expected {tag_ref} at {commit}, found {target or 'no tag'}.")

    if existing:
        release = existing[0]
        endpoint = f"{releases}/{release['id']}"
        if not release["prerelease"] or release["name"] != title or not (release["body"] or "").startswith(header):
            raise SystemExit(f"Existing release for {tag} was not generated for this commit.")
        assets = list_all(f"{endpoint}/assets")
        if not release["draft"]:
            # Rebuilds can differ in ZIP metadata. Verify the original published bytes against their notes.
            verify_release(release, assets, digests.keys(), header)
            print(f"Verified existing prerelease: {release['html_url']}")
            return

        # Replace all assets on our draft so an interrupted upload cannot mix builds.
        for asset in assets:
            api(f"{releases}/assets/{asset['id']}", "--method", "DELETE")
        update_release(endpoint, "PATCH", body=notes)
    else:
        if target is None:
            command("git", "push", "origin", f"{commit}:{tag_ref}")
        if git_tag_target(tag_ref) != commit:
            raise SystemExit(f"Could not verify {tag_ref} at {commit}.")
        # GitHub uses the existing tag for the commit. Do not ask the API to create a tag.
        release = update_release(releases, "POST", tag_name=tag, name=title, body=notes,
                                 draft=True, prerelease=True, make_latest="false")
        endpoint = f"{releases}/{release['id']}"

    command("gh", "release", "upload", tag, *(str(path) for path in paths))
    release = json.loads(api(endpoint))
    if not release["draft"] or not release["prerelease"] or release["tag_name"] != tag:
        raise SystemExit(f"Expected draft release for {tag} before publishing.")
    if verify_release(release, list_all(f"{endpoint}/assets"), digests.keys(), header) != digests:
        raise SystemExit(f"Uploaded assets for {tag} differ from the current build.")
    if git_tag_target(tag_ref) != commit:
        raise SystemExit(f"{tag_ref} changed before publication.")
    published = update_release(endpoint, "PATCH", draft=False, make_latest="false")
    if published["draft"] or not published["prerelease"] or published["tag_name"] != tag:
        raise SystemExit(f"GitHub did not publish the expected prerelease for {tag}.")
    if git_tag_target(tag_ref) != commit:
        raise SystemExit(f"{tag_ref} changed during publication.")
    if verify_release(published, list_all(f"{endpoint}/assets"), digests.keys(), header) != digests:
        raise SystemExit(f"Published assets for {tag} differ from the current build.")
    print(f"Published verified prerelease: {published['html_url']}")


if __name__ == "__main__":
    main()
