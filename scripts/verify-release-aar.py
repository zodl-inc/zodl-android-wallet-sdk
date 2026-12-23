#!/usr/bin/env python3
"""Refuse a backend-lib release AAR that must not be published.

The AAR must carry the SDK native library, libzcashwalletsdk.so, for every supported ABI, and that
library must not define a test-only dynamic symbol. Symbols of other libraries in the AAR are not
checked. Anything that cannot be read or understood is a failure.

Usage: verify-release-aar.py --readelf <llvm-readelf or readelf> <aar>
"""

import argparse
import os
import re
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

LIBRARY = "libzcashwalletsdk.so"

# ABI -> (ELF class, e_machine)
ABIS = {
    "armeabi-v7a": (1, 40),
    "arm64-v8a": (2, 183),
    "x86": (1, 3),
    "x86_64": (2, 62),
}

FORBIDDEN_MARKERS = ("FixtureNative", "nativeSealBenchmark")

TABLE_HEADER = re.compile(r"^Symbol table '\.dynsym' contains (\d+) entries:")
SYMBOL_ROW = re.compile(
    r"^\s*\d+:\s+[0-9a-fA-F]+\s+\S+\s+\S+\s+\S+\s+"
    r"(?:DEFAULT|HIDDEN|PROTECTED|INTERNAL)(?:\s+\[[^\]]*\])*\s+"
    r"(?P<section>\S+)(?:\s+(?P<name>\S+))?"
)


class VerificationError(Exception):
    pass


def defined_dynamic_symbols(readelf, library):
    try:
        result = subprocess.run(
            [readelf, "--dyn-syms", "--wide", str(library)],
            capture_output=True,
            text=True,
            errors="replace",
            # The output is parsed, and GNU readelf translates it according to the locale.
            env={**os.environ, "LC_ALL": "C"},
            timeout=120,
            check=False,
        )
    except (OSError, subprocess.SubprocessError) as error:
        raise VerificationError(f"could not run {readelf}: {error}") from error

    # readelf reports a damaged file as a warning and may still exit 0.
    if result.returncode != 0 or result.stderr.strip():
        raise VerificationError(
            f"readelf failed (exit {result.returncode}): {result.stderr.strip()[:500]}"
        )

    expected = None
    rows = []
    for line in result.stdout.splitlines():
        header = TABLE_HEADER.match(line)
        if header:
            if expected is not None:
                raise VerificationError("more than one dynamic symbol table")
            expected = int(header.group(1))
            continue
        row = SYMBOL_ROW.match(line)
        if row:
            rows.append(row)

    if expected is None:
        raise VerificationError("no dynamic symbol table")
    if len(rows) != expected:
        raise VerificationError(f"read {len(rows)} of {expected} dynamic symbols")

    return [row["name"] for row in rows if row["name"] and row["section"] != "UND"]


def check_library(readelf, abi, data, directory):
    elf_class, machine = ABIS[abi]
    if (
        len(data) < 20
        or data[:4] != b"\x7fELF"
        or data[4] != elf_class
        or int.from_bytes(data[18:20], "little") != machine
    ):
        raise VerificationError("not an ELF library for this ABI")

    library = Path(directory) / f"{abi}.so"
    library.write_bytes(data)
    symbols = defined_dynamic_symbols(readelf, library)

    # A JNI library without JNI exports means the symbols were not really inspected.
    if not any(name.startswith("Java_") for name in symbols):
        raise VerificationError("no defined Java_ export")

    forbidden = sorted(
        name for name in symbols if any(marker in name for marker in FORBIDDEN_MARKERS)
    )
    if forbidden:
        raise VerificationError("test-only exports: " + ", ".join(forbidden))


def verify(aar, readelf):
    """Returns the list of problems; an empty list means the AAR may be published."""
    problems = []
    try:
        with zipfile.ZipFile(aar) as archive, tempfile.TemporaryDirectory() as directory:
            names = archive.namelist()
            if len(names) != len(set(names)):
                return ["duplicate zip entries"]
            damaged = archive.testzip()
            if damaged is not None:
                return [f"damaged zip entry: {damaged}"]

            expected = {f"jni/{abi}/{LIBRARY}": abi for abi in ABIS}
            for name in names:
                if name.rsplit("/", 1)[-1] == LIBRARY and name not in expected:
                    problems.append(f"unexpected library: {name}")

            for entry, abi in expected.items():
                if entry not in names:
                    problems.append(f"missing {entry}")
                    continue
                try:
                    check_library(readelf, abi, archive.read(entry), directory)
                except VerificationError as error:
                    problems.append(f"{entry}: {error}")
    except Exception as error:  # fail closed on whatever a broken archive raises
        problems.append(f"could not read the AAR: {type(error).__name__}: {error}")
    return problems


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--readelf", required=True)
    parser.add_argument("aar")
    arguments = parser.parse_args(argv)

    problems = verify(arguments.aar, arguments.readelf)
    for problem in problems:
        print(f"::error::Release AAR refused: {problem}", file=sys.stderr)
    if problems:
        return 1
    print(f"Release AAR verified: {arguments.aar}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
