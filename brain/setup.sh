#!/usr/bin/env bash
# Fetches the planner brain at the commit named in brain/UPSTREAM, applies this repository's
# changes to it (brain/patches/*.patch, in name order) and installs it in a Python
# environment of its own (brain/.venv). Run it again after either of those changes.
#
#   brain/setup.sh                  fetch, patch, install
#   brain/setup.sh --check          only say whether brain/.venv matches UPSTREAM and the patches
#
# Needs git and Python 3.11 or newer. Nothing is installed outside brain/.
# See docs/13-brain-bridge.md.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
src="$here/.checkout"
venv="$here/.venv"
stamp="$venv/.freefall-brain"

read -r url commit < <(grep -v '^[[:space:]]*#' "$here/UPSTREAM" | grep -v '^[[:space:]]*$' | head -n 1)
if [[ ! "$commit" =~ ^[0-9a-f]{40}$ ]]; then
  echo "brain/UPSTREAM must name a full commit (40 hex digits), got '$commit'" >&2
  exit 2
fi

shopt -s nullglob
patches=("$here"/patches/*.patch)
want="$commit $(cat "${patches[@]}" /dev/null | sha256sum | cut -d' ' -f1)"

if [[ "${1:-}" == "--check" ]]; then
  if [[ -f "$stamp" && "$(cat "$stamp")" == "$want" ]]; then
    echo "brain/.venv is up to date ($commit, ${#patches[@]} patch(es))"
    exit 0
  fi
  echo "brain/.venv is missing or out of date: run brain/setup.sh" >&2
  exit 1
fi

python="${PYTHON:-python3}"
if ! "$python" -c 'import sys; sys.exit(0 if sys.version_info >= (3, 11) else 1)'; then
  echo "The brain needs Python 3.11 or newer (set PYTHON=/path/to/python3.11)" >&2
  exit 2
fi

if [[ ! -d "$src/.git" ]]; then
  git init -q "$src"
  git -C "$src" remote add origin "$url"
fi
git -C "$src" remote set-url origin "$url"
# One commit, by its full name: what arrives is what UPSTREAM says, or the fetch fails.
git -C "$src" fetch -q --depth 1 origin "$commit"
git -C "$src" checkout -q -f FETCH_HEAD
git -C "$src" clean -q -fd
got="$(git -C "$src" rev-parse HEAD)"
if [[ "$got" != "$commit" ]]; then
  echo "fetched $got, UPSTREAM says $commit" >&2
  exit 1
fi

for patch in "${patches[@]}"; do
  echo "applying $(basename "$patch")"
  git -C "$src" apply --whitespace=nowarn "$patch"
done

if [[ ! -x "$venv/bin/python" ]]; then
  "$python" -m venv "$venv"
fi
"$venv/bin/python" -m pip install -q --upgrade pip
# The brain pins every package it uses (its pyproject.toml). `websockets` is among them,
# which is all tools/brain_bridge.py needs, so this environment can run the bridge too.
"$venv/bin/python" -m pip install -q "$src"
printf '%s\n' "$want" > "$stamp"
echo "brain installed in brain/.venv ($commit, ${#patches[@]} patch(es))"
echo "start it with:  brain/.venv/bin/freefall serve --provider <vendor:model> --decider local"
