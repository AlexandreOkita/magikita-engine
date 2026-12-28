// SPDX-License-Identifier: GPL-3.0-or-later
// Creates one synthetic match on a fresh local development bridge. Restart after use.
import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
const base = process.env.FORGE_BRIDGE_URL ?? 'http://127.0.0.1:8088'
assert.equal(new URL(base).hostname, '127.0.0.1', 'Smoke test is local-only')
const token = process.env.FORGE_BRIDGE_TOKEN
const matchId = randomUUID()
assert.ok(token?.length >= 32, 'Set FORGE_BRIDGE_TOKEN')
async function request(path, body) {
  const response = await fetch(base + path, {
    method: body ? 'POST' : 'GET',
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json', 'X-Match-Id': matchId },
    body: body ? JSON.stringify(body) : undefined,
    signal: AbortSignal.timeout(5000),
  })
  assert.ok(response.ok, `HTTP ${response.status}: ${await (response.ok ? Promise.resolve('') : response.text())}`)
  return response.json()
}
assert.equal((await request('/health')).playableTeamUp, false)
await request('/session', Array.from({ length: 4 }, (_, seat) => ({
  name: `HTTP seat ${seat}`, bot: false,
  main: [{ name: 'Plains', count: 99 }], commanders: ['Isamaru, Hound of Konda'],
})))
const kept = new Set()
const deadline = Date.now() + 30000
while (kept.size < 4 && Date.now() < deadline) {
  for (let seat = 0; seat < 4; seat++) {
    const state = await request(`/seats/${seat}`)
    assert.notEqual(state.status, 'failed', state.error)
    const decision = state.decision
    if (!decision) continue
    const mulligan = decision.options.some(option => option.label.toLowerCase() === 'mulligan')
    if (mulligan) {
      for (let owner = 0; owner < 4; owner++) {
        assert.equal(state.players[owner].Hand.count, 7)
        assert.equal(state.players[owner].Hand.cards.length, owner === seat ? 7 : 0)
      }
      kept.add(seat)
    }
    const reply = { decisionId: decision.id, version: decision.version, requestId: randomUUID(), choices: [mulligan ? 'ok' : decision.options[0].id] }
    await request(`/decisions/${seat}`, reply)
    await request(`/decisions/${seat}`, reply) // Transport retry must not make another choice.
  }
  await new Promise(resolve => setTimeout(resolve, 20))
}
assert.equal(kept.size, 4)
console.log('PASS: real Forge HTTP session; four private hands, mulligans, idempotent replies. Restart bridge to clear test match.')
