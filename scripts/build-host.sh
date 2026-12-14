#!/usr/bin/env bash
# Prepare a Linux build host over ssh and record it in .build-host. Usage: scripts/build-host.sh user@host
set -euo pipefail
cd "$(dirname "$0")/.."
host=${1:?usage: scripts/build-host.sh user@host}
ssh "$host" 'bash -s' < scripts/remote-setup.sh
echo "$host" > .build-host
echo "build host ready: $host"
