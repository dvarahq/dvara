#!/usr/bin/env python3
"""
Every runtime dependency carries a licence this Apache-2.0 project can ship.

Reads the list that license-maven-plugin writes:

  ./mvnw org.codehaus.mojo:license-maven-plugin:2.4.0:aggregate-add-third-party \
      -Dlicense.excludedScopes=test,provided -Dlicense.thirdPartyFilename=THIRD-PARTY.txt
  check-dependency-licences.py target/generated-sources/license/THIRD-PARTY.txt

A dependency passes when at least one of its licences is on the list below (a dual-licensed one is taken under
the arm that can ship, as THIRD-PARTY.md records). A dependency with no licence at all fails. Copyleft-only
licences (GPL, LGPL, AGPL, MPL, CDDL, SSPL, BUSL, Commons Clause, non-commercial) are never on the list.
Exit 0 when every dependency passes, 1 when any fails, 2 when the file has no dependencies.
"""
import re
import sys

# Licence names as Maven poms spell them, matched case-insensitively. Each entry is one licence family.
CAN_SHIP = [
    r"apache",
    r"\bmit\b", r"mit license", r"mit-0",
    r"\bbsd\b", r"bsd-[23]-clause", r"new bsd", r"revised bsd", r"edl 1\.0", r"eclipse distribution license",
    r"\bisc\b",
    r"eclipse public license(?:[ -]*v?(?:ersion)?[ -]*)?2\.0", r"\bepl[ -]?2\.0\b",
    r"bouncy castle",
    r"public domain", r"\bcc0\b", r"unlicense",
    r"universal permissive license", r"\bupl\b",
    r"go license",
]
_CAN_SHIP = [re.compile(p, re.IGNORECASE) for p in CAN_SHIP]

# "     (Licence A) (Licence B) Name (group:artifact:version - url)"
_LINE = re.compile(r"^\s*((?:\([^()]*\)\s*)+)(.*?)\s*\(([^()\s]+:[^()\s]+:[^()\s]+)(?:\s+-\s+[^()]*)?\)\s*$")
_LICENCE = re.compile(r"\(([^()]*)\)")


def parse(text):
    """Yield (coordinates, [licences]) for each dependency line."""
    for line in text.splitlines():
        match = _LINE.match(line)
        if match:
            licences = [l.strip() for l in _LICENCE.findall(match.group(1)) if l.strip()]
            yield match.group(3), licences


def can_ship(licence):
    if re.search(r"unknown", licence, re.IGNORECASE):
        return False
    return any(p.search(licence) for p in _CAN_SHIP)


def check(text):
    deps = list(parse(text))
    failures = [(coords, licences) for coords, licences in deps if not any(can_ship(l) for l in licences)]
    return deps, failures


def main(argv):
    if len(argv) != 1:
        print(__doc__)
        return 2
    with open(argv[0], encoding="utf-8") as handle:
        deps, failures = check(handle.read())
    if not deps:
        print(f"{argv[0]}: no dependencies found; was the list generated?")
        return 2
    for coords, licences in failures:
        print(f"::error::{coords} has no licence this project can ship: {', '.join(licences) or 'none'}")
    if failures:
        print(f"{len(failures)} of {len(deps)} dependencies cannot ship. Replace the dependency, make it optional,"
              " or record a dual licence's permissive arm in THIRD-PARTY.md and here.")
        return 1
    print(f"dependency licences ok ({len(deps)} runtime dependencies)")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
