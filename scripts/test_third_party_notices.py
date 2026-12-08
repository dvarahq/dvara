"""Tests for third-party-notices.py: the file is built from the jars, and the check fails on a stale file."""
import importlib.util
import io
import os
import tempfile
import unittest
import zipfile
from contextlib import redirect_stdout

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("third_party_notices", os.path.join(HERE, "third-party-notices.py"))
notices = importlib.util.module_from_spec(spec)
spec.loader.exec_module(notices)

LIST = """
Lists of 4 third-party dependencies.
     (The Apache Software License, Version 2.0) lib-a (org.example:lib-a:1.0 - https://example.org)
     (MIT License) lib-b (org.example:lib-b:2.0 - https://example.org)
     (EPL-2.0) (LGPL-2.1-only) lib-c (org.example:lib-c:3.0 - https://example.org)
     (The Apache License, Version 2.0) own (com.dvarahq:own-module:9.0-SNAPSHOT - https://example.org)
"""


def jar(repo, group, artifact, version, entries):
    folder = os.path.join(repo, *group.split("."), artifact, version)
    os.makedirs(folder, exist_ok=True)
    with zipfile.ZipFile(os.path.join(folder, f"{artifact}-{version}.jar"), "w") as out:
        for name, text in entries.items():
            out.writestr(name, text)


class ThirdPartyNoticesTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.repo = os.path.join(self.dir.name, "repo")
        self.list = os.path.join(self.dir.name, "THIRD-PARTY.txt")
        self.out = os.path.join(self.dir.name, "THIRD-PARTY-NOTICES.md")
        with open(self.list, "w", encoding="utf-8") as handle:
            handle.write(LIST)
        jar(self.repo, "org.example", "lib-a", "1.0", {"META-INF/NOTICE": "Lib A\nCopyright Example A"})
        jar(self.repo, "org.example", "lib-b", "2.0", {"META-INF/LICENSE.txt": "MIT\nCopyright Example B"})
        jar(self.repo, "org.example", "lib-c", "3.0", {"META-INF/notice.txt": "Lib C notice"})

    def tearDown(self):
        self.dir.cleanup()

    def run_main(self, *extra):
        buffer = io.StringIO()
        with redirect_stdout(buffer):
            code = notices.main([self.list, "--repo", self.repo, "-o", self.out, *extra])
        return code, buffer.getvalue()

    def test_the_file_lists_third_party_dependencies_under_the_licence_taken(self):
        self.run_main()
        text = open(self.out, encoding="utf-8").read()
        self.assertIn("## Apache License 2.0 (1)", text)
        self.assertIn("## MIT License (1)", text)
        self.assertIn("- `org.example:lib-c:3.0` (also offered under: LGPL-2.1-only)", text)
        self.assertNotIn("com.dvarahq", text)

    def test_notices_and_non_apache_licences_are_carried_word_for_word(self):
        self.run_main()
        text = open(self.out, encoding="utf-8").read()
        self.assertIn("Copyright Example A", text)
        self.assertIn("Lib C notice", text)
        self.assertIn("Copyright Example B", text)

    def test_the_check_passes_on_a_current_file(self):
        self.run_main()
        code, _ = self.run_main("--check")
        self.assertEqual(0, code)

    def test_the_check_fails_on_a_stale_file(self):
        self.run_main()
        with open(self.out, "a", encoding="utf-8") as handle:
            handle.write("- `org.example:planted:0.1`\n")
        code, output = self.run_main("--check")
        self.assertEqual(1, code)
        self.assertIn("not current", output)

    def test_the_check_fails_when_a_dependency_changes(self):
        self.run_main()
        jar(self.repo, "org.example", "lib-a", "1.0", {"META-INF/NOTICE": "Lib A\nCopyright Someone Else"})
        code, _ = self.run_main("--check")
        self.assertEqual(1, code)

    def test_a_missing_jar_refuses_to_write_a_partial_file(self):
        os.remove(os.path.join(self.repo, "org", "example", "lib-b", "2.0", "lib-b-2.0.jar"))
        with self.assertRaises(SystemExit):
            self.run_main()
        self.assertFalse(os.path.exists(self.out))


if __name__ == "__main__":
    unittest.main()
