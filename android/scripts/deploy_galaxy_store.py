#!/usr/bin/env python3
"""Upload and submit a signed APK to Samsung Galaxy Store via Content Publish API.

Required environment variables:
  GALAXY_STORE_SERVICE_ACCOUNT_ID : Service Account ID from Galaxy Store Seller Portal
  GALAXY_STORE_PRIVATE_KEY        : PEM-encoded RSA private key for the Service Account
  GALAXY_STORE_CONTENT_ID         : 12-digit Content ID of the registered app
  APK_PATH                        : Path to the signed app-release.apk
Optional:
  GALAXY_STORE_SUBMIT             : 'true' (default) to call /seller/contentSubmit after upload
"""

import os
import sys
import time
from pathlib import Path

import jwt
import requests

DEVAPI_BASE = "https://devapi.samsungapps.com"


def require_env(name: str) -> str:
    val = os.environ.get(name, "").strip()
    if not val:
        raise SystemExit(f"Missing required environment variable: {name}")
    return val


def create_access_token(service_account_id: str, private_key_pem: str) -> str:
    now = int(time.time())
    payload = {
        "iss": service_account_id,
        "scopes": ["publishing"],
        "iat": now,
        "exp": now + 1200,
    }
    encoded_jwt = jwt.encode(payload, private_key_pem, algorithm="RS256")
    resp = requests.post(
        f"{DEVAPI_BASE}/auth/accessToken",
        headers={"Authorization": f"Bearer {encoded_jwt}"},
        timeout=30,
    )
    resp.raise_for_status()
    data = resp.json()
    token = (data.get("createdItem") or {}).get("accessToken")
    if not token:
        raise RuntimeError(f"Failed to obtain accessToken: {data}")
    return token


def main() -> None:
    service_account_id = require_env("GALAXY_STORE_SERVICE_ACCOUNT_ID")
    private_key_pem = require_env("GALAXY_STORE_PRIVATE_KEY")
    content_id = require_env("GALAXY_STORE_CONTENT_ID")
    apk_path = Path(require_env("APK_PATH"))
    should_submit = os.environ.get("GALAXY_STORE_SUBMIT", "true").lower() == "true"

    if not apk_path.is_file():
        raise SystemExit(f"APK file not found: {apk_path}")

    print("[1/5] Requesting Galaxy Store API access token...")
    access_token = create_access_token(service_account_id, private_key_pem)
    headers = {
        "Authorization": f"Bearer {access_token}",
        "service-account-id": service_account_id,
    }

    print("[2/5] Creating upload session...")
    sess_resp = requests.post(
        f"{DEVAPI_BASE}/seller/createUploadSessionId",
        headers=headers,
        timeout=30,
    )
    sess_resp.raise_for_status()
    sess_data = sess_resp.json()
    session_id = sess_data["sessionId"]
    upload_url = sess_data.get("url") or "https://seller.samsungapps.com/galaxyapi/fileUpload"

    print(f"[3/5] Uploading {apk_path.name} ({apk_path.stat().st_size:,} bytes)...")
    with apk_path.open("rb") as f:
        up_resp = requests.post(
            upload_url,
            headers=headers,
            data={"sessionId": session_id},
            files={"file": (apk_path.name, f, "application/vnd.android.package-archive")},
            timeout=300,
        )
    up_resp.raise_for_status()
    up_data = up_resp.json()
    file_key = up_data.get("fileKey")
    if not file_key:
        raise RuntimeError(f"Upload succeeded without fileKey: {up_data}")

    print(f"[4/5] Attaching binary to contentId={content_id} (gms=Y)...")
    bin_resp = requests.post(
        f"{DEVAPI_BASE}/seller/v2/content/binary",
        headers={**headers, "Content-Type": "application/json"},
        json={
            "contentId": content_id,
            "gms": "Y",
            "filekey": file_key,
        },
        timeout=60,
    )
    bin_resp.raise_for_status()
    print("Binary attached:", bin_resp.text)

    if should_submit:
        print(f"[5/5] Submitting update for contentId={content_id}...")
        sub_resp = requests.post(
            f"{DEVAPI_BASE}/seller/contentSubmit",
            headers={**headers, "Content-Type": "application/json"},
            json={"contentId": content_id},
            timeout=60,
        )
        sub_resp.raise_for_status()
        print("Submit response:", sub_resp.text)
    else:
        print("[5/5] Skipped contentSubmit (GALAXY_STORE_SUBMIT != true).")

    print("Galaxy Store deployment complete.")


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        sys.exit(1)
