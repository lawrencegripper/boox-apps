#!/usr/bin/env bash
# iroh path: unpaired peers dropped, paired 200, owner-only paths 403 over iroh, revoke. Usage: scripts/iroh-test.sh [reader-binary]
set -u
unset HERDR_ENV HERDR_PANE_ID TMUX_PANE REX_BLOCK
export READER_PANE=test-fake READER_DELIVER=false
B="${1:-$(cd "$(dirname "$0")/.." && pwd)/skill/bin/reader}"
export READER_STATE=$(mktemp -d) READER_PORT=8788 READER_NO_ADB=1
$B serve >/dev/null
for i in $(seq 1 30); do [ -f $READER_STATE/hub-addr.json ] && break; perl -e "select(undef,undef,undef,0.5)"; done; echo "hub addr: $($B id --addr | cut -c1-40)... relay $(jq -r .relay $READER_STATE/hub-addr.json)"
HUB=$($B id); echo "hub id ${HUB:0:16}..."
K=$READER_STATE/client.key
CID=$($B debug-call $K --id); echo "client id ${CID:0:16}..."
T=$(cat $READER_STATE/token)
echo "--- not paired"
$B debug-call $K $HUB GET /docs
echo "--- pairing over TCP with the tablet token is refused"
curl -s -o /dev/null -w "%{http_code}\n" -H "X-Reader-Token: $T" -H "Content-Type: application/json" -d "{\"name\":\"test-tablet\",\"id\":\"$CID\"}" http://127.0.0.1:8788/devices
echo "--- pair via the owner's socket"
curl -s --unix-socket $READER_STATE/hub.sock -H "Content-Type: application/json" -d "{\"name\":\"test-tablet\",\"id\":\"$CID\"}" http://localhost/devices; echo
$B devices
echo "--- paired"
$B debug-call $K $HUB GET /docs
$B debug-call $K $HUB GET /docs --token wrong
$B debug-call $K $HUB GET /devices
$B debug-call $K $HUB POST /reply '{"thread":"1","text":"x"}'
$B debug-call $K $HUB POST /doc '{"src":"/tmp/x.md","md":"x","pane":"block:evil"}'
$B debug-call $K $HUB GET "/hello?nonce=00112233445566778899aabbccddeeff"
mkdir -p $READER_STATE/2026-01-01-x; printf '# X\n\nhi\n' > $READER_STATE/2026-01-01-x/a.md
$B open $READER_STATE/2026-01-01-x/a.md >/dev/null
$B debug-call $K $HUB POST /messages '{"doc":"x-a","thread":"t1","id":"m1","author":"me","kind":"text","text":"over iroh","page":0}'
$B devices
echo "--- revoke"
$B revoke test-tablet
[ "$(cat $READER_STATE/token)" != "$T" ] && echo "token rotated"
$B debug-call $K $HUB GET /docs --token "$(cat $READER_STATE/token)"
$B devices
echo "--- iroh spans"; $B logs --grep '"transport":"iroh"' | tail -6
$B stop >/dev/null
