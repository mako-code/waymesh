# Copyright (c) Waymesh contributors
# SPDX-License-Identifier: BSD-3-Clause
import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock
from urllib.error import HTTPError

import upstream

IDENTITY = {
    "GIT_AUTHOR_NAME": "Test", "GIT_AUTHOR_EMAIL": "test@example.com",
    "GIT_COMMITTER_NAME": "Test", "GIT_COMMITTER_EMAIL": "test@example.com",
    "GIT_CONFIG_GLOBAL": os.devnull, "GIT_EDITOR": "true",
}


class EngineTest(unittest.TestCase):
    def test_latest_is_the_highest_even_minor_release(self):
        listed = [
            {"tag_name": tag, "prerelease": tag == "v1.108.0", "draft": tag == "v1.108.2"}
            for tag in ("v1.106.9", "v1.106.10", "v1.107.3", "v1.108.0", "v1.108.2", "v1.98.20")
        ]
        with mock.patch.object(upstream, "download", return_value=json.dumps(listed)):
            self.assertEqual(upstream.latest_engine(), "v1.106.10")

    def test_development_versions_are_refused_before_anything_changes(self):
        with mock.patch.object(upstream, "download") as download:
            for version in ("v1.107.0", "v1.108.0-pre", "main"):
                with self.subTest(version=version), self.assertRaises(SystemExit):
                    upstream.update_engine(version)
            download.assert_not_called()

    def test_explicit_older_version_warns_only_if_unreleased(self):
        version = "v1.106.9"
        latest = {"tag_name": "v1.106.10", "prerelease": False, "draft": False}
        revision = "a" * 40

        def download(url, token=None):
            if url == upstream.RELEASES:
                return json.dumps([latest])
            if url == upstream.TOOLCHAIN.format(version):
                return revision
            self.assertEqual(url, f"{upstream.RELEASES}/tags/{version}")
            if state == "missing":
                raise HTTPError(url, 404, "Not Found", {}, None)
            return json.dumps({
                "tag_name": version, "prerelease": state == "prerelease", "draft": state == "draft"
            })

        with tempfile.TemporaryDirectory() as temp, mock.patch.object(upstream, "ROOT", Path(temp)):
            (upstream.ROOT / "go.mod").write_text("tailscale.com v1.106.8\n")
            (upstream.ROOT / "go.toolchain.rev").write_text(revision + "\n")
            for state in ("missing", "draft", "prerelease", "published"):
                output = io.StringIO()
                with self.subTest(state=state), mock.patch.object(upstream, "download", download), \
                        mock.patch.object(subprocess, "run") as run, contextlib.redirect_stdout(output):
                    upstream.update_engine(version)
                    warned = f"has not released {version}" in output.getvalue()
                    self.assertEqual(warned, state != "published", output.getvalue())
                    self.assertEqual(run.call_count, 4)
                    self.assertIn(f"tailscale.com@{version}", run.call_args_list[1].args[0])

    def test_release_lookup_failure_is_not_an_unreleased_tag(self):
        error = HTTPError("https://example.com", 503, "Unavailable", {}, None)
        with error, mock.patch.object(upstream, "download", side_effect=error) as download:
            with self.assertRaises(HTTPError):
                upstream.update_engine("v1.106.9")
            download.assert_called_once()
            self.assertEqual(download.call_args.args[0], f"{upstream.RELEASES}/tags/v1.106.9")


class AppTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.official, self.ours = Path(temp.name, "official"), Path(temp.name, "ours")
        for patch in (
            mock.patch.dict(os.environ, IDENTITY),
            mock.patch.object(upstream, "ROOT", self.ours),
            mock.patch.object(upstream, "APP", str(self.official)),
        ):
            patch.start()
            self.addCleanup(patch.stop)
        self.git(Path(temp.name), "init", "-q", "-b", "main", str(self.official))
        self.commit(self.official, "base", {"App.kt": "one\n", "go.mod": "engine 1\n"})
        self.git(Path(temp.name), "clone", "-q", str(self.official), str(self.ours))
        self.commit(self.ours, "Waymesh", {"App.kt": "ours\n", "docs/upstream.md": "# Notes\n\n"})

    def git(self, repo, *args):
        return subprocess.run(
            ["git", *args], cwd=repo, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE
        ).stdout.decode().strip()

    def commit(self, repo, message, files):
        for name, text in files.items():
            path = repo / name
            path.parent.mkdir(exist_ok=True)
            path.write_text(text)
        self.git(repo, "add", ".")
        self.git(repo, "commit", "-q", "-m", message)
        return self.git(repo, "rev-parse", "HEAD")

    def pending(self):
        upstream.fetch()
        return upstream.pending()

    def test_engine_pins_are_separate_and_conflicts_are_counted(self):
        clean = self.commit(self.official, "new file", {"New.kt": "new\n"})
        pin = self.commit(self.official, "bump", {"go.mod": "engine 2\n"})
        clash = self.commit(self.official, "change", {"App.kt": "two\n"})
        self.assertEqual(self.pending(), ([clean, clash], [pin]))
        self.assertEqual(upstream.conflicts(clean), {})
        self.assertEqual(upstream.conflicts(clash), {"App.kt": 1})

    def test_fetch_survives_pruning(self):
        self.git(self.ours, "config", "fetch.prune", "true")
        for _ in range(3):
            self.assertEqual(self.pending(), ([], []))

    def test_port_is_remembered_after_a_conflict(self):
        clash = self.commit(self.official, "change", {"App.kt": "two\n"})
        with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
            upstream.port([clash[:10]])
        (self.ours / "App.kt").write_text("ours and two\n")
        self.git(self.ours, "add", ".")
        self.git(self.ours, "cherry-pick", "--continue")
        self.assertEqual(self.pending(), ([], []))

    def test_skip_records_the_reason_once(self):
        sha = self.commit(self.official, "change", {"App.kt": "two\n"})
        upstream.skip(sha, "Not needed.")
        self.assertIn(f"- `{sha[:10]}` change. Not needed.\n", upstream.notes().read_text())
        self.assertEqual(self.pending(), ([], []))
        with self.assertRaises(SystemExit):
            upstream.skip(sha, "Again.")

    def test_only_official_commits_can_be_ported(self):
        with self.assertRaises(SystemExit):
            upstream.port(["HEAD"])

    def test_markdown_does_not_link_or_mention(self):
        sha = self.commit(self.official, "fix `x` for @someone (#12)", {"New.kt": "new\n"})
        upstream.fetch()
        line = upstream.describe(sha, markdown=True)
        self.assertTrue(line.endswith("`fix 'x' for @someone (#12)`"), line)


if __name__ == "__main__":
    unittest.main()
