#!/usr/bin/env python3
"""Package reviewed reader rules with enough source data to retrieve each original."""

import argparse
import json
import re
from pathlib import Path
from urllib.parse import urlsplit, urlunsplit


FIELDS = (
    "sourceName", "seriesName", "chapterName", "chapterNumber", "pageNumber", "pageCount",
    "imageStage", "pageNumberStage", "extensionPackage", "extensionVersion", "extensionVersionCode",
    "appVersion", "algorithm", "width", "height", "removeTop", "removeBottom", "hide",
    "watermark", "watermarkMethod", "watermarkOutline", "maskAlgorithm", "maskAnchor", "maskPixelSha256",
)
URL_FIELDS = ("sourceBaseUrl", "seriesUrl", "chapterUrl", "pageUrl")


def public_url(value):
    url = urlsplit(value)
    if url.scheme not in ("", "http", "https"):
        raise ValueError(f"Unsupported source URL scheme: {url.scheme}")
    return urlunsplit((url.scheme, url.netloc.rsplit("@", 1)[-1], url.path, "", ""))


def package(records):
    result = {}
    for original in records:
        digest = original["sha256"]
        if not re.fullmatch(r"[0-9a-f]{64}", digest) or digest in result:
            raise ValueError(f"Invalid or duplicate original SHA-256: {digest}")
        if not all(original.get(field) for field in ("sourceName", "seriesName", "chapterUrl", "pageNumber")):
            raise ValueError(f"Missing source location for {digest}")
        if not 0 <= original["removeTop"] < original["removeBottom"] <= original["height"]:
            raise ValueError(f"Invalid spam band for {digest}")
        if original["hide"] and (
            "watermark" in original or original["removeTop"] != 0 or original["removeBottom"] != original["height"]
        ):
            raise ValueError(f"Invalid whole-page hide for {digest}")
        rule = {"sha256": digest, **{key: original[key] for key in FIELDS if key in original}}
        rule.update({key: public_url(original[key]) for key in URL_FIELDS if original.get(key)})
        result[digest] = rule
    return [result[digest] for digest in sorted(result)]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("rules", type=Path, help="Reviewed rules.json from the reader export")
    parser.add_argument("output", type=Path, help="reviewed-reader-spam.json packaged by the app")
    args = parser.parse_args()
    rules = package(json.loads(args.rules.read_text(encoding="utf-8-sig")))
    lines = ("  " + json.dumps(rule, ensure_ascii=False, separators=(",", ":")) for rule in rules)
    args.output.write_text("[\n" + ",\n".join(lines) + "\n]\n", encoding="utf-8", newline="\n")


if __name__ == "__main__":
    main()
