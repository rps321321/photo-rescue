"""Checks a copied PhotoRescue folder against the checksum list made on the phone. It never changes any files."""
import hashlib
import json
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path


def sha256(path):
    with open(path, "rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def verify(root):
    """Returns (files that match, list of problems, files not in the list, leftovers of shots deleted on the phone)."""
    lists = sorted(root.glob("checksums*.sha256"))
    if not lists:
        return 0, ["No checksums file found. Tap 'Check photos and prepare for PC' in the app, then copy again."], [], []
    expected = {}
    for item in lists:
        for line in item.read_text(encoding="utf-8").splitlines():
            digest, name = line.split("  ", 1)
            expected.setdefault(name, set()).add(digest)

    def check(name):
        path = root / name
        try:
            return None if sha256(path) in expected[name] else f"DIFFERENT  {name}"
        except FileNotFoundError:
            return f"MISSING    {name}"
        except OSError as e:
            return f"UNREADABLE {name} ({e})"

    with ThreadPoolExecutor(4) as pool:
        results = dict(zip(sorted(expected), pool.map(check, sorted(expected))))
    problems = [p for p in results.values() if p]
    present = {p.relative_to(root).as_posix() for p in root.rglob("*") if p.suffix in (".jpg", ".dng", ".json", ".aac")}

    def is_leftover(name):
        """An SD card copy keeps shots that were later rejected and deleted on the phone. A verified record proves that."""
        record = name.rpartition("/")[0] + "/item.json"
        if not name.endswith((".jpg", ".dng")) or results.get(record, "not listed"):
            return False
        frames = [f for s in json.loads((root / record).read_text(encoding="utf-8"))["shots"] for f in s["frames"]]
        return name.rpartition("/")[2] not in {f.get(key) for f in frames for key in ("file", "raw")}

    extra = sorted(present - set(expected))
    leftovers = [name for name in extra if is_leftover(name)]
    return len(expected) - len(problems), problems, [name for name in extra if name not in leftovers], leftovers


def main():
    text = sys.argv[1] if len(sys.argv) > 1 else input("Drag the copied PhotoRescue folder here and press Enter: ")
    root = Path(text.strip().strip('"'))
    if not root.is_dir():
        print(f"Not a folder: {root}")
        return 2
    print("Checking, please wait...")
    good, problems, extra, leftovers = verify(root)
    print(f"{good} files match.")
    if leftovers:
        print(f"{len(leftovers)} older files that are no longer on the phone, such as deleted rejected shots, are also here. They were not checked.")
    if extra:
        print(f"{len(extra)} files were added after the last check on the phone, so they cannot be verified.")
    if problems or extra or not good:
        print(f"\nNOT SAFE YET: {len(problems)} problems, {len(extra)} unverified files. Keep the photos on the phone.")
        print("In the app tap 'Check photos and prepare for PC', then copy PhotoRescue into a NEW empty folder here.")
        print("\n".join(problems[:50]))
        return 1
    print("\nALL GOOD: every listed file reached this PC unchanged.")
    print(f"Make sure the phone also said {good} files. If it said more, copy again.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
