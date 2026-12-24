import tempfile
import unittest
from pathlib import Path

from verify import sha256, verify


class VerifyTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        lines = []
        for name in ("a/अम्मा_1.jpg", "a/two.jpg", "b.json"):
            path = self.root / name
            path.parent.mkdir(exist_ok=True)
            path.write_bytes(name.encode() * 50)
            lines.append(f"{sha256(path)}  {name}\n")
        (self.root / "checksums.sha256").write_text("".join(lines), encoding="utf-8", newline="\n")

    def test_good_copy(self):
        self.assertEqual((3, [], []), verify(self.root))

    def test_truncated_missing_and_extra(self):
        (self.root / "a/two.jpg").write_bytes(b"short")
        (self.root / "b.json").unlink()
        (self.root / "new.jpg").write_bytes(b"x")
        good, problems, extra = verify(self.root)
        self.assertEqual((1, 2, ["new.jpg"]), (good, len(problems), extra))

    def test_no_list(self):
        (self.root / "checksums.sha256").unlink()
        self.assertTrue(verify(self.root)[1])


if __name__ == "__main__":
    unittest.main()
