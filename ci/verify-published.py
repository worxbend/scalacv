#!/usr/bin/env python3
"""Compare every remote release file with the artifact built for publication."""

import argparse
import base64
import hashlib
import http.client
import json
from pathlib import Path
import re
import time
import urllib.error
import urllib.request

from release_modules import (ARTIFACTS, CENTRAL, mill, pathref, release_tag_from_env, release_version,
                             required_env)
GROUP = "com.worxbend"
# The POM, binary, source and javadoc jar every published module must carry, as file-name suffixes.
RELEASE_SUFFIXES = (".pom", ".jar", "-sources.jar", "-javadoc.jar")


def request_headers(repository: str) -> dict[str, str]:
    if repository == CENTRAL:
        return {}
    if not re.fullmatch(r"https://maven\.pkg\.github\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository):
        raise ValueError("expected the Maven Central or GitHub Packages HTTPS repository")
    username = required_env("GITHUB_PACKAGES_USERNAME", "the GitHub Packages user that reads the release")
    password = required_env("GITHUB_PACKAGES_PASSWORD", "the GitHub Packages token that reads the release")
    credentials = f"{username}:{password}"
    return {"Authorization": "Basic " + base64.b64encode(credentials.encode()).decode()}


def artifact_files(data: dict, artifact: str, version: str) -> list[tuple[Path, str]]:
    if data["meta"] != {"group": GROUP, "id": artifact, "version": version}:
        raise ValueError(f"wrong published coordinates for {artifact}")
    expected = {f"{artifact}-{version}{suffix}" for suffix in RELEASE_SUFFIXES}
    payload = data["payload"]
    if len(payload) != len(expected) or {name for _, name in payload} != expected:
        raise ValueError(f"{artifact}: expected POM, binary, source and javadoc jars")
    group_path = GROUP.replace(".", "/")
    return [(Path(pathref(ref)), f"{group_path}/{artifact}/{version}/{name}")
            for ref, name in payload]


# How long a just-published file may take to appear: Central mirrors slowly, GitHub Packages almost at once.
CENTRAL_PROPAGATION_SECONDS = 900
PACKAGES_PROPAGATION_SECONDS = 120
REQUEST_TIMEOUT_SECONDS = 30
RETRY_INTERVAL_SECONDS = 5
TRANSIENT_HTTP_STATUSES = (404, 429, 500, 502, 503, 504)
# Failures worth retrying, including ones raised mid-body by response.read() rather than by the open.
TRANSIENT_TRANSPORT_ERRORS = (urllib.error.URLError, TimeoutError, ConnectionError, http.client.IncompleteRead)


def fetch_bytes(request, deadline, *, open_url, clock, sleep) -> bytes:
    while True:
        try:
            with open_url(request, timeout=REQUEST_TIMEOUT_SECONDS) as response:
                return response.read()
        except urllib.error.HTTPError as error:
            error.close()
            if error.code not in TRANSIENT_HTTP_STATUSES:
                raise
            failure = error
        except TRANSIENT_TRANSPORT_ERRORS as error:
            failure = error
        if clock() >= deadline:
            raise RuntimeError(f"could not fetch {request.full_url} before the deadline") from failure
        sleep(RETRY_INTERVAL_SECONDS)


def verify_files(files, repository, headers, *, open_url, clock, sleep) -> None:
    # One shared propagation deadline, not fifteen minutes per missing file.
    propagation = CENTRAL_PROPAGATION_SECONDS if repository == CENTRAL else PACKAGES_PROPAGATION_SECONDS
    deadline = clock() + propagation
    for local, relative in files:
        request = urllib.request.Request(f"{repository}/{relative}", headers=headers)
        downloaded = fetch_bytes(request, deadline, open_url=open_url, clock=clock, sleep=sleep)
        if hashlib.sha256(downloaded).digest() != hashlib.sha256(local.read_bytes()).digest():
            raise ValueError(f"remote release file differs from the built artifact: {relative}")
        print(f"Verified {relative}", flush=True)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("repository")
    args = parser.parse_args()
    repository = args.repository.rstrip("/")
    headers = request_headers(repository)
    tag = release_tag_from_env("remote verification requires a release tag")
    version = release_version(tag)
    files = []
    for module, artifact in ARTIFACTS.items():
        manifest = json.loads(mill("show", f"{module}.publishArtifacts"))
        files.extend(artifact_files(manifest, artifact, version))
    verify_files(files, repository, headers, open_url=urllib.request.urlopen,
                 clock=time.monotonic, sleep=time.sleep)


if __name__ == "__main__":
    main()
