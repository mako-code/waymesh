#!/usr/bin/env python3
# Copyright (c) Waymesh contributors
# SPDX-License-Identifier: BSD-3-Clause
"""Record the SHA-256 of each Tailscale Go toolchain archive that tool/go downloads."""
import json
from pathlib import Path
import sys
import urllib.request

PLATFORMS = ("darwin-amd64", "darwin-arm64", "linux-amd64", "linux-arm64")


def main():
    root = Path(__file__).resolve().parent.parent
    rev = (root / "go.toolchain.rev").read_text().strip()
    url = f"https://api.github.com/repos/tailscale/go/releases/tags/build-{rev}"
    with urllib.request.urlopen(url, timeout=60) as response:
        assets = {a["name"]: a.get("digest") or "" for a in json.load(response)["assets"]}
    lines = []
    for platform in PLATFORMS:
        digest = assets.get(f"{platform}.tar.gz", "")
        if not digest.startswith("sha256:"):
            sys.exit(f"build-{rev} has no SHA-256 for {platform}.tar.gz")
        lines.append(f"{digest.removeprefix('sha256:')}  build-{rev}/{platform}.tar.gz\n")
    (root / "go.toolchain.sha256").write_text("".join(lines))


if __name__ == "__main__":
    main()
