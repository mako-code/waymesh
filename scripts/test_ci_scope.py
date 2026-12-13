# Copyright (c) Waymesh contributors
# SPDX-License-Identifier: BSD-3-Clause
import runpy
import unittest
from pathlib import Path

scope = runpy.run_path(str(Path(__file__).with_name("ci-scope.py")))["scope"]


class CoverageTest(unittest.TestCase):
    def test_docs(self):
        self.assertEqual(scope(["docs/faq.md", "README.md"]), "docs")

    def test_quick(self):
        self.assertEqual(scope(["android/src/main/res/drawable/icon.xml", "README.md"]), "quick")

    def test_unknown_or_mixed_changes_need_all_suites(self):
        self.assertEqual(scope([]), "full")
        for path in (
            "libtailscale/backend.go", "android/src/main/java/com/tailscale/ipn/App.kt",
            "android/src/main/AndroidManifest.xml", "android/gradle/libs.versions.toml",
            ".github/workflows/android.yml", "Makefile", "unclassified", "docs2/test",
        ):
            with self.subTest(path=path):
                self.assertEqual(scope(["README.md", path]), "full")


if __name__ == "__main__":
    unittest.main()
