# Forge speed-up patches

Small patches to upstream Forge, applied at build time on top of the release pinned in `../Dockerfile`
(`FORGE_TAG`, `FORGE_REVISION`). This is not a fork: the Forge source is cloned fresh at the tag on every build.

**Keep the game rules unchanged.** Use patches only for performance. The bridge and the bot must run on plain
Forge. At a fixed event budget with the same search limits, completed searches must give the same decisions
and results on stock and patched builds. Keep gameplay policy in the bridge.
For example, patch 0011 exposes an allocation check. The bridge chooses the budget and discards a speculative
line that exceeds it, which can affect the search result. The hook is inactive during live play.

| patch | file / method | size | what it does | upstream status |
|---|---|---|---|---|
| `0001-lazy-load-memo.patch` | `forge-core` `StaticData.lazyLoadCard` | +8 | Bug fix. With lazy card loading (Forge 2.0.15+), a card whose rules are loaded but which has no printing under the looked-up name is loaded again on every lookup, and each attempt rescans every edition. It ran on every view update of such a card (37% of CPU on a busy board). The patch remembers "already loaded" in the existing `missingLazyCards` set (key + `\|loaded`, so `resetLazyLoadedCards` still clears it). | not sent yet; PR text ready in the lab notes (`notes/engine_patches.md`) |
| `0002-cardproperty-fallthrough-memo.patch` | `forge-game` `CardProperty.cardHasProperty` | +11 / -2 | Performance. `cardHasProperty` is one ~270-branch `if / else if` chain of `property.startsWith(...)`; a plain type test ("Creature", "Sliver") matches none and walks all of them before reaching `CardState.hasProperty`. Static abilities re-test every permanent at every state check. The patch remembers property strings that reached the final `else` and sends them straight there next time. Valid because every branch test reads only the property string (`CanBeSacrificedBy`, which also tests the ability, is never remembered). | not sent yet; PR text ready in the lab notes |
| `0003-cardproperty-fast-dispatch.patch` | `forge-game` `CardProperty.cardHasProperty` | +35 | Performance. O(1) `switch (property)` fast dispatch for the 30 hottest exact-match properties (`YouCtrl`, `OppCtrl`, `Other`, `Self`, `tapped`, `untapped`, `token`, `attacking`, `blocking`, `IsCommander`, `inZone*`, etc.) before walking the 259-branch chain. Passes `check-cardproperty.sh`; measured `1.46x` speedup (`-31.5%` decision time, `0` event diff out of 223,437 engine events). | local speed-up patch |

Measured on Forge 2.0.16 (seconds of bot thinking for one saved busy-board position, same answer and same engine event
count in every variant): stock 109 s, A 90 s, A+B 51 s. Normal boards do not change. Details: lab
`notes/engine_patch_scope.md` and `notes/engine_patches.md`.

## Additional patches for 2.0.16

Patches 0004 through 0006 speed up GameMemento undo, trigger lookup and state-based actions.
Apply 0007 through 0009 in order. They share code across forge-core and forge-game.

| Patch | Scope | What to check on upgrades |
|---|---|---|
| [0007](0007-card-state-and-copies.patch) | Card data, collections, keyword changes, last-known copies and simulation views | Copies must preserve identity relationships, history and cycles. Only speculative display work can be skipped. |
| [0008](0008-rule-evaluation.patch) | Replacement event index, trigger and static ability scans, property dispatch and zone queries | Preserve source order, overlays and last-known state. Review `candidateEvents` when a replacement changes `modeCheck`. Unknown implementations need the generic path. |
| [0009](0009-search-snapshots.patch) | GameMemento capture and restore, spell state, targeting and cache invalidation | Check saved fields against the recorder, including nested branches. Restoring a branch must invalidate any derived result that can change. |
| [0010](0010-mana-payment-prediction.patch) | Bound repeated mana strings in forge-ai payment probes by the unpaid cost. | Verify mixed colors, stacked multipliers, filter payments and full public predictions. |
| [0011](0011-simulation-mana-budget.patch) | Check expansion size before allocating a repeated mana string in a marked simulation. | A cancelled line must restore the game. Live production and callers using the original simulation marker remain unrestricted. |
| [0012](0012-simulation-dependency-work.patch) | Report the number of other effects compared in each dependency scan to an optional listener. | On cancellation the enclosing listener, game state and view tracker must be restored. Unmarked games have no listener. |
| [0013](0013-attachment-filter.patch) | Strip separator whitespace from the definition following `AttachedBy` or `EquippedBy`. | A qualified filter must count matching attachments. A bare property still refers to the source. |
| [0014](0014-combat-forecasts.patch) | Reuse unblocked damage and poison estimates in a single hypothetical combat. Limit rule scans to potential sources during blocker prediction. | Block assignments and ability conditions stay live. Discard the index on return and avoid retaining obsolete combat views. |
| [0015](0015-undo-turn-history.patch) | Bug fix. GameMemento saves the list multimaps made by `MultimapBuilder`, which it took for views: what entered each zone this turn and last turn, and the duration effects waiting on a phase. | An undo must keep what died this turn (morbid) and drop what died after the snapshot. `UndoDeathsTest` in the bridge covers both. If a Guava upgrade changes the class, the constant follows it. |

