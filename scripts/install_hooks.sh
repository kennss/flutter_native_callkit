#!/usr/bin/env bash
#
# @file        install_hooks.sh
# @description Installs the repository's git hooks: commit-msg (no attribution trailers) and
#              pre-commit (scripts/check_conventions.sh).
# @author      Kennt Kim
# @company     Calida Lab
# @created     2026-12-18
# @lastUpdated 2026-12-18
#
# @functions
#  - (main): link the hooks into .git/hooks
#
set -eu
cd "$(dirname "$0")/.."
ln -sf ../../scripts/commit-msg.sh .git/hooks/commit-msg
printf '#!/usr/bin/env bash\nexec scripts/check_conventions.sh\n' > .git/hooks/pre-commit
chmod +x .git/hooks/pre-commit scripts/commit-msg.sh scripts/check_conventions.sh
echo "hooks installed"
