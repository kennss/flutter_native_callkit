#!/usr/bin/env bash
#
# @file        check_conventions.sh
# @description Mechanical checks of CONVENTIONS.md for every source file of the plugin, the example and
#              the tests: the header (@file matching the name, @author Kennt Kim, @company Calida Lab,
#              @created, @lastUpdated), English only (no Hangul), no stray logging (print, debugPrint,
#              NSLog, println, android.util.Log outside Diag.kt / Log.swift), no force-try / force-unwrap
#              (Swift try!, Kotlin !! in main sources), no GlobalScope, and a Docs/TO-DO/<file>.md for
#              every TODO. Exit 1 with one line per finding.
# @author      Kennt Kim
# @company     Calida Lab
# @created     2026-12-18
# @lastUpdated 2026-12-18
#
# @functions
#  - sources(): the files checked (generated files and probes excluded)
#  - fail(file, text): record a finding
#
set -u
cd "$(dirname "$0")/.."

findings=0
fail() {
  echo "$1: $2"
  findings=$((findings + 1))
}

sources() {
  find lib test android/src ios/flutter_native_callkit/Sources example/lib \
    example/ios/Runner example/ios/RunnerTests example/android/app/src scripts \
    -type f \( -name '*.dart' -o -name '*.swift' -o -name '*.kt' -o -name '*.sh' \) \
    ! -name 'GeneratedPluginRegistrant.*' ! -path '*/build/*' ! -path '*/.dart_tool/*' 2>/dev/null
}

while IFS= read -r f; do
  name=$(basename "$f")
  head=$(head -n 30 "$f")
  grep -q "@file *$name" <<<"$head" || fail "$f" "header @file missing or not $name"
  grep -q "@author *Kennt Kim" <<<"$head" || fail "$f" "header @author Kennt Kim missing"
  grep -q "@company *Calida Lab" <<<"$head" || fail "$f" "header @company Calida Lab missing"
  grep -q "@created *20[0-9][0-9]-[0-9][0-9]-[0-9][0-9]" <<<"$head" || fail "$f" "header @created missing"
  grep -q "@lastUpdated *20[0-9][0-9]-[0-9][0-9]-[0-9][0-9]" <<<"$head" || fail "$f" "header @lastUpdated missing"
  if perl -CSD -ne '$k = 1 if /[\x{AC00}-\x{D7A3}\x{1100}-\x{11FF}\x{3130}-\x{318F}]/; END { exit($k ? 0 : 1) }' "$f"; then
    fail "$f" "Korean text (code, comments and strings are English)"
  fi
  case "$f" in
    *.dart)
      case "$f" in lib/*) grep -nE '\b(print|debugPrint)\(' "$f" >/dev/null && fail "$f" "print/debugPrint in the library" ;; esac ;;
    *.swift)
      grep -nE '\b(print|NSLog|debugPrint)\(' "$f" >/dev/null && fail "$f" "print/NSLog (use Log, I-6)"
      grep -nE 'try!' "$f" >/dev/null && fail "$f" "try!" ;;
    *.kt)
      grep -nE '\bprintln\(' "$f" >/dev/null && fail "$f" "println"
      grep -nE 'GlobalScope' "$f" >/dev/null && fail "$f" "GlobalScope"
      case "$f" in
        android/src/main/*)
          [ "$name" = "Diag.kt" ] || { grep -nE '\bLog\.[a-z]\(' "$f" >/dev/null && fail "$f" "android.util.Log outside Diag.kt (I-6)"; }
          grep -nE '[A-Za-z0-9_)\]]!!' "$f" >/dev/null && fail "$f" "!! in main sources" ;;
      esac ;;
  esac
  # The marker is split so this script does not match itself.
  if grep -n 'TO''DO:' "$f" >/dev/null; then
    [ -f "Docs/TO-DO/${name%.*}.md" ] || fail "$f" "TODO without Docs/TO-DO/${name%.*}.md"
  fi
done < <(sources)

if [ "$findings" -gt 0 ]; then
  echo "check_conventions: $findings finding(s)"
  exit 1
fi
echo "check_conventions: ok"
