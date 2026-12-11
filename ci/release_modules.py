"""The published modules and the helpers every release script shares: one source for each rule."""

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
# vMAJOR.MINOR.PATCH with an optional dot- or hyphen-separated alphanumeric pre-release suffix.
RELEASE_TAG = re.compile(r"v[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?")


def is_release_tag(tag: str) -> bool:
    return RELEASE_TAG.fullmatch(tag) is not None


def pathref(value: str) -> str:
    """The path of a Mill `ref:`/`qref:` value: everything after its third colon."""
    return value.split(":", 3)[3]


def mill(*args: str) -> str:
    """Run the checked-in Mill launcher at the repository root and return its stripped stdout."""
    return subprocess.check_output([str(ROOT / "mill"), *args], cwd=ROOT, text=True, timeout=900).strip()
