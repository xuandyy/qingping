#!/usr/bin/env python3
"""Offline, read-only triage of third-party splash rules; never emits an importable bundle."""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import re
import sys

LIMIT = 8 * 1024 * 1024
TIME = {"matchTime", "actionMaximum", "actionMaximumKey", "resetMatch", "actionDelay",
        "matchDelay", "actionCd", "actionCdKey", "priorityTime", "forcedTime"}
SCOPE = {"activityIds", "excludeActivityIds", "versionCodes", "versionNames",
         "excludeVersionCodes", "excludeVersionNames"}
META = {"key", "name", "desc", "snapshotUrls", "exampleUrls", "fastQuery", "rules", "matches"}
EXACT = re.compile(r"""\[id=(["'])([a-zA-Z]\w*(?:\.\w+)+:id/[\w.-]+)\1\]""", re.ASCII)


def gkd_reason(app, group, raw):
    rule = {"matches": raw} if isinstance(raw, str) else raw
    if not isinstance(rule, dict):
        return "unknown-structure"
    fields = set(app) | set(group) | set(rule)
    if fields & TIME:
        return "timing-or-action-limit"
    if fields & SCOPE:
        return "activity-or-version-scope"
    if "action" in fields or "position" in fields:
        return "action-or-position"
    if (set(app) - {"id", "name", "groups"}) or ((set(group) | set(rule)) - META):
        return "other-source-constraint"
    match = rule.get("matches")
    if isinstance(match, list) and len(match) == 1:
        match = match[0]
    if not isinstance(match, str) or not EXACT.fullmatch(match):
        return "not-one-exact-view-id"
    # Even an exact ID is NOT an approval: verify package safety, app version, inherited
    # defaults, click semantics, provenance, license, and built-in conflicts separately.
    return "manual-only"


def inspect(data, fmt):
    """Yield one disposition per relevant rule (per package record for hashed LTT data)."""
    if fmt == "ltt":
        if not isinstance(data, list) or not data:
            raise ValueError("expected a nonempty package-record list")
        for row in data:
            if not isinstance(row, dict) or len(row) != 1:
                raise ValueError("unexpected LTT record")
            pkg = next(iter(row))
            yield pkg, "-", "hashed-package" if re.fullmatch(r"-?[0-9]+", pkg) else "unsupported-ltt-record"
        return
    if fmt == "community":
        for entry in data["entries"]:
            for rule in entry["rule"]["rules"]:
                if rule.get("mode") == "splash":
                    yield rule["package"], entry["id"], ("activity-or-version-scope" if rule.get("activity")
                                                         else "unknown-community-semantics")
        return
    for app in data["apps"]:
        for group in app["groups"]:
            name = group["name"]
            if "开屏广告" not in name or "小程序" in name:
                continue
            value = group["rules"]
            for rule in value if isinstance(value, list) else [value]:
                yield app["id"], str(group.get("key", "?")), gkd_reason(app, group, rule)


def read_input(path):
    with path.open("rb") as f:
        raw = f.read(LIMIT + 1)
    if len(raw) > LIMIT:
        raise ValueError("input exceeds 8 MiB")
    text = raw.decode("utf-8-sig")
    if path.suffix.lower() == ".json5":
        try:
            import json5
        except ImportError:
            raise ValueError("JSON5 needs the optional json5 package, or supply pre-normalized JSON") from None
        data = json5.loads(text, allow_duplicate_keys=False)
    else:
        def unique(pairs):
            obj = dict(pairs)
            if len(obj) != len(pairs):
                raise ValueError("duplicate JSON key")
            return obj
        data = json.loads(text, object_pairs_hook=unique)
    return hashlib.sha256(raw).hexdigest(), data


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("format", choices=["gkd", "community", "ltt"])
    parser.add_argument("path", type=Path)
    parser.add_argument("--details", action="store_true", help="print package/group identifiers only")
    args = parser.parse_args()
    digest, data = read_input(args.path)
    counts, packages = Counter(), set()
    for pkg, group, reason in inspect(data, args.format):
        counts[reason] += 1
        packages.add(pkg)
        if args.details:
            print(pkg, group, reason, sep="\t")
    print(f"sha256={digest} packages={len(packages)} records={sum(counts.values())}")
    for reason, n in sorted(counts.items()):
        print(f"{reason}: {n}")
    print("No rules emitted or approved.")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, TypeError, KeyError, OSError, AttributeError, RecursionError) as exc:
        sys.exit(f"Cannot audit input: {exc}")
