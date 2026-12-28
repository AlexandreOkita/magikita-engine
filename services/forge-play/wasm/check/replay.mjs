// Plays recorded games (RecordGame.java) in the WebAssembly engine, as the page would, and fails unless each one goes the same way.
// With the project's bot (a game with work), so must each of its decisions, down to the search it took: a bot whose search is broken
// reports nothing and plays on, only worse.
// node replay.mjs <folder with the engine's files> <game.json>
import fs from "node:fs"
import path from "node:path"
import vm from "node:vm"
import { createRequire } from "node:module"
const [folder, file] = process.argv.slice(2)
const game = JSON.parse(fs.readFileSync(file)), still = new Int32Array(new SharedArrayBuffer(4))
const began = Date.now(), print = console.log
let asked = null, askedAt = 0, count = 0, decided = 0
// As long as RecordGame lets a question settle.
const SETTLE_MS = 100
const finish = why => {
  const mb = Math.round(process.resourceUsage().maxRSS / 1024)
  print(`${path.basename(file)}: ${why ?? "same game"}, ${count} answers, ${game.work ? `${decided} bot decisions, ` : ""}${((Date.now() - began) / 1000).toFixed(1)} s, ${mb} MB`)
  process.exit(why ? 1 : 0)
}
const answer = decision => {
  const next = game.answers[count]
  if (!next) return { n: count, action: "concede", body: {} }
  if (next.prompt !== decision.prompt) finish(`answer ${count} was for "${next.prompt}", but the engine asked "${decision.prompt}"`)
  return { n: count, action: "decisions", body: { decisionId: decision.id, version: decision.version, requestId: `replayed-answer-${count++}`, choices: next.choices } }
}
// As the worker does (public/play/engine-worker.js): packs one after the other are a pack.
const pack = Buffer.concat(["forge.pack", ...game.work ? ["bot.pack"] : []].map(name => fs.readFileSync(path.join(folder, name)))), even = Buffer.alloc(Math.ceil(pack.length / 2) * 2)
pack.copy(even)
globalThis.forgePage = {
  data: new Uint16Array(even.buffer, even.byteOffset, even.length / 2),
  start: () => JSON.stringify({ seat: 0, match: game.match, botPaceMs: 0, readMs: 0, seed: game.seed, work: game.work }),
  wait: ms => { Atomics.wait(still, 0, 0, Math.min(ms, 20)) },
  next: () => {
    const request = asked && Date.now() - askedAt >= SETTLE_MS ? answer(asked) : null
    asked = request ? null : asked
    return request ? JSON.stringify(request) : ""
  },
  reply: (n, status, body) => { if (status !== 200) finish(`request ${n} was refused: ${body}`) },
  failed: why => finish(`the engine stopped: ${why}`),
  view: text => {
    const { decision } = JSON.parse(text)
    if (decision?.id !== asked?.id) { asked = decision; askedAt = Date.now() }
  },
  result: text => {
    const result = JSON.parse(text)
    for (const key of ["turns", "reason", "A", "B", "startSeat", "plays", "lives"])
      if (JSON.stringify(result[key]) !== JSON.stringify(game.result[key])) finish(`${key} differs`)
    if (decided !== game.decisions.length) finish(`the bots made ${decided} decisions instead of ${game.decisions.length}`)
    finish()
  },
}
// Where the engine's own output goes. The launcher keeps the function it finds here.
console.log = line => {
  if (!String(line).startsWith("DECISION")) return
  if (line !== game.decisions[decided]) finish(`bot decision ${decided} was "${game.decisions[decided]}", but the engine's was "${line}"`)
  decided++
}
// The compiler's launcher is a classic script that looks for the engine beside itself.
const launcher = path.resolve(folder, "engine.js")
Object.assign(globalThis, { require: createRequire(launcher), __filename: launcher, __dirname: path.dirname(launcher) })
vm.runInThisContext(fs.readFileSync(launcher, "utf8"), { filename: launcher })
