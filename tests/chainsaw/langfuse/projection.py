"""Exercise only the synthetic projection observer with a local volume."""
import contextlib
import io
import sys
import tempfile
from pathlib import Path
from unittest.mock import patch

script = sys.stdin.read()
assert script.count('"/input"') == 1


def check(initial, changed, delay, expected):
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        clock = [0]

        def project(name, files):
            revision = root / name
            revision.mkdir()
            for key, value in files.items():
                (revision / key).write_text(value)
            link = root / "next"
            link.symlink_to(revision)
            link.replace(root / "..data")

        def advance(seconds):
            assert seconds > 0 and not clock[0]
            clock[0] = delay
            project("new", changed)

        project("old", initial)
        out = io.StringIO()
        with patch("time.monotonic", lambda: clock[0]), patch("time.sleep", advance), contextlib.redirect_stdout(out):
            try:
                exec(script.replace('"/input"', repr(directory)), {})
            except SystemExit as exc:
                assert exc.code == 1 and expected is None
            else:
                assert expected is not None
        if expected is None:
            assert "updated" not in out.getvalue()
        else:
            assert out.getvalue().splitlines() == expected


old = {"ticket": "BOXP-1285"}
new = dict(old, public="projection-v1")
check(old, new, 1000, ["waiting", "updated 1000000"])
check(new, new, 1, None)
check(old, dict(new, ticket="other"), 1, None)
check(old, dict(new, public="wrong"), 1, None)
check(old, dict(new, extra="x"), 1, None)
check(old, new, 2700, None)
print("OK projection observer, 6 cases")
