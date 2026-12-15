#!/usr/bin/env bash
# Todo contract tests against a throwaway state dir on port 8789. Needs jq and python3.
set -u
export READER_STATE=$(mktemp -d) READER_PORT=8789 READER_NO_ADB=1
R="${READER_BIN:-$(cd "$(dirname "$0")/../skill" && pwd)/bin/reader}"
U=http://127.0.0.1:8789
unset TMUX_PANE READER_PANE
export REX_BLOCK=block:test-fake
printf '#!/bin/sh\nprintf "%%s|%%s\\n" "$1" "$2" >> "%s/delivered.log"\n' "$READER_STATE" > "$READER_STATE/deliver.sh"
chmod +x "$READER_STATE/deliver.sh"
export READER_DELIVER="$READER_STATE/deliver.sh" READER_DELIVER_CHECK=true READER_TODO_PANE=block:test-fake-default
export READER_TODO_READ="sh -c 'sleep 0.2; echo \"  Buy milk  \"'"
$R serve >/dev/null
trap '$R stop >/dev/null' EXIT
T=$(cat $READER_STATE/token)
H=(-H "X-Reader-Token: $T" -H "Content-Type: application/json")
L() { curl -s --unix-socket "$READER_STATE/hub.sock" -H "Content-Type: application/json" "$@"; }
PNG=$(python3 -c 'import base64,zlib,struct
def c(t,d): return struct.pack(">I",len(d))+t+d+struct.pack(">I",zlib.crc32(t+d)&0xffffffff)
raw=b"".join(b"\0"+b"\xff"*3*8 for _ in range(4))
print(base64.b64encode(b"\x89PNG\r\n\x1a\n"+c(b"IHDR",struct.pack(">IIBBBBB",8,4,8,2,0,0,0))+c(b"IDAT",zlib.compress(raw))+c(b"IEND",b"")).decode())')

echo "--- tablet cannot use owner-only todo routes"
curl -s -o /dev/null -w "POST /todos/add over TCP: %{http_code}\n" "${H[@]}" -X POST -d '{"text":"x"}' $U/todos/add
curl -s -o /dev/null -w "GET /todos/local over TCP: %{http_code}\n" "${H[@]}" $U/todos/local
curl -s -o /dev/null -w "GET /todos without token: %{http_code}\n" $U/todos

echo "--- handwritten item from the tablet is read"
jq -n --arg p "$PNG" '{id:"i1",page:"today",created:1000,updated:1000,ink_rev:1,png_b64:$p,author:"claude"}' | curl -s "${H[@]}" -X POST --data-binary @- $U/todos/upsert; echo
for i in $(seq 1 30); do curl -s "${H[@]}" $U/todos | jq -e '.todos[] | select(.id=="i1" and .text != null)' >/dev/null && break; sleep 0.2; done
curl -s "${H[@]}" $U/todos | jq -c '.todos[] | {n, text, author, status, has_ink}'

echo "--- same ink rev again is not re-read; bad ids and pages refused"
jq -n --arg p "$PNG" '{id:"i1",page:"today",updated:1000,ink_rev:1,png_b64:$p}' | curl -s "${H[@]}" -X POST --data-binary @- $U/todos/upsert >/dev/null
ls $READER_STATE/files/todo | wc -l | tr -d ' ' | sed 's/^/ink files: /'
curl -s -o /dev/null -w "bad id: %{http_code}\n" "${H[@]}" -X POST -d '{"id":"../x","page":"today"}' $U/todos/upsert
curl -s -o /dev/null -w "bad page: %{http_code}\n" "${H[@]}" -X POST -d '{"id":"i9","page":"../etc"}' $U/todos/upsert

echo "--- Claude adds from a session; pane recorded"
$R todo add "Renew passport" --page later --due 2026-12-31
$R todo add "bad" --due tomorrow 2>&1 | tail -1
$R todo show T2 | jq -c '{n, text, author, page, due, pane}'

echo "--- offline edits: older tablet edit loses to a newer Claude move"
$R todo move 1 someday
curl -s "${H[@]}" -X POST -d '{"id":"i1","page":"later","updated":2000}' $U/todos/upsert >/dev/null
$R todo show 1 | jq -c '{page}'
curl -s "${H[@]}" -X POST -d "{\"id\":\"i1\",\"page\":\"today\",\"done\":true,\"updated\":$(( $(date +%s) * 1000 + 5000 ))}" $U/todos/upsert >/dev/null
$R todo show 1 | jq -c '{page, done, done_by}'

echo "--- brain-dump page title"
curl -s "${H[@]}" -X POST -d '{"id":"i3","page":"p123","page_title":"Dump 15 Dec","created":3000,"updated":3000}' $U/todos/upsert >/dev/null
curl -s "${H[@]}" $U/todos | jq -c '.pages'

echo "--- handoff delivers a quoted prompt to the item pane"
curl -s "${H[@]}" -X POST -d '{"id":"i1","op":"h1"}' $U/todos/handoff; echo
curl -s "${H[@]}" -X POST -d '{"id":"i1","op":"h1"}' $U/todos/handoff; echo " (same op again)"
ID2=$($R todo show 2 | jq -r .id)
curl -s "${H[@]}" -X POST -d "{\"id\":\"$ID2\",\"op\":\"h3\"}" $U/todos/handoff >/dev/null
for i in $(seq 1 20); do [ "$(grep -c "^block:" $READER_STATE/delivered.log 2>/dev/null)" = 2 ] && break; sleep 0.2; done
sed "s#$READER_STATE#\$STATE#" $READER_STATE/delivered.log
$R todo show 2 | jq -c '{status}'

echo "--- events carry todos"
curl -s "${H[@]}" "$U/events?since=0" | jq -c '[.events[] | select(.type=="todo") | .todo.n] | unique'

echo "--- CLI list"
$R todo ls

echo "--- notes page and Claude's notes"
curl -s -o /dev/null -w "POST /todos/note over TCP: %{http_code}\n" "${H[@]}" -X POST -d '{"ref":"1","text":"x"}' $U/todos/note
$R todo note 1 "Corner shop shuts at 6"
jq -n --arg p "$PNG" '{id:"i1",notes_rev:2,png_b64:$p}' | curl -s "${H[@]}" -X POST --data-binary @- $U/todos/notes; echo
jq -n --arg p "$PNG" '{id:"i1",notes_rev:1,png_b64:$p}' | curl -s "${H[@]}" -X POST --data-binary @- $U/todos/notes >/dev/null
$R todo show 1 | jq -c '{notes_rev, notes: [.notes[].text], notes_ink: (.notes_ink | split("/") | last)}'
curl -s "${H[@]}" $U/todos | jq -c '.todos[] | select(.id=="i1") | {has_notes_ink, notes_ink}'
: > $READER_STATE/delivered.log
curl -s "${H[@]}" -X POST -d '{"id":"i1","op":"h9"}' $U/todos/handoff >/dev/null
for i in $(seq 1 20); do [ -s $READER_STATE/delivered.log ] && break; sleep 0.2; done
sed "s#$READER_STATE#\$STATE#" $READER_STATE/delivered.log

echo "--- category colours"
$R todo color 2 blue
$R todo color 2 pink 2>&1 | tail -1
curl -s "${H[@]}" -X POST -d "{\"id\":\"i3\",\"page\":\"p123\",\"color\":\"teal\",\"updated\":$(( $(date +%s) * 1000 + 6000 ))}" $U/todos/upsert >/dev/null
curl -s -o /dev/null -w "tablet bad colour: %{http_code}\n" "${H[@]}" -X POST -d '{"id":"i3","page":"p123","color":"red"}' $U/todos/upsert
curl -s "${H[@]}" $U/todos | jq -c '[.todos[] | {n, color}]'
$R todo ls | grep -E "T2|T3"

echo "--- delete then undo from the tablet"
NOW=$(( $(date +%s) * 1000 + 7000 ))
curl -s "${H[@]}" -X POST -d "{\"id\":\"i3\",\"page\":\"p123\",\"deleted\":true,\"updated\":$NOW}" $U/todos/upsert >/dev/null
curl -s "${H[@]}" $U/todos | jq -c '[.todos[].n]'
curl -s "${H[@]}" -X POST -d "{\"id\":\"i3\",\"page\":\"p123\",\"deleted\":false,\"updated\":$(( NOW + 1 ))}" $U/todos/upsert >/dev/null
curl -s "${H[@]}" $U/todos | jq -c '[.todos[].n]'

echo "--- markdown detail"
printf '## What\nA thing.\n\n- why: it blocks Y\n- next: do Z\n' | $R todo add "Detailed item" --page someday --detail -
$R todo add "No detail" --page someday 2>&1 | tail -1 | cut -c1-60
printf '# Replaced\n' > $READER_STATE/d.md
$R todo detail 5 --file $READER_STATE/d.md
$R todo show 4 | jq -c '{n, detail, has: (.detail_at > 0)}'
$R todo show 5 | jq -c '{n, detail}'
curl -s "${H[@]}" -X POST -d '{"ref":"4","detail":"tablet tries"}' $U/todos/set >/dev/null
$R todo show 4 | jq -r '.detail' | head -1
$R todo detail 5 2>&1 | tail -1

echo "--- subtasks"
$R todo sub 2 "Find the old passport"
curl -s "${H[@]}" -X POST -d '{"id":"s1","parent":"i1","page":"today","created":9000,"updated":9000}' $U/todos/upsert >/dev/null
$R todo show 7 | jq -c '{n, parent, page}'
curl -s "${H[@]}" $U/todos | jq -c '[.todos[] | select(.parent != null) | {n, parent}]'
$R todo ls | grep -A1 "Renew passport"
