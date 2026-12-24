import json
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
        self.assertEqual((3, [], [], []), verify(self.root))

    def test_truncated_missing_and_extra(self):
        (self.root / "a/two.jpg").write_bytes(b"short")
        (self.root / "b.json").unlink()
        (self.root / "new.jpg").write_bytes(b"x")
        good, problems, extra, _ = verify(self.root)
        self.assertEqual((1, 2, ["new.jpg"]), (good, len(problems), extra))

    def test_only_deleted_shots_are_leftovers(self):
        item = self.root / "a/item.json"
        item.write_text(json.dumps({"shots": [{"frames": [{"file": "two.jpg", "raw": "two.dng"}]}]}))
        for name in ("a/old.jpg", "a/two.dng", "a/voice.aac"):
            (self.root / name).write_bytes(b"x")
        self.assertIn("a/old.jpg", verify(self.root)[2])  # the record itself is not verified yet
        with open(self.root / "checksums.sha256", "a", encoding="utf-8", newline="\n") as f:
            f.write(f"{sha256(item)}  a/item.json\n")
        self.assertEqual((4, [], ["a/two.dng", "a/voice.aac"], ["a/old.jpg"]), verify(self.root))

    def test_no_list(self):
        (self.root / "checksums.sha256").unlink()
        self.assertTrue(verify(self.root)[1])


if __name__ == "__main__":
    unittest.main()
