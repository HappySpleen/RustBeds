"""Exercise stable release resolution and publication without contacting GitHub."""

from copy import deepcopy
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from urllib.parse import parse_qs, urlsplit
from zipfile import ZipFile


spec = importlib.util.spec_from_file_location("stable", Path(__file__).with_name("publish-stable-release.py"))
stable = importlib.util.module_from_spec(spec)
spec.loader.exec_module(stable)

COMMIT = "a" * 40
TAG = "v1.2.3"
JAR = "RustBeds-1.2.3.jar"
RELEASES = "repos/local/RustBeds/releases"
RELEASE = f"{RELEASES}/1"


class ResolveTests(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.repo = Path(directory.name)
        self.git("init", "--quiet")
        self.git("config", "user.name", "Release fixture")
        self.git("config", "user.email", "fixture@example.test")

    def git(self, *args):
        return subprocess.check_output(("git", *args), cwd=self.repo, text=True).strip()

    def commit(self, version, on_main):
        (self.repo / "pom.xml").write_text(
            '<project xmlns="http://maven.apache.org/POM/4.0.0">'
            f"<version>{version}</version></project>",
            encoding="utf-8",
        )
        self.git("add", "pom.xml")
        self.git("commit", "--quiet", "--allow-empty", "-m", version)
        commit = self.git("rev-parse", "HEAD")
        if on_main:
            self.git("update-ref", stable.UPSTREAM_MAIN, commit)
        return commit

    def resolve(self, event, ref, requested_tag="", before=""):
        output = self.repo / "outputs.txt"
        result = subprocess.run(
            (sys.executable, stable.__file__, "resolve"), cwd=self.repo, text=True, capture_output=True,
            env={**os.environ, "GITHUB_SHA": self.git("rev-parse", "HEAD"), "GITHUB_EVENT_NAME": event,
                 "GITHUB_REF_TYPE": "tag" if ref.startswith("v") else "branch", "GITHUB_REF_NAME": ref,
                 "BEFORE_SHA": before, "REQUESTED_TAG": requested_tag, "GITHUB_OUTPUT": str(output)},
        )
        values = dict(line.split("=", 1) for line in output.read_text().splitlines()) if output.exists() else {}
        return result, values

    def test_new_snapshot_is_rejected_for_push_dispatch_and_tag(self):
        self.commit("1.2.3-SNAPSHOT", on_main=True)
        self.git("tag", "v1.2.3-SNAPSHOT")
        for event, ref in (("push", "main"), ("push", "v1.2.3-SNAPSHOT"), ("workflow_dispatch", "main")):
            with self.subTest(event=event, ref=ref):
                if event == "workflow_dispatch":
                    self.git("tag", "-d", "v1.2.3-SNAPSHOT")
                result, values = self.resolve(event, ref, "v1.2.3-SNAPSHOT")
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("requires a final Maven version", result.stderr)
                self.assertEqual(values, {})

    def test_new_off_main_dispatch_and_tag_are_rejected(self):
        self.commit("1.2.2", on_main=True)
        self.commit("1.2.3", on_main=False)
        result, values = self.resolve("workflow_dispatch", "candidate", TAG)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(stable.UPSTREAM_MAIN, result.stderr)
        self.assertEqual(values, {})
        self.git("tag", TAG)
        result, values = self.resolve("push", TAG)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(stable.UPSTREAM_MAIN, result.stderr)
        self.assertEqual(values, {})

    def test_existing_off_main_annotated_tag_is_verification_only(self):
        self.commit("1.2.2", on_main=True)
        historical = self.commit("1.2.3-legacy", on_main=False)
        self.git("tag", "-a", "v1.2.3-legacy", "-m", "Historical")
        self.commit("1.2.4", on_main=False)
        result, values = self.resolve("workflow_dispatch", "main", "v1.2.3-legacy")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(values, {"should_release": "true", "tag": "v1.2.3-legacy", "commit": historical,
                                  "create_tag": "false", "historical": "true", "verify_only": "true"})

    def test_unchanged_snapshot_push_still_skips(self):
        before = self.commit("1.2.3-SNAPSHOT", on_main=True)
        self.commit("1.2.3-SNAPSHOT", on_main=True)
        result, values = self.resolve("push", "main", before=before)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(values, {"should_release": "false"})

    def test_main_ancestor_can_be_released(self):
        candidate = self.commit("1.2.3", on_main=True)
        self.commit("1.2.4-SNAPSHOT", on_main=True)
        self.git("checkout", "--quiet", "--detach", candidate)
        result, values = self.resolve("workflow_dispatch", "main", TAG)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(values["commit"], candidate)
        self.assertEqual(values["create_tag"], "true")
        self.assertEqual(values["verify_only"], "false")


class GitHub:
    def __init__(self):
        self.ref = None
        self.annotated = False
        self.release = None
        self.assets = {}
        self.writes = []
        self.bad_upload = False
        self.move_tag_on_upload = False

    def command(self, args, input=None):
        if tuple(args[:2]) != ("gh", "api"):
            raise AssertionError(args)
        endpoint = args[2]
        url = urlsplit(endpoint)
        body = json.loads(input) if input is not None else None
        method = args[args.index("--method") + 1] if "--method" in args else "GET"
        if method != "GET":
            self.writes.append((method, url.path, body))
        path = url.path.lstrip("/")
        if path == "repos/local/RustBeds/git/matching-refs/tags/" + TAG:
            refs = [{"ref": f"refs/tags/{TAG}-rc", "object": {"type": "commit", "sha": COMMIT}}]
            if self.ref:
                target = {"type": "tag", "sha": "b" * 40} if self.annotated else {"type": "commit", "sha": self.ref}
                refs.append({"ref": f"refs/tags/{TAG}", "object": target})
            result = refs
        elif path == "repos/local/RustBeds/git/tags/" + "b" * 40:
            result = {"object": {"type": "commit", "sha": self.ref}}
        elif path == "repos/local/RustBeds/git/refs" and method == "POST":
            assert self.ref is None and body["ref"] == f"refs/tags/{TAG}"
            self.ref = body["sha"]
            result = body
        elif path == RELEASES and method == "GET":
            assert "--paginate" in args and "--slurp" in args
            result = [[], [self.release]] if self.release else [[]]
        elif path == RELEASES and method == "POST":
            assert self.ref == COMMIT and self.release is None and body["draft"]
            self.release = {"id": 1, "html_url": "https://example.test/release", **body}
            result = self.release
        elif path == RELEASE and method == "GET":
            result = self.release
        elif path == RELEASE and method == "PATCH":
            assert self.release["draft"]
            self.release.update(body)
            result = self.release
        elif path == f"{RELEASE}/assets" and method == "GET":
            assert "--paginate" in args and "--slurp" in args
            result = [[meta for meta, _ in self.assets.values()]]
        elif path == f"{RELEASE}/assets" and method == "POST":
            assert self.release["draft"] and url.netloc == "uploads.github.com"
            params = parse_qs(url.query)
            name = params["name"][0]
            if name == JAR:
                assert params["label"] == ["RustBeds 1.2.3.jar"]
            assert name not in self.assets
            data = Path(args[args.index("--input") + 1]).read_bytes()
            assert f"Content-Length: {len(data)}" in args
            result = self.add_asset(name, data)
            if self.bad_upload:
                result["digest"] = stable.digest(b"stale")
            if self.move_tag_on_upload:
                self.ref = "c" * 40
        elif path.startswith(f"{RELEASES}/assets/"):
            asset_id = int(path.rsplit("/", 1)[1])
            name = next(name for name, (meta, _) in self.assets.items() if meta["id"] == asset_id)
            if method == "DELETE":
                assert self.release["draft"]
                del self.assets[name]
                return b""
            assert "Accept: application/octet-stream" in args
            return self.assets[name][1]
        else:
            raise AssertionError(args)
        return json.dumps(result).encode()

    def add_asset(self, name, data, state="uploaded"):
        asset_id = max((meta["id"] for meta, _ in self.assets.values()), default=0) + 1
        meta = {"id": asset_id, "name": name, "digest": stable.digest(data), "state": state}
        self.assets[name] = meta, data
        return meta


class StableReleaseTests(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.bundle = Path(directory.name)
        with ZipFile(self.bundle / JAR, "w") as jar:
            jar.writestr("plugin.yml", "name: RustBeds\nversion: '1.2.3'\n")
        with ZipFile(self.bundle / stable.PACK, "w") as pack:
            pack.writestr("manifest.json", "{}")
        (self.bundle / stable.NOTES).write_text("Version notes.", encoding="utf-8")
        self.github = GitHub()
        self.env = {"GITHUB_REPOSITORY": "local/RustBeds", "CREATE_TAG": "true", "VERIFY_ONLY": "false"}
        self.start_patch(patch.object(stable.subprocess, "check_output", self.github.command))
        self.start_patch(patch.dict(os.environ, self.env))
        self.seal()

    def start_patch(self, mock):
        mock.start()
        self.addCleanup(mock.stop)

    def seal(self, legacy=False):
        files = {file.name: stable.digest(file.read_bytes())
                 for file in self.bundle.iterdir() if file.name != stable.MANIFEST}
        manifest = json.dumps({"tag": TAG, "commit": COMMIT, "legacy": legacy, "files": files}).encode()
        (self.bundle / stable.MANIFEST).write_bytes(manifest)
        os.environ["MANIFEST_DIGEST"] = stable.digest(manifest)

    def publish(self):
        stable.publish(self.bundle, TAG, COMMIT)

    def test_new_release_and_completed_retry_with_different_build(self):
        self.publish()
        self.assertFalse(self.github.release["draft"])
        self.assertEqual(set(self.github.assets), {JAR, stable.PACK})
        self.assertEqual([method for method, _, _ in self.github.writes], ["POST", "POST", "POST", "POST", "PATCH"])
        saved = deepcopy(self.github.assets)
        self.github.writes.clear()
        # A rebuild can change ZIP metadata while the published bytes remain valid.
        with ZipFile(self.bundle / JAR, "a") as jar:
            jar.comment = b"Different build"
        self.seal()
        self.publish()
        self.assertEqual(self.github.assets, saved)
        self.assertEqual(self.github.writes, [])

    def test_annotated_existing_tag_and_jar_only_release(self):
        self.github.ref = COMMIT
        self.github.annotated = True
        (self.bundle / stable.PACK).unlink()
        self.seal()
        self.publish()
        self.assertFalse(self.github.release["draft"])
        self.assertEqual(set(self.github.assets), {JAR})

    def test_interrupted_draft_upload_reuses_valid_asset(self):
        self.publish()
        self.github.release["draft"] = True
        jar = self.github.assets[JAR]
        del self.github.add_asset(stable.PACK, b"", state="starter")["digest"]
        self.github.writes.clear()
        self.publish()
        self.assertFalse(self.github.release["draft"])
        self.assertEqual(self.github.assets[JAR], jar)
        self.assertEqual([method for method, _, _ in self.github.writes], ["DELETE", "POST", "PATCH"])

    def test_foreign_draft_is_untouched(self):
        self.publish()
        self.github.release.update(draft=True, body="Hand-created draft.")
        self.github.writes.clear()
        with self.assertRaisesRegex(ValueError, "does not belong"):
            self.publish()
        self.assertEqual(self.github.writes, [])

    def test_wrong_or_missing_existing_tag_is_untouched(self):
        os.environ["CREATE_TAG"] = "false"
        for target in (None, "c" * 40):
            with self.subTest(target=target):
                self.github.ref = target
                with self.assertRaisesRegex(ValueError, "Expected v1.2.3"):
                    self.publish()
        self.assertEqual(self.github.writes, [])

    def test_tampered_handoff_is_rejected_before_api_calls(self):
        for name in (stable.MANIFEST, JAR, stable.PACK, stable.NOTES):
            with self.subTest(name=name):
                file = self.bundle / name
                original = file.read_bytes()
                file.write_bytes(original + b"tampered")
                with self.assertRaisesRegex(ValueError, "differs from the verified build"):
                    self.publish()
                file.write_bytes(original)
        self.assertIsNone(self.github.release)
        self.assertEqual(self.github.writes, [])

    def test_bad_upload_keeps_release_in_draft(self):
        self.github.bad_upload = True
        with self.assertRaisesRegex(ValueError, "draft .* differs"):
            self.publish()
        self.assertTrue(self.github.release["draft"])

    def test_tag_move_during_upload_keeps_release_in_draft(self):
        self.github.move_tag_on_upload = True
        with self.assertRaisesRegex(ValueError, "point to release commit"):
            self.publish()
        self.assertTrue(self.github.release["draft"])

    def test_bad_published_digest_is_untouched(self):
        self.publish()
        self.github.assets[JAR][0]["digest"] = stable.digest(b"replacement")
        self.github.writes.clear()
        with self.assertRaisesRegex(ValueError, "recorded checksums"):
            self.publish()
        self.assertEqual(self.github.writes, [])

    def test_legacy_release_downloads_existing_bytes_without_updates(self):
        self.seal(legacy=True)
        self.publish()
        self.github.release.update(body="Original historical release notes.", name="RustBeds 1.2.3")
        self.github.writes.clear()
        os.environ["VERIFY_ONLY"] = "true"
        self.publish()
        self.github.assets[JAR][0]["digest"] = stable.digest(b"incorrect digest")
        with self.assertRaisesRegex(ValueError, "reported digest"):
            self.publish()
        self.assertEqual(self.github.writes, [])

    def test_verification_only_cannot_create_or_resume_release(self):
        with patch.dict(os.environ, {"VERIFY_ONLY": "true"}):
            with self.assertRaisesRegex(ValueError, "No published stable release"):
                self.publish()
            self.assertEqual(self.github.writes, [])
        self.publish()
        self.github.release["draft"] = True
        self.github.writes.clear()
        with patch.dict(os.environ, {"VERIFY_ONLY": "true"}):
            with self.assertRaisesRegex(ValueError, "No published stable release"):
                self.publish()
        self.assertEqual(self.github.writes, [])

    def test_listing_failure_is_not_mistaken_for_an_absent_release(self):
        with patch.object(stable, "list_all", side_effect=subprocess.CalledProcessError(1, "gh api")):
            with self.assertRaises(subprocess.CalledProcessError):
                self.publish()
        self.assertEqual(self.github.writes, [])


if __name__ == "__main__":
    unittest.main()
