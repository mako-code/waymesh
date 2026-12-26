# Copyright (c) Waymesh contributors
# SPDX-License-Identifier: BSD-3-Clause
"""Exercise the build helpers in a temporary checkout without an SDK or toolchain."""
from concurrent.futures import ThreadPoolExecutor
import hashlib
import os
from pathlib import Path
import runpy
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
        (self.root / "existing.apk").write_text("stale")
        self.script("bin/docker", "touch calls")
        for goals in (
            ("android-smoke-test", "android-integration-test"),
            ("android-smoke-test-run", "android-smoke-test"),
            ("android-smoke-test-run", "android-integration-test-run"),
            ("android-smoke-test-run", "docker-tailscale-debug"),
            ("DEBUG_APK=./existing.apk", "existing.apk", "android-smoke-test-run"),
            ("docker-waymesh-smoke", "android-smoke-test", "DEBUG_APK=waymesh-smoke.apk"),
        ):
            with self.subTest(goals=goals):
                (self.root / "calls").unlink(missing_ok=True)
                result = self.command("make", "-j4", "-k", *goals)
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse((self.root / "calls").exists())

    def test_smoke_uses_the_requested_debug_build_or_prebuilt_release(self):
        self.script("bin/docker", """
            case "$*" in
                "images "*) echo cached ;;
                *" make tailscale-debug "*"DEBUG_APK=$DEBUG_APK"*) echo fresh > "$DEBUG_APK" ;;
                *" /usr/local/bin/run-android-integration-test /workspace/$DEBUG_APK "*"-android.quick")
                    cat "$DEBUG_APK" > tested ;;
                *) exit 2 ;;
            esac
        """)
        for goal, apk, expected in (
            ("android-smoke-test", "./custom.apk", "fresh"),
            ("android-smoke-test-run", "waymesh-smoke.apk", "release"),
        ):
            with self.subTest(goal=goal):
                (self.root / apk).write_text("release")
                result = self.command("make", "-j4", goal, f"DEBUG_APK={apk}", "SMOKE_SCOPE=quick")
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual((self.root / "tested").read_text().strip(), expected)

    def launch_emulator(self, *args, **env):
        runner = ROOT / "scripts/run-android-integration-test-docker.sh"
        (self.root / "runner").write_text(runner.read_text().replace("/dev/kvm", "/dev/null"))
        (self.root / "app.apk").touch()
        # Jump to the last second of the boot budget on the first poll delay.
        # Keep real timeout enforcement and give the emulator time to handle TERM.
        (self.root / "clock").write_text("""
            unset SECONDS
            SECONDS=0
            sleep() {
                SECONDS=$((SECONDS == 0 ? 299 : SECONDS + 1))
                command sleep 0.02
            }
            timeout() {
                echo "$*" >> limits
                command timeout "$@"
            }
        """)
        self.script("sdk/build-tools/34.0.0/aapt2", "echo app.waymesh.android.debug")
        self.script("bin/avdmanager", 'echo avd > "$ANDROID_AVD_HOME/$AVD.ini"')
        self.script("bin/emulator", """
            if [ "$1" = -list-avds ]; then echo "$AVD"; exit; fi
            trap 'echo terminated >> calls; exit 0' TERM
            echo $$ > pid
            i=0
            while [ ! -e crash ] && [ "$i" -lt 1000 ]; do
                sleep 0.01
                i=$((i + 1))
            done
            exit 1
        """)
        self.script("bin/adb", r"""
            echo "$*" >> calls
            if [ "$*" = devices ]; then
                printf 'List of devices attached\n'
                if [ "$OCCUPIED" ]; then printf 'emulator-5554\t%s\n' "$OCCUPIED"; fi
                exit "${DEVICES_STATUS:-0}"
            fi
            [ "$1" = -s ] && [ "$2" = emulator-5554 ] || exit 90
            shift 2
            while [ ! -s pid ]; do sleep 0.01; done
            if [ "$*" = "$DIE_AT" ]; then
                touch crash
                while kill -0 "$(cat pid)" 2>/dev/null; do sleep 0.01; done
            fi
            if [ "$*" = "$DELAY" ] && [ ! -e delayed ]; then
                touch delayed
                exit 124
            fi
            if [ "$*" = "$HANG_AT" ]; then exec sleep 3; fi
            case "$*" in
                get-state) reply=device ;;
                "shell getprop sys.boot_completed") reply=1 ;;
                "shell pm path android")
                    reply=package:/system/framework/framework-res.apk ;;
                "shell cmd activity get-current-user") reply=0 ;;
                "shell cmd activity get-started-user-state 0") reply=RUNNING_UNLOCKED ;;
                "emu avd name") reply=$(printf '%s\r\nOK' "$AVD") ;;
                *) exit 91 ;;
            esac
            if [ "$*" = "$FAIL_AT" ]; then
                if [ "$STDERR_ONLY" ]; then exec >&2; fi
                printf '%s\r\n' "${REPLY-$reply}"
                exit "${STATUS:-0}"
            fi
            printf '%s\r\n' "$reply"
        """)
        self.script("tool/go", r"""
            echo suite >> calls
            printf '%s\n' "$ANDROID_SERIAL" "$TS_TESTWRAPPER_MAX_RETRY_TIME" "$@" > suite
            exit "${SUITE_STATUS:-0}"
        """)
        for name in ("pid", "crash", "delayed", "limits", "suite"):
            (self.root / name).unlink(missing_ok=True)
        calls = self.root / "calls"
        calls.write_text("")
        result = self.command(
            "bash", "runner", "app.apk", *args, BASH_ENV=str(self.root / "clock"),
            ANDROID_HOME=str(self.root / "sdk"), ANDROID_SERIAL="foreign", AVD="owned",
            **env,
        )
        recorded = calls.read_text()
        self.assertNotIn("emu kill", recorded)
        self.assertNotIn("input keyevent", recorded)
        return result, recorded.splitlines()

    def test_emulator_ownership_before_tests_and_cleanup(self):
        for env in (
            {"OCCUPIED": "device"}, {"OCCUPIED": "offline"}, {"DEVICES_STATUS": "7"},
            {"DIE_AT": "get-state"}, {"DIE_AT": "emu avd name"},
            {"FAIL_AT": "emu avd name", "REPLY": "foreign\nOK"},
            {"FAIL_AT": "emu avd name", "REPLY": "owned\nKO"},
            {"FAIL_AT": "emu avd name", "STATUS": "8"},
        ):
            with self.subTest(env=env):
                result, calls = self.launch_emulator(**env)
                self.assertNotEqual(result.returncode, 0)
                self.assertNotIn("suite", calls)
                if "OCCUPIED" in env or "DEVICES_STATUS" in env:
                    self.assertFalse((self.root / "pid").exists())
                    self.assertEqual(calls, ["devices"])
                elif "DIE_AT" in env:
                    self.assertIn("Emulator exited before boot completed", result.stderr)
                    self.assertEqual(calls[-1], "-s emulator-5554 " + env["DIE_AT"])
                else:
                    self.assertEqual(calls[-2:], ["-s emulator-5554 emu avd name", "terminated"])

    def test_emulator_boot_requires_success_and_valid_replies(self):
        for probe, invalid in (
            ("get-state", "offline"),
            ("shell getprop sys.boot_completed", "10"),
            ("shell pm path android", "package:"),
            ("shell cmd activity get-current-user", "Error: unavailable"),
            ("shell cmd activity get-started-user-state 0", "RUNNING_LOCKED"),
        ):
            # A failed command can still print a valid-looking response.
            for failure in ({"REPLY": invalid}, {"STATUS": "9"}, {"STDERR_ONLY": "1"}):
                with self.subTest(probe=probe, failure=failure):
                    result, calls = self.launch_emulator(FAIL_AT=probe, **failure)
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn("Timed out waiting for emulator boot after 300s", result.stderr)
                    status = failure.get("STATUS", "0")
                    self.assertIn(f"emulator-5554, {probe}, exit {status}", result.stderr)
                    self.assertEqual(calls[-3:], [f"-s emulator-5554 {probe}"] * 2 + ["terminated"])

    def test_emulator_rejects_secondary_user_before_tests(self):
        probe = "shell cmd activity get-current-user"
        result, calls = self.launch_emulator(FAIL_AT=probe, REPLY="10")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Expected Android user 0", result.stderr)
        self.assertIn("reply 10", result.stderr)
        self.assertEqual(calls.count(f"-s emulator-5554 {probe}"), 1)
        self.assertEqual(calls[-2:], [f"-s emulator-5554 {probe}", "terminated"])

    def test_emulator_boot_deadline_and_suite_status(self):
        for delay, status, extra in (
            ("get-state", "0", ()),
            ("shell pm path android", "7", ("--android.serial=emulator-5554",)),
            ("shell cmd activity get-current-user", "0", ("-android.serial", "emulator-5554")),
            ("shell cmd activity get-started-user-state 0", "0", ()),
        ):
            with self.subTest(delay=delay, status=status):
                args = ("-run", "^TestAndroidSmoke$", "-android.quick", *extra)
                result, calls = self.launch_emulator(
                    *args, DELAY=delay, SUITE_STATUS=status, TS_TESTWRAPPER_MAX_RETRY_TIME="5m",
                )
                self.assertEqual(result.returncode, int(status), result.stderr)
                probes = [
                    "get-state", "shell getprop sys.boot_completed",
                    "shell pm path android", "shell cmd activity get-current-user",
                    "shell cmd activity get-started-user-state 0", "emu avd name",
                ]
                retry = probes.index(delay) + 1
                probes.insert(retry, delay)
                targeted = [f"-s emulator-5554 {probe}" for probe in probes]
                self.assertEqual(calls, ["devices", *targeted, "suite", "terminated"])
                limits = (self.root / "limits").read_text().splitlines()
                self.assertEqual(limits[0], "--signal=KILL 10 adb devices")
                self.assertEqual(limits[1:], [
                    f"--signal=KILL {5 if i < retry else 1} adb {cmd}"
                    for i, cmd in enumerate(targeted)
                ])
                self.assertEqual((self.root / "suite").read_text().splitlines(), [
                    "emulator-5554", "0s", "run", "tailscale.com/cmd/testwrapper",
                    "./integration/androidvmtest", "-count=1", "-v", "-timeout=30m",
                    "-android.apk=app.apk", *args,
                ])

    def test_emulator_user_readiness_obeys_boot_deadline_and_process_lifetime(self):
        readiness = "shell cmd activity get-started-user-state 0"
        for env in (
            {"DIE_AT": readiness},
            {"DELAY": "get-state", "HANG_AT": readiness},
        ):
            with self.subTest(env=env):
                result, calls = self.launch_emulator(**env)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(calls.count(f"-s emulator-5554 {readiness}"), 1)
                self.assertNotIn("suite", calls)
                self.assertIn(readiness, result.stderr)
                if "DIE_AT" in env:
                    self.assertIn("Emulator exited before boot completed", result.stderr)
                else:
                    self.assertIn("Timed out waiting for emulator boot after 300s", result.stderr)
                    self.assertEqual(calls[-1], "terminated")

    def test_emulator_rejects_argument_separators_before_launch(self):
        # testwrapper appends -json, which go test must see as its own flag.
        for separator in ("-args", "--args", "--"):
            with self.subTest(separator=separator):
                result, calls = self.launch_emulator(
                    "-run", "^TestAndroidSmoke$", "-android.quick", separator, "-android.serial", "emulator-5554"
                )
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("Pass test flags directly", result.stderr)
                self.assertEqual(calls, [])

    def test_emulator_rejects_apk_overrides_and_conflicting_serial_before_launch(self):
        for args in (
            ("-android.apk=",), ("--android.apk", "other.apk"),
            ("--android.apk=other.apk",), ("-android.apk", "app.apk"),
            ("-android.serial=foreign",), ("--android.serial", "foreign"),
            ("--android.serial=foreign",), ("-android.serial", "foreign"),
            ("-android.serial=emulator-5554", "-android.serial="), ("--android.serial",),
        ):
            with self.subTest(args=args):
                result, calls = self.launch_emulator(*args)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("Refusing to override", result.stderr)
                self.assertEqual(calls, [])
                self.assertFalse((self.root / "pid").exists())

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

    def test_gradle_waits_for_generated_inputs(self):
        (self.root / "android/Example Test.kt").touch()
        for name in (".git", "go.mod", "go.sum", "go.toolchain.rev"):
            (self.root / name).touch()
        unstripped = "android/libs/libtailscale_unstripped.aar"
        (self.root / "android/libs").mkdir()
        (self.root / unstripped).write_text("engine\n")
        self.script("scripts/package-engine.sh", 'cp "$1" "$2"')
        self.script("android/gradlew", "cat libs/libtailscale.aar ../tailscale.version > ../inputs")
        # Skip the Go build with -o so its own version dependency can't mask a missing one here.
        result = self.command("make", "-j4", "-o", unstripped, "test", "MKVERSION=echo version")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.root / "inputs").read_text(), "engine\nversion\n")

    def test_license_paths_and_config_exclusion(self):
        source = self.root / "source tree"
        source.mkdir()
        (source / "app.config.ts").write_text("excluded\n")
        (source / "empty.go").touch()
        for owner in ("Tailscale Inc & AUTHORS", "Waymesh contributors"):
            (source / f"{owner}.go").write_text(
                f"// Copyright (c) {owner}\n// SPDX-License-Identifier: BSD-3-Clause\n"
            )
        checker = ROOT / "scripts/check_license_headers.sh"
        shutil.copy(checker, self.root)
        result = self.command("sh", checker.name, source)
        self.assertEqual(result.returncode, 0, result.stderr)
        bad = source / "file name\n[1].kt"
        for contents in ("missing license\n", "\n\nclass MissingLicense\n"):
            with self.subTest(contents=contents):
                bad.write_text(contents)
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

    def test_parallel_go_bootstrap_uses_one_verified_archive(self):
        (self.root / "tool").mkdir()
        shutil.copy(ROOT / "tool/go", self.root / "tool/go")
        (self.root / "go.mod").write_text("go 1.24.0\n")
        (self.root / "go.toolchain.rev").write_text("pinned\n")
        self.script("go/bin/go", 'echo "$1"')
        (self.root / "go/VERSION").write_text("go1.24.0\n")
        archive = self.root / "go.tar.gz"
        subprocess.run(["tar", "-czf", archive, "go"], cwd=self.root, check=True)
        digest = hashlib.sha256(archive.read_bytes()).hexdigest()
        self.script("bin/uname", 'if [ "$1" = -m ]; then echo x86_64; else echo Linux; fi')
        (self.root / "go.toolchain.sha256").write_text(f"{digest}  build-pinned/linux-amd64.tar.gz\n")
        self.script("bin/curl", """
            while [ "$1" != -o ]; do shift; done
            echo download >> calls
            sleep 0.2
            cp go.tar.gz "$2"
        """)
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(lambda arg: self.command("./tool/go", arg), ["version", "env"]))
        for result, arg in zip(results, ["version", "env"]):
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), arg)
        self.assertEqual((self.root / "calls").read_text().splitlines(), ["download"])

    def test_release_revision_is_the_clean_android_stamp(self):
        verify = runpy.run_path(str(ROOT / "scripts/check-release-apk.py"))["verify_engine"]
        engine, app = b"a" * 40, b"b" * 40
        data = (b"\ndep\ttailscale.com\tv1.2.3\th1:example\n"
                b"1.2.3-t" + engine[:9] + b"-g" + app[:9] + b"\0" +
                engine + b"\0" + app + b"\0" + b"0" * 40 + b"\0")
        args = ("libgojni.so", "v1.2.3", "h1:example")
        verify(data, *args, app.decode())
        for wrong in (engine, b"0" * 40, app[:9] + b"c" * 31):
            with self.assertRaisesRegex(ValueError, "revision"):
                verify(data, *args, wrong.decode())
        with self.assertRaisesRegex(ValueError, "revision"):
            verify(data.replace(app, app + b"-dirty"), *args, app.decode())


if __name__ == "__main__":
    unittest.main()
