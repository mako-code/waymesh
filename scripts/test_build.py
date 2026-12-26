# Copyright (c) Waymesh contributors
# SPDX-License-Identifier: BSD-3-Clause
"""Exercise the build helpers in a temporary checkout without an SDK or toolchain."""
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parent.parent


class BuildTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        self.home = self.root / "test home"
        self.home.mkdir()
        (self.root / "android").mkdir()
        for name in ("Makefile", "android/gradle.properties"):
            shutil.copy(ROOT / name, self.root / name)
        self.env = {
            "HOME": str(self.home),
            "PWD": str(self.root),
            "PATH": f"{self.root}/bin:{os.defpath}",
            "ANDROID_SDK_ROOT": str(self.root / "sdk"),
            "JAVA_HOME": str(self.root / "jdk"),
        }

    def script(self, name, body):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("#!/bin/sh\n" + body + "\n")
        path.chmod(0o755)

    def command(self, *args, cwd=None, **env):
        return subprocess.run(
            args, cwd=cwd or self.root, env={**self.env, **env}, text=True, capture_output=True,
            timeout=30,
        )

    def test_emulator_suites_wait_for_the_debug_build(self):
        self.script("bin/docker", """
            case "$*" in
                "images "*) echo cached ;;
                *" make tailscale-debug "*) echo build >> calls; exit "${BUILD_STATUS:-0}" ;;
                *" /usr/local/bin/run-android-integration-test "*) echo run >> calls ;;
                *) exit 2 ;;
            esac
        """)
        for suite in ("android-integration-test", "android-smoke-test"):
            # With -k, a failed build still allows any independent runner to start.
            for target, status, expected in (
                (suite, 1, ["build"]), (suite, 0, ["build", "run"]), (suite + "-run", 0, ["run"])
            ):
                with self.subTest(target=target, status=status):
                    calls = self.root / "calls"
                    calls.write_text("")
                    result = self.command("make", "-j4", "-k", target, BUILD_STATUS=str(status))
                    self.assertEqual(result.returncode == 0, status == 0, result.stderr)
                    self.assertEqual(calls.read_text().splitlines(), expected)

    def test_go_test_requires_successful_package_discovery(self):
        self.script("tool/go", """
            case "$1" in
                list)
                    echo github.com/tailscale/tailscale-android/libtailscale
                    if [ "$LIST_STATUS" = 1 ]; then echo partial; exit 1; fi ;;
                test) echo "$*" >> calls ;;
            esac
        """)
        for status in ("0", "1"):
            with self.subTest(status=status):
                result = self.command("make", "go-test", LIST_STATUS=status)
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse((self.root / "calls").exists())

    def test_emulator_goals_cannot_share_a_device_or_race_a_build(self):
        self.script("bin/docker", "touch calls")
        for goals in (
            ("android-smoke-test", "android-integration-test"),
            ("android-smoke-test-run", "android-smoke-test"),
            ("android-smoke-test-run", "android-integration-test-run"),
            ("android-smoke-test-run", "docker-tailscale-debug"),
        ):
            with self.subTest(goals=goals):
                result = self.command("make", "-j4", *goals)
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse((self.root / "calls").exists())

    def test_custom_debug_apk_is_built_before_use(self):
        (self.root / "custom.apk").write_text("stale")
        self.script("bin/docker", """
            case "$*" in
                "images "*) echo cached ;;
                *" make tailscale-debug "*"DEBUG_APK=custom.apk"*) echo fresh > custom.apk ;;
                *" make tailscale-debug "*) echo fresh > tailscale-debug.apk ;;
                *" /usr/local/bin/run-android-integration-test /workspace/custom.apk "*)
                    cat custom.apk > tested ;;
                *) exit 2 ;;
            esac
        """)
        result = self.command("make", "android-smoke-test", "DEBUG_APK=custom.apk")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.root / "tested").read_text().strip(), "fresh")

    def test_emulator_ownership_before_unlock_and_cleanup(self):
        runner = ROOT / "scripts/run-android-integration-test-docker.sh"
        # Run the actual boot sequence on hosts without KVM too.
        (self.root / "runner").write_text(runner.read_text().replace("/dev/kvm", "/dev/null"))
        (self.root / "app.apk").touch()
        self.script("sdk/build-tools/34.0.0/aapt2", "echo app.waymesh.android.debug")
        self.script("bin/avdmanager", 'echo avd > "$ANDROID_AVD_HOME/$AVD.ini"')
        self.script("bin/emulator", """
            if [ "$1" = -list-avds ]; then echo "$AVD"; exit; fi
            trap 'echo terminated >> calls; exit 0' TERM
            echo $$ > pid
            if [ "$CASE" = dead ]; then exit 1; fi
            i=0
            while [ "$i" -lt 150 ]; do
                sleep 0.1
                i=$((i + 1))
            done
        """)
        self.script("bin/adb", r"""
            case "$*" in
                devices)
                    if [ "$CASE" = occupied ]; then printf 'emulator-5554\tdevice\n'; fi ;;
                "shell getprop sys.boot_completed")
                    while [ ! -s pid ]; do sleep 0.01; done
                    if [ "$CASE" = dead ]; then
                        while kill -0 "$(cat pid)" 2>/dev/null; do sleep 0.01; done
                    fi
                    echo 1 ;;
                "emu avd name") printf '%s\r\nOK\r\n' "$RESPONDER" ;;
                *) echo "$*" >> calls ;;
            esac
        """)
        self.script("tool/go", "echo suite >> calls")
        pid = self.root / "pid"
        for case in ("occupied", "dead", "foreign", "owned"):
            with self.subTest(case=case):
                pid.unlink(missing_ok=True)
                calls = self.root / "calls"
                calls.write_text("")
                result = self.command(
                    "bash", "runner", "app.apk", CASE=case, ANDROID_HOME=str(self.root / "sdk"),
                    AVD="owned", RESPONDER="other" if case == "foreign" else "owned",
                )
                self.assertEqual(result.returncode == 0, case == "owned", result.stderr)
                self.assertEqual(pid.exists(), case != "occupied")
                expected = ["shell input keyevent 82", "suite"] if case == "owned" else []
                if case in ("foreign", "owned"):
                    expected.append("terminated")
                self.assertEqual(calls.read_text().splitlines(), expected)

    def test_clean_dry_run(self):
        result = self.command("make", "-n", "clean")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("pkill", result.stdout)
        removed = [
            arg for line in result.stdout.splitlines() if line.startswith("rm ")
            for arg in shlex.split(line)[1:]
        ]
        for name in ("tailscale-go", "tailscale-go.extracted"):
            self.assertIn(str(self.home / ".cache" / name), removed)

    def test_bind_requires_both_flag_helpers(self):
        for name in ("go.mod", "go.sum", "go.toolchain.rev", "tailscale.version"):
            (self.root / name).touch()
        (self.root / "android/build/go/bin").mkdir(parents=True)
        (self.root / "android/build/go/bin/gobind").touch()
        self.script("android/build/go/bin/gomobile", """
            printf '%s\\n' "$@" > bind
            touch android/libs/libtailscale_unstripped.aar
        """)
        for failed in ("build-tags.sh", "version-ldflags.sh", None):
            with self.subTest(failed=failed):
                for helper in ("build-tags.sh", "version-ldflags.sh"):
                    self.script(helper, f"echo {helper}; exit {int(helper == failed)}")
                result = self.command("make", "build-unstripped-aar")
                self.assertEqual(result.returncode == 0, failed is None, result.stderr)
                self.assertEqual((self.root / "bind").exists(), failed is None)
        args = (self.root / "bind").read_text().splitlines()
        self.assertTrue(args[args.index("-tags") + 1].startswith("build-tags.sh "))
        self.assertTrue(args[args.index("-ldflags") + 1].endswith(" version-ldflags.sh"))

    def test_license_paths_and_config_exclusion(self):
        source = self.root / "source tree"
        source.mkdir()
        (source / "app.config.ts").write_text("excluded\n")
        for owner in ("Tailscale Inc & AUTHORS", "Waymesh contributors"):
            (source / f"{owner}.go").write_text(
                f"// Copyright (c) {owner}\n// SPDX-License-Identifier: BSD-3-Clause\n"
            )
        checker = ROOT / "scripts/check_license_headers.sh"
        shutil.copy(checker, self.root)
        result = self.command("sh", checker.name, source)
        self.assertEqual(result.returncode, 0, result.stderr)
        bad = source / "file name\n[1].kt"
        bad.write_text("missing license\n")
        result = self.command(checker, source)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(bad.name, result.stdout)

    def test_license_read_error_fails(self):
        (self.root / "source.java").write_text("unreadable\n")
        self.script("bin/head", "exit 1")
        result = self.command(ROOT / "scripts/check_license_headers.sh", ".")
        self.assertNotEqual(result.returncode, 0)

    def test_cached_go_from_subdirectory(self):
        repo = self.root / "source tree"
        (repo / "tool").mkdir(parents=True)
        shutil.copy(ROOT / "tool/go", repo / "tool/go")
        (repo / "go.mod").write_text("go 1.24.0\n")
        (repo / "go.toolchain.rev").write_text("pinned\n")
        cache = self.home / ".cache/tailscale-go"
        self.script(cache / "bin/go", 'echo "$PWD $*"')
        (cache / "VERSION").write_text("go1.24.0\n")
        cache.with_suffix(".extracted").write_text("pinned\n")
        subdir = repo / "libtailscale"
        subdir.mkdir()
        result = self.command("../tool/go", "version", cwd=subdir)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), f"{subdir} version")


if __name__ == "__main__":
    unittest.main()
