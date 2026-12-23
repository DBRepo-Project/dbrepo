"""Bind the path dependency to the local sdist even when PyPI has the same version."""
import hashlib
import json
from pathlib import Path
import sys
import tomllib

service = Path(sys.argv[1])
version = tomllib.loads(Path("lib/python/pyproject.toml").read_text())["project"]["version"]
archive = Path("lib/python/dist") / f"dbrepo-{version}.tar.gz"
lock = service / "Pipfile.lock"
data = json.loads(lock.read_text())
entry = data["default"]["dbrepo"]
if entry.get("path") != f"./lib/{archive.name}":
    raise ValueError("Expected the local DBRepo client as a path dependency")
source = archive.read_bytes()
if (service / entry["path"]).read_bytes() != source:
    raise ValueError("Packaged client differs from the build output")
entry["hashes"] = ["sha256:" + hashlib.sha256(source).hexdigest()]
lock.write_text(json.dumps(data, indent=4) + "\n")
