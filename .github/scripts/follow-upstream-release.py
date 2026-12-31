#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0

import json
import os
import re
import subprocess
import sys
from pathlib import Path

from fork_release_policy import (
    ANDROID_MAX_VERSION_CODE, distribution_floor, latest_stable, upstream_version_code,
)
from merge_upstream import apply_fork_overlay

UPSTREAM = "Asterisk4Magisk/AsteriskNG"
FIRST_TRACKED_TAG = "v1.5.1"
REVISION_PROPERTY = "asteriskNgForkRevision"
INITIAL_VERSION_CODE = 555
FORK_POINT = "1805436e4276b2a2e595339c782316fc4a39cc8b"
PROJECT_CONFIG = "buildSrc/src/main/kotlin/BuildConfig.kt"
STABLE = r"v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)"
FORK = rf"({STABLE})-r\.(?P<revision>[1-9][0-9]*)"


def run(*args, data=None):
    return subprocess.run(args, input=data, text=True, check=True, stdout=subprocess.PIPE).stdout.strip()


def releases(repo):
    pages = json.loads(run("gh", "api", "--paginate", "--slurp", f"repos/{repo}/releases?per_page=100"))
    return [release for page in pages for release in page]


def version(tag):
    return tuple(int(part) for part in tag[1:].split("."))


def was_published(upstream_tag, fork_releases):
    for release in fork_releases:
        if release["draft"]:
            continue
        tag = release["tag_name"]
        if tag == f"{upstream_tag}-r.1":
            return True
        if release["prerelease"]:
            continue
        match = re.fullmatch(FORK, tag)
        if match and version(match[1]) >= version(upstream_tag):
            return True
    return False


def next_fork_revision(upstream_tag, fork_releases):
    revisions = []
    for release in fork_releases:
        if release["draft"] or release["prerelease"]:
            continue
        match = re.fullmatch(FORK, release["tag_name"])
        if match and match[1] == upstream_tag:
            revisions.append(int(match["revision"]))
    if not revisions:
        raise ValueError(f"No published fork revision for upstream {upstream_tag}")
    return max(revisions) + 1


def official_tag_commit(upstream_tag):
    git_ref = json.loads(run("gh", "api", f"repos/{UPSTREAM}/git/ref/tags/{upstream_tag}"))["object"]
    while git_ref["type"] == "tag":
        git_ref = json.loads(run("gh", "api", f"repos/{UPSTREAM}/git/tags/{git_ref['sha']}"))["object"]
    if git_ref["type"] != "commit":
        raise ValueError(f"Upstream tag {upstream_tag} does not resolve to a commit")
    return git_ref["sha"]


def release_candidate(upstream_release, fork_releases, repo, revision):
    upstream_tag = upstream_release["tag_name"]
    fork_tag = f"{upstream_tag}-r.{revision}"
    fork_source = run("git", "rev-parse", "HEAD")
    run("git", "fetch", "--no-tags", f"https://github.com/{UPSTREAM}.git",
        "+refs/heads/main:refs/remotes/upstream/main",
        f"+refs/tags/{upstream_tag}:refs/upstream-release/{upstream_tag}")
    upstream_commit = run("git", "rev-parse", "--verify", f"refs/upstream-release/{upstream_tag}^{{commit}}")
    if official_tag_commit(upstream_tag) != upstream_commit:
        raise ValueError(f"GitHub and Git disagree on the commit for {upstream_tag}")
    config = run("git", "show", f"{upstream_commit}:{PROJECT_CONFIG}")
    match = re.search(r'^\s*const val VERSION_NAME = "([^"]+)"', config, re.MULTILINE)
    if not match or match[1] != upstream_tag[1:]:
        raise ValueError(f"{upstream_tag} resolves to {upstream_commit}, whose source version is {match[1] if match else 'missing'}")

    minimum = upstream_version_code(upstream_release, upstream_commit)
    floor = distribution_floor(repo, fork_releases, max(minimum, INITIAL_VERSION_CODE))
    ref = f"refs/tags/{fork_tag}"
    existing = run("git", "ls-remote", "--tags", "origin", ref)
    overlay_source = fork_source
    if existing:
        run("git", "fetch", "--no-tags", "origin", f"{ref}:refs/fork-release/{fork_tag}")
        candidate = run("git", "rev-parse", f"refs/fork-release/{fork_tag}^{{commit}}")
        parents = run("git", "show", "-s", "--format=%P", candidate).split()
        if len(parents) != 2 or parents[0] != upstream_commit:
            raise ValueError(f"Existing {fork_tag} does not have the expected upstream first parent")
        overlay_source = parents[1]
        if subprocess.run(["git", "merge-base", "--is-ancestor", overlay_source, fork_source]).returncode:
            raise ValueError(f"Existing {fork_tag} has a fork parent outside the current fork history")

    bases = run("git", "merge-base", "--all", overlay_source, "refs/remotes/upstream/main").splitlines()
    if len(bases) != 1:
        raise ValueError("Cannot identify a unique fork overlay base")
    if subprocess.run(["git", "merge-base", "--is-ancestor", FORK_POINT, bases[0]]).returncode:
        raise ValueError("Fork overlay base predates the original fork point. Confirm upstream history.")
    overlay = subprocess.check_output(["git", "diff", "--binary", "--full-index", bases[0], overlay_source])
    if not overlay:
        raise ValueError("Fork overlay is empty")
    run("git", "switch", "--detach", upstream_commit)
    try:
        apply_fork_overlay(overlay)
    except (ValueError, OSError, subprocess.CalledProcessError) as error:
        raise ValueError(f"Cannot apply fork changes to {upstream_tag}: {error}") from error
    match = re.search(r'^\s*const val VERSION_NAME = "([^"]+)"', Path(PROJECT_CONFIG).read_text(), re.MULTILINE)
    if not match or match[1] != upstream_tag[1:]:
        raise ValueError("Fork overlay changed the upstream source version")
    properties = Path("gradle.properties")
    contents = properties.read_text()
    revision_line = rf"^{REVISION_PROPERTY}=.*$"
    property_value = f"{REVISION_PROPERTY}={revision}"
    if re.search(revision_line, contents, re.MULTILINE):
        contents = re.sub(revision_line, property_value, contents, flags=re.MULTILINE)
    else:
        contents = f"{contents}\n{property_value}\n"
    properties.write_text(contents)
    run("git", "add", "gradle.properties")
    # Release tags keep the fork's own workflow definitions. Upstream workflow changes
    # are brought into main by sync-upstream; pushing workflow changes with GITHUB_TOKEN is rejected.
    run("git", "rm", "-r", "-f", "--ignore-unmatch", ".github/workflows")
    run("git", "checkout", overlay_source, "--", ".github/workflows")
    # A retry may reproduce a tag created before the updater moved out of MainActivity.
    if not existing and "features.updater.AppUpdateEffect(" not in Path("app/src/main/kotlin/app/AppContent.kt").read_text():
        raise ValueError("Fork overlay lost the startup update check and notification handler")
    about_entry = "AppUpdateSection()" if existing else "features.updater.AppUpdateSection()"
    if about_entry not in Path("app/src/main/kotlin/features/about/AboutPage.kt").read_text():
        raise ValueError("Fork overlay lost the app updater entry")
    tree = run("git", "write-tree")

    if existing:
        if run("git", "rev-parse", f"{candidate}^{{tree}}") != tree:
            raise ValueError(f"Existing {fork_tag} differs from its recorded fork overlay. Inspect the failed release tag.")
        print(f"Reusing {fork_tag} at {candidate}", flush=True)
    else:
        candidate = run(
            "git", "-c", "user.name=github-actions[bot]",
            "-c", "user.email=41898282+github-actions[bot]@users.noreply.github.com",
            "commit-tree", tree, "-p", upstream_commit, "-p", fork_source,
            "-m", f"Prepare {UPSTREAM.split('/')[1]} {fork_tag}", "-m", f"Upstream-release: {upstream_tag}",
        )
    code = int(run("git", "rev-list", "--count", candidate))
    print(f"Upstream tag {upstream_tag} -> {upstream_commit}; upstream main {run('git', 'rev-parse', 'refs/remotes/upstream/main')}")
    print(f"Fork {fork_tag} -> {candidate}; versionCode {code}")

    require_higher(code, floor)
    print(f"versionCode {code} exceeds distribution floor {floor}.")
    return fork_tag, candidate, upstream_commit, code, existing


