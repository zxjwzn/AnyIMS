#!/usr/bin/env python3
"""Package AnyIMS KernelSU/Magisk/APatch Root module ZIP with Unix LF and POSIX forward-slash paths."""

from __future__ import annotations

import argparse
import os
import shutil
import sys
import zipfile
from pathlib import Path

REQUIRED_ENTRIES = [
    "module.prop",
    "customize.sh",
    "service.sh",
    "uninstall.sh",
    "system/system_ext/priv-app/AnyIMS/AnyIMS.apk",
    "system/system_ext/etc/permissions/privapp-permissions-io.github.anyims.xml",
    "system/system_ext/etc/sysconfig/anyims-sysconfig.xml",
]


def main() -> int:
    parser = argparse.ArgumentParser(description="Package AnyIMS Root module ZIP")
    parser.add_argument("--apk", required=True, help="Path to built APK to embed as AnyIMS.apk")
    parser.add_argument("--out-zip", required=True, help="Output module ZIP path")
    parser.add_argument("--module-dir", default="module", help="Source module directory")
    parser.add_argument("--stage-dir", default="build/module-stage", help="Temporary staging directory")
    args = parser.parse_args()

    apk_src = Path(args.apk)
    module_dir = Path(args.module_dir)
    stage_dir = Path(args.stage_dir)
    out_zip = Path(args.out_zip)

    if not apk_src.is_file():
        print(f"ERROR: APK not found: {apk_src}", file=sys.stderr)
        return 1

    if stage_dir.exists():
        shutil.rmtree(stage_dir)
    shutil.copytree(module_dir, stage_dir)

    # Normalize Unix LF line endings on shell scripts, XMLs, and module.prop
    for p in sorted(stage_dir.rglob("*")):
        if p.is_file() and p.suffix in {".sh", ".xml", ".prop"}:
            raw = p.read_bytes()
            normalized = raw.replace(b"\r\n", b"\n")
            p.write_bytes(normalized)

    apk_dst = stage_dir / "system" / "system_ext" / "priv-app" / "AnyIMS" / "AnyIMS.apk"
    apk_dst.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(apk_src, apk_dst)

    out_zip.parent.mkdir(parents=True, exist_ok=True)
    if out_zip.exists():
        out_zip.unlink()

    with zipfile.ZipFile(out_zip, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as zf:
        for root, _, files in os.walk(stage_dir):
            for fname in sorted(files):
                full_path = Path(root) / fname
                rel_path = full_path.relative_to(stage_dir).as_posix()
                zf.write(full_path, rel_path)

    # Post-package integrity verification
    with zipfile.ZipFile(out_zip, "r") as zf:
        names = set(zf.namelist())
        if any("\\" in n for n in names):
            print("ERROR: ZIP contains Windows backslash paths!", file=sys.stderr)
            return 1
        missing = [e for e in REQUIRED_ENTRIES if e not in names]
        if missing:
            print(f"ERROR: ZIP missing required entries: {missing}", file=sys.stderr)
            return 1
        for entry in names:
            if entry.endswith((".sh", ".xml", ".prop")) and b"\r\n" in zf.read(entry):
                print(f"ERROR: CRLF detected in packaged entry: {entry}", file=sys.stderr)
                return 1

    size_kb = out_zip.stat().st_size / 1024.0
    print(f"Packaged and verified module ZIP: {out_zip.as_posix()} ({size_kb:.1f} KB)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
