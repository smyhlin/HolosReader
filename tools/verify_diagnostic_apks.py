#!/usr/bin/env python3
"""Fail if the new diagnostic logger is missing from its APK or leaks into normal APK DEX."""

import re
import sys
from pathlib import Path
from zipfile import ZipFile

MARKERS = (
    b"HolosTtsDiag",
    b"hardware_queued_frames_est=",
    b"emotion_async",
    b"track_refill",
    b"process_cpu_core_equiv_milli=",
    b"thermal_status=",
    b"thermal_headroom_milli=",
)


def dex_strings_present(apk: Path, markers: tuple[bytes, ...]) -> set[bytes]:
    with ZipFile(apk) as package:
        dex = [name for name in package.namelist() if re.fullmatch(r"classes\d*\.dex", name)]
        if not dex:
            raise SystemExit(f"No DEX entries: {apk}")
        present = set()
        for name in dex:
            data = package.read(name)
            present.update(marker for marker in markers if marker in data)
        return present


def main(paths: list[str]) -> None:
    if len(paths) < 3:
        raise SystemExit("Usage: verify_diagnostic_apks.py DIAGNOSTIC.apk DEBUG.apk RELEASE.apk [RELEASE.apk ...]")
    for index, value in enumerate(paths):
        apk = Path(value)
        present = dex_strings_present(apk, MARKERS)
        expected = set(MARKERS) if index == 0 else set()
        if present != expected:
            raise SystemExit(f"Diagnostic marker mismatch in {apk}: expected {sorted(expected)}, got {sorted(present)}")
        print(f"{apk}: {'logger present' if index == 0 else 'diagnostics absent'}")


if __name__ == "__main__":
    main(sys.argv[1:])
