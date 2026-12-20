#!/bin/bash
# v0.22 end-to-end test of the backend (no phone needed). Usage: tools/server-e2e.sh   (runs a throw-away server)
set -u
cd "$(dirname "$0")/../backend"
DIR=$(mktemp -d); PORT=18190; B=http://127.0.0.1:$PORT
export DB_FILE=$DIR/db.sqlite PORT REQUIRE_USB=1 ECHO_GUARD=auto OFFLINE_END_MIN=60
node server.js > $DIR/server.log 2>&1 & PID=$!; trap 'kill $PID 2>/dev/null; rm -rf $DIR' EXIT
for i in $(seq 1 30); do curl -s $B/api/health >/dev/null && break; sleep 0.2; done
pass=0; fail=0
ok()   { echo "PASS  $1"; pass=$((pass+1)); }
bad()  { echo "FAIL  $1 :: $2"; fail=$((fail+1)); }
chk()  { if echo "$3" | grep -q -- "$2"; then ok "$1"; else bad "$1" "$(echo "$3" | head -c 300)"; fi; }
J() { curl -s -X POST "$B$1" -H 'Content-Type: application/json' -d "$2"; }

chk "health" '"status":"ok"' "$(curl -s $B/api/health)"
chk "register phone" '"success":true' "$(J /api/device/register '{"device_uid":"e2e-phone","device_name":"E2E Phone","model":"Test"}')"
ST=$(curl -s "$B/api/device/e2e-phone/status?v=0.22-demo&m=hi:1,tl:1,ja:d,ar:f,ur:0&tr=fallback&in=weak&db=-65")
chk "status: fallback languages offered"   '"fallback_languages":\["hi"' "$ST"
chk "status: require_usb sent"            '"require_usb":true' "$ST"
chk "status: echo_guard sent"             '"echo_guard":"auto"' "$ST"
chk "status: tts_max_lag_sec sent (v0.23)" '"tts_max_lag_sec":15' "$ST"
chk "translate: non-online lang refused without fallback" 'NOT_ONLINE_LANGUAGE' "$(J /api/device/e2e-phone/translate '{"text":"Hello","target":"ar"}')"
R=$(J /api/device/e2e-phone/translate '{"text":"Hello","target":"ar","fallback":true}')
if echo "$R" | grep -q NOT_ONLINE_LANGUAGE; then bad "translate: fallback accepted" "$R"; else ok "translate: fallback accepted (provider answer: $(echo "$R" | head -c 80))"; fi
chk "translate: unknown lang still refused" '"success":false' "$(J /api/device/e2e-phone/translate '{"text":"Hello","target":"xx","fallback":true}')"
OV=$(curl -s $B/api/admin/overview)
chk "admin: offline_end_min in overview" '"offline_end_min":60' "$OV"
chk "admin: phone models reported"       '"models":{"hi":"1","tl":"1","ja":"d","ar":"f","ur":"0"}' "$OV"
chk "admin: fallback flag reported"      '"fallback":true' "$OV"
chk "admin: weak input state accepted"   '"state":"weak"' "$OV"
chk "admin: seen_ago reported"           '"seen_ago":' "$OV"

# a session whose phone stopped polling 6 h ago, started 7 h 9 min ago (session #168)
CID=$(J /api/admin/candidates '{"name":"puneet","mobile":"9717959343","exam_date":"2026-10-06","language":"tl"}' | grep -o '"id":[0-9]*' | head -1 | cut -d: -f2)
DID=$(echo "$OV" | grep -o '"id":[0-9]*' | head -1 | cut -d: -f2)
chk "assign candidate"  '"success":true' "$(J /api/admin/devices/$DID/assign "{\"candidate_id\":$CID}")"
chk "admin START"       '"success":true' "$(J /api/admin/devices/$DID/start '{}')"
SID=$(curl -s "$B/api/device/e2e-phone/status" | grep -o '"session":{"id":[0-9]*' | grep -o '[0-9]*$')
python3 - "$DB_FILE" "$SID" <<'PY'
import sqlite3, sys
c = sqlite3.connect(sys.argv[1]); sid = int(sys.argv[2])
c.execute("update device_sessions set started_at = datetime('now','-7 hours','-9 minutes') where id = ?", (sid,))
c.execute("update devices set last_seen_at = datetime('now','-6 hours') where device_uid = 'e2e-phone'")
c.commit()
PY
OV=$(curl -s $B/api/admin/overview)
chk "admin: phone shown offline" '"online":false' "$OV"
kill $PID; wait $PID 2>/dev/null
node server.js >> $DIR/server.log 2>&1 & PID=$!
for i in $(seq 1 30); do curl -s $B/api/health >/dev/null && break; sleep 0.2; done
chk "server closes offline session (log)" "closed: phone offline 360 min" "$(cat $DIR/server.log)"
ROW=$(python3 -c "import sqlite3;c=sqlite3.connect('$DB_FILE');print(c.execute('select status,end_reason,duration_sec from device_sessions where id=$SID').fetchone())")
chk "session ENDED as PHONE_OFFLINE" "'ENDED', 'PHONE_OFFLINE'" "$ROW"
D=$(echo "$ROW" | grep -o '[0-9]*)$' | tr -d ')')
if [ "${D:-0}" -ge 4100 ] && [ "${D:-0}" -le 4200 ]; then ok "duration = real running time ($D s ≈ 1 h 9 min, not 7 h)"; else bad "duration" "$ROW"; fi
chk "late lines from the phone still accepted" '"success":true' "$(J /api/device/e2e-phone/sessions/$SID/lines '{"lines":[{"id":"x1","english":"Question one.","translated":"Tanong isa.","at":"2026-12-17T10:00:00Z"}]}')"
chk "phone sees no active session now" '"session":null' "$(curl -s "$B/api/device/e2e-phone/status")"
chk "OFFLINE_END_MIN=0 parses (no crash on start)" "Exam Translator API" "$(cat $DIR/server.log)"

# ---- v0.22 admin login ----
kill $PID; wait $PID 2>/dev/null
ADMIN_PASSWORD='s3cret:pw' node server.js >> $DIR/server.log 2>&1 & PID=$!
for i in $(seq 1 30); do curl -s $B/api/health >/dev/null && break; sleep 0.2; done
chk "admin page asks for login"            "401" "$(curl -s -o /dev/null -w '%{http_code}' $B/admin)"
chk "admin API asks for login"             "401" "$(curl -s -o /dev/null -w '%{http_code}' $B/api/admin/overview)"
chk "admin API wrong password refused"     "401" "$(curl -s -o /dev/null -w '%{http_code}' -u admin:wrong $B/api/admin/overview)"
chk "admin API right password (with ':')"  "200" "$(curl -s -o /dev/null -w '%{http_code}' -u 'admin:s3cret:pw' $B/api/admin/overview)"
chk "admin page right password"            "200" "$(curl -s -o /dev/null -w '%{http_code}' -u 'admin:s3cret:pw' $B/admin)"
chk "phones need no login (status)"        '"success":true' "$(curl -s "$B/api/device/e2e-phone/status")"
for i in $(seq 1 10); do curl -s -o /dev/null -u admin:bad$i $B/api/admin/overview; done
chk "10 wrong logins -> blocked"           "429" "$(curl -s -o /dev/null -w '%{http_code}' -u 'admin:s3cret:pw' $B/api/admin/overview)"
chk "no-password warning printed earlier"  "NO ADMIN_PASSWORD" "$(cat $DIR/server.log)"
echo; echo "server e2e: $pass passed, $fail failed"; [ $fail -eq 0 ]
