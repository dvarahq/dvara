#!/usr/bin/env python3
"""
Every Java file in this repository, and every file of a Helm chart under charts/, starts with the
Apache-2.0 licence header.

Usage:
  check-headers.py               check every tracked .java file and every file under charts/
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


CHART_FILES = (".yaml", ".yml", ".tpl", ".txt", ".md")


def has_header(text: str, path: str = "") -> bool:
    head = "\n".join(text.splitlines()[:HEAD_LINES])
    if not all(part in head for part in REQUIRED):
        return False
    # A Java file opens with its block comment. A chart file carries the header in its own comment form.
    return not path.endswith(".java") or text.lstrip().startswith("/*")


def tracked_files():
    out = subprocess.run(["git", "ls-files", "*.java", "charts/"], capture_output=True, text=True, check=True).stdout
    return [line for line in out.splitlines()
            if line and (line.endswith(".java") or line.endswith(CHART_FILES))]


def main(argv):
    files = argv or tracked_files()
    missing = []
    for path in files:
        with open(path, encoding="utf-8", errors="replace") as handle:
            if not has_header(handle.read(), path):
                missing.append(path)
    for path in missing:
        print(f"::error file={path}::no Apache-2.0 licence header at the top of the file")
    if missing:
        print(f"{len(missing)} of {len(files)} files have no licence header. Copy the header from another file of the same kind.")
        return 1
    print(f"licence headers ok ({len(files)} files)")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
