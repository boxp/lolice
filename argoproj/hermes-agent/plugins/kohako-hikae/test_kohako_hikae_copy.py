"""BOXP-786/BOXP-798: this directory is a copy of a release of the public boxp/kohako-hikae.

The source of truth (code, tests, model, releases) is that repository; SOURCE.json names the
release (tag, commit, sha256) this copy was taken from. Do not edit the three files here.
Here we only check that the copy is the one SOURCE.json names and that it still registers what
the bootstrap and the spec expect (three hooks and the recall tool, no model call at load).
scripts/kohako-hikae-source.sh verify (CI) compares the copy with the public repository;
to update, run scripts/kohako-hikae-source.sh sync vX.Y.Z and commit the result in one PR.
"""
import hashlib
import importlib.util
import json
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
SHA256 = json.loads((HERE / "SOURCE.json").read_text())["sha256"]


class Ctx:
    def __init__(self):
        self.hooks, self.tools = [], []

    def get_config(self, key, default=None):
        return default

    def register_hook(self, name, fn):
        self.hooks.append(name)

    def register_tool(self, name, toolset, schema, fn, **kwargs):
        self.tools.append((name, toolset))


class KohakoHikaeCopy(unittest.TestCase):
    def test_files_are_the_reviewed_copy(self):
        for name, digest in SHA256.items():
            self.assertEqual(hashlib.sha256((HERE / name).read_bytes()).hexdigest(), digest, name)
        shipped = sorted(p.name for p in HERE.iterdir() if p.is_file() and not p.name.startswith("test_"))
        self.assertEqual(shipped, sorted(["SOURCE.json", "__init__.py", "core.py", "plugin.yaml"]))
        self.assertEqual(sorted(SHA256), ["__init__.py", "core.py", "plugin.yaml"])

    def test_registers_three_hooks_and_recall(self):
        spec = importlib.util.spec_from_file_location("kohako_hikae_copy", HERE / "__init__.py", submodule_search_locations=[str(HERE)])
        module = importlib.util.module_from_spec(spec)
        sys.modules["kohako_hikae_copy"] = module
        self.addCleanup(sys.modules.pop, "kohako_hikae_copy", None)
        spec.loader.exec_module(module)
        ctx = Ctx()
        module.register(ctx)
        self.assertEqual(sorted(ctx.hooks), ["post_compaction", "post_llm_call", "pre_llm_call"])
        self.assertEqual(ctx.tools, [("recall", "kohako-hikae")])


if __name__ == "__main__":
    unittest.main()
