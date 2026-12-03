#!/usr/bin/env bash
# Run SwiftPM with Xcode's toolchain and nothing else of the shell's environment —
# a development shell (nix) sets an SDK and compiler flags Xcode's Swift cannot use.
#
#   ./swift.sh build | test | run wiki-app
#   ./swift.sh xcodebuild …         (Xcode's build tool, as clean: the iOS builds)
#
# DEVELOPER_DIR may name another Xcode.
set -euo pipefail
# xcodebuild works on the package in the directory it is run from; swift on this one
[ "${1:-}" = xcodebuild ] || cd "$(dirname "$0")"
dev="${DEVELOPER_DIR:-/Applications/Xcode.app/Contents/Developer}"
case "$dev" in /nix/*) dev=/Applications/Xcode.app/Contents/Developer ;; esac
exec env -i HOME="$HOME" USER="${USER:-}" TMPDIR="${TMPDIR:-$(getconf DARWIN_USER_TEMP_DIR)}" PATH=/usr/bin:/bin:/usr/sbin:/sbin \
  DEVELOPER_DIR="$dev" ${WIKI_SERVER:+WIKI_SERVER="$WIKI_SERVER"} ${WIKI_TOKEN:+WIKI_TOKEN="$WIKI_TOKEN"} \
  ${MOLDABLE_SNAPSHOTS:+MOLDABLE_SNAPSHOTS="$MOLDABLE_SNAPSHOTS"} \
  $( [ "${1:-}" = xcodebuild ] && echo /usr/bin/xcrun || echo /usr/bin/swift ) "$@"
