#!/usr/bin/env python3
"""
Every Java file in this repository starts with the Apache-2.0 licence header.

Usage:
  check-headers.py               check every tracked .java file
  check-headers.py FILE...       check these files

Exit 0 when every file carries the header, 1 when any does not (each one named).
"""
import subprocess
import sys

REQUIRED = (
    "Copyright",
    "Licensed under the Apache License, Version 2.0",
    "http://www.apache.org/licenses/LICENSE-2.0",
)
HEAD_LINES = 20


def has_header(text: str) -> bool:
    head = "\n".join(text.splitlines()[:HEAD_LINES])
    return text.lstrip().startswith("/*") and all(part in head for part in REQUIRED)


def tracked_java_files():
    out = subprocess.run(["git", "ls-files", "*.java"], capture_output=True, text=True, check=True).stdout
    return [line for line in out.splitlines() if line]


def main(argv):
    files = argv or tracked_java_files()
    missing = []
    for path in files:
        with open(path, encoding="utf-8", errors="replace") as handle:
            if not has_header(handle.read()):
                missing.append(path)
    for path in missing:
        print(f"::error file={path}::no Apache-2.0 licence header at the top of the file")
    if missing:
        print(f"{len(missing)} of {len(files)} Java files have no licence header. Copy the header from any other file.")
        return 1
    print(f"licence headers ok ({len(files)} Java files)")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
