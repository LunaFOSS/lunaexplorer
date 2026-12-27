#!/usr/bin/env python3
"""Check the packaged release manifest against this app's reviewed permissions."""

import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys


ANDROID = "http://schemas.android.com/apk/res/android:"


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"Duplicate policy key {key}")
        result[key] = value
    return result


def read_policy(path):
    policy = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique_object)
    if not isinstance(policy, dict) or policy.keys() - {"usesCleartextTraffic"} != {"package", "permissions"}:
        raise ValueError("Expected package and permissions in APK policy")
    if "usesCleartextTraffic" in policy and policy["usesCleartextTraffic"] != "absent":
        raise ValueError("Only 'absent' can override the default usesCleartextTraffic policy")
    if not isinstance(policy["package"], str) or not policy["package"]:
        raise ValueError("Expected a package name")
    if not isinstance(policy["permissions"], dict):
        raise ValueError("Expected permission names mapped to maxSdkVersion or null")
    for name, maximum in policy["permissions"].items():
        if not name or maximum is not None and (type(maximum) is not int or maximum < 1):
            raise ValueError(f"Invalid permission or maxSdkVersion for {name!r}")
    return policy


def elements(tree):
    """Read each element with its own attributes from Build Tools' aapt2 xmltree."""
    tag = None
    for line in tree.splitlines():
        line = line.strip()
        if line.startswith("N: "):
            continue
        if line.startswith("E: "):
            if tag:
                yield tag, attrs
            tag = line.split()[1]
            attrs = {}
            continue
        match = re.fullmatch(r"A: ([^(=]+)(?:\(0x[0-9a-fA-F]+\))?=(.*)", line)
        if not tag or not match:
            raise ValueError(f"Unexpected aapt2 output {line!r}")
        key = match[1]
        if key.startswith(ANDROID):
            key = "android:" + key.removeprefix(ANDROID)
        if key in attrs:
            raise ValueError(f"Duplicate {key} on {tag}")
        attrs[key] = match[2].split(" (Raw: ", 1)[0]
    if tag:
        yield tag, attrs


def check(tree, policy):
    package = None
    app = None
    permissions = {}
    for tag, attrs in elements(tree):
        if tag == "manifest":
            if package is not None or attrs.get("package") != json.dumps(policy["package"]):
                raise ValueError(f"Expected one manifest for {policy['package']}")
            package = policy["package"]
        elif tag == "application":
            if app is not None:
                raise ValueError("Duplicate application")
            app = attrs
        elif tag.startswith("uses-permission"):
            if tag != "uses-permission" or attrs.keys() - {"android:name", "android:maxSdkVersion"}:
                raise ValueError(f"Unsupported {tag} declaration {attrs}")
            name = json.loads(attrs.get("android:name", "null"))
            if not isinstance(name, str) or not name or name in permissions:
                raise ValueError(f"Missing or duplicate permission {name!r}")
            maximum = attrs.get("android:maxSdkVersion")
            permissions[name] = int(maximum) if maximum is not None else None

    if package is None or app is None:
        raise ValueError("Missing manifest or application")
    if app.get("android:allowBackup") != "false":
        raise ValueError("Release requires allowBackup=false")
    for key in ("android:debuggable", "android:testOnly", "android:usesCleartextTraffic"):
        if app.get(key, "false") != "false":
            raise ValueError(f"Release must not enable {key}")
    expected = policy["permissions"]
    changes = [
        f"{name} expected {expected.get(name, 'absent')}, found {permissions.get(name, 'absent')}"
        for name in sorted(permissions.keys() | expected.keys())
        if permissions.get(name, "absent") != expected.get(name, "absent")
    ]
    if changes:
        raise ValueError("Permissions or maxSdkVersion changed\n" + "\n".join(changes))
    if policy.get("usesCleartextTraffic") == "absent":
        if "android:usesCleartextTraffic" in app:
            raise ValueError("Expected usesCleartextTraffic to remain absent")
    elif "android.permission.INTERNET" in permissions and "android:usesCleartextTraffic" not in app:
        raise ValueError("Network apps require explicit usesCleartextTraffic=false")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--policy", type=Path, default=Path(".github/apk-policy.json"))
    parser.add_argument("--aapt2", type=Path)
    args = parser.parse_args()
    if args.aapt2 is None:
        sdk = os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT")
        if not sdk:
            parser.error("Set ANDROID_HOME or supply --aapt2")
        args.aapt2 = Path(sdk) / "build-tools/36.0.0/aapt2"
    try:
        policy = read_policy(args.policy)
        result = subprocess.run(
            [args.aapt2, "dump", "xmltree", args.apk, "--file", "AndroidManifest.xml"],
            stdout=subprocess.PIPE, encoding="utf-8", check=True,
        )
        check(result.stdout, policy)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(f"APK policy failed for {args.apk} — {error}")
    print(f"Verified {policy['package']} and {len(policy['permissions'])} requested permissions")


if __name__ == "__main__":
    main()
