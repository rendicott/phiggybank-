#!/usr/bin/env python3
"""Upload an AAB to Google Play using a service account.

Usage: python3 upload_to_play.py <aab-path> [track]   (track default: internal)
Reads credentials from SERVICE_ACCOUNT_JSON (path or raw JSON) and
PACKAGE_NAME / SERVICE_ACCOUNT_FILE env overrides if set.
"""
import json
import os
import sys

from google.oauth2 import service_account
from googleapiclient.discovery import build
from googleapiclient.http import MediaFileUpload

PACKAGE_NAME = os.environ.get("PACKAGE_NAME", "net.bytester.phiggybank")
SCOPES = ["https://www.googleapis.com/auth/androidpublisher"]


def credentials():
    raw = os.environ.get("SERVICE_ACCOUNT_JSON", "")
    if os.path.exists(raw):
        raw = open(raw).read()
    if not raw:
        sys.exit("SERVICE_ACCOUNT_JSON env var not set")
    info = json.loads(raw)
    return service_account.Credentials.from_service_account_info(info, scopes=SCOPES)


def main():
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    aab, track = sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else "internal"
    svc = build("androidpublisher", "v3", credentials=credentials())
    edit = svc.edits().insert(packageName=PACKAGE_NAME, body={}).execute()
    edit_id = edit["id"]
    print(f"Uploading {aab} to {PACKAGE_NAME} (edit {edit_id})")
    media = MediaFileUpload(aab, mimetype="application/octet-stream", resumable=True)
    bundle = svc.edits().bundles().upload(
        packageName=PACKAGE_NAME, editId=edit_id, media_body=media
    ).execute()
    version = bundle["versionCode"]
    print(f"Uploaded as versionCode {version}")
    svc.edits().tracks().update(
        packageName=PACKAGE_NAME,
        editId=edit_id,
        track=track,
        body={"track": track, "releases": [
            {"name": os.environ.get("RELEASE_NAME", ""),
             "versionCodes": [str(version)], "status": "completed"}]},
    ).execute()
    svc.edits().commit(packageName=PACKAGE_NAME, editId=edit_id).execute()
    print(f"Committed: versionCode {version} live on '{track}' track")


if __name__ == "__main__":
    main()
