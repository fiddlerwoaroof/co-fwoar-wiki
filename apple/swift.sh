#!/usr/bin/env bash
# Run SwiftPM with Xcode's toolchain and nothing else of the shell's environment —
# a development shell (nix) sets an SDK and compiler flags Xcode's Swift cannot use.
#
#   ./swift.sh bundle               the Mac app as a .app (.build/app/)
#   ./swift.sh build | test | run wiki-app
#   ./swift.sh xcodebuild …         (Xcode's build tool, as clean: the iOS builds)
#
# DEVELOPER_DIR may name another Xcode.
set -euo pipefail
# xcodebuild works on the package in the directory it is run from; swift on this one
[ "${1:-}" = xcodebuild ] || cd "$(dirname "$0")"
dev="${DEVELOPER_DIR:-/Applications/Xcode.app/Contents/Developer}"
case "$dev" in /nix/*) dev=/Applications/Xcode.app/Contents/Developer ;; esac
# ./swift.sh bundle -> .build/app/Wiki.app: the Mac app as a bundle to open from the
# Finder or keep in /Applications — the release build of wiki-app, its resource bundles
# in Contents/Resources (where SwiftPM's Bundle.module looks in an app), its icon
# (Resources/AppIcon.icns), an Info.plist, and
# an ad hoc signature ($SIGN_IDENTITY names a real one). $BUNDLE_ID overrides co.fwoar.wiki.
if [ "${1:-}" = bundle ]; then
  swift() { env -i HOME="$HOME" USER="${USER:-}" TMPDIR="${TMPDIR:-$(getconf DARWIN_USER_TEMP_DIR)}" \
    PATH=/usr/bin:/bin:/usr/sbin:/sbin DEVELOPER_DIR="$dev" /usr/bin/swift "$@"; }
  swift build -c release --product wiki-app
  bin="$(swift build -c release --show-bin-path)"
  app=.build/app/Wiki.app
  rm -rf "$app"
  mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
  cp "$bin/wiki-app" "$app/Contents/MacOS/wiki-app"
  # the icon, rendered from the favicon by the repository's scripts/build-icons.sh
  cp Resources/AppIcon.icns "$app/Contents/Resources/AppIcon.icns"
  for b in "$bin"/*.bundle; do
    case "$b" in *Tests.bundle) ;; *) [ -e "$b" ] && cp -R "$b" "$app/Contents/Resources/" ;; esac
  done
  version="$(git describe --always --dirty 2>/dev/null || echo 0)"
  build="$(git rev-list --count HEAD 2>/dev/null || echo 1)"
  cat > "$app/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleExecutable</key><string>wiki-app</string>
  <key>CFBundleIconFile</key><string>AppIcon</string>
  <key>CFBundleIdentifier</key><string>${BUNDLE_ID:-co.fwoar.wiki}</string>
  <key>CFBundleName</key><string>Wiki</string>
  <key>CFBundleDisplayName</key><string>Wiki</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>CFBundleShortVersionString</key><string>0.1</string>
  <key>CFBundleVersion</key><string>$build</string>
  <key>CFBundleGetInfoString</key><string>$version</string>
  <key>LSMinimumSystemVersion</key><string>27.0</string>
  <key>LSApplicationCategoryType</key><string>public.app-category.productivity</string>
  <key>NSPrincipalClass</key><string>NSApplication</string>
  <key>NSHighResolutionCapable</key><true/>
  <key>NSSupportsAutomaticTermination</key><false/>
  <key>UTExportedTypeDeclarations</key>
  <array>
    <dict>
      <key>UTTypeIdentifier</key><string>co.fwoar.moldable.presentation</string>
      <key>UTTypeDescription</key><string>Moldable presentation</string>
      <key>UTTypeConformsTo</key><array><string>public.json</string></array>
    </dict>
  </array>
</dict>
</plist>
PLIST
  codesign --force --sign "${SIGN_IDENTITY:--}" --timestamp=none "$app"
  codesign --verify --strict "$app"
  echo "$PWD/$app"
  exit 0
fi
exec env -i HOME="$HOME" USER="${USER:-}" TMPDIR="${TMPDIR:-$(getconf DARWIN_USER_TEMP_DIR)}" PATH=/usr/bin:/bin:/usr/sbin:/sbin \
  DEVELOPER_DIR="$dev" ${WIKI_SERVER:+WIKI_SERVER="$WIKI_SERVER"} ${WIKI_TOKEN:+WIKI_TOKEN="$WIKI_TOKEN"} \
  ${MOLDABLE_SNAPSHOTS:+MOLDABLE_SNAPSHOTS="$MOLDABLE_SNAPSHOTS"} \
  $( [ "${1:-}" = xcodebuild ] && echo /usr/bin/xcrun || echo /usr/bin/swift ) "$@"
