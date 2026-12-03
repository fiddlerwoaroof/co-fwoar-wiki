# The wiki's app

The wiki read natively on the Mac and on iOS: MoldableKit (`libs/moldable-native`), the
framework's SwiftUI port, plus what the wiki adds. The wiki's server draws each pane tree
(its capabilities — a page's text, the graph — stay on the server); the app draws it.

| Part | What it is |
|---|---|
| `WikiKit` | `WikiReader`: a session over a wiki's server. A page is the `page` UI in the state `{page: ref}`; `show-page` and `show-home` are its effects; every link goes through the shell's route table (`ui/shell.edn`) by the core; the pages read are a history. It draws the wiki's own Markdown nodes (a wiki link, a note's mark). `TokenStore` keeps a server's token in the Keychain. |
| `wiki-app` | the Mac app: `WIKI_SERVER` (default `http://127.0.0.1:8788`), `WIKI_TOKEN` |
| `Apps/Wiki.swiftpm` | the iOS app (an app package, which Xcode builds): a wiki's address and its token, then its pages |

```sh
./swift.sh build
./swift.sh test                    # over the fixtures: no server needed
WIKI_SERVER=http://127.0.0.1:8788 ./swift.sh run wiki-app
(cd Apps/Wiki.swiftpm && ../../swift.sh xcodebuild -scheme Wiki -destination 'generic/platform=iOS Simulator' build)
```

`swift.sh` runs Xcode's toolchain with none of the shell's environment (a nix shell's SDK
and flags break it).

The tests' fixtures are the `page` UI's pane trees for two example pages the program ships,
drawn on the JVM; write them again when the page's pane changes:

```sh
for p in example-concept example-author; do
  bin/wiki ui page --panes --state "{\"page\":\"$p\"}" > libs/wiki/apple/Tests/WikiKitTests/Fixtures/page-$p.json
done
```

The iOS app's bundle identifier (`com.example.Wiki`) is a placeholder: set your own, and
your team, to sign it.

Not yet: reading a wiki offline (a wiki document drawn on the device needs the wiki's
components and its pages' texts in the core) and the transport over Iroh — the server's
side is built (`wiki serve --iroh`, `wiki pair`; see the wiki's page moldable-native).
