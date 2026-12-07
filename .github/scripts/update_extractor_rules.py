#!/usr/bin/env python3
"""Daily health-check and auto-updater for remote_assets/extractor_rules.json."""

import datetime
import json
import os
import urllib.request
from concurrent.futures import ThreadPoolExecutor

RULES_PATH = "remote_assets/extractor_rules.json"
TEST_VIDEO_ID = "GxBSyx85Kp8"
USER_AGENT = "SNfetchPLAYER-HealthCheck/1.0"

PIPED_REGISTRY_URL = "https://raw.githubusercontent.com/TeamPiped/piped-instances/main/instances.json"
INVIDIOUS_REGISTRY_URL = "https://api.invidious.io/instances.json?sort_by=type,health"

ANDROID_VERSION_CANDIDATES = [
    "21.02.35",
    "20.10.38",
    "19.44.38",
]


def fetch_json(url: str, timeout: int = 8):
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def test_piped(base_url: str) -> str | None:
    base = base_url.strip().rstrip("/")
    if not base.startswith("https://"):
        return None
    try:
        data = fetch_json(f"{base}/streams/{TEST_VIDEO_ID}", timeout=6)
        if data.get("hls") or data.get("audioStreams") or data.get("videoStreams"):
            return base
    except Exception:
        pass
    return None


def test_invidious(base_url: str) -> str | None:
    base = base_url.strip().rstrip("/")
    if not base.startswith("https://"):
        return None
    try:
        data = fetch_json(f"{base}/api/v1/videos/{TEST_VIDEO_ID}", timeout=6)
        if data.get("formatStreams") or data.get("adaptiveFormats"):
            return base
    except Exception:
        pass
    return None


def test_cobalt(base_url: str) -> str | None:
    base = base_url.strip().rstrip("/")
    if not base.startswith("https://"):
        return None
    try:
        payload = json.dumps({"url": f"https://www.youtube.com/watch?v={TEST_VIDEO_ID}"}).encode("utf-8")
        req = urllib.request.Request(
            base,
            data=payload,
            headers={
                "Accept": "application/json",
                "Content-Type": "application/json",
                "User-Agent": USER_AGENT,
            },
        )
        with urllib.request.urlopen(req, timeout=6) as resp:
            data = json.loads(resp.read().decode("utf-8"))
            if data.get("url") or data.get("status") in ("tunnel", "redirect", "stream"):
                return base
    except Exception:
        pass
    return None


def test_android_client(version: str) -> bool:
    payload = json.dumps({
        "videoId": TEST_VIDEO_ID,
        "context": {
            "client": {
                "clientName": "ANDROID",
                "clientVersion": version,
                "hl": "en",
                "gl": "US",
                "androidSdkVersion": 30,
                "osName": "Android",
                "osVersion": "11",
            }
        },
    }).encode("utf-8")
    req = urllib.request.Request(
        "https://www.youtube.com/youtubei/v1/player",
        data=payload,
        headers={
            "Content-Type": "application/json",
            "User-Agent": f"com.google.android.youtube/{version} (Linux; U; Android 11) gzip",
            "Origin": "https://www.youtube.com",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=8) as resp:
            data = json.loads(resp.read().decode("utf-8"))
            if data.get("playabilityStatus", {}).get("status") == "OK":
                sd = data.get("streamingData", {})
                if sd.get("formats") or sd.get("adaptiveFormats"):
                    return True
    except Exception:
        pass
    return False


def main():
    if os.path.exists(RULES_PATH):
        with open(RULES_PATH, "r", encoding="utf-8") as f:
            current = json.load(f)
    else:
        current = {}

    piped_candidates = list(current.get("piped_instances", []))
    try:
        reg = fetch_json(PIPED_REGISTRY_URL, timeout=8)
        for entry in reg:
            api_url = entry.get("api_url", "").strip()
            if api_url and api_url not in piped_candidates:
                piped_candidates.append(api_url)
    except Exception as e:
        print(f"Warning: could not fetch Piped registry: {e}")

    invidious_candidates = list(current.get("invidious_instances", []))
    try:
        reg = fetch_json(INVIDIOUS_REGISTRY_URL, timeout=8)
        for entry in reg:
            if isinstance(entry, list) and len(entry) >= 2:
                domain, info = entry[0], entry[1]
                if info.get("type") == "https" and info.get("api") is True:
                    url = f"https://{domain}"
                    if url not in invidious_candidates:
                        invidious_candidates.append(url)
    except Exception as e:
        print(f"Warning: could not fetch Invidious registry: {e}")

    cobalt_candidates = list(current.get("cobalt_instances", ["https://api.cobalt.tools"]))

    with ThreadPoolExecutor(max_workers=10) as ex:
        healthy_piped = [u for u in ex.map(test_piped, piped_candidates[:20]) if u][:6]
        healthy_invidious = [u for u in ex.map(test_invidious, invidious_candidates[:20]) if u][:6]
        healthy_cobalt = [u for u in ex.map(test_cobalt, cobalt_candidates) if u][:4]

    current_android = current.get("android_client_version", "21.02.35")
    selected_android = current_android
    if not test_android_client(current_android):
        for candidate in ANDROID_VERSION_CANDIDATES:
            if test_android_client(candidate):
                selected_android = candidate
                break

    new_rules = dict(current)
    new_rules["android_client_version"] = selected_android
    if healthy_piped:
        new_rules["piped_instances"] = healthy_piped
    if healthy_invidious:
        new_rules["invidious_instances"] = healthy_invidious
    if healthy_cobalt:
        new_rules["cobalt_instances"] = healthy_cobalt

    comparable_old = {k: v for k, v in current.items() if k != "updated_at"}
    comparable_new = {k: v for k, v in new_rules.items() if k != "updated_at"}

    if comparable_old == comparable_new:
        print("No changes in healthy extractor rules.")
        return

    new_rules["updated_at"] = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    with open(RULES_PATH, "w", encoding="utf-8") as f:
        json.dump(new_rules, f, indent=2)
        f.write("\n")

    print("Updated extractor_rules.json:", json.dumps(new_rules, indent=2))


if __name__ == "__main__":
    main()
