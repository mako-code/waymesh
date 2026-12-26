#!/usr/bin/env python3
# Copyright (c) Waymesh contributors
# SPDX-License-Identifier: BSD-3-Clause
"""Bring official Tailscale updates into Waymesh. See docs/upstream.md."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parent.parent
APP = "https://github.com/tailscale/tailscale-android"
REF = "refs/upstream/main"
# Some tags are test candidates that Tailscale never releases, so tags are not enough.
RELEASES = "https://api.github.com/repos/tailscale/tailscale/releases"
TOOLCHAIN = "https://raw.githubusercontent.com/tailscale/tailscale/{}/go.toolchain.rev"
# Upstream follows development engines and Waymesh follows stable ones, so a
# commit that only moves the pin never applies.
ENGINE_FILES = {"go.mod", "go.sum", "go.toolchain.rev"}


def git(*args, check=True):
    done = subprocess.run(["git", *args], cwd=ROOT, stdout=subprocess.PIPE, check=check)
    return done.stdout.decode(errors="replace").strip()


def download(url, token=None):
    request = urllib.request.Request(url)
    if token:
        request.add_unredirected_header("Authorization", f"Bearer {token}")
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode()


# Engine


def version_key(version):
    """Sort key of a stable release. Tailscale gives those an even minor number."""
    match = re.fullmatch(r"v(\d+)\.(\d+)\.(\d+)", version)
    if match and int(match[2]) % 2 == 0:
        return tuple(map(int, match.groups()))
    return None


def published(release):
    return not release["prerelease"] and not release["draft"]


def latest_engine():
    # CI runners share an address, and GitHub limits anonymous requests from each one.
    releases = json.loads(download(RELEASES, os.getenv("GH_TOKEN")))
    tags = [r["tag_name"] for r in releases if published(r)]
    return max(filter(version_key, tags), key=version_key)


def engine_released(version):
    # Older releases can be absent from the first page of the releases list.
    try:
        release = json.loads(download(f"{RELEASES}/tags/{version}", os.getenv("GH_TOKEN")))
    except urllib.error.HTTPError as error:
        if error.code != 404:
            raise
        error.close()
        return False
    return published(release)


def current_engine():
    return re.search(r"^\s*tailscale\.com (v\S+)", (ROOT / "go.mod").read_text(), re.M)[1]


def update_engine(version):
    if not version:
        version = latest_engine()
    elif not version_key(version):
        sys.exit(f"{version} is not a stable version, such as v1.106.7")
    elif not engine_released(version):
        print(f"Note: Tailscale has not released {version}. The latest release is {latest_engine()}.")
    # A newer engine can need a newer Go than the pinned one, and then the old
    # toolchain refuses to load it. Switch the toolchain first.
    revision = download(TOOLCHAIN.format(version)).strip()
    if not re.fullmatch(r"[0-9a-f]{40}", revision):
        sys.exit(f"tailscale.com {version} has no usable go.toolchain.rev")
    print(f"Updating tailscale.com {current_engine()} to {version}", flush=True)
    pin = ROOT / "go.toolchain.rev"
    if pin.read_text().strip() != revision:
        pin.write_text(revision + "\n")
    go = str(ROOT / "tool/go")
    for command in (
        [sys.executable, str(ROOT / "scripts/update-toolchain-sums.py")],
        [go, "get", f"tailscale.com@{version}"],
        [go, "mod", "tidy"],
        # The module itself is checksummed. Confirm that it names the same toolchain.
        [go, "test", "-run", "^TestGoToolchainRevMatchesOSS$", "."],
    ):
        subprocess.run(command, cwd=ROOT, check=True)


# App


def fetch():
    # With fetch.prune set, git would delete a ref outside the usual remote layout.
    git("fetch", "--quiet", "--no-tags", "--no-prune", APP, f"+refs/heads/main:{REF}")


def notes():
    return ROOT / "docs/upstream.md"


def decided():
    """Commits that were ported, or that docs/upstream.md says are not needed."""
    log = git("log", "--format=%B", f"{git('merge-base', 'HEAD', REF)}..HEAD")
    ported = re.findall(r"^\(cherry picked from commit ([0-9a-f]{40})\)$", log, re.M)
    return tuple(ported + re.findall(r"^- `([0-9a-f]{10,40})` ", notes().read_text(), re.M))


def conflicts(sha):
    """Files that would conflict when porting a commit, with the number of places in each."""
    done = subprocess.run(
        ["git", "merge-tree", "--write-tree", "--name-only", "--no-messages",
         f"--merge-base={sha}^", "HEAD", sha],
        cwd=ROOT, stdout=subprocess.PIPE,
    )
    if done.returncode not in (0, 1):
        done.check_returncode()
    tree, *paths = done.stdout.decode().splitlines()
    found = {}
    for path in paths if done.returncode else ():
        text = git("show", f"{tree}:{path}", check=False)
        found[path] = max(1, len(re.findall(r"^<{7} ", text, re.M)))
    return found


def pending():
    """Split undecided commits, oldest first, into ones to review and engine pins."""
    review, pins = [], []
    done = decided()
    for sha in git(
        "rev-list", "--reverse", "--no-merges", "--right-only", "--cherry-pick", f"HEAD...{REF}"
    ).split():
        if any(sha.startswith(known) for known in done):
            continue
        files = set(git("diff-tree", "--no-commit-id", "--name-only", "-r", sha).splitlines())
        (pins if files <= ENGINE_FILES else review).append(sha)
    return review, pins


def describe(sha, markdown):
    date, subject = git("show", "--no-patch", "--format=%cs %s", sha).split(" ", 1)
    short = sha[:10]
    if markdown:
        # Code spans keep upstream's #numbers and @names from linking to Waymesh or notifying.
        return f"[`{short}`]({APP}/commit/{sha}) {date} `{subject.replace('`', chr(39))}`"
    return f"{short}  {date}  {subject}"


def status(markdown):
    fetch()
    current, latest = current_engine(), latest_engine()
    review, pins = pending()
    heading = "## " if markdown else ""
    bullet = "- " if markdown else "  "
    print(f"{heading}Engine\n")
    if (version_key(current) or ()) >= version_key(latest):
        print(f"Up to date at {current}.")
    else:
        compare = f"https://github.com/tailscale/tailscale/compare/{current}...{latest}"
        print(f"{current} can move to {latest}. Run make update-oss.\n{compare}")
    print(f"\n{heading}Android app\n")
    if not review:
        print("Nothing to review.")
    for sha in review:
        found = conflicts(sha)
        print(bullet + describe(sha, markdown))
        places = ", ".join(f"{Path(path).name} ({count})" for path, count in found.items())
        print(f"    conflicts: {places}" if found else "    applies cleanly")
    if pins:
        print("\nLeft out because they only move upstream's engine pin: "
              + ", ".join(sha[:10] for sha in pins))


def resolve(commit):
    sha = git("rev-parse", "--verify", "--quiet", f"{commit}^{{commit}}", check=False)
    if not sha or git("merge-base", sha, REF, check=False) != sha:
        sys.exit(f"{commit} is not a commit on the official app's main branch")
    return sha


def port(commits):
    fetch()
    shas = [resolve(commit) for commit in commits]
    # -x records the origin, which is how status knows the commit was ported.
    done = subprocess.run(
        ["git", "-c", "merge.conflictStyle=zdiff3", "cherry-pick", "-x", "--signoff", *shas],
        cwd=ROOT,
    )
    if done.returncode:
        sys.exit("\nResolve the files above, git add them, then run git cherry-pick --continue.\n"
                 "Keep the 'cherry picked from' line. To give up, run git cherry-pick --abort.")


def skip(commit, reason):
    fetch()
    sha = resolve(commit)
    if any(sha.startswith(known) for known in decided()):
        sys.exit(f"{sha[:10]} is already decided")
    subject = git("show", "--no-patch", "--format=%s", sha)
    with notes().open("a") as file:
        file.write(f"- `{sha[:10]}` {subject}. {reason}\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    command = commands.add_parser("status", help="list what is new in the engine and the app")
    command.add_argument("--markdown", action="store_true")
    command = commands.add_parser("engine", help="move to a stable engine and its Go toolchain")
    command.add_argument("version", nargs="?", help="for example v1.106.7, default latest release")
    command = commands.add_parser("port", help="cherry-pick commits from the official app")
    command.add_argument("commit", nargs="+")
    command = commands.add_parser("skip", help="record why a commit is not needed")
    command.add_argument("commit")
    command.add_argument("reason")
    args = parser.parse_args()
    try:
        if args.command == "status":
            status(args.markdown)
        elif args.command == "engine":
            update_engine(args.version)
        elif args.command == "port":
            port(args.commit)
        else:
            skip(args.commit, args.reason)
    except subprocess.CalledProcessError as error:
        sys.exit(f"Failed: {' '.join(map(str, error.cmd))}")


if __name__ == "__main__":
    main()
