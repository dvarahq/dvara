#!/usr/bin/env python3
"""The README must not quote a version that is no longer the current one.

Four lines of this README named 1.8.0-rc1 while rc2 and then the final release
shipped. Nobody noticed, because nothing looked. A checklist item would have had
the same fate, so this is a check the build runs.

It flags a CONCRETE version only. The README uses a literal `<version>` as a
placeholder in several places, and a placeholder is always correct.

Three shapes are checked:

  ghcr.io/dvarahq/dvara-ai-gateway:1.2.3    an image tag (or its earlier name, dvara-gateway-oss)
  <version>1.2.3</version>                  a Maven coordinate
  com.dvarahq:artifact:1.2.3                a Gradle coordinate

For an image, `latest` and the major.minor stream are both fine: they move on
their own and cannot go stale. Anywhere else the version must be the newest
release tag exactly, because a dependency coordinate has to be reproducible.

Run it by hand the same way CI does: python3 scripts/check-readme-versions.py

scripts/cut-release.sh checks the README it is about to propose before the release is tagged, so
it names the release to check against instead of reading the newest tag:

  python3 scripts/check-readme-versions.py --release 1.8.5
"""

import re
import subprocess
import sys

# A line that must keep an old version on purpose — an upgrade note, say. Add an
# entry only with the reason it is provably right. An exclusion added to make a
# build pass is how a guard starts rotting.
ALLOW: set[tuple[str, int, str]] = set()

# The root README, the two starter READMEs and the Helm chart's README all quote a version. The starters
# were left out once, and they still named 1.8.2 after 1.9.0 shipped; the chart's named 1.35.0 at 1.44.0.
READMES = (
    "README.md",
    "dvara-spring-boot-starter/README.md",
    "dvara-spring-boot-starter-gateway/README.md",
    "charts/dvara-ai-gateway/README.md",
)


def current_release(rev: str = "HEAD") -> str:
    """The newest release tag this commit builds on. A missing tag is a hard failure, not a skip.

    Only tags in the commit's own history count, and not a tag on the commit itself. A pull request's
    check runs on the merge commit made when the request was opened; a release tagged after that is
    in the clone's tags but not in the commit, whose README rightly names the release before it.
    Comparing against every tag turned each open pull request red at each release, for a README it
    never changed. A release commit's own README names the release before it too, since the README
    moves on in the next commit (scripts/cut-release.sh), so a tag on the commit is left out.

    Passing when the version cannot be determined would make this check
    unfailable, which is the defect it exists to prevent rather than a safe
    default.
    """
    out = subprocess.run(
        ["git", "tag", "-l", "--merged", rev, "--no-contains", rev],
        capture_output=True, text=True, check=True,
    ).stdout.split()

    # The ordering is done here rather than with `git tag --sort=-v:refname`,
    # which ranks 1.8.0-rc2 ABOVE 1.8.0: git treats the suffix as extra version
    # detail unless versionsort.suffix is configured. That is not a detail — it
    # made this check pick a release candidate as the current release, and so
    # demand that the README name the rc.
    parsed = []
    for t in out:
        # A hotfix has a fourth number (1.8.2.1): it is newer than 1.8.2 and older than 1.8.3.
        m = re.fullmatch(r"(\d+)\.(\d+)\.(\d+)(?:\.(\d+))?(?:-rc(\d+))?", t)
        if m:
            major, minor, patch, hotfix, rc = m.groups()
            # A final release outranks every candidate of the same number.
            parsed.append(((int(major), int(minor), int(patch), int(hotfix or 0),
                            0 if rc else 1, int(rc or 0)), t))
    if not parsed:
        print("::error::no release tag found, so the README cannot be checked against one. "
              "Fetch tags (actions/checkout needs fetch-depth: 0) and re-run.")
        sys.exit(1)
    return max(parsed)[1]


def main() -> int:
    args = sys.argv[1:]
    if args[:1] == ["--release"] and len(args) == 2:
        version = args[1]
    elif not args:
        version = current_release()
    else:
        print("usage: check-readme-versions.py [--release <version>]", file=sys.stderr)
        return 2
    stream = ".".join(version.split(".")[:2])          # 1.8.0 -> 1.8
    checks = [
        (re.compile(r"dvara-(?:ai-gateway|gateway-oss):([A-Za-z0-9._-]+)"), "image tag", {"latest", version, stream}),
        (re.compile(r"<version>(\d[^<]*)</version>"), "Maven version", {version}),
        (re.compile(r"com\.dvarahq:[A-Za-z0-9.-]+:(\d[A-Za-z0-9.-]*)"), "Gradle version", {version}),
    ]

    hits = []
    for readme in READMES:
        text = open(readme, encoding="utf-8").read()
        lines = text.splitlines()
        for pattern, what, allowed in checks:
            for m in pattern.finditer(text):
                found = m.group(1)
                if found in allowed:
                    continue
                line = text[: m.start()].count("\n") + 1
                if (readme, line, found) in ALLOW:
                    continue
                hits.append((readme, line, what, found, lines[line - 1].strip()[:110]))

    for readme, line, what, found, src in sorted(hits):
        print(f"::error file={readme},line={line}::{what} '{found}' is not the current "
              f"release '{version}': {src}")

    if hits:
        print()
        print(f"The current release is {version}. A README that names an older version sends")
        print("someone to an image or an artifact that is not the one this repository")
        print("documents, and it stays wrong until a human happens to notice — which is how")
        print("1.8.0-rc1 survived two releases.")
        print("For an image, 'latest' or the major.minor stream also pass, since neither goes")
        print("stale. A dependency coordinate must be the exact version.")
        return 1

    print(f"readme versions ok (current release {version}; 'latest' and {stream} accepted for images)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
