# The wiki's app

The wiki read natively on the Mac and on iOS: MoldableKit (`libs/moldable-native`), the
framework's SwiftUI port, plus what the wiki adds. The wiki's server draws each pane tree
(its capabilities — a page's text, the graph — stay on the server); the app draws it.

| Part | What it is |
|---|---|
| `WikiKit` | `WikiReader`: a session over a wiki's server. A page is the `page` UI in the state `{page: ref}`; `show-page` and `show-home` are its effects; every link goes through the shell's route table (`ui/shell.edn`) by the core; the pages read are a history. It draws the wiki's own Markdown nodes (a wiki link, a note's mark). `TokenStore` keeps a server's token in the Keychain. |
| `wiki-app` | the Mac app: the wiki its Settings (⌘,) choose — an address, or a server's Iroh ticket or id, its token kept in the Keychain, this Mac paired there — unless `WIKI_SERVER` or an argument names one (default `http://127.0.0.1:8788`); `WIKI_TOKEN`; `--id`, `--pair CODE` |
| `Apps/Wiki.swiftpm` | the iOS app (an app package, which Xcode builds): a wiki's address and its token, or a server over Iroh paired by scanning its code; then its pages |

```sh
./swift.sh build
./swift.sh test                    # over the fixtures: no server needed
WIKI_SERVER=http://127.0.0.1:8788 ./swift.sh run wiki-app
./swift.sh bundle                  # .build/app/Wiki.app, to open from the Finder (ad hoc signed)
(cd Apps/Wiki.swiftpm && ../../swift.sh xcodebuild -scheme Wiki -destination 'generic/platform=iOS Simulator' build)
```

`swift.sh` runs Xcode's toolchain with none of the shell's environment (a nix shell's SDK
and flags break it). `bundle` builds the release binary and makes the app of it: the
binary, the resource bundles in `Contents/Resources` (where `Bundle.module` looks in an
app), an `Info.plist` (`co.fwoar.wiki`, or `$BUNDLE_ID`; macOS 27, so it is drawn in the
current design) and a signature, ad hoc unless `$SIGN_IDENTITY` names one. Opened from the
Finder the app has no environment: which wiki it reads is its Settings' (kept in the user
defaults as `server`, as the iOS app keeps it).

Layout is swift-format's and the rest swiftlint's, with the configuration here
(`.swift-format`, `.swiftlint.yml`); the wiki's repository runs both with
`scripts/swift-lint.sh`.

The tests' fixtures are the `page` UI's pane trees for two example pages the program ships,
drawn on the JVM; write them again when the page's pane changes:

```sh
for p in example-concept example-author; do
  bin/wiki ui page --panes --state "{\"page\":\"$p\"}" > libs/wiki/apple/Tests/WikiKitTests/Fixtures/page-$p.json
done
```

The iOS app's bundle identifier is `co.fwoar.moldable.Wiki` (`Apps/Wiki.swiftpm/Package.swift`).
Its team is given when it is built for a device, not written in the package:

```sh
(cd Apps/Wiki.swiftpm && ../../swift.sh xcodebuild -scheme Wiki -destination 'generic/platform=iOS' \
  -allowProvisioningUpdates DEVELOPMENT_TEAM=<team> archive -archivePath ../../.build/Wiki.xcarchive)
```

(`swift.sh` clears the environment, so the team goes on the command line.) Don't set the
team in Xcode's Signing & Capabilities: for an app package Xcode writes `Package.swift`
again, and drops the app target's dependency on WikiKit — every build then fails with
"Unable to resolve module dependency: 'WikiKit'".

Not yet: reading a wiki offline (a wiki document drawn on the device needs the wiki's
components and its pages' texts in the core).

## Over Iroh

The wiki is reached wherever its server is, with no address and no token kept on the
device (MoldableIroh, `libs/moldable-native/swift-iroh`). The operator runs
`wiki serve --iroh`, then `wiki pair`, which shows a QR code:

- **iOS:** "Scan the code from `wiki pair`" (or paste its text). The device pairs once, by
  its key (kept in the Keychain, this device only), and opens the wiki.
- **Mac:** Settings → Iroh: paste the code's text (`wiki pair --text`) and Pair; the app then
  reads that server. Or from a terminal, `./swift.sh run wiki-app --pair 'CODE'`, then
  `WIKI_SERVER=<the server's ticket or id> ./swift.sh run wiki-app`.
- **Without a code:** the app shows this device's id (`wiki-app --id`); the operator runs
  `wiki device add <id>`; the app opens the server by its id.
