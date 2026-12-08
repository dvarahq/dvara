#!/usr/bin/env python3
"""
Writes THIRD-PARTY-NOTICES.md, or checks that the committed one is current.

The list of runtime dependencies comes from the same run the licence check reads:

  ./mvnw org.codehaus.mojo:license-maven-plugin:2.4.0:aggregate-add-third-party \
      -Dlicense.excludedScopes=test,provided -Dlicense.thirdPartyFilename=THIRD-PARTY.txt

For each dependency the file names the licence this distribution takes it under (for a dual-licensed one, the
first of its licences that can ship, as check-dependency-licences.py decides) and a link to that licence. It then
carries, word for word, the NOTICE file of every dependency jar that has one (Apache-2.0 section 4(d)) and the
LICENSE file of every dependency not under Apache-2.0 (whose licences ask for their text and copyright notice to
travel with copies). Identical texts are printed once, with every dependency that ships them.

  third-party-notices.py THIRD-PARTY.txt [--repo DIR] [-o FILE]   write the file (default THIRD-PARTY-NOTICES.md)
  third-party-notices.py THIRD-PARTY.txt [--repo DIR] --check     exit 1 when the committed file is not current

--repo is the local Maven repository holding the dependency jars (default ~/.m2/repository). A jar that is not
there fails both modes: the file must never be written from a partial set.
"""
import argparse
import importlib.util
import os
import re
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_OUTPUT = os.path.join(HERE, os.pardir, "THIRD-PARTY-NOTICES.md")

# This project's own modules are not third-party.
OWN_GROUPS = ("com.dvarahq",)

# Licence families: (pattern on the name a pom declares, family name, link). The first match wins.
FAMILIES = [
    (r"apache", "Apache License 2.0", "https://www.apache.org/licenses/LICENSE-2.0"),
    (r"\bmit\b|mit license|mit-0", "MIT License", "https://opensource.org/license/mit"),
    (r"bsd-2-clause", "BSD 2-Clause License", "https://opensource.org/license/bsd-2-clause"),
    (r"edl 1\.0|eclipse distribution license|bsd-3-clause|new bsd|revised bsd",
     "Eclipse Distribution License 1.0 (BSD 3-Clause)", "https://www.eclipse.org/org/documents/edl-v10.php"),
    (r"\bbsd\b", "BSD License", "https://opensource.org/license/bsd-3-clause"),
    (r"eclipse public license|\bepl[ -]?2\.0\b", "Eclipse Public License 2.0", "https://www.eclipse.org/legal/epl-2.0/"),
    (r"\bisc\b", "ISC License", "https://opensource.org/license/isc-license-txt"),
    (r"bouncy castle", "Bouncy Castle Licence", "https://www.bouncycastle.org/licence.html"),
    (r"universal permissive license|\bupl\b", "Universal Permissive License 1.0", "https://opensource.org/license/upl"),
    (r"\bcc0\b", "CC0 1.0 (public domain)", "https://creativecommons.org/publicdomain/zero/1.0/"),
    (r"unlicense", "The Unlicense", "https://unlicense.org/"),
    (r"public domain", "Public domain", ""),
    (r"go license", "Go License (BSD 3-Clause)", "https://go.dev/LICENSE"),
]
_FAMILIES = [(re.compile(p, re.IGNORECASE), name, link) for p, name, link in FAMILIES]
APACHE = "Apache License 2.0"

_NOTICE = re.compile(r"^META-INF/NOTICE(\.txt|\.md)?$", re.IGNORECASE)
_LICENSE = re.compile(r"^META-INF/LICEN[CS]E(\.txt|\.md)?$", re.IGNORECASE)


