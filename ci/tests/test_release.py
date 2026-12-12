from contextlib import ExitStack
import json
import os
from pathlib import Path
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from support import load_script

release = load_script("validate-release")
published = load_script("verify-published")
RELEASE_SUFFIXES = published.RELEASE_SUFFIXES
compatibility = load_script("binary-compatibility")


class ReleaseValidationTest(unittest.TestCase):
    def test_release_and_prerelease(self):
        for version in ("0.4.3", "0.5.0-RC.1"):
            self.assertEqual(version, release.validate_versions("v" + version, dict.fromkeys(release.MODULES, version)))

    def test_rejects_branches_snapshots_and_malformed_tags(self):
        for tag in ("master", "0.4.3", "v0.4", "v0.4.3-SNAPSHOT", "v0.4.3\n", "v0.4.3;echo hi"):
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                release.validate_versions(tag, dict.fromkeys(release.MODULES, tag[1:]))

    def test_validate_tag_returns_the_version_and_rejects_snapshots(self):
        self.assertEqual("0.5.0-RC.1", release.validate_tag("v0.5.0-RC.1"))
        for tag in ("master", "v0.4.3-SNAPSHOT", "v0.4.3-snapshot"):
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                release.validate_tag(tag)

    def test_release_tag_from_env_requires_a_tag_ref_with_a_release_name(self):
        with patch.dict(os.environ, {"GITHUB_REF_TYPE": "tag", "GITHUB_REF_NAME": "v0.4.3"}, clear=True):
            self.assertEqual("v0.4.3", release.release_tag_from_env("boom"))
        for env in ({"GITHUB_REF_TYPE": "branch", "GITHUB_REF_NAME": "v0.4.3"},
                    {"GITHUB_REF_TYPE": "tag", "GITHUB_REF_NAME": "v0.4"},
                    {"GITHUB_REF_TYPE": "tag"}, {}):
            with self.subTest(env=env), patch.dict(os.environ, env, clear=True):
                with self.assertRaisesRegex(ValueError, "^boom$"):
                    release.release_tag_from_env("boom")

    def test_required_env_returns_a_set_value_and_rejects_unset_or_empty(self):
        with patch.dict(os.environ, {"CI_PROBE": "value"}, clear=True):
            self.assertEqual("value", release.required_env("CI_PROBE", "a probe"))
        for env in ({}, {"CI_PROBE": ""}):
            with self.subTest(env=env), patch.dict(os.environ, env, clear=True):
                with self.assertRaisesRegex(ValueError, "^CI_PROBE must be set: a probe$"):
                    release.required_env("CI_PROBE", "a probe")

    def test_rejects_dirty_stale_or_incomplete_versions(self):
        for bad in ("0.4.2", "0.4.3-DIRTY123", None):
            versions = dict.fromkeys(release.MODULES, "0.4.3")
            versions["zio"] = bad
            with self.subTest(version=bad), self.assertRaises(ValueError):
                release.validate_versions("v0.4.3", versions)
        for modules in (release.MODULES[:-1], (*release.MODULES, "examples")):
            with self.subTest(modules=modules), self.assertRaises(ValueError):
                release.validate_versions("v0.4.3", dict.fromkeys(modules, "0.4.3"))

    def test_changelog_requires_exact_heading(self):
        release.validate_changelog("0.4.3", "## [0.4.3] — 2026-10-15\n")
        for text in ("## [Unreleased]", "## [0.4.30]", "Mention 0.4.3", "## [0x4x3]"):
            with self.subTest(text=text), self.assertRaises(ValueError):
                release.validate_changelog("0.4.3", text)


