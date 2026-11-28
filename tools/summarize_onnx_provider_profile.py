#!/usr/bin/env python3
"""Summarize executed ORT node events without logging inputs or graph names."""

import argparse
import json
import math
import re
from pathlib import Path

PROVIDER = re.compile(r"[A-Za-z][A-Za-z0-9]*ExecutionProvider")
UNKNOWN = "Unknown"


def summarize(profile):
    events = profile.get("traceEvents") if isinstance(profile, dict) else profile
    if not isinstance(events, list):
        raise ValueError("expected an ORT profiling event list")

    providers = {}
    for event in events:
        if not isinstance(event, dict) or event.get("cat") != "Node" or event.get("ph") != "X":
            continue
        name = event.get("name")
        if not isinstance(name, str) or not name.endswith("_kernel_time"):
            continue
        args = event.get("args")
        provider = args.get("provider") if isinstance(args, dict) else None
        if not isinstance(provider, str) or not PROVIDER.fullmatch(provider):
            provider = UNKNOWN
        result = providers.setdefault(provider, {"event_count": 0, "duration_us": 0.0})
        result["event_count"] += 1
        duration = event.get("dur")
        if type(duration) in (int, float) and math.isfinite(duration) and duration >= 0:
            result["duration_us"] += duration
    return providers


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("profile", type=Path)
    parser.add_argument("--require-exclusive", metavar="PROVIDER")
    args = parser.parse_args(argv)
    if args.require_exclusive and not PROVIDER.fullmatch(args.require_exclusive):
        parser.error("--require-exclusive needs an ONNX Runtime execution provider name")
    try:
        providers = summarize(json.loads(args.profile.read_text(encoding="utf-8")))
    except (OSError, ValueError):
        parser.exit(1, "Could not read an ONNX Runtime profile.\n")

    print(json.dumps(providers, sort_keys=True))
    if not providers or (args.require_exclusive and set(providers) != {args.require_exclusive}):
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
