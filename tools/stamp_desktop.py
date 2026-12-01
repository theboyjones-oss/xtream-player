#!/usr/bin/env python3
"""Refresh desktop/PanGaze/version.json: SHA-256 of each file the Mac updater replaces, and a build number
that goes up by one whenever any of them changed. Run before committing changes to desktop/PanGaze."""
import hashlib, json, os, sys

DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "desktop", "PanGaze")
FILES = ["xtream-player.html", "help.html", "remote.html", "server.py", "recorder.py", "caster.py"]
path = os.path.join(DIR, "version.json")
old = json.load(open(path)) if os.path.exists(path) else {"build": 0, "files": {}}
files = {f: hashlib.sha256(open(os.path.join(DIR, f), "rb").read()).hexdigest() for f in FILES}
build = old.get("build", 0) + (1 if files != old.get("files") else 0)
json.dump({"build": build, "files": files}, open(path, "w"), indent=1)
print("desktop build", build, "(unchanged)" if build == old.get("build") else "")
sys.exit(0)
