#!/usr/bin/env python3
"""Writes data/cameras-meta.json for cameras.json. Run it whenever cameras.json changes.

The app asks for this small file once a day; when its date is newer than the data it holds, the app
downloads cameras.json and checks it against the checksum here before using it.
"""
import hashlib
import json
import pathlib

root = pathlib.Path(__file__).resolve().parent.parent
raw = (root / "cameras.json").read_bytes()
data = json.loads(raw)
meta = {"updated": data["updated"], "count": len(data["cams"]), "sha256": hashlib.sha256(raw).hexdigest()}
(root / "data").mkdir(exist_ok=True)
(root / "data" / "cameras-meta.json").write_text(json.dumps(meta) + "\n")
print(meta)
