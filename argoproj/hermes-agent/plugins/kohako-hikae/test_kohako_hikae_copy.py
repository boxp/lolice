"""BOXP-786: this directory is a copy of boxp/kohako-hikae (commit c8818d6); its tests and model live there.

Here we only check that the copy is the reviewed one and that it still registers what the
bootstrap and the spec expect (three hooks and the recall tool, no model call at load).
To update: copy the three files from the new commit and replace the digests below in the same PR.
"""
import hashlib
import importlib.util
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
SHA256 = {
    "plugin.yaml": "40efbb6bca706328bbb23f6f19555fc43c0cbfb3aefc927c79732f675bfea6a5",
    "__init__.py": "da0c8edb4d81ff1f91a92058e2003846b668ce4b42c572effa41655a11b33626",
    "core.py": "2a9cff0e0680fe838266eb321366fb415abfb2b7e301cb031ba95fe67a160374",
}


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
        self.assertEqual(shipped, sorted(SHA256))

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
