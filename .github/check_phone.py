"""Reads a backup written by the phone, following the PC program's format, and checks every file."""
import hashlib
import json
import pathlib
import sys
import zlib

folder = pathlib.Path(sys.argv[1])
data = (folder / "cloudsave.dat").read_bytes()
assert data.startswith(b"SaveScum2\n")
index = json.loads(zlib.decompress(data[10:]))
for gid, game in index["games"].items():
    for path, (size, when, sha, parts) in game["files"].items():
        raw = b""
        for key, start, length in parts:
            number, full, packed = index["pieces"][key]
            file = (folder / f"cloudsave_p{number:04d}.dat").read_bytes()
            piece = zlib.decompress(file)
            assert (len(file), len(piece), hashlib.sha1(piece).hexdigest()) == (packed, full, key), path
            raw += piece[start:start + length]
        assert (len(raw), hashlib.sha1(raw).hexdigest()) == (size, sha), path
        print(gid, path, size, len(parts))
assert index["games"]["g1"]["roots"] == ["Saves", "Saves~2", "one.sav"]
assert "Two/deep/\u00e9 b.sav" in index["games"]["g2"]["files"]
