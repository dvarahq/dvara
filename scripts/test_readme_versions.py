"""Tests for check-readme-versions.py: the current release is the newest tag the commit builds on."""
import importlib.util
import os
import subprocess
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("check_readme_versions", os.path.join(HERE, "check-readme-versions.py"))
readme = importlib.util.module_from_spec(spec)
spec.loader.exec_module(readme)


def git(*args):
    return subprocess.run(["git", *args], capture_output=True, text=True, check=True).stdout.strip()


class CurrentReleaseTest(unittest.TestCase):
    def setUp(self):
        self.old = os.getcwd()
        self.dir = tempfile.TemporaryDirectory()
        os.chdir(self.dir.name)
        git("init", "-q", "-b", "main")
        git("config", "user.email", "t@example.com")
        git("config", "user.name", "t")
        git("config", "commit.gpgsign", "false")

    def tearDown(self):
        os.chdir(self.old)
        self.dir.cleanup()

    def commit(self, message):
        git("commit", "-q", "--allow-empty", "-m", message)
        return git("rev-parse", "HEAD")

    def test_a_release_tagged_after_the_commit_does_not_count(self):
        self.commit("first")
        git("tag", "1.43.0")
        opened = self.commit("a pull request's merge commit")
        self.commit("release")
        git("tag", "1.44.0")
        self.assertEqual("1.43.0", readme.current_release(opened))
        self.assertEqual("1.44.0", readme.current_release(self.commit("the next commit, after the release")))

    def test_the_release_commit_itself_names_the_release_before_it(self):
        self.commit("first")
        git("tag", "1.43.0")
        release = self.commit("release")
        git("tag", "1.44.0")
        self.assertEqual("1.43.0", readme.current_release(release))

    def test_a_final_release_outranks_its_candidates(self):
        self.commit("first")
        git("tag", "1.8.0-rc2")
        self.commit("final")
        git("tag", "1.8.0")
        self.assertEqual("1.8.0", readme.current_release(self.commit("after")))

    def test_no_tag_in_the_history_fails(self):
        first = self.commit("first")
        self.commit("release")
        git("tag", "1.44.0")
        with self.assertRaises(SystemExit):
            readme.current_release(first)


if __name__ == "__main__":
    unittest.main()
