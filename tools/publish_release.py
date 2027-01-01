#!/usr/bin/env python3
"""Publish a ChemoChat build to the public releases-only repo.

Run by CI (.github/workflows/build.yml) after the APK build. If the
RELEASES_TOKEN secret is not set, this prints a clear notice and
exits 0 — the build stays green and nothing is published. That is
the state until Dan does the one-time setup in README "Updates".

With a token (fine-grained PAT scoped ONLY to dannwold/app-releases,
Contents read/write), it:
  1. refuses to publish over a newer manifest already live
     (an old branch can never downgrade what phones are offered),
  2. creates/reuses the GitHub Release tagged chemochat-v<version>
     in dannwold/app-releases and uploads ChemoChat.apk as its
     asset (replacing any same-name asset from a re-run),
  3. writes chemochat.json (manifest with the APK's SHA-256) to
     the root of dannwold/app-releases via the Contents API.

The token comes from the environment only; it is never printed and
never goes near the app. Source stays in the private repo — only
the APK and manifest become public.
"""

import base64
import json
import os
import sys
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from make_update_manifest import (  # noqa: E402
    ASSET_NAME,
    RELEASES_REPO,
    build_manifest,
    read_gradle_version,
)

API = "https://api.github.com"
MANIFEST_NAME = "chemochat.json"
APK_PATH = Path(os.environ.get("APK_PATH", "ChemoChat.apk"))
GRADLE_FILE = Path("app/build.gradle.kts")


def api_request(token: str, method: str, url: str,
                payload: dict | None = None,
                raw: bytes | None = None,
                content_type: str = "application/json") -> tuple[int, dict]:
    data = raw if raw is not None else (
        json.dumps(payload).encode() if payload is not None else None
    )
    request = urllib.request.Request(url, data=data, method=method)
    request.add_header("Authorization", f"Bearer {token}")
    request.add_header("Accept", "application/vnd.github+json")
    request.add_header("X-GitHub-Api-Version", "2022-11-28")
    if data is not None:
        request.add_header("Content-Type", content_type)
    try:
        with urllib.request.urlopen(request, timeout=120) as response:
            body = response.read()
            return response.status, json.loads(body) if body else {}
    except urllib.error.HTTPError as error:
        body = error.read()
        try:
            parsed = json.loads(body) if body else {}
        except json.JSONDecodeError:
            parsed = {"message": body.decode(errors="replace")}
        return error.code, parsed


def fail(step: str, status: int, body: dict) -> SystemExit:
    return SystemExit(
        f"publish failed at {step}: HTTP {status} "
        f"{body.get('message', body)}"
    )


def existing_manifest_version_code(token: str) -> int | None:
    status, body = api_request(
        token, "GET",
        f"{API}/repos/{RELEASES_REPO}/contents/{MANIFEST_NAME}",
    )
    if status == 404:
        return None
    if status != 200:
        raise fail("reading existing manifest", status, body)
    try:
        decoded = base64.b64decode(body["content"]).decode()
        return int(json.loads(decoded)["versionCode"])
    except (KeyError, ValueError, json.JSONDecodeError):
        return None  # unreadable manifest: publishing a good one fixes it


def get_or_create_release(token: str, tag: str, version_name: str,
                          notes: str) -> dict:
    status, body = api_request(
        token, "GET", f"{API}/repos/{RELEASES_REPO}/releases/tags/{tag}"
    )
    if status == 200:
        return body
    if status != 404:
        raise fail("looking up release", status, body)
    status, body = api_request(
        token, "POST", f"{API}/repos/{RELEASES_REPO}/releases",
        payload={
            "tag_name": tag,
            "name": f"ChemoChat {version_name}",
            "body": notes,
        },
    )
    if status != 201:
        raise fail("creating release", status, body)
    return body


def upload_asset(token: str, release: dict, apk: Path) -> None:
    for asset in release.get("assets", []):
        if asset.get("name") == ASSET_NAME:
            status, body = api_request(
                token, "DELETE",
                f"{API}/repos/{RELEASES_REPO}/releases/assets/{asset['id']}",
            )
            if status not in (204, 404):
                raise fail("deleting stale asset", status, body)
    upload_url = release["upload_url"].split("{")[0]
    status, body = api_request(
        token, "POST", f"{upload_url}?name={ASSET_NAME}",
        raw=apk.read_bytes(),
        content_type="application/vnd.android.package-archive",
    )
    if status != 201:
        raise fail("uploading APK asset", status, body)


def write_manifest(token: str, manifest: dict, version_name: str) -> None:
    status, body = api_request(
        token, "GET",
        f"{API}/repos/{RELEASES_REPO}/contents/{MANIFEST_NAME}",
    )
    payload = {
        "message": f"ChemoChat {version_name} update manifest",
        "content": base64.b64encode(
            (json.dumps(manifest, indent=2) + "\n").encode()
        ).decode(),
    }
    if status == 200 and body.get("sha"):
        payload["sha"] = body["sha"]
    elif status != 404:
        raise fail("reading manifest for update", status, body)
    status, body = api_request(
        token, "PUT",
        f"{API}/repos/{RELEASES_REPO}/contents/{MANIFEST_NAME}",
        payload=payload,
    )
    if status not in (200, 201):
        raise fail("writing manifest", status, body)


def main() -> int:
    token = os.environ.get("RELEASES_TOKEN", "").strip()
    if not token:
        print(
            "::notice title=Update publish skipped::RELEASES_TOKEN is "
            "not set, so this build was not published to "
            f"{RELEASES_REPO}. One-time setup: see README, Updates "
            "section. The app handles the missing manifest quietly."
        )
        return 0

    if not APK_PATH.is_file():
        raise SystemExit(f"APK not found: {APK_PATH}")
    version_code, version_name = read_gradle_version(GRADLE_FILE)
    # Release notes default to the commit subject (CI passes it via
    # UPDATE_NOTES); keep them short enough for the update dialog.
    notes = os.environ.get("UPDATE_NOTES", "").strip().splitlines()
    notes = (notes[0].strip()[:500] if notes else "") or (
        f"ChemoChat {version_name}"
    )
    tag = f"chemochat-v{version_name}"

    live_code = existing_manifest_version_code(token)
    if live_code is not None and live_code > version_code:
        print(
            f"::notice title=Update publish skipped::Live manifest is "
            f"versionCode {live_code}, this build is {version_code}; "
            "not downgrading what phones are offered."
        )
        return 0

    manifest = build_manifest(APK_PATH, version_code, version_name, notes)
    release = get_or_create_release(token, tag, version_name, notes)
    upload_asset(token, release, APK_PATH)
    write_manifest(token, manifest, version_name)
    print(
        f"Published ChemoChat {version_name} ({version_code}) to "
        f"{RELEASES_REPO} release {tag}; manifest {MANIFEST_NAME} "
        f"sha256={manifest['sha256']}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