def require_higher(code, floor):
    if not floor < code <= ANDROID_MAX_VERSION_CODE:
        raise ValueError(f"Candidate versionCode {code} must exceed distribution floor {floor} and fit Android's limit")


def main():
    repo = os.environ["GITHUB_REPOSITORY"]
    fork_releases = releases(repo)
    latest = latest_stable(UPSTREAM)
    latest_tag = latest["tag_name"]
    if sys.argv[1:] == ["--publish-check"]:
        tag = os.environ["RELEASE_TAG"]
        if tag == f"{latest_tag}-r.1":
            eligible = not was_published(latest_tag, fork_releases)
        else:
            eligible = tag == f"{latest_tag}-r.{next_fork_revision(latest_tag, fork_releases)}"
        if not eligible:
            raise ValueError(f"{tag} is no longer the latest unpublished fork candidate")
        if official_tag_commit(latest_tag) != os.environ["UPSTREAM_COMMIT"]:
            raise ValueError(f"Upstream tag {latest_tag} moved after planning")
        minimum = max(INITIAL_VERSION_CODE, upstream_version_code(latest))
        require_higher(int(os.environ["RELEASE_VERSION_CODE"]), distribution_floor(repo, fork_releases, minimum))
        print("Publication preflight passed.")
        return

    check_only = os.environ["CHECK_ONLY"] == "true"
    next_revision = os.environ.get("NEXT_REVISION") == "true"
    override = os.environ.get("UPSTREAM_START_TAG")
    if override and not re.fullmatch(STABLE, override):
        raise ValueError("UPSTREAM_START_TAG must be a stable tag in vX.Y.Z format")
    if override:
        start = json.loads(run("gh", "api", f"repos/{UPSTREAM}/releases/tags/{override}"))
        if start["draft"] or start["prerelease"]:
            raise ValueError("UPSTREAM_START_TAG must refer to a formal upstream release")
    if version(latest_tag) < version(override or FIRST_TRACKED_TAG) or (
        not next_revision and was_published(latest_tag, fork_releases)
    ):
        print(f"No pending fork release for upstream Latest {latest_tag}.")
        return

    revision = next_fork_revision(latest_tag, fork_releases) if next_revision else 1
    tag, candidate, upstream_commit, code, existing = release_candidate(latest, fork_releases, repo, revision)
    if check_only:
        print("Check only: no remote tag or release created. Build workflow was not invoked.")
        return

    if os.environ.get("SIGNING_READY") != "true":
        raise ValueError("Release signing configuration is required before a tag can be created")
    if not existing:
        run("git", "push", "origin", f"{candidate}:refs/tags/{tag}")
    with open(os.environ["GITHUB_OUTPUT"], "a") as stream:
        stream.write(f"release_tag={tag}\nrelease_commit={candidate}\n")
        stream.write(f"upstream_commit={upstream_commit}\nversion_code={code}\n")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, subprocess.CalledProcessError) as error:
        sys.exit(f"::error::{error}")