class ReleaseMainTest(unittest.TestCase):
    TAG = "v0.4.3"
    SHA = "a" * 40
    ENV = {"GITHUB_REF_TYPE": "tag", "GITHUB_REF_NAME": TAG, "GITHUB_SHA": SHA}

    def run_main(self, env=None, tagged_sha=SHA, publishable=None):
        """Run main() against faked git and mill, leaving the (git diff, rev-parse, mill) mocks in self.mocks."""
        publishable = release.MODULES if publishable is None else publishable

        def fake_mill(command, _target):
            if command == "resolve":
                return "\n".join(f"{module}.publishArtifacts" for module in publishable)
            return json.dumps(self.TAG[1:])

        def fake_rev_parse(args, **_):
            return f"{self.SHA if args[-1] == 'HEAD' else tagged_sha}\n"

        with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
            root = Path(tmp)
            (root / "CHANGELOG.md").write_text(f"## [{self.TAG[1:]}] — 2026-10-15\n")
            stack.enter_context(patch.dict(os.environ, self.ENV if env is None else env, clear=True))
            stack.enter_context(patch.object(release, "ROOT", root))
            run = stack.enter_context(patch.object(release.subprocess, "run"))
            rev_parse = stack.enter_context(
                patch.object(release.subprocess, "check_output", side_effect=fake_rev_parse))
            mill = stack.enter_context(patch.object(release, "mill", side_effect=fake_mill))
            try:
                release.main()
            finally:
                self.root, self.mocks = root, (run, rev_parse, mill)

    def test_branch_dispatch_is_rejected_before_any_git_or_mill_call(self):
        with self.assertRaisesRegex(ValueError, "select a release tag"):
            self.run_main(env={**self.ENV, "GITHUB_REF_TYPE": "branch"})
        for mock in self.mocks:
            mock.assert_not_called()

    def test_checkout_must_be_the_tag_commit(self):
        with self.assertRaisesRegex(ValueError, "exact event tag commit"):
            self.run_main(tagged_sha="b" * 40)
        self.mocks[2].assert_not_called()

    def test_checkout_must_be_the_commit_the_release_event_fired_on(self):
        with self.assertRaisesRegex(ValueError, "exact event tag commit"):
            self.run_main(env={**self.ENV, "GITHUB_SHA": "c" * 40})
        self.mocks[2].assert_not_called()

    def test_a_missing_event_commit_is_rejected(self):
        env = {key: value for key, value in self.ENV.items() if key != "GITHUB_SHA"}
        with self.assertRaisesRegex(ValueError, "^GITHUB_SHA must be set"):
            self.run_main(env=env)
        self.mocks[2].assert_not_called()

    def test_an_extra_publishable_module_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "unexpected publishable modules"):
            self.run_main(publishable=(*release.MODULES, "examples"))

    def test_happy_path_validates_every_module(self):
        with patch("builtins.print") as printed:
            self.run_main()
        run, _, mill = self.mocks
        run.assert_called_once_with(["git", "diff", "--exit-code", "HEAD"], cwd=self.root, check=True)
        self.assertEqual(1 + len(release.MODULES), mill.call_count)
        printed.assert_called_once()
        self.assertTrue(printed.call_args.args[0].startswith(f"Validated {self.TAG} at {self.SHA}"))


class PublishedFilesTest(unittest.TestCase):
    def test_central_never_receives_github_credentials(self):
        with patch.dict(os.environ, {"GITHUB_PACKAGES_USERNAME": "user", "GITHUB_PACKAGES_PASSWORD": "secret"}):
            self.assertEqual({}, published.request_headers(published.CENTRAL))
            self.assertIn("Authorization", published.request_headers("https://maven.pkg.github.com/worxbend/scalacv"))
        for url in ("http://maven.pkg.github.com/a/b", "https://other.example/repo", "https://maven.pkg.github.com.evil/a/b"):
            with self.assertRaises(ValueError):
                published.request_headers(url)

    def test_exact_release_payload(self):
        data = {"meta": {"group": "com.worxbend", "id": "scalacv_3", "version": "0.4.3"},
                "payload": [["ref:v0:hash:/tmp/out.jar", f"scalacv_3-0.4.3{suffix}"]
                            for suffix in RELEASE_SUFFIXES]}
        files = published.artifact_files(data, "scalacv_3", "0.4.3")
        self.assertEqual(4, len(files))
        self.assertTrue(all(path == Path("/tmp/out.jar") for path, _ in files))
        with self.assertRaises(ValueError):
            published.artifact_files(data, "scalacv_3", "0.4.4")
        data["payload"].pop()
        with self.assertRaises(ValueError):
            published.artifact_files(data, "scalacv_3", "0.4.3")

    def test_rejects_wrong_coordinates_and_a_renamed_payload_file(self):
        def manifest():
            return {"meta": {"group": "com.worxbend", "id": "scalacv_3", "version": "0.4.3"},
                    "payload": [["ref:v0:hash:/tmp/out.jar", f"scalacv_3-0.4.3{suffix}"]
                                for suffix in RELEASE_SUFFIXES]}
        for field, wrong in (("group", "com.example"), ("id", "scalacv-zio_3")):
            data = manifest()
            data["meta"][field] = wrong
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, "wrong published coordinates"):
                published.artifact_files(data, "scalacv_3", "0.4.3")
        renamed = manifest()
        renamed["payload"][-1][1] = "scalacv_3-0.4.3-extra.jar"
        with self.assertRaisesRegex(ValueError, "expected POM, binary, source and javadoc jars"):
            published.artifact_files(renamed, "scalacv_3", "0.4.3")