def _load_licence_check():
    spec = importlib.util.spec_from_file_location("check_dependency_licences",
                                                  os.path.join(HERE, "check-dependency-licences.py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


LICENCE_CHECK = _load_licence_check()


def family(licence):
    for pattern, name, link in _FAMILIES:
        if pattern.search(licence):
            return name, link
    return licence, ""


def elected(licences):
    """The licence this distribution takes a dependency under: the first declared one that can ship."""
    for licence in licences:
        if LICENCE_CHECK.can_ship(licence):
            return licence
    return None


def dependencies(text):
    """[(group, artifact, version, declared licences, elected family, link)] for third-party dependencies."""
    result = []
    for coords, licences in LICENCE_CHECK.parse(text):
        group, artifact, version = coords.split(":")[:3]
        if group.startswith(OWN_GROUPS):
            continue
        chosen = elected(licences)
        if chosen is None:
            raise SystemExit(f"{coords} has no licence that can ship; run check-dependency-licences.py first")
        name, link = family(chosen)
        result.append((group, artifact, version, licences, name, link))
    return sorted(set((g, a, v, tuple(l), n, k) for g, a, v, l, n, k in result))


def jar_path(repo, group, artifact, version):
    return os.path.join(repo, *group.split("."), artifact, version, f"{artifact}-{version}.jar")


def jar_texts(path, pattern):
    """The texts in a jar whose entry names match pattern, normalised so identical files compare equal."""
    texts = []
    with zipfile.ZipFile(path) as jar:
        for name in sorted(jar.namelist()):
            if pattern.match(name):
                text = jar.read(name).decode("utf-8", errors="replace").replace("\r\n", "\n").strip()
                if text:
                    texts.append(text)
    return texts


def collect(deps, repo):
    """({notice text: [coords]}, {licence text: [coords]}); raises when a jar is missing."""
    notices, licences = {}, {}
    missing = []
    for group, artifact, version, _declared, name, _link in deps:
        path = jar_path(repo, group, artifact, version)
        if not os.path.isfile(path):
            missing.append(f"{group}:{artifact}:{version}")
            continue
        coords = f"{group}:{artifact}:{version}"
        for text in jar_texts(path, _NOTICE):
            notices.setdefault(text, []).append(coords)
        if name != APACHE:
            for text in jar_texts(path, _LICENSE):
                licences.setdefault(text, []).append(coords)
    if missing:
        raise SystemExit("jars not in " + repo + " (build first, or pass --repo): " + ", ".join(missing))
    return notices, licences


def render(deps, notices, licences):
    out = [
        "# Third-party notices",
        "",
        "Generated by `scripts/third-party-notices.py` from the runtime dependencies that",
        "`license-maven-plugin:2.4.0:aggregate-add-third-party` lists (test and provided scopes left out).",
        "Do not edit by hand; the build fails when this file is not current. Regenerate with:",
        "",
        "```bash",
        "./mvnw org.codehaus.mojo:license-maven-plugin:2.4.0:aggregate-add-third-party \\",
        "  -Dlicense.excludedScopes=test,provided -Dlicense.thirdPartyFilename=THIRD-PARTY.txt",
        "python3 scripts/third-party-notices.py target/generated-sources/license/THIRD-PARTY.txt",
        "```",
        "",
        "Each dependency is listed under the licence this distribution takes it under. Where a dependency offers",
        "more than one licence, the first one that can ship in an Apache-2.0 product is taken, and its other",
        "licences are shown in brackets.",
        "",
        f"{len(deps)} third-party dependencies.",
    ]
    by_family = {}
    for group, artifact, version, declared, name, link in deps:
        by_family.setdefault((name, link), []).append((group, artifact, version, declared))
    for (name, link), members in sorted(by_family.items(), key=lambda item: (-len(item[1]), item[0][0])):
        out += ["", f"## {name} ({len(members)})", ""]
        if link:
            out += [f"Licence text: {link}", ""]
        for group, artifact, version, declared in members:
            others = [d for d in declared if family(d)[0] != name]
            suffix = f" (also offered under: {'; '.join(others)})" if others else ""
            out.append(f"- `{group}:{artifact}:{version}`{suffix}")
    out += ["", "## Notices carried from dependencies", "",
            "The NOTICE files the dependencies ship, word for word. Each is printed once, after the list of",
            "dependencies that ship it."]
    out += _texts(notices)
    out += ["", "## Licence texts of dependencies not under Apache-2.0", "",
            "The LICENSE files these dependencies ship, word for word, with their copyright notices."]
    out += _texts(licences)
    return "\n".join(out) + "\n"


def _texts(texts):
    out = []
    for text, coords in sorted(texts.items(), key=lambda item: sorted(item[1])[0]):
        out += ["", "Shipped by: " + ", ".join(f"`{c}`" for c in sorted(coords)), "", "```text", text, "```"]
    if not texts:
        out += ["", "None."]
    return out


def build(third_party_txt, repo):
    with open(third_party_txt, encoding="utf-8") as handle:
        deps = dependencies(handle.read())
    if not deps:
        raise SystemExit(f"{third_party_txt}: no third-party dependencies found; was the list generated?")
    notices, licences = collect(deps, repo)
    return render(deps, notices, licences)


def main(argv):
    parser = argparse.ArgumentParser(description="Write or check THIRD-PARTY-NOTICES.md")
    parser.add_argument("third_party_txt")
    parser.add_argument("--repo", default=os.path.expanduser("~/.m2/repository"))
    parser.add_argument("-o", "--output", default=DEFAULT_OUTPUT)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args(argv)
    text = build(args.third_party_txt, args.repo)
    if args.check:
        try:
            with open(args.output, encoding="utf-8") as handle:
                current = handle.read()
        except FileNotFoundError:
            current = ""
        if current != text:
            print(f"::error::{os.path.basename(args.output)} is not current. Regenerate it with "
                  "scripts/third-party-notices.py and commit the result.")
            return 1
        print(f"{os.path.basename(args.output)} is current")
        return 0
    with open(args.output, "w", encoding="utf-8") as handle:
        handle.write(text)
    print(f"wrote {os.path.relpath(args.output)}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
