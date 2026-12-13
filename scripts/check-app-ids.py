#!/usr/bin/env python3
# Copyright (c) Waymesh contributors
# SPDX-License-Identifier: BSD-3-Clause
"""Catch changes to install identity and cross-app launcher shortcuts."""
import json
from pathlib import Path
from xml.etree import ElementTree

android = Path(__file__).resolve().parents[1] / "android"
attr = "{http://schemas.android.com/apk/res/android}"
for variant, source, expected in (
    ("debug", "debug", "app.waymesh.android.debug"),
    ("release", "main", "app.waymesh.android"),
):
    metadata = android / "build/outputs/apk" / variant / "output-metadata.json"
    actual = json.loads(metadata.read_text())["applicationId"]
    if actual != expected:
        raise SystemExit(f"{variant} has ID {actual}, expected {expected}")
    shortcuts = ElementTree.parse(android / "src" / source / "res/xml/shortcuts.xml")
    intents = shortcuts.findall("shortcut/intent")
    for action in ("CONNECT_VPN", "DISCONNECT_VPN"):
        matches = [i for i in intents if i.get(attr + "action") == f"{actual}.{action}"]
        if len(matches) != 1 or matches[0].get(attr + "targetPackage") != actual:
            raise SystemExit(f"Wrong or missing {action} shortcut for {actual}")
    print(f"{variant} identity and shortcuts OK ({actual})")
