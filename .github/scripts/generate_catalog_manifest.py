#!/usr/bin/env python3
"""
Scans remote_assets/ and generates remote_assets/catalog_manifest.json with size & sha256
for full delta-sync (add, update, delete) and dynamic TV/Jingle pack discovery.
"""
import hashlib
import json
import os

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
REMOTE_ASSETS = os.path.join(ROOT, "remote_assets")
MANIFEST_PATH = os.path.join(REMOTE_ASSETS, "catalog_manifest.json")

GITHUB_RAW_BASE = "https://raw.githubusercontent.com/StationNorthMedia/SNfetchPLAYER/main/remote_assets"
GITLAB_RAW_BASE = "https://gitlab.com/station-north-net-group/snfetchplayer/-/raw/main/remote_assets"

PLAYLIST_META = {
    "main_top100.json": ("default_main_top100", "Station North Main Mix"),
    "us_rnb_top50.json": ("preset_rnb_top50", "US R&B Top 50"),
    "us_hiphop_top50.json": ("preset_hiphop_top50", "US HipHop Top 50"),
    "female_kpop_top50.json": ("preset_female_kpop_50", "Female K-Pop Top 50"),
    "late_night_alt_rnb_50.json": ("preset_late_night_alt_rnb_50", "Late Night Alt R&B 50"),
    "neo_soul_50.json": ("preset_neo_soul_50", "Neo Soul 50"),
    "groove_trap_house_50.json": ("preset_groove_trap_50", "Groove Trap House 50"),
    "afrobeats_amapiano_50.json": ("preset_afrobeats_amapiano_50", "Afrobeats & Amapiano 50"),
    "dancehall_reggae_fusion_50.json": ("preset_dancehall_reggae_50", "Dancehall & Reggae Fusion 50"),
    "reggaeton_latin_urban_30.json": ("preset_reggaeton_latin_30", "Reggaeton & Latin Urban 30"),
    "deep_house_uk_garage_50.json": ("preset_deep_house_ukg_50", "Deep House & UK Garage 50"),
    "disco_house_50.json": ("preset_disco_house_50", "Disco House 50"),
    "funk_soul_boogie_70s_80s_50.json": ("preset_funk_soul_70s_80s_50", "Funk, Soul & Boogie 70s/80s 50"),
    "us_90s_pop_throwbacks_50.json": ("preset_us_90s_pop_50", "US 90s Pop Throwbacks 50"),
    "soft_rock_top30.json": ("preset_soft_rock_30", "Soft Rock Top 30"),
}


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def scan_folder(subpath: str, allowed_exts=(".mp4", ".mp3", ".m4a", ".png", ".jpg", ".webp", ".json")):
    folder = os.path.join(REMOTE_ASSETS, subpath)
    entries = []
    if not os.path.isdir(folder):
        return entries
    for fname in sorted(os.listdir(folder)):
        fpath = os.path.join(folder, fname)
        if not os.path.isfile(fpath) or fname.startswith("."):
            continue
        if allowed_exts and not fname.lower().endswith(allowed_exts):
            continue
        entry = {
            "filename": fname,
            "url": f"{GITHUB_RAW_BASE}/{subpath}/{fname}",
            "fallback_url": f"{GITLAB_RAW_BASE}/{subpath}/{fname}",
            "size": os.path.getsize(fpath),
            "sha256": sha256_file(fpath),
        }
        if subpath == "playlists" and fname.lower().endswith(".json"):
            preset_id, display_name = PLAYLIST_META.get(
                fname,
                (f"preset_{os.path.splitext(fname)[0]}", os.path.splitext(fname)[0].replace("_", " ").title()),
            )
            entry["id"] = preset_id
            entry["name"] = display_name
        entries.append(entry)
    return entries


def main():
    tv_packs = {}
    jingle_packs = {}

    for entry in sorted(os.listdir(REMOTE_ASSETS)):
        full = os.path.join(REMOTE_ASSETS, entry)
        if not os.path.isdir(full) or entry.startswith("."):
            continue
        if entry.startswith("tv_"):
            tv_packs[entry] = scan_folder(entry, (".mp4", ".mkv", ".webm"))
        elif entry.startswith("jingles"):
            jingle_packs[entry] = scan_folder(entry, (".mp3", ".m4a", ".ogg", ".wav"))

    manifest = {
        "jingles": jingle_packs.get("jingles", []),
        "tv_ids": tv_packs.get("tv_ids", []),
        "tv_bumper": tv_packs.get("tv_bumper", []),
        "comic": scan_folder("comic", (".png", ".jpg", ".jpeg", ".webp", ".json")),
        "playlists": scan_folder("playlists", (".json",)),
        "tv_packs": tv_packs,
        "jingle_packs": jingle_packs,
    }

    with open(MANIFEST_PATH, "w", encoding="utf-8") as f:
        json.dump(manifest, f, indent=2, ensure_ascii=False)
        f.write("\n")

    print(
        f"Generated catalog_manifest.json: "
        f"tv_packs={list(tv_packs.keys())}, "
        f"jingle_packs={list(jingle_packs.keys())}, "
        f"playlists={len(manifest['playlists'])}, "
        f"comic={len(manifest['comic'])}"
    )


if __name__ == "__main__":
    main()
