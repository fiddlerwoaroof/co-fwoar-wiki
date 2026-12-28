# The sync specification

A TLA+ specification of how a native app's offline copy of the graph is brought along from a
server that is often away, checked with TLC before the sync was built (`ticket:27c9ef87`,
part of `ticket:f3544c7d`). The operator asked whether TLA+ or Alloy suited the protocol and
chose a small TLA+ specification written first (the author's instruction). The goal behind it is
the email-like model: a local copy first, synchronized when the server is there
(the author's instruction).

It lives in `spec/sync/` at the repository's root, beside `test/`: it is about two libraries
at once — the store in `libs/wiki` and the apps in `libs/wiki-apple` and
`libs/moldable-native` — so it belongs to neither, and each stays splittable without it.

| File | What it is |
|---|---|
| `spec/sync/Sync.tla` | the copy, the server's store, and catching up: the fast path and the repair |
| `spec/sync/CatchUp.tla` | catching a copy up as it was built (`ticket:6a22da5d`): a copy named by its root, the server's recent trees, the walk |
| `spec/sync/SyncWrites.tla` | writes queued on a device while offline — a design not yet chosen |
| `spec/sync/*.cfg` | the models TLC checks: the design, and variants broken on purpose |
| `spec/lists/Grants.tla` | a shared list's grants, their ending, and claims ([[share-edge-mirror]], "Shared lists"): a separate model, with eleven `.cfg` of its own |
| `scripts/tlc.sh` | checks every model |

## Running it

`scripts/tlc.sh` checks every `spec/**/*.cfg` and exits 1 if any model does otherwise than
its first line says: `\* expect: ok`; `\* expect: violation of invariant NoMix` (TLC must
report exactly that invariant violated); or `\* expect: violation of property Converges` (TLC
must report a temporal property violated, and that must be the one property the model
checks, since TLC does not say which). So a variant broken on purpose passes exactly when
TLC refutes it. `scripts/tlc.sh spec/sync/Sync.cfg` checks one, from any directory; `-v`
prints TLC's whole output, a counterexample's trace included. A model expected to fail is
checked with one worker, so the trace that violates an invariant is a shortest one and the
same each time; a liveness counterexample is not promised to be shortest. A model is
named `<Module>.<variant>.cfg`. TLC comes from the flake's development shell (nixpkgs'
`tlaplus`, which also has `pcal` and `tlasany`); the script runs itself under `nix develop`,
host-only. Run it after any change under `spec/`.

## What `Sync.tla` models

**What exists, as it is** ([[graph-store]], "A store per branch"):

- The served branch's store is a sequence of *marks*, each a git commit brought in under a
  *derivation* (the schema, the namespaces — made, no longer a file: the author's instruction — and
  `wiki.graph.replay/derivation-version`). A
  mark's transaction is its place in the sequence, so a number is used again after a rewind.
- A copy is named by commit, transaction and generation (the author's instruction,
  the author's instruction). The generation is the running hash over the marks; an ideal hash of a
  chain is the chain, so the model's generation is the sequence of (commit, derivation)
  pairs up to the mark.
- `copy-standing` is written clause for clause: *same*, when the name is the head's;
  *behind*, when it is the name of an earlier mark of this history; *refetch* otherwise, with
  its reason (`derived otherwise`, `left behind`, `not in this history`).
- The server commits; changes its derivation without making the store again; rewinds the
  store to an earlier mark, keeping the ids up to there and retiring the state it leaves;
  ages and then collects what is retired, never before the retention time; loses the store
  and makes it again by replay — the same commits under the same transactions, all derived
  as the present derives, the retired states gone. It goes away and comes back.
- Messages are a set: delayed, reordered, and lost. A client gives up waiting and asks again,
  so an answer to a question it no longer waits on can still arrive.

**What is to be built** (`ticket:6a22da5d`):

- *The fast path.* A copy that is behind is sent the difference from its mark to the head,
  which names both ends. The client applies it only onto the copy it is from.
- *The repair.* Any other copy is sent the head's name and its summaries. The client
  compares them with its own chunk by chunk and asks for the chunks that differ; the copy
  they would make is kept only if it sums to the root it was told. A whole fetch is the
  repair in which every chunk differs.

**What is abstracted:**

- *The graph* is a few chunks, each holding what the last commit to write it left, tagged
  with the derivation that numbered it. A commit writes one chunk.
- *The Merkle structure* is a function from a chunk's content to its summary, with the two
  properties `ticket:6a22da5d` relies on: equal content gives equal summaries whatever built
  it (history independence), and unequal content gives unequal summaries (no collisions).
  The walk down the tree is one question and one answer; the root is the summaries together.
- *Git and the store are one step*: a commit is brought in as it is made. A branch merged
  into main, the ledger and the comparison of two orders are not modelled; a rewind stands
  for whatever puts a store back (`rewind!`, `back-to-mark!`).
- *The store's lock* is not modelled: every server step is atomic, which is what the lock
  gives a writer. The one place a reader can see between a writer's steps — a head past its
  last mark — is modelled, as a switch.
- *The derivation* is one number standing for three things the real generation hashes: the
  schema and the namespaces, which are hashed as read (or made), and `derivation-version`, which is
  raised by hand. The variant that leaves the derivation out of the generation leaves out
  all three, though only the last can really be forgotten.
- *Time* is the age of a retired state in ticks, not a clock.
- *Fairness* is to each kind of message for each client: a server that goes on answering a
  client's hellos also comes to its request for chunks. Fair only to a client's messages as
  a whole, a request could wait for ever behind hellos sent again (TLC showed it).
- *Tokens*: a copy cut down by a capability is not modelled.

## Properties

Safety, as invariants:

- **`NoMix`** — a copy is exactly the state it names: every chunk of the one history, derived
  the one way, that its commit, transaction and generation stand for. Never a mixture of
  generations, never a difference laid over a copy derived otherwise, never half a commit.
- **`StandingSound`** — *same*, *behind* and *refetch* mean what they say of any copy a
  client holds, at any moment, whatever the server did since the copy was made: *same* only
  of the head, *behind* only of a state this history really passed through, *refetch* of
  every other. That a copy of a retired or collected state is told to fetch again holds by
  how `copy-standing` is written — it never reads what is retired to decide — so TLC adds
  nothing there; what it checks of retirement is the next two.
- **`WhySound`** — the reason given with *refetch* is `left behind` exactly of a copy of a
  state a rewind left that is still kept; once that state is collected, or the store made
  again, it is `not in this history`. The exception is `derived otherwise`, which comes
  first, as in `copy-standing`: a copy whose commit and transaction are in the present
  history under another generation is told that, whatever is retired, and the property
  says nothing more of it.
- **`Kept`** — no retired state is collected before the retention time (a ghost records the
  age of each at its collection). A store made again loses what was retired whatever its
  age; that is not a collection and is left out.
- **`DiffSound`** — a difference in flight is from a state to a later one of the same
  history and makes exactly that state, however late it arrives. It compares the message
  with the marks as they were when it was made (a ghost the server puts in), so it is a
  property of the server's answer, not of the network.

Liveness, under weak fairness:

- **`Converges`** — once the server stops changing and stays reachable, every client comes
  to hold its head and keeps it.

**`Converges` and timeouts.** The client of `Sync.cfg` takes an answer only while it waits
for it. For that client `Converges` is checked with a timeout that, once the server has
settled, fires only when nothing of the client's is in flight. That is an oracle: no client
sees the network. It stands for a timeout grown longer than the round trip (backoff), which
the model does not have. A client's retries are bounded besides: it asks again only while
fewer than `MaxInFlight` of its messages are in flight (`Hello`'s guard), a bound on the
model and not a rule a client keeps. A second client (`JudgeByContent`) needs none: it judges an answer
by what the answer says — a difference by the copy it is from, a refetch likewise, chunks
by the root — whatever it is waiting for, and a repair outlasts a timeout. It may give up
at any moment for ever and still converges (`Sync.live-judge-by-content.cfg`), and it keeps
every safety property (`Sync.judge-by-content.cfg`; with a copy held by name,
`Sync.named-copy-judge-by-content.cfg`).

Both clients' `Converges` assumes that no message is lost once the server has settled
(`Lose` is not taken then). `JudgeByContent` does away with the timeout oracle, not with
that: a network that goes on losing messages for ever is outside what is checked.

## Results

TLC 2.19, 2026-12-11. Two keys, one change of derivation, one rewind, one remake throughout;
16 workers for the models that hold. Times are from one run of 27 models together
(about sixteen minutes in all), on a machine doing other work.

| Model | Bounds | Result | Distinct states | Time |
|---|---|---|---|---|
| `Sync.cfg` — the design, safety | 1 client, 4 commits, retention 2, 2 messages in flight | holds | 1,218,798 | 59 s |
| `Sync.named-copy.cfg` — a copy held by name, safety | the same | holds | 1,116,499 | 47 s |
| `Sync.named-copy-judge-by-content.cfg` — both, the recommended pairing, safety | the same | holds | 1,904,628 | 100 s (run alone) |
| `Sync.judge-by-content.cfg` — answers judged by content, safety | the same | holds | 2,165,074 | 75 s |
| `Sync.two-clients.cfg` — safety | 2 clients, 3 commits, retention 2, 1 in flight | holds | 740,844 | 25 s |
| `Sync.live.cfg` — `Converges`, accurate timeouts | 1 client, 3 commits, retention 2, 2 in flight | holds | 757,227 | 215 s |
| `Sync.live-judge-by-content.cfg` — `Converges`, any timeouts | the same | holds | 1,313,505 | 213 s |
| `Sync.live-two-clients.cfg` — `Converges`, accurate timeouts | 2 clients, 2 commits, retention 1, 1 in flight | holds | 395,667 | 157 s |
| `SyncWrites.cfg` — safety | 2 devices, 2 writes each | holds | 403,144 | 9 s |
| `SyncWrites.live.cfg` — `Drains` | 2 devices, 2 writes each, 1 in flight | holds | 269,280 | 48 s |

Two clients with four commits and two messages in flight each did not finish (more than
12 million distinct states after six minutes, still growing). Nothing is lost by one client:
in `Sync.tla` clients act neither on each other nor on the server, so two of them reach no
state of a client that one does not. The safety models leave out a server that is away or
has settled (`Awake`): such a server only answers later or does less.

**The variants broken on purpose.** Every property above is refuted by at least one, so none
holds vacuously. The length is that of TLC's shortest trace.

| Property | Model | What is broken | Trace |
|---|---|---|---|
| `NoMix` | `Sync.no-base-check.cfg` | the client does not check that a difference is from the copy it holds | 15 states: the client asks twice; the answer to the second question (commit 1 to 3) is applied, then the first (1 to 2) arrives and is laid over it. The copy says commit 2 and holds commit 3's chunk. |
| `NoMix` | `Sync.no-root-check.cfg` | repaired chunks are not checked against the root | 8 states: told to repair to a head, the store is made again under another derivation before the chunks are read. |
| `NoMix` | `Sync.summary-by-name.cfg` | a numbered copy, summaries of the names only | 9 states: the same race passes the root check, because the names agree. |
| `NoMix`, `StandingSound` | `Sync.generation-misses-derivation.cfg`, `.standing.cfg` | the generation does not change when the derivation does | 12 and 8 states: a store made again by other code answers *behind* (or *same*) to a copy the old code numbered. |
| `NoMix`, `StandingSound`, `DiffSound` | `Sync.standing-ignores-generation.cfg`, `.standing.cfg`, `.diff.cfg` | `copy-standing` compares commit and transaction only | 12, 8 and 11 states: the same history, by the other route — the generation is right and nobody reads it. |
| `NoMix`, `StandingSound`, `DiffSound` | `Sync.head-past-mark.cfg`, `.standing.cfg`, `.diff.cfg` | the server answers from a head past its last mark | 10, 7 and 9 states: a copy of the last mark, asked about while the next commit is half brought in, is answered *behind* with half that commit and a name no mark has. |
| `Kept` | `Sync.collects-early.cfg` | a retired state is collected whatever its age | 4 states: commit, rewind, collect. |
| `WhySound` | `Sync.reasons-swapped.cfg` | `left behind` and `not in this history` said of each other's copies | 8 states: a copy of a state rewound a moment ago is told it is not in this history. |
| `Converges` | `Sync.live-hasty-timeouts.cfg` | the first client, with timeouts that never become accurate | a loop: it gives up before each answer, and an answer that comes when it is not waiting is dropped. |
| `AtMostOnce` | `SyncWrites.no-ids.cfg` | the server keeps no record of the writes it answered | 6 states: a note sent again is added again. |
| `NeverSilentlyLost` | `SyncWrites.no-ids-misreported.cfg` | the same | 7 states: a compare-and-set that was applied, sent again, is reported as a conflict. |
| `AtMostOnce` | `SyncWrites.record-lost.cfg` | the record is not remade with the store | 7 states: applied, the store made again, applied again. |
| `Drains` | `SyncWrites.live-no-second-answer.cfg` | a write seen before is dropped, not answered again | a loop: the first answer was lost, and every sending again is swallowed. |

## What it found

**For the sync to be built** (`ticket:6a22da5d`):

- *A difference names both ends, and the client checks the first.* Not the server's doing:
  the answer is true when it is made and still true late, but the client may have moved.
- *The root is the check on a repair.* Matching the chunks to the state being repaired to
  by its name would not be enough — a client that asks twice can be sent chunks of the
  right state for another set of keys (reasoned while the model was written, not a variant
  TLC ran). Checking what the chunks make against the root covers every case and needs no
  other bookkeeping: whichever question the chunks answer, and whatever the server did
  between the two answers, a copy that sums to the root is the state the root names.
- *A copy by name, or summaries that cover the numbers.* Summaries of the named facts are
  sound only if the copy holds no entity numbers of the store's. The copy today
  (`db.json`) does. Either the copy is held by name (then a store made again under another
  schema repairs to nothing fetched, and the fast path's difference is in named form too),
  or the summaries cover the numbers (then such a remake is a whole fetch). Both pass;
  the operator chose the copy by name (the author's instruction), as the sync was built.
- *Judge an answer by what it says, not by what is awaited.* A client that takes an answer
  only in the phase that waits for it stops converging as soon as its timeouts are shorter
  than the round trip — whether the repair is one exchange or two: the guard drops a single
  refetch answer as well. The remedy is not fewer exchanges. Either the timeout backs off
  (assumed by the oracle, not modelled), or the client takes any answer whose own content
  fits — the copy it is from, the root it sums to — and keeps a repair across a timeout.
  The second is checked: safe, and convergent under any timeouts. It is the design
  recommended to `ticket:6a22da5d`.
- *Retention is not what keeps a client safe.* This is how `copy-standing` is written, not
  something TLC found: it never reads what is retired to choose between *behind* and
  *refetch*. The time changes only the reason given (`WhySound`), and what a client can
  still read by id meanwhile (the author's instruction).
- *The transaction adds nothing to the name the generation does not say*, in a model where
  the hash has no collisions: the generation is a hash over the commits before it.

**Bearing on what exists** (reported, not changed here):

- `copy-standing` reads the connection's head as it is. Given a head past its last mark — a
  commit half brought in (as the code reads, a reader in another process takes no lock and
  the replay commits each of a commit's transactions; not shown by a test here), or a step
  that was killed — a copy of the last mark is answered *behind*, with `:to` naming the
  head's last transaction, which is no mark's. Nothing calls `copy-standing` for a client
  yet, so nothing is wrong today. For a route built on it as it is, the cost would be a
  copy showing half a commit for a while and then a needless refetch: its name matches
  no mark, so the next answer is *refetch*. `reading` already reads as of the mark
  (`state`); the route must do the same (`ticket:85772c28`).
- *Behind* is only as true as `derivation-version` is kept: of what the generation hashes,
  it is the one part raised by hand. One test holds the rule ([[graph-store]], "What a
  client holds").

## The sync as built: `CatchUp.tla`

`Sync.tla` was written before the sync was built. The sync built (`ticket:6a22da5d`,
the author's instruction; [[graph-store]], "A copy brought up to date by difference") took its
findings: the copy is held by name (design (a) of review item `6cace760`), an answer is
judged by what it says, a difference names the copy it is from and the client checks it,
and what a walk brings is checked against the root. It names a copy otherwise, though: by
the root of a Merkle Search Tree over its named facts and the hash of its schema, not by
(commit, transaction, generation) — the commit is said only to be shown. So the fast path
needs no history at all: the server keeps the trees of the last few states it served (in
memory, per cut), and a copy whose root is one of them is sent the difference from it.
`CatchUp.tla` models that protocol, as `co.fwoar.moldable.sync` and `wiki.sync` have it:

- the server's present is a state (the chunks, the schema) that commits, changes of schema,
  rewinds to any state it had and remakes under another derivation change; it keeps up to
  `Keep` trees, may lose them all (a restart), and may always answer with the whole;
- a client asks with its root and schema; it is told *same* (root and schema are the
  present's), sent a *difference* from a tree kept, the present's root to *walk* to, or the
  *whole*; a walk asks for the chunks that differ under the root it walks to and is answered
  from that tree, or told it is *gone* (the client then asks for the whole);
- messages are lost, delayed and reordered; the client gives up on a request at any moment,
  and takes any answer by what it says. Its timeout is fair (a request that fails is given
  up), which `Converges` needs: a lost question otherwise waits for ever.

Its properties: **`NoMix`** — a copy is exactly a state the server had, schema and all,
and is named by its root; **`NodesOfRoot`** — nodes sent under a root are that root's;
**`Converges`** — a client the server stays reachable to comes to hold its present, schema
and all. A rewind needs no reason or retention here: a copy is named by what it holds, so
a copy of a state rewound away is sent the difference from it where its tree is kept, and
walks where not.

| Model | Bounds | Result | Distinct states | Time |
|---|---|---|---|---|
| `CatchUp.cfg` — the design, safety | 1 client, 3 commits, 2 trees kept, 2 in flight, a change of schema, a rewind, a remake, a restart | holds | 13,213,351 | 44 s |
| `CatchUp.serves-head.verified.cfg` — a server that sends nodes from its present, the client checking | the same | `NoMix` holds | 14,685,412 | 51 s |
| `CatchUp.live.cfg` — `Converges` | 1 client, 2 commits, 1 tree kept, 2 in flight | holds | 4,944,528 | 321 s |

| Property | Model | What is broken | Trace |
|---|---|---|---|
| `NoMix` | `CatchUp.no-base-check.cfg` | a difference is laid over the copy without checking the base it names | 13 states: two questions cross a commit; the later difference is laid over the copy, then the earlier one over that. |
| `NoMix` | `CatchUp.no-node-check.cfg` | what a walk brought is kept without hashing it against the root walked to | 16 states: the nodes of an earlier walk arrive during a later one and are kept. |
| `NodesOfRoot` | `CatchUp.serves-head.cfg` | the server sends the nodes asked for from its present, not the tree named | 11 states: a rewind between the root sent and the nodes asked for. |
| `Converges` | `CatchUp.same-ignores-meta.cfg` | *same* is said of a copy whose root is the present's whatever its schema | a loop: after a change of schema alone the copy is told, for ever, that it is the present. |

What it says of the code: the client's two checks are what keep a copy whole — the server
is trusted for nothing (`CatchUp.serves-head.verified.cfg`: a server answering from the
wrong tree costs a fetch, never a mixture) — and the schema is part of what *same* compares.
Not modelled: a walk's levels (one step, as in `Sync.tla`), the threshold past which the
whole is sent (the server may always send it), and the capability's cut (each cut is a
server of its own, with trees of its own).

## Offline writes: `SyncWrites.tla`

The apps read only, and the operator chose no outbox for now (the author's instruction);
[[moldable-native]]'s plan is an outbox whose writes are shown as pending. So writes are a
separate module, of a design not chosen, that says what any such design needs.

It models two kinds of write as the server has them — one that sets an attribute from the
value the device saw to another (the `change` command's compare-and-set), one that adds
something (a note, a reply) — made at any time, queued, sent oldest first and again until
answered, with someone else changing the attribute at the server meanwhile, messages lost
and the store made again.

- **`AtMostOnce`** — a write is applied at most once, however often it is sent.
- **`NeverSilentlyLost`** — a write is in the outbox and shown as pending, or the device was
  told what became of it, applied or refused, and what it was told is so.
- **`Drains`** — once the server stays reachable, every pending write is applied or reported.

What it forces: a write carries an id made on the device; the server keeps what it answered
for each id — compare-and-set alone misreports a write that was applied; and that record is
remade from git with the store, so it must be derived from what is committed; and a write
sent again is answered again with what was recorded, never dropped as a duplicate. In the model
applying a write and recording its id are one step, so the conclusion is stronger than "the
record is kept": the id is in the same commit as the write it names, or a crash between the
two applies it twice. The outbox is assumed durable — a device that restarts still has its
queue and its ids; a device that loses them loses the writes, and nothing here shows it. What it
left to the operator is decided (the author's instruction): there is to be an outbox in time, not now — the email-like model (the author's instruction) means one, and "no outbox yet" (the author's instruction) stands until the operator asks for it; a write the server refuses is kept on the device as a draft to redo, with the reason shown, and is never dropped; a second write may be queued on a first not yet answered, and if the first is refused the second is refused with it and both are kept as drafts (this last is the operator's decision for the device: the model itself applies an addition whatever came before it). Ids are remembered for good, in the commit of the write they name (the author's instruction).

One design an outbox could take is in weiher-2022-blackbird (see local-first). There every write to the backend goes through one queue of identifiers and verbs, which deduplicates "so only the final version of an object gets sent if there are multiple updates" (source:Blackbird-A-reference-architecture-for-local-first-connected-mobile-apps.md, § Backend communication). That coalescing happens on the device before a write is sent. What this module forbids is the server dropping a write sent again. So the two need not conflict. But a coalesced compare-and-set compares against a different value than either write it replaces, and an addition cannot be coalesced. The operator's ruling: an outbox, when built, starts without coalescing — every write keeps its own id and the value it was compared from, sent oldest first; coalescing may be added later only for successive changes of one attribute, never for additions (the author's instruction).

Not modelled: a write and the copy together (a device sees its own write in its copy only
after the next sync); the rewinding of a branch that holds a write's commit, since git keeps
the commit and the store derives it again.

## Sources

- `ticket:27c9ef87` (this specification), `ticket:6a22da5d` (the sync), `ticket:f3544c7d`
- [[graph-store]], [[moldable-native]]
- source:Blackbird-A-reference-architecture-for-local-first-connected-mobile-apps.md (§ Backend communication) — a coalescing write queue, for comparison
- [[facts#f9185601]] (this documentation came with the tool)
