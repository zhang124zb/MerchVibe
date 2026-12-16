import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'

export async function verifyAccountTaskLimit({ user, secondSession, setPlan, makeQuote, submit, startRunning, failRunning }) {
  const read = id => user('/generation/tasks/' + id)
  const cancel = id => user('/generation/tasks/' + id + '/cancel', { method: 'POST', body: {}, status: 200 })
  const held = async () => Number((await user('/wallet')).held)
  const createRequest = async mode => ({ quoted: await makeQuote(mode), key: randomUUID() })
  const send = (request, account = user) => submit(request.quoted, request.key, account)

  function blocked(result, limit) {
    assert.equal(result.status, 409)
    assert.equal(result.value.code, 'ACTIVE_TASK_LIMIT')
    assert.match(result.value.message, new RegExp(String(limit)))
  }

  async function race(modes, available, limit) {
    const requests = await Promise.all(modes.map(createRequest))
    const responses = await Promise.all(requests.map((request, index) => send(request, index % 2 ? secondSession : user)))
    const accepted = responses.flatMap((result, index) => result.status === 202 ? [{ result, request: requests[index] }] : [])
    const rejected = responses.flatMap((result, index) => result.status === 202 ? [] : [{ result, request: requests[index] }])
    assert.equal(accepted.length, available)
    assert.equal(rejected.length, 1)
    blocked(rejected[0].result, limit)
    assert.equal(new Set(accepted.map(({ result }) => result.value.id)).size, available)
    return { accepted, rejected: rejected[0].request }
  }

  for (const tier of ['FREE', 'BASIC']) {
    await setPlan(tier, tier === 'FREE' ? 500 : undefined)
    const { accepted, rejected } = await race(['ECONOMY', 'ECONOMY'], 1, 1)
    const active = accepted[0]
    assert.equal(active.result.value.status, 'QUEUED')
    assert.equal(await held(), active.request.quoted.points)
    assert.equal((await send(active.request, secondSession)).value.id, active.result.value.id)
    await cancel(active.result.value.id)
    const retry = await send(rejected)
    assert.equal(retry.status, 202)
    await cancel(retry.value.id)
    assert.equal(await held(), 0)
  }

  await setPlan('PRO')
  const started = await send(await createRequest('HIGH_SPEED'))
  assert.equal(started.status, 202)
  startRunning(started.value.id)
  assert.equal((await read(started.value.id)).status, 'RUNNING')
  const pro = await race(['ECONOMY', 'HIGH_SPEED', 'ECONOMY'], 2, 3)
  assert.ok(pro.accepted.some(({ result }) => result.value.mode === 'ECONOMY'))
  assert.equal(await held(), pro.accepted.reduce((sum, { request }) => sum + request.quoted.points, started.value.points))
  await Promise.all(pro.accepted.map(({ result }) => cancel(result.value.id)))
  await failRunning(started.value.id)
  assert.equal(await held(), 0)
  const afterFailure = await send(pro.rejected)
  assert.equal(afterFailure.status, 202)
  await cancel(afterFailure.value.id)

  await setPlan('FLAGSHIP')
  const flagship = await race(['HIGH_SPEED', 'ECONOMY', 'HIGH_SPEED', 'ECONOMY', 'HIGH_SPEED', 'ECONOMY'], 5, 5)
  assert.equal(await held(), flagship.accepted.reduce((sum, { request }) => sum + request.quoted.points, 0))
  await setPlan('FREE')
  const afterDowngrade = await createRequest('ECONOMY')
  blocked(await send(afterDowngrade, secondSession), 1)
  for (const { result } of flagship.accepted) {
    assert.equal((await read(result.value.id)).status, 'QUEUED')
    await cancel(result.value.id)
  }
  assert.equal(await held(), 0)
  const retry = await send(afterDowngrade)
  assert.equal(retry.status, 202)
  await cancel(retry.value.id)
}
