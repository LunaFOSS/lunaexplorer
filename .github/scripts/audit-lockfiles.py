#!/usr/bin/env python3
"""Check lockfiles against locally downloaded public advisory databases."""

import hashlib
import json
import os
from pathlib import Path
import platform
import re
import subprocess
import sys
import tempfile
from urllib.request import urlopen

VERSION = "v2.8.1"
URL = f"https://github.com/google/osv-scanner/releases/download/{VERSION}/osv-scanner_linux_amd64"
SHA256 = "57f5f728d1d2e5fe74c38e9e900d3ce707316b206360cfc3a798eb997d183b1f"


def install(directory):
    if sys.platform != "linux" or platform.machine() not in {"x86_64", "amd64"}:
        raise ValueError("The pinned OSV scanner requires Linux x86-64")
    executable = directory / "osv-scanner"
    with urlopen(URL, timeout=60) as source:
        binary = source.read(100_000_000)
    if hashlib.sha256(binary).hexdigest() != SHA256:
        raise ValueError("OSV scanner checksum mismatch")
    executable.write_bytes(binary)
    executable.chmod(0o700)
    return executable


def parse(payload, paths, status):
    if status not in (0, 1):
        raise ValueError("OSV scanner failed")
    findings = set()
    scanned = set()
    for result in json.loads(payload)["results"]:
        path = Path(result["source"]["path"])
        if path not in paths or not result["packages"]:
            raise ValueError("Unexpected or empty scanner result")
        scanned.add(path)
        for entry in result["packages"]:
            for advisory in entry.get("vulnerabilities", []):
                package = entry["package"]
                identifier = advisory["id"]
                if not re.fullmatch(r"[a-zA-Z0-9_.-]+", identifier):
                    raise ValueError("Invalid advisory ID")
                findings.add((paths[path], package["name"], package["version"], identifier))
    if scanned != paths.keys() or bool(findings) != bool(status):
        raise ValueError("Incomplete OSV results")
    return sorted(findings)


def scan(manifests):
    """Return matches by checkout. Never run an app or a project-provided scanner."""
    if not manifests:
        raise ValueError("No lockfiles selected")
    with tempfile.TemporaryDirectory(prefix="luna-osv-") as tmp:
        root = Path(tmp)
        paths = {}
        args = [str(install(root)), "scan", "source", "--offline",
                "--download-offline-databases", "--all-packages", "--format=json"]
        for index, (name, manifest) in enumerate(manifests):
            if manifest.name not in {"go.mod", "Cargo.lock"} or manifest.is_symlink():
                raise ValueError("Invalid manifest")
            path = root / str(index) / manifest.name
            path.parent.mkdir()
            path.write_bytes(manifest.read_bytes())
            paths[path] = name
            args.extend(["-L", str(path)])
        # No GitHub credentials, repository config, inherited scanner cache or private source.
        result = subprocess.run(args, cwd=tmp, env={"HOME": tmp, "XDG_CACHE_HOME": tmp + "/cache",
                                "PATH": os.defpath}, capture_output=True, timeout=300)
        return parse(result.stdout, paths, result.returncode)


if __name__ == "__main__":
    try:
        matches = scan([("app", Path(arg)) for arg in sys.argv[1:]])
    except (ValueError, TypeError, KeyError, OSError, subprocess.SubprocessError):
        sys.exit("Advisory check incomplete. Review the scanner pin, database access and manifests.")
    if matches:
        sys.exit("Review the dependency advisory matches in the private LunaFOSS digest.")
    print("All configured lockfiles were checked. No known advisory matches.")
