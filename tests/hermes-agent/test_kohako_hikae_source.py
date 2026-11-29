"""BOXP-798: kohako-hikae の写しと公開の版の照合（仕様「公開と配布」P5・P7 の例）。

公開のリポジトリの代わりに、その場で作った手元の git リポジトリを読ませる
（KOHAKO_HIKAE_SOURCE_URL。台本が本番で読む先は SOURCE.json の repository から決まる）。
"""
import hashlib
import json
import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "scripts/kohako-hikae-source.sh"
FILES = ("plugin.yaml", "__init__.py", "core.py")


def git(cwd, *args):
    env = dict(os.environ, GIT_AUTHOR_NAME="t", GIT_AUTHOR_EMAIL="t@example.invalid",
               GIT_COMMITTER_NAME="t", GIT_COMMITTER_EMAIL="t@example.invalid")
    return subprocess.run(("git", "-c", "commit.gpgsign=false", "-c", "tag.gpgsign=false") + args,
                          cwd=cwd, env=env, check=True, capture_output=True, text=True).stdout.strip()


def sha(path):
    return hashlib.sha256(pathlib.Path(path).read_bytes()).hexdigest()


class KohakoHikaeSourceTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = pathlib.Path(tmp.name)
        self.upstream = self.tmp / "upstream"
        self.upstream.mkdir()
        git(self.upstream, "init", "-q", "-b", "main")
        self.c1 = self.release("0.1.0", "one")
        self.copy = self.tmp / "copy"
        self.copy.mkdir()
        self.run_script("sync", "v0.1.0")

    def release(self, version, body, tag=None):
        (self.upstream / "plugin.yaml").write_text(f'name: kohako-hikae\nversion: "{version}"\n')
        (self.upstream / "__init__.py").write_text(f"# {body}\n")
        (self.upstream / "core.py").write_text(f"VALUE = '{body}'\n")
        (self.upstream / "README.md").write_text("not shipped\n")
        git(self.upstream, "add", "-A")
        git(self.upstream, "commit", "-q", "-m", version)
        git(self.upstream, "tag", tag or f"v{version}")
        return git(self.upstream, "rev-parse", "HEAD")

    def run_script(self, *args, check=True, url=None):
        env = dict(os.environ, KOHAKO_HIKAE_DIR=str(self.copy),
                   KOHAKO_HIKAE_SOURCE_URL=url or str(self.upstream))
        result = subprocess.run(("bash", str(SCRIPT)) + args, env=env, capture_output=True, text=True)
        if check and result.returncode != 0:
            self.fail(f"{args}: {result.stdout}{result.stderr}")
        return result

    def source(self):
        return json.loads((self.copy / "SOURCE.json").read_text())

    def write_source(self, data):
        (self.copy / "SOURCE.json").write_text(json.dumps(data, indent=2) + "\n")

    def assert_rejected(self, word, **kwargs):
        result = self.run_script("verify", check=False, **kwargs)
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertIn(word, result.stderr)

    def test_sync_writes_the_three_files_and_source(self):
        self.assertEqual(self.source(), {
            "repository": "boxp/kohako-hikae", "tag": "v0.1.0", "commit": self.c1,
            "sha256": {name: sha(self.upstream / name) for name in FILES},
        })
        for name in FILES:
            self.assertEqual((self.copy / name).read_bytes(), (self.upstream / name).read_bytes())
        self.assertFalse((self.copy / "README.md").exists())
        self.assertIn("v0.1.0", self.run_script("verify").stdout)

    def test_one_character_edit_of_the_copy_is_rejected(self):  # P5 (a)
        with open(self.copy / "core.py", "a") as fh:
            fh.write("#")
        self.assert_rejected("(a)")

    def test_content_that_is_not_in_the_public_repository_is_rejected(self):  # P5 (b)
        with open(self.copy / "core.py", "a") as fh:
            fh.write("#")
        data = self.source()
        data["sha256"]["core.py"] = sha(self.copy / "core.py")
        self.write_source(data)
        self.assert_rejected("(b)")

    def test_tag_that_points_to_another_commit_is_rejected(self):  # P5 (c)
        c2 = self.release("0.1.1", "two")
        data = self.source()
        data["commit"] = c2
        self.write_source(data)
        self.assert_rejected("(c)")
        data.update(commit=self.c1, tag="v0.1.1")
        self.write_source(data)
        self.assert_rejected("(c)")

    def test_tag_that_does_not_exist_or_unreadable_repository_is_rejected(self):
        data = self.source()
        data["tag"] = "v9.9.9"
        self.write_source(data)
        self.assert_rejected("読めない")
        self.run_script("sync", "v0.1.0")
        self.assert_rejected("読めない", url=str(self.tmp / "nowhere"))

    def test_other_repository_and_malformed_source_are_rejected(self):
        good = self.source()
        for change in ({"repository": "someone/kohako-hikae"}, {"tag": "0.1.0"}, {"tag": "v0.1"},
                       {"tag": "v0.1.0-rc1"}, {"commit": self.c1[:12]}, {"extra": 1},
                       {"sha256": {"plugin.yaml": good["sha256"]["plugin.yaml"]}},
                       {"sha256": dict(good["sha256"], **{"extra.py": "0" * 64})}):
            with self.subTest(change=change):
                self.write_source(dict(good, **change))
                self.assert_rejected("SOURCE.json")
        (self.copy / "SOURCE.json").unlink()
        self.assert_rejected("SOURCE.json")

    def test_tag_whose_version_differs_from_plugin_yaml_is_rejected(self):  # P2
        self.release("0.1.1", "two", tag="v0.2.0")
        result = self.run_script("sync", "v0.2.0", check=False)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("version", result.stderr)
        self.assertEqual(self.source()["tag"], "v0.1.0")
        self.run_script("verify")

    def test_upgrade_and_revert(self):  # P5, P7
        before = {name: (self.copy / name).read_bytes() for name in FILES + ("SOURCE.json",)}
        c2 = self.release("0.1.1", "two")
        self.run_script("sync", "v0.1.1")
        self.assertEqual(self.source()["commit"], c2)
        self.assertEqual((self.copy / "core.py").read_text(), "VALUE = 'two'\n")
        self.run_script("verify")
        for name, data in before.items():  # the revert of the upgrade PR
            (self.copy / name).write_bytes(data)
        self.run_script("verify")

    def test_annotated_tag_is_followed_to_its_commit(self):
        c2 = self.release("0.1.1", "two", tag="unused")
        git(self.upstream, "tag", "-a", "v0.1.1", "-m", "release")
        self.run_script("sync", "v0.1.1")
        self.assertEqual(self.source()["commit"], c2)
        self.run_script("verify")

    def test_the_copy_in_this_repository_matches_its_source(self):  # P5 (a), no network
        here = ROOT / "argoproj/hermes-agent/plugins/kohako-hikae"
        data = json.loads((here / "SOURCE.json").read_text())
        self.assertEqual(data["repository"], "boxp/kohako-hikae")
        self.assertEqual(sorted(data["sha256"]), sorted(FILES))
        for name in FILES:
            self.assertEqual(sha(here / name), data["sha256"][name], name)


if __name__ == "__main__":
    unittest.main()
