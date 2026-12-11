#!/usr/bin/env python3
"""Verify zero leaked android/telephony hidden-api-stubs classes in DEX and R8 component preservation."""

from __future__ import annotations

import argparse
import struct
import sys
import zipfile
from pathlib import Path


REQUIRED_RELEASE_COMPONENTS = [
    "Lio/github/anyims/ui/AnyImsApp;",
    "Lio/github/anyims/ui/MainActivity;",
    "Lio/github/anyims/ui/SlotDetailActivity;",
    "Lio/github/anyims/ui/SimProfilesActivity;",
    "Lio/github/anyims/ui/AutoDataSimActivity;",
    "Lio/github/anyims/ims/AnyImsService;",
    "Lio/github/anyims/ims/AnyImsNetworkService;",
    "Lio/github/anyims/ims/AnyImsQualifiedNetworksService;",
    "Lio/github/anyims/engine/BootReceiver;",
    "Lio/github/anyims/engine/SimEventWakeReceiver;",
    "Lio/github/anyims/engine/VoWiFiAlarmReceiver;",
    "Lio/github/anyims/net/StandbyNetworkWakeReceiver;",
    "Lio/github/anyims/poc/PocControlReceiver;",
]


def read_uleb128(data: bytes, offset: int) -> tuple[int, int]:
    result = 0
    shift = 0
    while True:
        b = data[offset]
        offset += 1
        result |= (b & 0x7F) << shift
        if (b & 0x80) == 0:
            return result, offset
        shift += 7


def extract_defined_classes(apk_path: Path) -> tuple[int, set[str]]:
    defined: set[str] = set()
    with zipfile.ZipFile(apk_path, "r") as zf:
        dex_names = sorted(n for n in zf.namelist() if n.startswith("classes") and n.endswith(".dex"))
        if not dex_names:
            raise RuntimeError(f"No DEX files found in {apk_path}")
        for name in dex_names:
            dex = zf.read(name)
            if not dex.startswith(b"dex\n"):
                raise RuntimeError(f"Invalid DEX header in {apk_path}:{name}")
            string_ids_off = struct.unpack_from("<I", dex, 60)[0]
            type_ids_off = struct.unpack_from("<I", dex, 68)[0]
            class_defs_size = struct.unpack_from("<I", dex, 96)[0]
            class_defs_off = struct.unpack_from("<I", dex, 100)[0]

            def get_string(idx: int) -> str:
                str_data_off = struct.unpack_from("<I", dex, string_ids_off + idx * 4)[0]
                _, pos = read_uleb128(dex, str_data_off)
                end = dex.index(0, pos)
                return dex[pos:end].decode("utf-8", errors="replace")

            for i in range(class_defs_size):
                class_idx = struct.unpack_from("<I", dex, class_defs_off + i * 32)[0]
                desc_idx = struct.unpack_from("<I", dex, type_ids_off + class_idx * 4)[0]
                defined.add(get_string(desc_idx))
    return len(dex_names), defined


def main() -> int:
    parser = argparse.ArgumentParser(description="Audit Debug and Release APKs for DEX stub leaks and R8 preservation")
    parser.add_argument("--debug-apk", default="app/build/outputs/apk/debug/app-debug.apk")
    parser.add_argument("--release-apk", default="app/build/outputs/apk/release/app-release.apk")
    args = parser.parse_args()

    debug_apk = Path(args.debug_apk)
    release_apk = Path(args.release_apk)

    for apk in (debug_apk, release_apk):
        if not apk.is_file():
            print(f"ERROR: APK not found: {apk}", file=sys.stderr)
            return 1
        dex_count, classes = extract_defined_classes(apk)
        leaked = sorted(c for c in classes if c.startswith("Landroid/telephony/"))
        print(f"{apk.as_posix()}: {dex_count} DEX file(s), {len(classes)} class_defs, {len(leaked)} leaked android/telephony stubs")
        if leaked:
            print(f"ERROR: Leaked hidden-api-stubs classes in {apk}: {leaked}", file=sys.stderr)
            return 1

    _, release_classes = extract_defined_classes(release_apk)
    missing = [c for c in REQUIRED_RELEASE_COMPONENTS if c not in release_classes]
    if missing:
        print(f"ERROR: Missing required R8-preserved components in {release_apk}: {missing}", file=sys.stderr)
        return 1

    print(f"DEX stub-leak audit and R8 preservation check ({len(REQUIRED_RELEASE_COMPONENTS)} components) PASSED.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
