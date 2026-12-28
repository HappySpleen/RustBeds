"""Build a stable release handoff and publish verified assets for its source commit."""

import hashlib
from io import BytesIO
import json
import os
from pathlib import Path
import re
from shutil import copyfile
import subprocess
import sys
from urllib.parse import urlencode
import xml.etree.ElementTree as ET
from zipfile import BadZipFile, ZipFile


VERSION = r"[0-9]+\.[0-9]+\.[0-9]+(?:[-.][0-9A-Za-z.-]+)?"
STABLE_VERSION = r"[0-9]+\.[0-9]+\.[0-9]+"
UPSTREAM_MAIN = "refs/remotes/origin/main"
SHA256 = r"sha256:[0-9a-f]{64}"
PACK = "RustBeds-Bedrock-Details.mcpack"
NOTES = "release-notes.md"
MANIFEST = "manifest.json"
MARKER = "<!-- rustbeds-stable-release "
SCRIPT_DIR = Path(__file__).resolve().parent


def git(*args):
    return subprocess.check_output(("git", *args), text=True, encoding="utf-8").strip()


def git_exists(*args):
    return subprocess.run(("git", *args), stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0


def output(**values):
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as stream:
        for name, value in values.items():
            print(f"{name}={value}", file=stream)


def pom_version(xml):
    return ET.fromstring(xml).findtext("{http://maven.apache.org/POM/4.0.0}version") or ""


def resolve():
    commit = git("rev-parse", "--verify", f"{os.environ['GITHUB_SHA']}^{{commit}}")
    if git("rev-parse", "HEAD") != commit:
        raise ValueError("Checkout does not match the event commit.")

    manual = os.environ["GITHUB_EVENT_NAME"] == "workflow_dispatch"
    tag_push = not manual and os.environ["GITHUB_REF_TYPE"] == "tag"
    if manual:
        version = os.environ["REQUESTED_TAG"].removeprefix("refs/tags/").removeprefix("v")
    elif tag_push:
        version = os.environ["GITHUB_REF_NAME"].removeprefix("v")
    else:
        version = pom_version(Path("pom.xml").read_bytes())
        if not version:
            raise ValueError("pom.xml does not define project.version.")
        before = os.environ["BEFORE_SHA"]
        if (before and git_exists("cat-file", "-e", f"{before}:pom.xml")
                and version == pom_version(git("show", f"{before}:pom.xml"))):
            print(f"::notice::Maven project version is still {version}. Skipping release.")
            output(should_release="false")
            return

    if not re.fullmatch(VERSION, version):
        raise ValueError(f"Invalid release version: {version!r}.")

    tag = f"v{version}"
    ref = f"refs/tags/{tag}"
    use_existing = manual and git_exists("show-ref", "--verify", "--quiet", ref)
    historical = False
    if use_existing:
        commit = git("rev-parse", "--verify", f"{ref}^{{commit}}")
        historical = not git_exists("cat-file", "-e", f"{commit}:.github/scripts/check-release-requirements.py")
    if pom_version(git("show", f"{commit}:pom.xml")) != version:
        raise ValueError(f"Release tag {tag} does not match the Maven project version at {commit}.")

    eligibility_error = None
    if not re.fullmatch(STABLE_VERSION, version):
        eligibility_error = f"A new stable release requires a final Maven version, found {version}."
    elif not git_exists("merge-base", "--is-ancestor", commit, UPSTREAM_MAIN):
        eligibility_error = f"A new stable release requires a commit reachable from {UPSTREAM_MAIN}, found {commit}."
    if eligibility_error:
        if not use_existing:
            raise ValueError(eligibility_error)
        print(f"::notice::{eligibility_error} Checking the existing release without publishing.")
    output(
        should_release="true", tag=tag, commit=commit,
        create_tag=str(not (use_existing or tag_push)).lower(),
        historical=str(historical).lower(),
        verify_only=str(eligibility_error is not None).lower(),
    )


def digest(data):
    return f"sha256:{hashlib.sha256(data).hexdigest()}"


def archive_files(archive):
    entries = [entry for entry in archive.infolist() if not entry.is_dir()]
    files = {entry.filename: archive.read(entry) for entry in entries}
    if len(files) != len(entries):
        raise ValueError("Bedrock pack contains duplicate files.")
    return files


def changelog_notes(version, tag):
    changelog = Path("CHANGELOG.md").read_text(encoding="utf-8")
    heading = re.search(rf"(?m)^## \[{re.escape(version)}\].*$", changelog)
    if heading:
        section = re.split(r"(?m)^(?:---[ \t]*$|## \[)", changelog[heading.end():], maxsplit=1)[0].strip("\n")
        if section.strip():
            return section
    return f"RustBeds {version}\n\nBuilt from tag {tag}."


def stage(bundle, tag, commit):
    if git("rev-parse", "HEAD") != commit or git("status", "--porcelain", "--untracked-files=no"):
        raise ValueError("The build must match the selected release commit with no tracked changes.")
    version = tag.removeprefix("v")
    if pom_version(Path("pom.xml").read_bytes()) != version:
        raise ValueError(f"Release tag {tag} does not match the Maven project version.")

    jar = Path(f"target/RustBeds-{version}.jar")
    checker = [sys.executable, str(SCRIPT_DIR / "check-release-requirements.py"), str(jar)]
    # Only manual selections of tags that predate the checker use the historical README rules.
    if os.environ["HISTORICAL"] == "true":
        checker.append("--historical")
    subprocess.run(checker, check=True)

    with ZipFile(jar) as archive:
        invalid_entry = archive.testzip()
        if invalid_entry is not None:
            raise ValueError(f"The packaged JAR has a corrupt entry: {invalid_entry}.")
        descriptor = archive.read("plugin.yml").replace(b"\r\n", b"\n")
    expected_descriptor = Path("src/main/resources/plugin.yml").read_bytes().replace(b"\r\n", b"\n")
    if descriptor != expected_descriptor.replace(b"${project.version}", version.encode("utf-8")):
        raise ValueError("The packaged plugin.yml differs from the release descriptor.")

    assets = [jar]
    source = Path("src/main/bedrock-details-pack")
    pack = Path("target") / PACK
    if source.is_dir() or pack.exists():
        expected = {file.relative_to(source).as_posix(): file.read_bytes() for file in source.rglob("*") if file.is_file()}
        with ZipFile(pack) as archive:
            if not expected or archive_files(archive) != expected:
                raise ValueError("The packaged Bedrock pack differs from its release sources.")
        assets.append(pack)

    bundle.mkdir()
    for asset in assets:
        copyfile(asset, bundle / asset.name)
    (bundle / NOTES).write_text(changelog_notes(version, tag), encoding="utf-8")
    manifest = {
        "tag": tag,
        "commit": commit,
        "legacy": not Path(".github/scripts/publish-stable-release.py").exists(),
        "files": {file.name: digest(file.read_bytes()) for file in bundle.iterdir()},
    }
    data = json.dumps(manifest, sort_keys=True).encode("utf-8")
    (bundle / MANIFEST).write_bytes(data)
    output(manifest_digest=digest(data))


def read_bundle(bundle, tag, commit):
    data = (bundle / MANIFEST).read_bytes()
    if digest(data) != os.environ["MANIFEST_DIGEST"]:
        raise ValueError("The downloaded manifest differs from the verified build.")
    manifest = json.loads(data)
    if manifest["tag"] != tag or manifest["commit"] != commit:
        raise ValueError("The downloaded build belongs to a different release target.")
    files = manifest["files"]
    required = {NOTES, f"RustBeds-{tag[1:]}.jar"}
    if files.keys() not in (required, required | {PACK}) or {p.name for p in bundle.iterdir()} != files.keys() | {MANIFEST}:
        raise ValueError("Unexpected file set in the stable release bundle.")
    for name, sha256 in files.items():
        if digest((bundle / name).read_bytes()) != sha256:
            raise ValueError(f"The downloaded {name} differs from the verified build.")
    return manifest


def api(endpoint, *args, **fields):
    command = ["gh", "api", endpoint, *args]
    if fields:
        command.extend(("--input", "-"))
    response = subprocess.check_output(command, input=json.dumps(fields).encode() if fields else None)
    return json.loads(response) if response else None


def list_all(endpoint):
    pages = api(f"{endpoint}?per_page=100", "--paginate", "--slurp")
    return [item for page in pages for item in page]


def tag_target(repo, tag):
    refs = api(f"{repo}/git/matching-refs/tags/{tag}")
    ref = next((entry for entry in refs if entry["ref"] == f"refs/tags/{tag}"), None)
    if ref is None:
        return None
    target = ref["object"]
    while target["type"] == "tag":
        target = api(f"{repo}/git/tags/{target['sha']}")["object"]
    if target["type"] != "commit":
        raise ValueError(f"{tag} does not point to a commit.")
    return target["sha"]


def require_tag(repo, tag, commit):
    if tag_target(repo, tag) != commit:
        raise ValueError(f"Expected {tag} to point to release commit {commit}.")


def checksum_notes(commit, digests):
    entries = "\n".join(f"- `{name}` — `{sha256}`" for name, sha256 in sorted(digests.items()))
    return f"{MARKER}{commit} -->\n### Downloads and SHA-256\n\n{entries}"


def asset_digests(assets, names):
    digests = {asset["name"]: asset.get("digest") for asset in assets}
    if len(assets) != len(names) or digests.keys() != names or any(
        asset["state"] != "uploaded" or not re.fullmatch(SHA256, asset.get("digest") or "") for asset in assets
    ):
        raise ValueError("Release assets are missing, unexpected, or lack verified SHA-256 digests.")
    return digests


def verify_legacy_assets(releases, bundle, assets):
    # Earlier releases lack a build checksum in their notes. Check the downloaded bytes against
    # GitHub's digest and compare the descriptor and pack contents to the selected tag's build.
    for asset in assets:
        data = subprocess.check_output((
            "gh", "api", f"{releases}/assets/{asset['id']}", "-H", "Accept: application/octet-stream",
        ))
        name = asset["name"]
        if digest(data) != asset["digest"]:
            raise ValueError(f"Published {name} did not download with its reported digest.")
        with ZipFile(BytesIO(data)) as published, ZipFile(bundle / name) as built:
            if name == PACK:
                matches = archive_files(published) == archive_files(built)
            else:
                matches = (
                    published.namelist().count("plugin.yml") == 1 and published.testzip() is None
                    and published.read("plugin.yml").replace(b"\r\n", b"\n")
                    == built.read("plugin.yml").replace(b"\r\n", b"\n")
                )
            if not matches:
                raise ValueError(f"Published {name} does not match the release checkout's packaged contents.")


def require_release(release, tag, version, draft):
    if release["tag_name"] != tag or release["name"] != version or release["prerelease"] or release["draft"] != draft:
        raise ValueError(f"Expected {'a stable draft' if draft else 'a stable release'} for {tag}.")


def publish(bundle, tag, commit):
    verification_mode = os.environ["VERIFY_ONLY"]
    if verification_mode not in ("true", "false"):
        raise ValueError("Missing or invalid stable release verification mode.")
    verify_only = verification_mode == "true"
    manifest = read_bundle(bundle, tag, commit)
    digests = {name: sha256 for name, sha256 in manifest["files"].items() if name != NOTES}
    version = tag[1:]
    notes = (bundle / NOTES).read_text(encoding="utf-8") + "\n\n" + checksum_notes(commit, digests)
    repository = os.environ["GITHUB_REPOSITORY"]
    repo = f"repos/{repository}"
    releases = f"{repo}/releases"
    existing = [release for release in list_all(releases) if release["tag_name"] == tag]
    if len(existing) > 1:
        raise ValueError(f"More than one release uses {tag}.")
    if verify_only and not existing:
        raise ValueError(f"No published stable release for {tag} to verify.")

    target = tag_target(repo, tag)
    if target is None and not existing and os.environ["CREATE_TAG"] == "true":
        api(f"{repo}/git/refs", "--method", "POST", ref=f"refs/tags/{tag}", sha=commit)
        target = tag_target(repo, tag)
    if target != commit:
        raise ValueError(f"Expected {tag} at {commit}, found {target or 'no tag'}.")

    if existing:
        endpoint = f"{releases}/{existing[0]['id']}"
        release = api(endpoint)
        if verify_only and release["draft"]:
            raise ValueError(f"No published stable release for {tag} to verify.")
        assets = list_all(f"{endpoint}/assets")
        if not release["draft"]:
            actual = asset_digests(assets, digests.keys())
            body = release["body"] or ""
            if manifest["legacy"] and MARKER not in body:
                if release["tag_name"] != tag or release["prerelease"]:
                    raise ValueError(f"Expected a historical stable release for {tag}.")
                verify_legacy_assets(releases, bundle, assets)
            else:
                require_release(release, tag, version, draft=False)
                if not body.rstrip().endswith(checksum_notes(commit, actual)):
                    raise ValueError(f"The published release for {tag} differs from its recorded checksums.")
            require_tag(repo, tag, commit)
            print(f"Verified existing stable release: {release['html_url']}")
            return

        require_release(release, tag, version, draft=True)
        if f"{MARKER}{commit} -->" not in (release["body"] or "").splitlines():
            raise ValueError(f"The draft for {tag} does not belong to this release workflow and commit.")
        if any(asset["name"] not in digests for asset in assets):
            raise ValueError(f"The draft for {tag} has unexpected assets.")
        if release["body"] != notes:
            release = api(endpoint, "--method", "PATCH", body=notes)
            require_release(release, tag, version, draft=True)
    else:
        assets = []
        release = api(releases, "--method", "POST", tag_name=tag, target_commitish=commit,
                      name=version, body=notes, draft=True, prerelease=False)
        endpoint = f"{releases}/{release['id']}"
        require_release(release, tag, version, draft=True)

    # Reuse matching draft assets and replace only interrupted or stale draft uploads.
    pending = set(digests)
    for asset in assets:
        name = asset["name"]
        if asset["state"] == "uploaded" and asset.get("digest") == digests[name]:
            pending.remove(name)
        else:
            api(f"{releases}/assets/{asset['id']}", "--method", "DELETE")
    for name in sorted(pending):
        query = {"name": name}
        if name != PACK:
            query["label"] = f"RustBeds {version}.jar"
        upload = f"https://uploads.github.com/{endpoint}/assets?{urlencode(query)}"
        path = bundle / name
        api(upload, "--method", "POST", "-H", "Content-Type: application/octet-stream",
            "-H", f"Content-Length: {path.stat().st_size}", "--input", str(path))

    release = api(endpoint)
    require_release(release, tag, version, draft=True)
    if release["body"] != notes or asset_digests(list_all(f"{endpoint}/assets"), digests.keys()) != digests:
        raise ValueError(f"The draft for {tag} differs from the verified build.")
    require_tag(repo, tag, commit)
    published = api(endpoint, "--method", "PATCH", draft=False)
    require_release(published, tag, version, draft=False)
    require_tag(repo, tag, commit)
    if published["body"] != notes or asset_digests(list_all(f"{endpoint}/assets"), digests.keys()) != digests:
        raise ValueError(f"The published release for {tag} differs from the verified build.")
    print(f"Published verified stable release: {published['html_url']}")


if __name__ == "__main__":
    try:
        if sys.argv[1:] == ["resolve"]:
            resolve()
        elif len(sys.argv) == 3 and sys.argv[1] in ("stage", "publish"):
            operation = stage if sys.argv[1] == "stage" else publish
            operation(Path(sys.argv[2]), os.environ["RELEASE_TAG"], os.environ["RELEASE_COMMIT"])
        else:
            raise ValueError("Usage: publish-stable-release.py resolve | (stage | publish) <bundle>.")
    except (BadZipFile, ET.ParseError, KeyError, OSError, ValueError, subprocess.CalledProcessError) as error:
        raise SystemExit(f"Stable release failed: {error}") from None