Patch 0010 applies only to the AI’s affordability checks. A whole copy of a repeating mana sequence either pays at least one unit of the remaining cost or leaves it unchanged. Further copies of the same sequence cannot help once all payable units have been covered. The public mana forecast retains its full output.

Patch 0011 covers resolution during lookahead. The bridge supplies a per-thread check through the simulation marker from patch 0007. The default limit is 131,072 characters for a single expanded mana string. Set `-Dftab.line.mana.chars=N` to adjust it. Exceeding the limit ends the speculative line without scoring the partially applied action. Stock Forge and the earlier marker lack this check.

Patch 0012 lets the bridge count dependency checks that can run for a long time between priority decisions.
Each simulated end-of-turn rollout gets a separate allowance of 262,144 comparisons, adjustable with
`-Dftab.line.dependencies=N` (zero disables it). Exceeding the allowance discards the rollout. Neither guard
changes live resolution. Under extreme conditions, skipping a line can change the bot's choice.
The decision log includes cumulative JVM counters `manaCapsTotal` and `dependencyCapsTotal`. Compare
successive values when multiple games use the same JVM.

Build all three jars together with `sh build-local.sh` after changing the patch set. Use a separate output
directory for each build you want to compare. Set `FORGE_PATCHED_JARS` to select one.

### Regression checks

Run in PowerShell from `bridge` with Java 21, a compiled bridge and dependencies in `target/dependency`.
Set `FORGE_ASSETS` to the Forge GUI assets directory with a trailing slash.

```powershell
$jars = $env:FORGE_PATCHED_JARS
$cp = "$jars/forge-core-2.0.16.jar;$jars/forge-game-2.0.16.jar;$jars/forge-ai-2.0.16.jar;target/classes;target/dependency/*"
javac -proc:none --release 17 -encoding UTF-8 -cp $cp -d target/patch-tests (Get-ChildItem ../forge-patches/tests/*.java).FullName
if ($LASTEXITCODE) { throw 'Could not compile patch tests' }
$tests = 'EnginePatchTest', 'SnapshotPatchTest', 'BranchRollbackTest', 'RulesScanTest',
         'DeferredStateTest', 'forge.game.snapshot.SnapshotFieldsTest', 'forge.game.snapshot.SiblingSnapshotTest',
         'CollectionProbeTest', 'rl.play.ChoiceRollbackTest', 'ManaPredictionTest'
foreach ($test in $tests) {
    java -Xmx1500m "-Dfile.encoding=UTF-8" -cp "target/patch-tests;$cp" $test $env:FORGE_ASSETS
    if ($LASTEXITCODE) { throw $test }
}
```

## The guard

`check-cardproperty.sh <forge checkout>` checks the top-level dispatch tests in `CardProperty.cardHasProperty`
and `CardStateProperty.hasProperty` after the source and color setup. Patches 0002 and 0008 rely on the tests
reading only the property string. If an upgrade adds a test that also reads the card or the ability, review
the affected shortcut before rebuilding. The Dockerfile and `build-local.sh` run this guard after applying the patches.

## Building

- Production image: `../Dockerfile` applies every `*.patch` here in name order. `git apply --check` runs first; a patch
  that no longer applies stops the build with `FORGE PATCH DOES NOT APPLY to <tag>: <patch>`.
  `docker build --build-arg FORGE_PATCHES=0 ...` builds plain upstream Forge.
- Local development: `sh build-local.sh` makes the patched `forge-core`, `forge-game` and `forge-ai` jars in
  `~/.deckbench/forge-patched/<tag>/` (the Maven cache keeps stock Forge).

## Upgrading Forge

1. Bump `FORGE_TAG` and `FORGE_REVISION` in `../Dockerfile` (and `bridge/pom.xml`, `scripts/forge-play-prepare.ts`).
2. Build (`docker build ...` or `sh build-local.sh` for a quick check: it stops on the same errors).
3. A patch does not apply: if upstream fixed the same problem, delete the patch; otherwise regenerate it against the new
   tag (`git diff` in a clone after re-applying the change by hand) and keep it inside one method - patches that touch
   neighbouring lines break more often. To ship the upgrade at once, build with `FORGE_PATCHES=0`.
4. The guard fails: see above.
5. Run the regression checks above and compare the same seeded game on both builds.
