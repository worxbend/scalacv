"""The published modules and the helpers every release script shares: one source for each rule."""

import os
from pathlib import Path
import re
import subprocess

ARTIFACTS = {
    "core": "scalacv_3",
    "vision": "scalacv-vision_3",
    "graphs": "scalacv-graphs_3",
    "zio": "scalacv-zio_3",
}
MODULES = tuple(ARTIFACTS)

ROOT = Path(__file__).resolve().parents[1]
CENTRAL = "https://repo.maven.apache.org/maven2"
# vMAJOR.MINOR.PATCH with an optional dot- or hyphen-separated alphanumeric pre-release suffix.
RELEASE_TAG = re.compile(r"v[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?")


def is_release_tag(tag: str) -> bool:
    return RELEASE_TAG.fullmatch(tag) is not None


def release_version(tag: str) -> str:
    """The version a release tag names: the tag without its leading `v`."""
    return tag[1:]


def release_tag_from_env(message: str) -> str:
    """The release tag GitHub Actions dispatched on, or a ValueError carrying `message` for a branch or malformed tag."""
    tag = os.environ.get("GITHUB_REF_NAME", "")
    if os.environ.get("GITHUB_REF_TYPE") != "tag" or not is_release_tag(tag):
        raise ValueError(message)
    return tag


def required_env(name: str, purpose: str) -> str:
    """The value of environment variable `name`, or a ValueError naming it and its `purpose` when unset or empty."""
    value = os.environ.get(name, "")
    if not value:
        raise ValueError(f"{name} must be set: {purpose}")
    return value


def pathref(value: str) -> str:
    """The path of a Mill `ref:`/`qref:` value: everything after its third colon."""
    return value.split(":", 3)[3]


def mill(*args: str) -> str:
    """Run the checked-in Mill launcher at the repository root and return its stripped stdout."""
    return subprocess.check_output([str(ROOT / "mill"), *args], cwd=ROOT, text=True, timeout=900).strip()