class BinaryCompatibilityTest(unittest.TestCase):
    def test_pathref_keeps_everything_after_the_third_colon(self):
        self.assertEqual("/out/core.jar", compatibility.pathref("ref:v0:4f2a:/out/core.jar"))
        self.assertEqual("C:/out/core.jar", compatibility.pathref("ref:v0:4f2a:C:/out/core.jar"))
        self.assertEqual("/odd:dir/a:b.jar", compatibility.pathref("qref:v1:00ff:/odd:dir/a:b.jar"))

    def test_selectors_join_targets_with_a_plus_between_each_and_none_leading(self):
        self.assertEqual([], compatibility.selectors([]))
        self.assertEqual(["core.jar"], compatibility.selectors(["core.jar"]))
        self.assertEqual(
            ["core.jar", "+", "core.runClasspath", "+", "zio.jar"],
            compatibility.selectors(["core.jar", "core.runClasspath", "zio.jar"]),
        )

    def test_cached_outputs_reads_jar_and_run_classpath_from_mill_out_tree(self):
        with tempfile.TemporaryDirectory() as tmp:
            checkout = Path(tmp)
            for module in compatibility.MODULES:
                out = checkout / "out" / module
                out.mkdir(parents=True)
                (out / "jar.json").write_text(json.dumps({"value": f"ref:v0:1a2b:/out/{module}.jar"}))
                (out / "runClasspath.json").write_text(json.dumps(
                    {"value": [f"qref:v1:3c4d:/cache/{module}-dep.jar", "ref:v0:5e6f:/out/classes"]}))
            self.assertEqual(
                {m: (f"/out/{m}.jar", os.pathsep.join((f"/cache/{m}-dep.jar", "/out/classes")))
                 for m in compatibility.MODULES},
                compatibility.cached_outputs(checkout),
            )

    def test_checkout_baseline_rejects_a_tag_that_moved_off_its_pinned_commit(self):
        expected, actual = "a" * 40, "b" * 40
        with tempfile.TemporaryDirectory() as tmp, patch.object(
                compatibility, "run", return_value=SimpleNamespace(stdout=f"{actual}\n")) as run:
            with self.assertRaisesRegex(RuntimeError, f"expected {expected}, got {actual}"):
                compatibility.checkout_baseline("v0.4.0", expected, Path(tmp))
        run.assert_called_once()

    def test_compare_module_is_compatible_only_when_japicmp_exits_zero(self):
        jars = {"core": ("/old/core.jar", "")}
        for returncode, compatible in ((0, True), (1, False)):
            with self.subTest(returncode=returncode), tempfile.TemporaryDirectory() as tmp, \
                    patch.object(compatibility.subprocess, "run",
                                 return_value=subprocess.CompletedProcess([], returncode)), \
                    patch("builtins.print"):
                self.assertIs(compatible, compatibility.compare_module(
                    Path("japicmp.jar"), "v0.4.0", "core", jars, jars, Path(tmp)))

    def test_cached_outputs_fails_when_a_module_was_not_built(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(FileNotFoundError):
                compatibility.cached_outputs(Path(tmp))

    def test_outputs_retries_transient_mill_failure_then_returns_cached_outputs(self):
        checkout = Path("/tmp/checkout")
        expected = {"core": ("/out/core.jar", "")}
        error = subprocess.CalledProcessError(1, ["mill"])
        with patch.object(compatibility, "run", side_effect=[error, None]) as run, \
                patch.object(compatibility, "cached_outputs", return_value=expected) as cached, \
                patch("builtins.print"):
            self.assertEqual(expected, compatibility.outputs(checkout, sleep=lambda _: None))
        self.assertEqual(2, run.call_count)
        cached.assert_called_once_with(checkout)

    def test_outputs_propagates_persistent_mill_failure(self):
        checkout = Path("/tmp/checkout")
        error = subprocess.CalledProcessError(1, ["mill"])
        with patch.object(compatibility, "run", side_effect=error) as run, \
                patch.object(compatibility, "cached_outputs") as cached, \
                patch("builtins.print"):
            with self.assertRaises(subprocess.CalledProcessError):
                compatibility.outputs(checkout, sleep=lambda _: None)
        self.assertEqual(compatibility.BUILD_ATTEMPTS, run.call_count)
        cached.assert_not_called()


if __name__ == "__main__":
    unittest.main()
