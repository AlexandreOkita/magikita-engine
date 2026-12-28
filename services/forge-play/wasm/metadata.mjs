// What the engine reaches by reflection, which the compiler cannot see: node metadata.mjs <classes> <jars...>
// Listed by package rather than by what a few games happened to use, so a card nobody tried here still works.
import { execFileSync } from "node:child_process"
import fs from "node:fs"
const [classes, ...jars] = process.argv.slice(2)
// Created by name, from card scripts and from the AI's tables.
const created = /^forge\.(game\.(ability\.effects|trigger|replacement|keyword|ability|staticability|cost)|ai|ai\.ability)\.[^.]+$/
const types = []
for (const jar of jars) for (const line of execFileSync("jar", ["tf", jar], { maxBuffer: 1 << 28 }).toString().split("\n")) {
  if (!line.startsWith("forge/") || !line.endsWith(".class")) continue
  const type = line.slice(0, -6).replaceAll("/", ".")
  // Undo and rewind copy every field of the game's own objects.
  types.push({ type, allDeclaredFields: true, ...(created.test(type) && { allDeclaredConstructors: true }),
    // A resumed game begins at a step of Forge's loop (TurnSave.play).
    ...(type === "forge.game.phase.PhaseHandler" && { methods: [{ name: "onPhaseBegin", parameterTypes: [] }] }) })
}
// Records and events: turned to and from JSON, and found by their annotations. Not the server's own parts, which would come along.
const server = /^(BridgeServer|ServerThreads|RelayClient|HostPairing|IncidentReporter|DeadMan|Tickets|BotBench)\b/
for (const file of fs.readdirSync(`${classes}/deckbench/bridge`)) if (file.endsWith(".class") && !server.test(file))
  types.push({ type: `deckbench.bridge.${file.slice(0, -6)}`, allDeclaredConstructors: true, allDeclaredMethods: true, allDeclaredFields: true })
// The project's bot: its listeners are found by their annotations. Without them it reports no error, it just plays without looking ahead.
for (const file of fs.readdirSync(`${classes}/rl/play`)) if (file.endsWith(".class"))
  types.push({ type: `rl.play.${file.slice(0, -6)}`, allDeclaredConstructors: true, allDeclaredMethods: true, allDeclaredFields: true })
// And what it looks up by name, some of it only to do without when it is missing.
types.push({ type: "forge.util.SimMark", allDeclaredMethods: true }, { type: "forge.game.undo.GameMemento", allPublicMethods: true },
  { type: "forge.game.phase.PhaseHandler", allDeclaredMethods: true })
// HumanGui answers for this interface through a proxy, and runs the interface's own default methods, which takes the lookup.
const gui = "forge.gui.interfaces.IGuiGame"
types.push({ type: gui, allPublicMethods: true },
  { type: { proxy: [gui] }, methods: [{ name: "proxyClassLookup", parameterTypes: ["java.lang.invoke.MethodHandles$Lookup"] }] })
process.stdout.write(JSON.stringify({ reflection: types }))
