#!/usr/bin/env python3
"""Require an exact release tag, changelog entry and matching versions for every published artifact."""

import json
import re
import subprocess

from release_modules import MODULES, ROOT, is_release_tag, mill, release_tag_from_env, release_version, required_env


def validate_tag(tag: str) -> str:
    """The version a well-formed, non-snapshot release tag publishes: the tag without its leading `v`."""
    if not is_release_tag(tag):
        raise ValueError(f"invalid release tag: {tag!r}")
    version = release_version(tag)
    if version.upper().endswith("-SNAPSHOT"):
        raise ValueError("release tags cannot publish snapshots")
    return version


def validate_versions(tag: str, versions: dict[str, str]) -> str:
    expected = validate_tag(tag)
    if set(versions) != set(MODULES):
        raise ValueError(f"release versions must cover exactly {', '.join(MODULES)}")
    for module, version in versions.items():
        if version != expected:
            raise ValueError(f"{module}.publishVersion {version!r} does not match {tag!r}")
    return expected


def validate_changelog(version: str, changelog: str) -> None:
    if not re.search(rf"^## \[{re.escape(version)}\](?:\s|$)", changelog, re.MULTILINE):
        raise ValueError(f"CHANGELOG.md needs a '## [{version}]' release heading")


def main() -> None:
    tag = release_tag_from_env("select a release tag, not a branch, when dispatching publication")
    version = validate_tag(tag)
    subprocess.run(["git", "diff", "--exit-code", "HEAD"], cwd=ROOT, check=True)
    head = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    tagged = subprocess.check_output(["git", "rev-parse", f"refs/tags/{tag}^{{commit}}"], cwd=ROOT, text=True).strip()
    if head != tagged or head != required_env("GITHUB_SHA", "the commit the release event fired on"):
        raise ValueError("checkout must be the exact event tag commit")
    modules = {line.removesuffix(".publishArtifacts") for line in
               mill("resolve", "__:PublishModule.publishArtifacts").splitlines()}
    if modules != set(MODULES):
        raise ValueError(f"unexpected publishable modules: {sorted(modules)}")
    versions = {module: json.loads(mill("show", f"{module}.publishVersion")) for module in MODULES}
    validate_versions(tag, versions)
    validate_changelog(version, (ROOT / "CHANGELOG.md").read_text())
    print(f"Validated {tag} at {head}: exactly {len(MODULES)} libraries, version {version}")


if __name__ == "__main__":
    main()
