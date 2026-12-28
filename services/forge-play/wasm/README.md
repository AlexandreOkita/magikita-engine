# Forge in the player's browser

The bridge and Forge as WebAssembly, for one player against bots with no server. It is built from the server's own Dockerfile, so both
always run the same Forge, patches and bridge. With the `localGames` flag on, the site plays such games at `/play/local/<room>`: the page's
side is `lib/play/browserEngine.ts` and `public/play/engine-worker.js`. In development it uses the files in `wasm/out`; with
`PLAY_ENGINE_URL` set, the version that address's `latest.json` names. `npm run play:deploy` deploys it together with the server
([how](../README.md#the-browsers-engine)).

## Building it

From `services/forge-play`, with 8 GB of memory for Docker:

    docker build --target browser --output wasm/out .

That leaves four files in `wasm/out`: `engine.js` (the launcher), `engine.js.wasm`, `forge.pack` (every card script and what else a game
reads) and `bot.pack` (the models of this project's bot, `bridge/data/models`). `--build-arg COMPILE_ARGS=-Ob` compiles faster and runs slower. The server's image (`--target bridge`) builds none of this.

To try a deploy without an account, `npm run play:deploy -- --to <folder>` leaves there what the bucket would have. Whatever
serves the folder must send `Content-Encoding: br` for the four files, which are stored compressed, and allow the site's origin (CORS).

The build fails unless the engine plays the same games as the server. `check/deckbench/bridge/RecordGame.java` plays four on the server's
Java, with a scripted player, and `check/replay.mjs` gives the engine the same answers: every question, play and life total must match.
Those are against Forge's AI. Two shorter ones are against this project's bot, given a fixed amount of work instead of time
(`play.budget.events`): each of its decisions must take the same work too. It is the only sign of a broken search, which reports nothing.

## How it works

- **One thread.** `BrowserThreads` replaces `ServerThreads`: work for another thread is queued, and runs wherever the engine would have
  waited for it. `one-thread.patch` does the same to Forge, on top of `forge-patches`, and is not in the server's image. It also makes undo
  use plain fields, because WebAssembly has no compare-and-set for some of them, and reads the card scripts from one file.
- **The page.** `BrowserTable` does `BridgeServer`'s part, with the same requests (`TableProtocol`). `Page` lists what the script around
  the engine provides, on `globalThis.forgePage`.
- **It never gives its thread back.** The engine blocks while it waits for the player, so it needs a worker of its own, and requests have
  to reach it through shared memory.
- **Reloading the page.** At the start of every player's turn the engine gives `Page.save` the game as text (`TurnSave`), and a start with
  that text goes on from there. Its `lost` lists the cards whose effects are not in it. A turn in progress is lost, and so is rewind's past.
- **Reflection.** The compiler only keeps what it can see being used. `metadata.mjs` lists the rest by package, so a card no test played
  works too, and an agent adds what it sees in a minute of two games. A missing entry shows up as an error naming the class, except in
  this project's bot: it plays on without looking ahead. The build's check is what notices.
- **The bots.** The site's rule (the `labBot` flag): this project's bot or Forge's AI, as the match says. `BrowserBot` loads ours, with 3
  seconds for a big decision instead of the server's 6, and without the search it does on the server while the player thinks, which needs a
  second thread. `bot.pack` is only downloaded for it. If its models are missing the engine does not start, and the game goes to the server.
- **Memory.** Measured on 2026-12-27, in Node, with undo and rewind on. A game of 150 answers against Forge's AI finishes with a heap of
  550 MB. One of 60 answers and 232 bot decisions against ours finishes with 900 MB and runs out at 800. The card scripts are one file for
  this: as 34,000 files they took 400 MB more. The site only plays here on a computer with 8 GB or more
  (`lib/play/localGames.ts`). In Chromium 156 on a computer with 24 GB, a whole game against ours (11 turns, 700 answers) peaked at
  3.3 GB for the page and ended at 2.1, much of it garbage the browser had not collected yet; a reload or a rematch goes back to about
  1 GB. Measure with macOS's `footprint`: `ps` also counts up to 1.7 GB the browser has already given back.

## When Forge moves

Fix `one-thread.patch` if it no longer applies (the build stops and says so), then build. If the engine stops with a missing class,
method or field, add its package to `metadata.mjs`. If a bot decision differs, look for something of the bot that is found by name or by an
annotation and is not listed there.
