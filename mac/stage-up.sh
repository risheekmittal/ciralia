#!/bin/zsh
# One command to get the stage ready for a take:
#   ./stage-up.sh        start everything (agent + phone mirror, overlay card), reset the stage
#   ./stage-up.sh reset  between takes: clear the stage, check nothing is live, keep apps running
#   ./stage-up.sh down   stop the agent, overlay and phone mirror
# Needs once: Accessibility for the app running this script (System Settings → Privacy &
# Security → Accessibility), so windows can be tiled and Chrome taken out of full screen.
set -u
HERE=${0:A:h}
source ~/.ciralia/config
: "${CIRALIA_BASE:=https://ciralia.com}"
H=(-H "Authorization: Bearer ${CIRALIA_TOKEN}" -H 'Content-Type: application/json')
LOGS=${HOME}/.ciralia/stage-logs; mkdir -p $LOGS
say_ok()  { print -P "%F{green}✓%f $*"; }
say_bad() { print -P "%F{red}✗%f $*"; }

reset_stage() {
  curl -fsS -X POST "${CIRALIA_BASE}/api/stage/reset" "${H[@]}" >/dev/null && say_ok "stage reset" || say_bad "stage reset failed"
  local live; live=$(curl -fsS "${CIRALIA_BASE}/api/patch.js?site=switchwithai&css=1&t=$(date +%s)" | wc -c | tr -d ' ')
  [[ "$live" == "0" ]] && say_ok "nothing live on switchwithai.com" || say_bad "a change is LIVE on switchwithai.com ($live bytes): say \"rehne do\" or roll back first"
}

down() {
  pkill -f ciralia-stage-agent.sh; pkill -f CiraliaOverlay; pkill -x scrcpy; sleep 0.5
  say_ok "agent, overlay and phone mirror stopped"
}

case "${1:-up}" in
  reset) reset_stage; exit ;;
  down)  down; exit ;;
esac

# Accessibility: without it nothing can be tiled, so say so up front.
if ! osascript -e 'tell application "System Events" to get name of first process' >/dev/null 2>&1; then
  say_bad "no Accessibility permission for this terminal app: System Settings → Privacy & Security → Accessibility"
fi
# Chrome out of macOS full screen (a full-screen window cannot be tiled).
osascript >/dev/null 2>&1 <<'EOF'
tell application "System Events" to tell process "Google Chrome"
  repeat with w in windows
    try
      if value of attribute "AXFullScreen" of w is true then set value of attribute "AXFullScreen" of w to false
    end try
  end repeat
end tell
EOF

adb get-state >/dev/null 2>&1 && say_ok "phone connected ($(adb shell dumpsys battery | awk '/level/{print $2}')% battery)" \
  || say_bad "phone not connected over USB (adb)"

down >/dev/null 2>&1; sleep 1
[[ -x $HERE/CiraliaOverlay ]] || swiftc -O $HERE/CiraliaOverlay.swift -o $HERE/CiraliaOverlay
nohup $HERE/CiraliaOverlay > $LOGS/overlay.log 2>&1 &
nohup $HERE/ciralia-stage-agent.sh > $LOGS/agent.log 2>&1 &
sleep 2
pgrep -f CiraliaOverlay >/dev/null && say_ok "overlay card up (bottom left)" || say_bad "overlay did not start: $LOGS/overlay.log"
pgrep -f ciralia-stage-agent.sh >/dev/null && say_ok "stage agent up" || say_bad "agent did not start: $LOGS/agent.log"
reset_stage
print "\nReady. On the phone: open Ciralia, tap the mic (the card turns green), then say the first line."
