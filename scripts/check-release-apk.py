#!/usr/bin/env python3
# Copyright (c) Waymesh contributors
# SPDX-License-Identifier: BSD-3-Clause
"""Check the actual native payload of a universal Waymesh APK, before or after signing."""
import argparse
from pathlib import Path
import re
import struct
import zipfile

# Expected ELF class and e_machine, for 32/64-bit ARM and Intel.
ARCH = {"armeabi-v7a": (1, 40), "arm64-v8a": (2, 183), "x86": (1, 3), "x86_64": (2, 62)}


def verify_library(data, abi, path):
    kind, machine = ARCH[abi]
    if data[:6] != b"\x7fELF" + bytes([kind, 1]) or struct.unpack_from("<H", data, 18)[0] != machine:
        raise ValueError(f"{path} has the wrong ELF architecture")
    if kind == 2:
        offset = struct.unpack_from("<Q", data, 32)[0]
        size, count = struct.unpack_from("<HH", data, 54)
        header = "<IIQQQQQQ"
    else:
        offset = struct.unpack_from("<I", data, 28)[0]
        size, count = struct.unpack_from("<HH", data, 42)
        header = "<IIIIIIII"
    loads = 0
    for i in range(count):
        fields = struct.unpack_from(header, data, offset + i * size)
        if fields[0] != 1:  # PT_LOAD
            continue
        loads += 1
        loc = 2 if kind == 2 else 1
        if fields[-1] < 16384 or (fields[loc] - fields[loc+1]) % 16384:
            raise ValueError(f"{path} is incompatible with 16 KB pages")
    if not loads:
        raise ValueError(f"No loadable segments in {path}")


def pinned_engine():
    root = Path(__file__).resolve().parents[1]
    pins = re.findall(r"^\s*(?:require\s+)?tailscale\.com\s+(\S+)", (root / "go.mod").read_text(), re.M)
    if len(pins) != 1 or not re.fullmatch(r"v\d+\.\d*[02468]\.\d+", pins[0]):
        raise ValueError(f"Expected a stable Tailscale tag in go.mod, found {pins}")
    version = pins[0]
    for line in (root / "go.sum").read_text().splitlines():
        module, tag, digest = line.split()
        if (module, tag) == ("tailscale.com", version):
            return version, digest
    raise ValueError(f"Missing Go checksum for tailscale.com {version}")


def verify_engine(data, path, version, digest, revision=None):
    # Go embeds tab-delimited dependency records. A local replace has no module digest.
    records = set(re.findall(rb"\ndep\ttailscale\.com\t([^\n]+)", data))
    if records != {f"{version}\t{digest}".encode()}:
        raise ValueError(f"{path} does not contain the pinned tailscale.com {version} and checksum")
    if revision:
        # mkversion stamps both repos. Only -g identifies the Android commit.
        stamp = revision.encode()
        long_version = re.escape(version[1:].encode()) + rb"-t[0-9a-f]{9}-g" + stamp[:9] + b"\0"
        if not re.search(long_version, data) or b"\0" + stamp + b"\0" not in data:
            raise ValueError(f"{path} was not built from clean revision {revision}")


def verify(apk, revision=None, public=False):
    if public and not revision:
        raise ValueError("A public build needs --revision with the release commit")
    if revision and not re.fullmatch(r"[a-f0-9]{40}", revision):
        raise ValueError("Expected the full Git SHA of the release commit")
    version, digest = pinned_engine()
    with zipfile.ZipFile(apk) as archive:
        # gomobile can preserve an absolute module replacement even with -trimpath.
        if public:
            for entry in archive.infolist():
                data = archive.read(entry)
                if any(prefix in data for prefix in (b"/Users/", b"/home/", b":\\Users\\")):
                    raise ValueError(f"Home directory path in {entry.filename}. Build in a neutral checkout.")
        if "assets/debug_policies.json" in archive.namelist():
            raise ValueError("Debug policies must never be shipped")
        libs = [f for f in archive.namelist() if f.startswith("lib/") and f.endswith(".so")]
        if len(set(libs)) != len(libs):
            raise ValueError("Duplicate native libraries")
        abis = {f.split("/")[1] for f in libs}
        if abis != ARCH.keys():
            raise ValueError(f"Expected a universal APK. Found {sorted(abis)}")
        for name in archive.namelist():
            if name.startswith("classes") and name.endswith(".dex"):
                dex = archive.read(name)
                if any(marker in dex for marker in (
                    b"app.waymesh.android.integration.LOGIN",
                    b"com/tailscale/ipn/IntegrationLoginWorker;",
                    b"com/tailscale/ipn/IntegrationLoginReceiver;",
                )):
                    raise ValueError(f"Debug-only login fixture in {name}")
        for abi in sorted(abis):
            engine = f"lib/{abi}/libgojni.so"
            if engine not in libs:
                raise ValueError(f"Missing VPN engine for {abi}")
            paths = [f for f in libs if f.startswith(f"lib/{abi}/")]
            for path in paths:
                data = archive.read(path)
                verify_library(data, abi, path)
                if path == engine:
                    verify_engine(data, path, version, digest, revision)
            print(f"{abi}: Tailscale {version} verified, {len(paths)} ELF libraries verified (16 KB)")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--revision", help="Require a clean native build of this full Git SHA")
    parser.add_argument("--public", action="store_true", help="Reject home directory paths in distribution builds")
    args = parser.parse_args()
    try:
        verify(args.apk, args.revision, args.public)
    except (ValueError, struct.error, zipfile.BadZipFile) as error:
        parser.error(str(error))
