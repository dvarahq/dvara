"""Tests for check-headers.py and check-dependency-licences.py: each check is proved able to fail."""
import importlib.util
import os
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))


def load(name, file):
    spec = importlib.util.spec_from_file_location(name, os.path.join(HERE, file))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


headers = load("check_headers", "check-headers.py")
deps = load("check_dependency_licences", "check-dependency-licences.py")

HEADER = """/*
 * Copyright 2026 DVARA Labs, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package x;
"""


class HeaderTest(unittest.TestCase):
    def test_a_full_header_passes(self):
        self.assertTrue(headers.has_header(HEADER))

    def test_no_header_fails(self):
        self.assertFalse(headers.has_header("package x;\nclass Y {}\n"))

    def test_a_cut_short_header_fails(self):
        self.assertFalse(headers.has_header("/*\n * Copyright 2026 DVARA Labs, Inc.\n */\npackage x;\n"))


LIST = """
Lists of 4 third-party dependencies.
     (Apache License 2.0) Jackson databind (com.fasterxml.jackson.core:jackson-databind:2.20.0 - https://github.com/FasterXML/jackson)
     (Eclipse Public License - v 2.0) (GNU Lesser General Public License) Logback Classic (ch.qos.logback:logback-classic:1.5.20 - http://logback.qos.ch)
     (MIT License) SLF4J API (org.slf4j:slf4j-api:2.0.17 - http://www.slf4j.org)
     (Bouncy Castle Licence) Bouncy Castle Provider (org.bouncycastle:bcprov-jdk18on:1.82 - https://www.bouncycastle.org/java.html)
"""


class DependencyLicenceTest(unittest.TestCase):
    def test_permissive_and_dual_licensed_pass(self):
        found, failures = deps.check(LIST)
        self.assertEqual(4, len(found))
        self.assertEqual([], failures)

    def test_a_planted_copyleft_only_dependency_fails(self):
        planted = LIST + "     (GNU Lesser General Public License v2.1) MariaDB Connector (org.mariadb.jdbc:mariadb-java-client:3.5.0 - https://mariadb.com)\n"
        _, failures = deps.check(planted)
        self.assertEqual(["org.mariadb.jdbc:mariadb-java-client:3.5.0"], [c for c, _ in failures])

    def test_unknown_and_non_commercial_fail(self):
        for licence in ("Unknown license", "Server Side Public License", "CC BY-NC 4.0", "GPL v3"):
            with self.subTest(licence=licence):
                _, failures = deps.check(f"     ({licence}) Thing (g:a:1 - https://x)\n")
                self.assertEqual(1, len(failures))


if __name__ == "__main__":
    unittest.main()
