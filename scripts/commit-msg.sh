#!/usr/bin/env bash
#
# @file        commit-msg.sh
# @description Git commit-msg hook: rejects a Co-Authored-By trailer or any AI attribution line
#              (AGENTS.md: the owner is the sole author). Install with scripts/install_hooks.sh.
# @author      Kennt Kim
# @company     Calida Lab
# @created     2026-12-18
# @lastUpdated 2026-12-18
#
# @functions
#  - (main): grep the message file, exit 1 on a match
#
set -eu
if grep -inE '^(co-authored-by:|.*generated with \[?claude|.*🤖)' "$1" >/dev/null; then
  echo "commit-msg: no Co-Authored-By trailer or AI attribution (AGENTS.md)" >&2
  exit 1
fi
