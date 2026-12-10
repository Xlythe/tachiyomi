#!/usr/bin/env python3
"""Find earlier-looking removals in an export from export_reader_image_rules.py."""

import argparse
import hashlib
import json
from collections import defaultdict
from pathlib import Path

import numpy as np
from PIL import Image


def sample(directory, rule):
    original = directory / (rule["sha256"] + ".original")
    if not original.is_file():
        return None
    if hashlib.sha256(original.read_bytes()).hexdigest() != rule["sha256"]:
        raise ValueError(f"Original bytes do not match {original.name}")
    with Image.open(original) as page:
        height = rule["removeBottom"] - rule["removeTop"]
        rows = round(72 * height / rule["width"])
        if rows < 6:
            return None
        band = page.crop((0, rule["removeTop"], rule["width"], rule["removeBottom"]))
        pixels = np.asarray(band.convert("RGB").resize((72, rows), Image.Resampling.BILINEAR), dtype=np.int16)
        return pixels if np.abs(np.diff(pixels, axis=1)).mean() >= 4 else None


def compare(current, earlier):
    if abs(len(current) - len(earlier)) <= max(2, 0.04 * len(current)):
        resized = Image.fromarray(earlier.astype(np.uint8)).resize((72, len(current)), Image.Resampling.BILINEAR)
        return float(np.abs(current - np.asarray(resized)).mean()), "similar extent"
    short, long = sorted((current, earlier), key=len)
    if len(short) < 12 or len(short) < 0.15 * len(long):
        return float("inf"), ""
    probe = len(short) // 2
    positions = len(long) - len(short) + 1
    errors = np.abs(long[probe:probe + positions] - short[probe]).mean(axis=(1, 2))
    offsets = np.argsort(errors)[:5]
    error = min(float(np.abs(short - long[i:i + len(short)]).mean()) for i in offsets)
    relation = "later report is a fragment" if short is current else "earlier report is a fragment"
    return error, relation


def location(rule):
    keys = (
        "sourceName", "seriesName", "seriesUrl", "chapterNumber", "chapterUrl", "pageNumber",
        "sha256", "removeTop", "removeBottom",
    )
    return {key: rule.get(key) for key in keys}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("export", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    rules = json.loads((args.export / "rules.json").read_text(encoding="utf-8-sig"))
    history = defaultdict(list)
    by_height = defaultdict(list)
    result = {
        "reports": len(rules),
        "usable_spam_bands": 0,
        "missing_originals": [],
        "repeat_candidates": [],
        "cross_series_candidates": [],
    }
    for rule in sorted(rules, key=lambda r: r["createdAt"]):
        if "watermark" in rule:
            continue
        if not (args.export / (rule["sha256"] + ".original")).is_file():
            result["missing_originals"].append(location(rule))
            continue
        pixels = sample(args.export, rule)
        if pixels is None:
            continue
        result["usable_spam_bands"] += 1
        series_key = rule["sourceId"], rule.get("seriesUrl") or rule["seriesName"]
        earlier_matches = []
        for previous, earlier_pixels in history[series_key]:
            if rule["chapterUrl"] == previous["chapterUrl"]:
                continue
            error, relation = compare(pixels, earlier_pixels)
            if error <= 12:
                earlier_matches.append({"report": location(previous), "mean_rgb_error": round(error, 2), "relation": relation})
        if earlier_matches:
            result["repeat_candidates"].append({"report": location(rule), "earlier_matches": earlier_matches})
        history[series_key].append((rule, pixels))
        # Across series, require similar extent and much closer visual agreement.
        rows = len(pixels)
        cross_series = []
        for height in range(max(6, rows - 2), rows + 3):
            for previous, earlier_pixels in by_height[height]:
                if previous["seriesName"] == rule["seriesName"] or previous["seriesUrl"] == rule["seriesUrl"]:
                    continue
                error, relation = compare(pixels, earlier_pixels)
                if error <= 3:
                    cross_series.append({"report": location(previous), "mean_rgb_error": round(error, 2), "relation": relation})
        if cross_series:
            result["cross_series_candidates"].append({"report": location(rule), "earlier_matches": cross_series})
        by_height[rows].append((rule, pixels))
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
