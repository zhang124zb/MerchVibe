import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'

const post = (body, status = 200, key) => ({
  method: 'POST', body, status, ...(key ? { headers: { 'Idempotency-Key': key } } : {}),
})

export async function verifyCanvasVideoEdits({ owner, other, admin, publisher, complete }) {
  const reason = 'Synthetic project video editing. No provider requests.'
  const provider = await admin('/ai/providers', post({
    name: 'Project video edit fixture', apiMode: 'TOKEN_PLAN',
    baseUrl: 'https://token-plan.maas.qianwenaiapi.com', enabled: true, reason,
  }))
  const configured = await admin('/ai/providers/' + provider.id + '/credential',
    post({ apiKey: 'sk-sp-synthetic-video-edit-fixture-key', version: provider.version, reason }))
  const draft = await admin('/model-revisions', post({
    name: 'Canvas video edit original model', providerConnectionId: configured.id, providerModel: 'wan3.0-video',
    type: 'VIDEO', mode: 'ECONOMY', tier: 'BASIC', cost: 7.51, ratio: '16:9', quality: '480P', duration: 8, reason,
  }))
  await publisher('/model-revisions/' + draft.id + '/publish', post({ reason }))
  const model = (await owner('/generation/models?type=VIDEO&mode=ECONOMY')).find(item => item.name === draft.name)
  assert.ok(model)
  const project = await owner('/canvas/projects', post({ title: '宣传片局部修改' }, 201))
  const projectPath = '/canvas/projects/' + project.id
  const endpoint = projectPath + '/video-edits'
  const history = '/generation/video-history?projectId=' + project.id
  const task = id => '/generation/tasks/' + id
  const params = { ratio: '16:9', quality: '480P', duration: 8, quantity: 1 }
  const quoted = await owner('/generation/quotes', post({
    type: 'VIDEO', mode: 'ECONOMY', modelId: model.id, params, prompt: '香水的透明瓶身和标签',
  }))
  const original = await owner('/generation/tasks', post({ quoteId: quoted.quoteId, canvasProjectId: project.id }, 202, randomUUID()))
  assert.equal(original.canvasProjectId, project.id)
  complete(original.id)
  const base = await owner(projectPath)
  assert.equal(base.items.length, 1)
  const [card] = base.items
  assert.deepEqual([card.type, card.sourceType, card.sourceId], ['VIDEO', 'TASK', original.id])
  const originalName = `TASK:${original.id}:0`
  const saveNames = (project, imageNames, status = 200) => owner(projectPath, {
    method: 'PUT', status, body: {
      title: project.title, version: project.version,
      items: project.items.map(item => item.id === card.id ? { ...item, imageNames } : item),
    },
  })
  await saveNames(base, { [originalName]: '视'.repeat(11) }, 400)
  const named = await saveNames(base, { [originalName]: '品牌宣传片' })
  const source = await owner(task(original.id))
  assert.deepEqual(source.params, params)
  assert.equal(source.videoEditSupported, true)
  await other(history, { status: 404 })
  assert.deepEqual((await owner(history)).items.map(item => item.id), [original.id])

  const input = {
    itemId: card.id, sourceId: original.id, startMs: 1000, endMs: 5000, instruction: '保留瓶身，给背景增加冰雾',
  }
  const editQuote = (changes, status = 200, client = owner) =>
    client(endpoint + '/quotes', post({ ...input, ...changes }, status))
  await editQuote({}, 404, other)
  await editQuote({ startMs: 2000, endMs: 1000 }, 400)
  await editQuote({ startMs: 0, endMs: 1000 }, 400)
  const apply = (id, version, status, client = owner) =>
    client(endpoint + '/' + id + '/apply', post({ version }, status))
  const edit = await editQuote({})
  assert.equal(edit.mode, 'ECONOMY')
  assert.equal(edit.generationPoints, 3.76)
  const submit = (request, key = randomUUID(), status = 202) =>
    owner('/generation/tasks', post({ quoteId: request.quoteId }, status, key))
  const previous = await owner('/wallet')
  const canceled = await submit(edit)
  assert.equal(Number((await owner('/wallet')).held), Number(previous.held) + edit.points)
  await owner(task(original.id) + '/media', { method: 'DELETE', status: 409 })
  await owner(task(canceled.id) + '/cancel', post({}))
  assert.equal((await owner('/wallet')).held, previous.held)
  const quotedEdit = await editQuote({})
  const key = randomUUID()
  const candidate = await submit(quotedEdit, key)
  assert.equal((await submit(quotedEdit, key)).id, candidate.id)
  assert.deepEqual(
    [candidate.videoEdit.projectId, candidate.videoEdit.itemId, candidate.videoEdit.sourceId,
      candidate.videoEdit.startMs, candidate.videoEdit.endMs],
    [project.id, card.id, original.id, 1000, 5000],
  )
  complete(candidate.id, original.id)
  const result = await owner(task(candidate.id))
  assert.equal(result.status, 'SUCCEEDED')
  assert.equal(result.points, 3.76)
  assert.equal(result.storageState, 'TEMPORARY')
  const settled = await owner('/wallet')
  assert.equal(settled.held, previous.held)
  assert.equal(settled.entries[0].kind, 'CONSUMPTION')
  assert.equal(settled.entries[0].points, '3.76')
  assert.deepEqual((await owner(projectPath)).items, named.items)
  assert.ok((await owner(history)).items.some(item => item.id === candidate.id))
  await apply(candidate.id, named.version, 404, other)
  await apply(candidate.id, named.version + 1, 409)
  const applied = await apply(candidate.id, named.version, 200)
  assert.equal(applied.items[0].type, 'VIDEO')
  assert.equal(applied.items[0].id, card.id)
  assert.equal(applied.items[0].sourceId, candidate.id)
  assert.deepEqual(applied.items[0].imageNames, { [originalName]: '品牌宣传片' })
  assert.deepEqual(applied.imageVersions[card.id], [{ sourceType: 'TASK', sourceId: original.id, mediaIndex: 0 }])
  const names = { [originalName]: '原始视频', [`TASK:${candidate.id}:0`]: '冰雾宣传片' }
  const renamed = await saveNames(applied, names)
  assert.deepEqual((await owner(projectPath)).items[0].imageNames, names)
  const restored = await owner(endpoint + '/undo', post({
    version: renamed.version, itemId: card.id, expectedTaskId: candidate.id,
  }))
  assert.deepEqual(restored.items, [{ ...card, imageNames: { [originalName]: '原始视频' } }])
  await admin('/model-revisions/' + draft.id + '/suspend', post({ reason }))
}
