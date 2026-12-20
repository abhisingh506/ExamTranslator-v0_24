#!/bin/bash
# OPTIONAL — words the small speech model mis-heard in the driving-theory test audio (sessions #63 / #64).
# Adds them to Admin -> Glossary, so the phone corrects them before translation. Run once on the server:
#     bash /opt/exam-api/deploy/glossary-driving-test.sh
# The right-hand side is what the audio most probably said — check the list before using it in an exam, and
# delete an entry in Admin -> Glossary if it is wrong for your papers. (A bigger speech model,
# vosk-model-en-us-0.22-lgraph, needs fewer of these.)
API=${API:-http://127.0.0.1:8080/api}
add() { curl -s -X POST "$API/admin/glossary" -H 'Content-Type: application/json' \
          -d "{\"english\":\"$1\",\"heard\":\"$2\"}" | head -c 120; echo; }
add "road signs"            "woot signs, what signs"
add "lane change"           "lean change"
add "hand signal"           "hans signal"
add "mirrors only"          "meters only"
add "head check"            "head chick"
add "driving straight"      "driving street"
add "only parking"          "only barking"
add "wear seat belt"        "we're seat belt"
add "drive with instructor" "dr with instructor"
add "drive under the influence" "dr on the influence"
add "faster"                "foster"
add "mobile phone"          "will by phone, more by phone"
add "theory knowledge"      "trd knowledge"
add "patience and practice" "patients and practice, patients at in practice"
add "lessons one and two"   "listens one and two, lessons one and to"
add "warning only"          "wanting only"
add "instructor approval only" "instructor approval lonely"
add "if instructor approves" "have instructed approves"
add "allowed if"            "allowed have"
add "test fee"              "test v"
add "only if failed"        "only field"
add "and rear"              "andrea"
add "engine load"           "engine lord"
add "looking straight only" "looking street only"
add "drive faster"          "dr foster"
