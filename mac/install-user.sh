#!/bin/bash
# Onesie: set up the background server for the person logged in (no Terminal needed).
# Run by the installer package after it puts Onesie.app in Applications, and by Onesie.app
# itself if the background server isn't set up yet. Keeps your saved data (xp-*.json).
#   --open   open Onesie (its own window) when it's running
SRC="$(cd "$(dirname "$0")" && pwd)/pangaze"
DEST="$HOME/Library/Application Support/PanGaze"
LABEL="org.pangaze.server"
PLIST="$HOME/Library/LaunchAgents/$LABEL.plist"
LOG="$HOME/Library/Logs/PanGaze.log"
URL="http://localhost:8899"
ping_ok() { /usr/bin/curl -s -m 2 "$URL/__xp_ping" 2>/dev/null | grep -q xp-proxy; }
QUIET=""; for a in "$@"; do [ "$a" = "--quiet" ] && QUIET=1; done
# a message box that closes by itself after a minute, so nothing ever waits forever
say() { [ -n "$QUIET" ] && { echo "Onesie: $1"; return; }; /usr/bin/osascript -e "display dialog \"$1\" with title \"Onesie\" buttons {\"OK\"} default button \"OK\" giving up after 60$2" >/dev/null 2>&1; }

# 1. Python 3: Homebrew / python.org first, then Apple's (only real once the developer tools are installed)
PY=""
for p in /opt/homebrew/bin/python3 /usr/local/bin/python3 /Library/Frameworks/Python.framework/Versions/Current/bin/python3; do
  [ -x "$p" ] && "$p" -c 'import sys' >/dev/null 2>&1 && { PY="$p"; break; }
done
if [ -z "$PY" ] && /usr/bin/xcode-select -p >/dev/null 2>&1 && /usr/bin/python3 -c 'import sys' >/dev/null 2>&1; then PY=/usr/bin/python3; fi
if [ -z "$PY" ]; then
  /usr/bin/xcode-select --install >/dev/null 2>&1
  say "Onesie needs Apple's free developer tools (they include Python).\n\nA window is asking to install them: click Install and wait for it to finish. Then open Onesie from your Applications folder and it will finish setting up." " with icon caution"
  exit 2
fi

# 2. Copy Onesie where background programs may read it (your data stays)
mkdir -p "$DEST" "$HOME/Library/LaunchAgents" "$HOME/Library/Logs"
for f in "$SRC"/*; do
  n="$(basename "$f")"
  case "$n" in xp-*.json) [ -e "$DEST/$n" ] || cp -f "$f" "$DEST/";; *) cp -f "$f" "$DEST/$n";; esac
done

# 3. Start at login, keep running
launchctl bootout "gui/$(id -u)" "$PLIST" >/dev/null 2>&1
sleep 1
"$PY" - "$PLIST" "$PY" "$DEST" "$LOG" "$LABEL" <<'PYEOF'
import plistlib, sys
plist, py, dest, log, label = sys.argv[1:6]
with open(plist, "wb") as f:
    plistlib.dump({"Label": label, "ProgramArguments": [py, dest + "/server.py", "--lan", "--no-open"],
                   "WorkingDirectory": dest, "RunAtLoad": True, "KeepAlive": True, "ProcessType": "Interactive",
                   "StandardOutPath": log, "StandardErrorPath": log,
                   "EnvironmentVariables": {"PATH": "/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"}}, f)
PYEOF
launchctl bootstrap "gui/$(id -u)" "$PLIST" >/dev/null 2>&1 || launchctl load -w "$PLIST" >/dev/null 2>&1
for i in $(seq 1 24); do ping_ok && break; sleep 0.5; done
if ! ping_ok; then        # couldn't register it (unusual): run it now anyway; it registers at next login
  (cd "$DEST" && nohup "$PY" server.py --lan --no-open >>"$LOG" 2>&1 &)
  for i in $(seq 1 24); do ping_ok && break; sleep 0.5; done
fi

# 4. The old copy from the Terminal installer isn't needed any more (the new app is in Applications)
# older copies in your own Applications folder (PanGaze was the old name)
[ -d "/Applications/Onesie.app" ] && rm -rf "$HOME/Applications/PanGaze.app" "$HOME/Applications/Onesie.app"

if ! ping_ok; then
  say "Onesie didn't start. The log may say why:\n$LOG" " with icon caution"
  exit 1
fi
if [ "$1" = "--open" ] && [ -z "$QUIET" ]; then
  APPB="$(cd "$(dirname "$0")/../.." && pwd)"     # the Onesie.app this came from
  if [ -x "$APPB/Contents/MacOS/Onesie" ] && [ -f "$APPB/Contents/Resources/window.js" ]; then open "$APPB"
  elif open -Ra Firefox >/dev/null 2>&1; then open -a Firefox "$URL"; else open "$URL"; fi
fi
exit 0
