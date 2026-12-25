#!/usr/bin/env python3
# Copyright (c) Waymesh contributors
# SPDX-License-Identifier: BSD-3-Clause
"""Choose emulator coverage. Unknown paths and non-PR builds get every test."""
import os
import subprocess


def scope(paths):
    result = "docs"
    for path in paths:
        if path.startswith("docs/") or path in {
            "README.md", "CODE_OF_CONDUCT.md", "CONTRIBUTING.md", "SECURITY.md", "ROADMAP.md"
        }:
            continue
        if path.startswith((
            "android/src/main/java/com/tailscale/ipn/ui/theme/",
            "android/src/main/res/drawable",
            "android/src/main/res/mipmap",
            ".github/ISSUE_TEMPLATE/",
        )) or path in {
            "android/src/main/java/com/tailscale/ipn/ui/components/WaymeshArt.kt",
            "android/src/main/java/com/tailscale/ipn/ui/components/Snowfall.kt",
            "android/src/main/java/com/tailscale/ipn/ui/view/AppearanceView.kt",
            ".github/dependabot.yml", ".github/pull_request_template.md",
            ".github/workflows/go_mod_tidy.yml", ".github/workflows/license-headers.yml",
            ".github/workflows/upstream.yml", "scripts/upstream.py", "scripts/test_upstream.py",
        }:
            result = "quick"
        else:
            return "full"
    return result if paths else "full"


def main():
    level = "full"
    if os.getenv("GITHUB_EVENT_NAME") == "pull_request":
        # Checkout uses the synthetic merge commit. Its first parent is the
        # exact base being tested. Include both sides of renames and deletions.
        diff = subprocess.run(
            ["git", "diff", "--no-renames", "--name-only", "-z", "HEAD^1", "HEAD"],
            stdout=subprocess.PIPE,
        )
        if diff.returncode == 0:
            level = scope(os.fsdecode(diff.stdout).rstrip("\0").split("\0"))
    print(level)


if __name__ == "__main__":
    main()
