import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from support import load_script

release = load_script("validate-release")
published = load_script("verify-published")
compatibility = load_script("binary-compatibility")


class ReleaseValidationTest(unittest.TestCase):
    def test_release_and_prerelease(self):
        for version in ("0.4.3", "0.5.0-RC.1"):
            self.assertEqual(version, release.validate_versions("v" + version, dict.fromkeys(release.MODULES, version)))

    def test_rejects_branches_snapshots_and_malformed_tags(self):
        for tag in ("master", "0.4.3", "v0.4", "v0.4.3-SNAPSHOT", "v0.4.3\n", "v0.4.3;echo hi"):
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                release.validate_versions(tag, dict.fromkeys(release.MODULES, tag[1:]))

    def test_rejects_dirty_stale_or_incomplete_versions(self):
        for bad in ("0.4.2", "0.4.3-DIRTY123", None):
            versions = dict.fromkeys(release.MODULES, "0.4.3")
            versions["zio"] = bad
            with self.assertRaises(ValueError):
                release.validate_versions("v0.4.3", versions)
        for modules in (release.MODULES[:-1], (*release.MODULES, "examples")):
            with self.assertRaises(ValueError):
                release.validate_versions("v0.4.3", dict.fromkeys(modules, "0.4.3"))

    def test_changelog_requires_exact_heading(self):
        release.validate_changelog("0.4.3", "## [0.4.3] — 2026-10-15\n")
        for text in ("## [Unreleased]", "## [0.4.30]", "Mention 0.4.3", "## [0x4x3]"):
            with self.assertRaises(ValueError):
                release.validate_changelog("0.4.3", text)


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
                "payload": [["ref:v0:hash:/tmp/out.jar", f"scalacv_3-0.4.3{suffix}"] for suffix in
                            (".pom", ".jar", "-sources.jar", "-javadoc.jar")]}
        files = published.artifact_files(data, "scalacv_3", "0.4.3")
        self.assertEqual(4, len(files))
        self.assertTrue(all(path == Path("/tmp/out.jar") for path, _ in files))
        with self.assertRaises(ValueError):
            published.artifact_files(data, "scalacv_3", "0.4.4")
        data["payload"].pop()
        with self.assertRaises(ValueError):
            published.artifact_files(data, "scalacv_3", "0.4.3")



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

    def test_cached_outputs_fails_when_a_module_was_not_built(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(FileNotFoundError):
                compatibility.cached_outputs(Path(tmp))


if __name__ == "__main__":
    unittest.main()
