#!/usr/bin/env python3
"""Generate the ChemoChat self-update manifest (chemochat.json).

The app (v1.4+) fetches this file from the public releases-only repo
dannwold/app-releases, compares versionCode, downloads the APK from
the release asset URL, and refuses to install unless the APK's
SHA-256 matches the hash pinned here.

Usage:
    python3 tools/make_update_manifest.py \
        --apk app/build/outputs/apk/debug/app-debug.apk \
        --version-code 5 --version-name 1.4 \
        --notes "What changed" \
        [--out chemochat.json]

versionCode/versionName default to the values in app/build.gradle.kts
so CI and the APK can never disagree. The apkUrl follows the shared
release layout: tag chemochat-v<versionName>, asset ChemoChat.apk
in dannwold/app-releases.
"""

import argparse
import hashlib
import json
import re
import sys
from pathlib import Path

RELEASES_REPO = "dannwold/app-releases"
ASSET_NAME = "ChemoChat.apk"


def read_gradle_version(gradle_file: Path) -> tuple[int, str]:
    text = gradle_file.read_text(encoding="utf-8")
    code = re.search(r"versionCode\s*=\s*(\d+)", text)
    name = re.search(r'versionName\s*=\s*"([^"]+)"', text)
    if not code or not name:
        raise SystemExit(f"versionCode/versionName not found in {gradle_file}")
    return int(code.group(1)), name.group(1)


def sha256_hex(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def build_manifest(apk: Path, version_code: int, version_name: str,
                   notes: str) -> dict:
    tag = f"chemochat-v{version_name}"
    return {
        "app": "chemochat",
        "versionCode": version_code,
        "versionName": version_name,
        "apkUrl": (
            f"https://github.com/{RELEASES_REPO}/releases/download/"
            f"{tag}/{ASSET_NAME}"
        ),
        "sha256": sha256_hex(apk),
        "notes": notes,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--version-code", type=int)
    parser.add_argument("--version-name")
    parser.add_argument("--notes", default="")
    parser.add_argument("--gradle-file", type=Path,
                        default=Path("app/build.gradle.kts"))
    parser.add_argument("--out", type=Path, default=Path("chemochat.json"))
    args = parser.parse_args()

    if not args.apk.is_file():
        raise SystemExit(f"APK not found: {args.apk}")
    gradle_code, gradle_name = read_gradle_version(args.gradle_file)
    version_code = args.version_code or gradle_code
    version_name = args.version_name or gradle_name
    if version_code != gradle_code or version_name != gradle_name:
        raise SystemExit(
            f"version mismatch: manifest would say {version_name} "
            f"({version_code}) but {args.gradle_file} says "
            f"{gradle_name} ({gradle_code})"
        )

    manifest = build_manifest(
        args.apk, version_code, version_name,
        args.notes or f"ChemoChat {version_name}",
    )
    args.out.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(manifest, indent=2))
    print(f"wrote {args.out}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
