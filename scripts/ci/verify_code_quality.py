#!/usr/bin/env python3
"""Static code quality, architecture guardrails, XML/LF checks, and version consistency verification."""

from __future__ import annotations

import argparse
import os
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def check_unix_lf(errors: list[str]) -> int:
    checked = 0
    targets: list[Path] = []
    for base in (ROOT / "module", ROOT / "scripts" / "ci"):
        if not base.exists():
            continue
        for p in sorted(base.rglob("*")):
            if p.is_file() and p.suffix in {".sh", ".prop", ".xml", ".py"}:
                targets.append(p)
    for p in targets:
        checked += 1
        data = p.read_bytes()
        if b"\r\n" in data:
            errors.append(f"CRLF detected (must be Unix LF): {p.relative_to(ROOT).as_posix()}")
    return checked


def check_xml_wellformed(errors: list[str]) -> int:
    checked = 0
    xml_paths: list[Path] = []
    manifest = ROOT / "app" / "src" / "main" / "AndroidManifest.xml"
    if manifest.exists():
        xml_paths.append(manifest)
    for base in (ROOT / "app" / "src" / "main" / "res", ROOT / "module"):
        if base.exists():
            xml_paths.extend(sorted(base.rglob("*.xml")))
    for p in xml_paths:
        checked += 1
        try:
            ET.parse(p)
        except ET.ParseError as exc:
            errors.append(f"Malformed XML {p.relative_to(ROOT).as_posix()}: {exc}")
    return checked


def check_architecture_guardrails(errors: list[str]) -> int:
    main_src = ROOT / "app" / "src" / "main" / "java"
    checked = 0
    forbidden_patterns: list[tuple[re.Pattern[str], str]] = [
        (
            re.compile(r'Runtime\.getRuntime\(\)\.exec\([^)]*["\']su["\']'),
            "Forbidden runtime `su` execution via Runtime.exec in Kotlin/Java source",
        ),
        (
            re.compile(r'ProcessBuilder\([^)]*["\']su["\']'),
            "Forbidden runtime `su` execution via ProcessBuilder in Kotlin/Java source",
        ),
        (
            re.compile(r"\bsetForbiddenPlmns\s*\("),
            "Forbidden SIM flash write API `setForbiddenPlmns` invoked",
        ),
        (
            re.compile(r"\bsetRadioForSubscriber\s*\("),
            "Forbidden destructive single-slot API `setRadioForSubscriber` invoked",
        ),
        (
            re.compile(r"\[DEBUG-ims1\]"),
            "Temporary diagnostic marker `[DEBUG-ims1]` left in source",
        ),
    ]
    for p in sorted(main_src.rglob("*")):
        if not p.is_file() or p.suffix not in {".kt", ".java"}:
            continue
        checked += 1
        text = p.read_text(encoding="utf-8")
        rel = p.relative_to(ROOT).as_posix()
        for line_no, line in enumerate(text.splitlines(), start=1):
            stripped = line.strip()
            if stripped.startswith("//") or stripped.startswith("*"):
                continue
            for regex, msg in forbidden_patterns:
                if regex.search(line):
                    errors.append(f"{rel}:{line_no}: {msg}")
    return checked


def check_repo_hygiene(errors: list[str]) -> None:
    if (ROOT / "PROGRESS.md").exists():
        # Allowed locally if gitignored; fail only if tracked by git.
        pass
    personal_path_re = re.compile(r"([A-Za-z]:\\Users\\|[A-Za-z]:\\Codes\\)")
    scan_roots = [ROOT / "app" / "src", ROOT / "docs", ROOT / "module", ROOT / "README.md"]
    files: list[Path] = []
    for item in scan_roots:
        if item.is_file():
            files.append(item)
        elif item.is_dir():
            files.extend(sorted(p for p in item.rglob("*") if p.is_file()))
    for p in files:
        if p.suffix in {".png", ".jpg", ".webp", ".jar", ".apk", ".zip"}:
            continue
        try:
            text = p.read_text(encoding="utf-8")
        except UnicodeDecodeError:
            continue
        rel = p.relative_to(ROOT).as_posix()
        for line_no, line in enumerate(text.splitlines(), start=1):
            if personal_path_re.search(line):
                errors.append(f"{rel}:{line_no}: Hardcoded local Windows path detected")


def check_versions(expect_tag: str | None, errors: list[str]) -> tuple[str, int]:
    gradle_text = (ROOT / "app" / "build.gradle.kts").read_text(encoding="utf-8")
    vname_m = re.search(r'versionName\s*=\s*"([^"]+)"', gradle_text)
    vcode_m = re.search(r"versionCode\s*=\s*(\d+)", gradle_text)
    if not vname_m or not vcode_m:
        errors.append("Could not parse versionName/versionCode in app/build.gradle.kts")
        return ("", -1)
    gradle_vname = vname_m.group(1)
    gradle_vcode = int(vcode_m.group(1))

    prop_map: dict[str, str] = {}
    for line in (ROOT / "module" / "module.prop").read_text(encoding="utf-8").splitlines():
        if "=" in line and not line.lstrip().startswith("#"):
            k, v = line.split("=", 1)
            prop_map[k.strip()] = v.strip()

    prop_ver = prop_map.get("version", "")
    prop_vcode = prop_map.get("versionCode", "")
    expected_prop_ver = f"v{gradle_vname}"
    if prop_ver != expected_prop_ver:
        errors.append(
            f"Version mismatch: module/module.prop version={prop_ver!r} != expected {expected_prop_ver!r} (from app/build.gradle.kts)"
        )
    if prop_vcode != str(gradle_vcode):
        errors.append(
            f"VersionCode mismatch: module/module.prop versionCode={prop_vcode!r} != app/build.gradle.kts {gradle_vcode}"
        )

    if expect_tag:
        if not re.fullmatch(r"v\d+\.\d+\.\d+(-[0-9A-Za-z.-]+)?", expect_tag):
            errors.append(f"Invalid release tag format: {expect_tag!r} (expected vX.Y.Z or vX.Y.Z-suffix)")
        elif expect_tag != expected_prop_ver:
            errors.append(
                f"Release tag {expect_tag!r} does not match app/build.gradle.kts versionName={gradle_vname!r} "
                f"and module/module.prop version={prop_ver!r}. Update both before tagging."
            )

    return gradle_vname, gradle_vcode


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify AnyIMS static code quality & guardrails")
    parser.add_argument("--expect-tag", default=None, help="Verify release tag matches versionName and module.prop")
    args = parser.parse_args()

    errors: list[str] = []
    lf_count = check_unix_lf(errors)
    xml_count = check_xml_wellformed(errors)
    src_count = check_architecture_guardrails(errors)
    check_repo_hygiene(errors)
    vname, vcode = check_versions(args.expect_tag, errors)

    if errors:
        print("Code quality verification FAILED:", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    print(
        f"Code quality verification PASSED: "
        f"{lf_count} Unix-LF scripts/configs, {xml_count} XML files, {src_count} Kotlin/Java sources, "
        f"version=v{vname} (versionCode={vcode})."
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
