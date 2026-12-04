#!/bin/zsh
# ciralia-stage-agent — runs the Mac side of the Ciralia demo stage.
#
# Pulls named commands from the Ciralia Worker (/api/stage/desktop/next) and runs ONLY these:
#   layout_split    phone mirror (scrcpy) · session feed · the website, tiled left to right
#   open_fullscreen a Ciralia page (the compare screen) filling the display
#   back_to_split   close the compare screen, bring the three panes back
# Nothing else is executable from the network: an unknown command is logged and skipped.
# Outbound only — no port is opened on this Mac. It remembers what it has run, so a command
# never runs twice and pulling writes nothing to the Worker's store.
#
# Config: ~/.ciralia/config  (CIRALIA_TOKEN=..., optional CIRALIA_BASE=https://ciralia.com)
# Run:    ./ciralia-stage-agent.sh      (Ctrl-C to stop)
set -u
CONFIG="${HOME}/.ciralia/config"
LAST="${HOME}/.ciralia/stage-last-cmd"
[[ -f "$CONFIG" ]] || { echo "Missing $CONFIG — see README.md"; exit 1; }
source "$CONFIG"
: "${CIRALIA_TOKEN:?set CIRALIA_TOKEN in $CONFIG}"
: "${CIRALIA_BASE:=https://ciralia.com}"
CHROME="Google Chrome"

log() { print -r -- "$(date +%H:%M:%S) $*"; }

screen_size() {   # → "W H" of the main display (points)
  osascript -e 'tell application "Finder" to get bounds of window of desktop' | awk -F', ' '{print $3, $4}'
}

ensure_scrcpy() {
  if ! pgrep -x scrcpy >/dev/null; then
    if ! adb get-state >/dev/null 2>&1; then log "phone not connected over adb — skipping mirror"; return 1; fi
    # Phone audio comes to the Mac too, so Ciralia's voice can reach the call when routed to media.
    scrcpy --window-title "Phone" --stay-awake --no-control >/dev/null 2>&1 &
    sleep 3
  fi
}

# Open a Chrome window: app mode (no address bar, so no token on screen) or a normal tab window.
chrome_window() {   # $1 = url, $2 = app|tab
  if [[ "$2" == "app" ]]; then
    open -na "$CHROME" --args --app="$1"
  else
    osascript -e "tell application \"$CHROME\" to make new window" \
              -e "tell application \"$CHROME\" to set URL of active tab of front window to \"$1\""
  fi
  sleep 1.5
}

# Place the frontmost window of a process whose title contains $2.
place() {   # $1 = process, $2 = title fragment, $3..$6 = x y w h
  osascript <<EOF >/dev/null 2>&1
tell application "System Events" to tell process "$1"
  repeat with w in windows
    if name of w contains "$2" then
      set position of w to {$3, $4}
      set size of w to {$5, $6}
      perform action "AXRaise" of w
      exit repeat
    end if
  end repeat
end tell
EOF
}

layout_split() {   # $1 = site url
  read W H <<< "$(screen_size)"
  local top=25 h=$((H - top))
  local pw=$((W * 22 / 100)) fw=$((W * 28 / 100)) sw=$((W - pw - fw))
  ensure_scrcpy && place scrcpy "Phone" 0 $top $pw $h
  chrome_window "${CIRALIA_BASE}/api/stage/feed?token=${CIRALIA_TOKEN}" app
  place "$CHROME" "Ciralia · session" $pw $top $fw $h
  chrome_window "$1" tab
  place "$CHROME" "SwitchWithAI" $((pw + fw)) $top $sw $h
  log "split: phone | feed | site"
}

open_fullscreen() {   # $1 = path on the Worker
  read W H <<< "$(screen_size)"
  chrome_window "${CIRALIA_BASE}$1?token=${CIRALIA_TOKEN}" app
  place "$CHROME" "Ciralia · compare" 0 25 $W $((H - 25))
  log "fullscreen: $1"
}

back_to_split() {
  osascript -e "tell application \"$CHROME\" to close (every window whose name contains \"Ciralia · compare\")" >/dev/null 2>&1
  read W H <<< "$(screen_size)"
  local top=25 h=$((H - top)) pw=$((W * 22 / 100)) fw=$((W * 28 / 100))
  place scrcpy "Phone" 0 $top $pw $h
  place "$CHROME" "Ciralia · session" $pw $top $fw $h
  place "$CHROME" "SwitchWithAI" $((pw + fw)) $top $((W - pw - fw)) $h
  log "back to split"
}

mkdir -p "${HOME}/.ciralia"
last="$(cat "$LAST" 2>/dev/null)"
if [[ -z "$last" ]]; then
  # First run: start from now. Commands queued before this Mac was listening are history.
  last="$(curl -fsS --max-time 8 -H "Authorization: Bearer ${CIRALIA_TOKEN}" "${CIRALIA_BASE}/api/stage/desktop/next" 2>/dev/null \
          | python3 -c 'import json,sys; c=json.load(sys.stdin).get("cmds",[]); print(c[-1]["id"] if c else "")' 2>/dev/null)"
  print -r -- "$last" > "$LAST"
fi
log "stage agent up · ${CIRALIA_BASE} · after=${last:-start}"
while true; do
  resp="$(curl -fsS --max-time 8 -H "Authorization: Bearer ${CIRALIA_TOKEN}" \
          "${CIRALIA_BASE}/api/stage/desktop/next?after=${last}" 2>/dev/null)" || { sleep 2; continue; }
  # One command per line: id<TAB>cmd<TAB>arg (python3 ships with macOS command line tools).
  echo "$resp" | python3 -c '
import json,sys
for c in json.load(sys.stdin).get("cmds",[]):
    a=c.get("args") or {}
    print("\t".join([c["id"], c["cmd"], a.get("site_url") or a.get("path") or ""]))
' | while IFS=$'\t' read -r id cmd arg; do
    case "$cmd" in
      layout_split)    layout_split "$arg" ;;
      open_fullscreen) open_fullscreen "$arg" ;;
      back_to_split)   back_to_split ;;
      *)               log "skipped unknown command: $cmd" ;;
    esac
    last="$id"; print -r -- "$id" > "$LAST"
  done
  last="$(cat "$LAST" 2>/dev/null)"
  sleep 1
done
