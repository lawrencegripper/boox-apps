#!/usr/bin/env bash
# Export the current tree (tracked + untracked, minus git-ignored) into a new repo with one commit.
# usage: scripts/publish-fresh.sh <target-dir> [remote-url]
set -euo pipefail
cd "$(dirname "$0")/.."
target=${1:?usage: publish-fresh.sh <target-dir> [remote-url]}
remote=${2:-}

[[ -e $target ]] && { echo "$target already exists" >&2; exit 1; }
mkdir -p "$target"

git ls-files -z --cached --others --exclude-standard \
  | while IFS= read -r -d '' f; do [[ -e $f ]] && printf '%s\0' "$f"; done \
  | COPYFILE_DISABLE=1 tar --no-xattrs --null -T - -cf - | tar -xf - -C "$target"

cd "$target"
git init -q -b main
git add -A
git commit -q -m "Initial public release"
[[ -n $remote ]] && git remote add origin "$remote"
echo "$target: $(git ls-files | wc -l | tr -d ' ') files in $(git rev-parse --short HEAD)"
[[ -n $remote ]] && echo "review, then: git -C $target push -u origin main"
