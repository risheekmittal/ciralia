#!/bin/zsh
# Dry run of the stage flow through the same requests the phone and the Chrome extension send.
source ~/.ciralia/config
B=https://ciralia.com; H=(-H "Authorization: Bearer $CIRALIA_TOKEN" -H 'Content-Type: application/json')
SID="dryrun-$(date +%s)"
say() {  # $1 = what the wearer says
  print -r -- "\n🗣  $1"
  local body; body=$(python3 -c 'import json,sys; print(json.dumps({"type":"voice","text":sys.argv[1],"user_said":sys.argv[1],"session_id":sys.argv[2],"device":"dryrun"}))' "$1" "$SID")
  curl -sS --max-time 120 -X POST "$B/api/ciralia" "${H[@]}" -d "$body" \
    | python3 -c 'import json,sys; d=json.load(sys.stdin); print("   intent:", (d.get("plan") or {}).get("intent") or [a.get("intent") for a in d.get("actions") or []], "| confirm:", d.get("confirm_with")); print("   ciralia:", d.get("speak"))'
}
events() {
  curl -sS "$B/api/stage/state?since=${1:-0}" "${H[@]}" | python3 -c '
import json,sys
d=json.load(sys.stdin)
for e in d["events"][-4:]: print("   · " + e["step"] + ": " + e["text"])
for p in d["patches"][-1:]: print("   patch " + p["id"] + ": " + p["status"] + " · " + p["label"] + " · PR " + str(p.get("pr_number")))'
}
livecss() { curl -sS "$B/api/patch.js?css=1&site=switchwithai&t=$(date +%s)" | head -c 300; print; }

print "── reset"; curl -sS -X POST "$B/api/stage/reset" "${H[@]}"; print
print "── pointer: the homepage heading (as the extension sends it)"
curl -sS -X POST "$B/api/context" "${H[@]}" -d '{"source":"browser","url":"https://www.switchwithai.com/","title":"SwitchWithAI","pointer":{"selector":"h1.font-serif","tag":"h1","text":"SwitchWithAI · ATS resume tailoring Your resume. Still yours. Just better.","outer_html":"<h1 class=\"font-serif text-display-xl font-normal text-ink\"><span class=\"eyebrow\">SwitchWithAI · ATS resume tailoring</span><span>Your resume.</span><span>Still yours.</span><span><span class=\"italic text-accent-deep\">Just better.</span></span></h1>"}}'; print

say "I don't like the font on this heading. Check competitors and find me a better one."
events
say "doosra wala"
events
if [[ "$1" == "veto" ]]; then
  # The video's veto beat: cancel the preview, re-pick from the same options, a bare yes is refused.
  say "ruko"
  events
  print "── preview after ruko (should be none):"
  curl -sS "$B/api/stage/state" "${H[@]}" | python3 -c 'import json,sys; d=json.load(sys.stdin); print("   previews:", [p["id"] for p in d["patches"] if p["status"]=="preview"] or "none")'
  say "doosra wala"
  events
  say "haan"
  events
fi
print "── public CSS before deploy (should be empty):"; livecss
say "deploy kar do"
events
print "── public CSS after deploy (should have the change):"; livecss
sleep 5
say "rehne do, mujhe pasand nahi aaya"
events
print "── public CSS after rollback (should be empty):"; livecss
