import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'

const post = (body, status = 200, requestKey) => ({ method: 'POST', body, status,
  ...(requestKey ? { headers: { 'Idempotency-Key': requestKey } } : {}) })

const taskSource = sourceId => ({ sourceType: 'TASK', sourceId, mediaIndex: 0 })
const picture = (sourceId, label = 'Original') => ({
  id: randomUUID(), type: 'IMAGE', x: 125, y: -14, ...taskSource(sourceId), label,
})

export async function verifyCanvasImageEdits({ owner, other, admin, publisher, png, createOriginal, complete, setPlan, withLocalOwner }) {
  const reason = 'Isolated image edit fixture. No provider calls.'
  const connect = async (name, apiMode, baseUrl) => {
    const connection = await admin('/ai/providers', post({ name, apiMode, baseUrl, enabled: true, reason }))
    const apiKey = apiMode === 'TOKEN_PLAN' ? 'sk-sp-synthetic-canvas-test-key' : 'synthetic-canvas-test-key'
    return admin('/ai/providers/' + connection.id + '/credential',
      post({ apiKey, version: connection.version, reason }))
  }
  const imageProvider = await connect('Canvas test Qwen', 'TOKEN_PLAN', 'https://token-plan.maas.qianwenaiapi.com')
  const promptProvider = await connect('Canvas test vision', 'OPENAI_COMPATIBLE', 'https://api.openai.com/v1')
  const publish = async fields => {
    const draft = await admin('/model-revisions', post({ ...fields, reason }))
    await publisher('/model-revisions/' + draft.id + '/publish', post({ reason }))
    return draft
  }
  const imageFields = {
    tier: 'BASIC', type: 'IMAGE', mode: 'ECONOMY', cost: 5, ratio: '1:1', quality: '1K',
    providerConnectionId: imageProvider.id, providerModel: 'qwen-image-3.0-pro',
  }
  await admin('/model-revisions', post({ ...imageFields, name: 'Retired specialty editor', imageLocalEdit: true, reason }, 400))
  const basicDraft = await publish({ ...imageFields, name: 'Canvas economy image' })
  const alternateDraft = await publish({ ...imageFields, name: 'Alternate canvas economy image', cost: 4 })
  const speedDraft = await publish({ ...imageFields, name: 'Canvas high speed image', mode: 'HIGH_SPEED', tier: 'PRO', cost: 7 })
  const getOrdinary = async (draft, mode) => {
    const model = (await owner('/generation/models?type=IMAGE&mode=' + mode)).find(model => model.name === draft.name)
    assert.ok(model, 'Published regular image model must appear in the generation catalog')
    assert.equal(model.referenceImageSupported, true)
    return model
  }
  const economy = await getOrdinary(basicDraft, 'ECONOMY')
  const alternate = await getOrdinary(alternateDraft, 'ECONOMY')
  const speed = await getOrdinary(speedDraft, 'HIGH_SPEED')

  const original = await createOriginal(economy)
  const speedOriginal = await createOriginal(speed)
  const project = await owner('/canvas/projects', post({ title: 'Image edit version chain fixture' }, 201))
  const projectPath = '/canvas/projects/' + project.id
  const endpoint = projectPath + '/image-edits'
  const item = picture(original)
  const speedItem = picture(speedOriginal, 'High speed original')
  const savedItems = [item, speedItem]
  const save = (snapshot, items, account = owner) =>
    account(projectPath, { method: 'PUT', body: { version: snapshot.version, title: snapshot.title, items } })
  const modelList = (mode, card = item, account = owner) =>
    account(endpoint + '/models?' + new URLSearchParams({ mode, itemId: card.id }))
  let current = await save(project, savedItems)
  const expectOrigin = async (mode, card, model) => {
    const list = await modelList(mode, card)
    assert.equal(list.mode, model.mode)
    assert.equal(list.modelLocked, true)
    assert.deepEqual(list.items.map(value => value.id), [model.id])
  }
  await expectOrigin('HIGH_SPEED', item, economy)
  await expectOrigin('ECONOMY', speedItem, speed)
  const request = {
    itemId: item.id, ...taskSource(original), modelId: economy.id, mode: 'HIGH_SPEED',
    rect: { x: 0, y: 0, width: 1, height: 1, imageWidth: 1, imageHeight: 1 }, instruction: 'Change the selected pixel',
  }
  const requestQuote = (changes = {}, status = 200, account = owner) =>
    account(endpoint + '/quotes', post({ ...request, ...changes }, status))
  const submit = (quoted, key = randomUUID(), status = 202, account = owner) =>
    account('/generation/tasks', post({ quoteId: quoted.quoteId }, status, key))
  const taskPath = task => '/generation/tasks/' + task.id
  const scoped = endpoint + '?itemId=' + item.id

  await other(endpoint + '/models', { status: 404 })
  await other(endpoint + '/quotes', post(request, 404))
  await requestQuote({ rect: { ...request.rect, width: 2 } }, 400)
  assert.equal((await requestQuote({ rect: { ...request.rect, imageWidth: 2 } }, 400)).code, 'CANVAS_EDIT_INPUT_INVALID')
  assert.equal((await requestQuote({ modelId: alternate.id }, 409)).code, 'CANVAS_EDIT_MODEL_CHANGED')
  assert.equal((await requestQuote({ modelId: speed.id }, 403)).code, 'MODEL_UNAVAILABLE')
  assert.equal((await requestQuote({}, 409)).code, 'VISION_MODEL_UNAVAILABLE')
  const visionDraft = await publish({
    name: 'Canvas vision understanding', tier: 'BASIC', type: 'PROMPT', mode: 'HIGH_SPEED', cost: 2,
    providerConnectionId: promptProvider.id, providerModel: 'fixture-vision', imageInput: true, ratio: '1:1', quality: 'TEXT',
  })

  const staleQuote = await requestQuote()
  current = await save(current, [speedItem])
  assert.equal((await submit(staleQuote, randomUUID(), 409)).code, 'CANVAS_EDIT_SOURCE_CHANGED')
  current = await save(current, savedItems)
  const pointsBefore = (await owner('/me')).credits
  const failed = await submit(await requestQuote())
  assert.equal((await owner('/wallet')).held, '7')
  const duplicate = await requestQuote()
  assert.equal((await submit(duplicate, randomUUID(), 409)).code, 'CANVAS_EDIT_ACTIVE')
  complete(failed.id, null)
  assert.equal((await owner(taskPath(failed))).status, 'FAILED')
  assert.equal((await owner('/me')).credits, pointsBefore)
  assert.equal((await owner('/wallet')).held, '0')
  assert.deepEqual(await owner(projectPath), current)

  const billed = await requestQuote()
  assert.equal(billed.mode, 'ECONOMY')
  assert.equal(billed.generationPoints, 5)
  assert.equal(billed.referenceAnalysisPoints, 2)
  assert.equal(billed.points, 7)
  const requestKey = randomUUID()
  const first = await submit(billed, requestKey)
  assert.equal(first.modelId, economy.id)
  assert.equal(first.canvasProjectId, project.id)
  assert.equal(first.imageEdit.autoReplace, true)
  assert.equal(first.imageEdit.itemId, item.id)
  assert.deepEqual(first.imageEdit.rect, request.rect)
  assert.deepEqual(first.params, { ratio: '1:1', quality: '1K', quantity: 1 })
  assert.equal((await submit(billed, requestKey)).id, first.id)
  complete(first.id, png)
  const finished = await owner(taskPath(first))
  assert.equal(finished.status, 'SUCCEEDED')
  assert.equal(finished.storageState, 'SAVED')
  assert.equal((await owner('/me')).credits, pointsBefore - 7)
  assert.equal((await owner('/wallet')).held, '0')
  const once = await owner(projectPath)
  assert.equal(once.version, current.version + 1)
  assert.deepEqual(once.items, [{ ...item, sourceId: first.id }, speedItem])
  assert.deepEqual(once.imageVersions[item.id], [taskSource(original)])
  assert.deepEqual((await owner(scoped)).previousSource, taskSource(original))
  await expectOrigin('HIGH_SPEED', item, economy)

  const second = await submit(await requestQuote({ sourceId: first.id }))
  complete(second.id, png)
  const twice = await owner(projectPath)
  assert.deepEqual(twice.items, [{ ...item, sourceId: second.id }, speedItem])
  assert.deepEqual(twice.imageVersions[item.id], [taskSource(original), taskSource(first.id)])
  assert.equal((await owner('/me')).credits, pointsBefore - 14)
  const restored = await owner(endpoint + '/undo', post({
    version: twice.version, itemId: item.id, expectedTaskId: second.id,
  }))
  assert.deepEqual(restored.items, once.items)
  assert.deepEqual(restored.imageVersions[item.id], [taskSource(original)])

  const orphan = await submit(await requestQuote({ sourceId: first.id }))
  const moved = await save(restored, [speedItem])
  complete(orphan.id, png)
  assert.deepEqual(await owner(projectPath), moved)
  assert.equal((await owner(taskPath(orphan))).storageState, 'TEMPORARY')
  const recovered = await owner(endpoint + '/' + orphan.id + '/apply', post({ version: moved.version, action: 'ADD' }))
  assert.equal(recovered.items.at(-1).sourceId, orphan.id)

  const speedRequest = { itemId: speedItem.id, sourceId: speedOriginal, modelId: speed.id, mode: 'ECONOMY' }
  const speedQuote = await requestQuote(speedRequest)
  assert.equal(speedQuote.mode, 'HIGH_SPEED')
  assert.equal(speedQuote.points, 9)

  await withLocalOwner(async localOwner => {
    const uploaded = await localOwner('/assets/reference-images', { method: 'POST', binaryBody: png, status: 201 })
    const reference = { id: randomUUID(), type: 'IMAGE', x: 40, y: 65, sourceType: 'REFERENCE', sourceId: uploaded.id }
    try {
      const uploadedProject = await save(recovered, [...recovered.items, reference], localOwner)
      const list = await modelList('ECONOMY', reference, localOwner)
      assert.equal(list.mode, 'ECONOMY')
      assert.equal(list.modelLocked, false)
      assert.ok(list.items.some(model => model.id === alternate.id))
      const uploadedQuote = await requestQuote({ itemId: reference.id, sourceType: 'REFERENCE',
        sourceId: uploaded.id, modelId: alternate.id, mode: 'ECONOMY' }, 200, localOwner)
      assert.equal(uploadedQuote.points, 6)
      const uploadedEdit = await submit(uploadedQuote, randomUUID(), 202, localOwner)
      complete(uploadedEdit.id, png)
      const withUpload = await localOwner(projectPath)
      assert.equal(withUpload.version, uploadedProject.version + 1)
      assert.equal(withUpload.items.at(-1).sourceId, uploadedEdit.id)
      assert.deepEqual(withUpload.imageVersions[reference.id],
        [{ sourceType: 'REFERENCE', sourceId: uploaded.id, mediaIndex: 0 }])
      await localOwner('/assets/reference-images/' + uploaded.id, { method: 'DELETE', status: 409 })
      const inherited = await modelList('HIGH_SPEED', reference, localOwner)
      assert.equal(inherited.modelLocked, true)
      assert.deepEqual(inherited.items.map(model => model.id), [alternate.id])
    } finally {
      const latest = await localOwner(projectPath)
      if (latest.items.some(card => card.id === reference.id)) {
        await save(latest, latest.items.filter(card => card.id !== reference.id), localOwner)
      }
      await localOwner('/assets/reference-images/' + uploaded.id, { method: 'DELETE', status: 204 })
    }
  })

  const assetPath = projectPath + '/assets'
  const uploaded = await owner(assetPath, { method: 'POST', binaryBody: png, status: 201 })
  const uploadSource = { sourceType: 'UPLOAD', sourceId: uploaded.id, mediaIndex: 0 }
  const uploadNameKey = `UPLOAD:${uploaded.id}:0`
  const uploadCard = { ...picture(uploaded.id, 'Uploaded product photo'), sourceType: 'UPLOAD',
    imageNames: { [uploadNameKey]: '首版商品图' } }
  delete uploadCard.mediaIndex
  const beforeUpload = await owner(projectPath)
  await save(beforeUpload, [...beforeUpload.items, uploadCard])
  const uploadModels = await modelList('ECONOMY', uploadCard)
  assert.equal(uploadModels.modelLocked, false)
  assert.ok(uploadModels.items.some(model => model.id === alternate.id))

  const assetFields = { referenceAssetId: uploaded.id, referenceAssetProjectId: project.id }
  const generationRequest = {
    ...assetFields, type: 'IMAGE', mode: 'ECONOMY', modelId: alternate.id, prompt: 'Create a product photo from this reference',
    params: { ratio: '1:1', quality: '1K', quantity: 1 },
  }
  const sibling = await owner('/canvas/projects', post({ title: 'Another project' }, 201))
  await owner('/generation/quotes', post({ ...generationRequest, referenceAssetProjectId: sibling.id }, 404))
  const siblingWithReference = await owner('/canvas/projects/' + sibling.id, { method: 'PUT', body: {
    version: sibling.version, title: sibling.title, items: [{ ...uploadCard, id: randomUUID() }],
  } })
  assert.equal((await owner('/generation/quotes', post({ ...generationRequest, referenceAssetProjectId: sibling.id }))).points, 6)
  await owner('/canvas/projects/' + sibling.id, { method: 'PUT', body: {
    version: siblingWithReference.version, title: sibling.title, items: [],
  } })
  await other('/generation/quotes', post(generationRequest, 404))
  const regularQuote = await owner('/generation/quotes', post(generationRequest))
  assert.equal(regularQuote.points, 6)
  await submit(regularQuote, randomUUID(), 400)
  await owner('/generation/tasks', post({ quoteId: regularQuote.quoteId, canvasProjectId: sibling.id }, 400, randomUUID()))
  const regular = await owner('/generation/tasks',
    post({ quoteId: regularQuote.quoteId, canvasProjectId: project.id }, 202, randomUUID()))
  assert.equal(regular.canvasProjectId, project.id)
  assert.equal(regular.referenceAssetId, uploaded.id)
  assert.equal(regular.referenceAssetProjectId, project.id)
  complete(regular.id, png, png)
  assert.equal((await owner(taskPath(regular))).status, 'SUCCEEDED')

  const editQuote = await requestQuote({ ...uploadSource, itemId: uploadCard.id, modelId: alternate.id, mode: 'ECONOMY' })
  const uploadedEdit = await submit(editQuote)
  complete(uploadedEdit.id, png, png)
  const afterUploadEdit = await owner(projectPath)
  const editedCard = afterUploadEdit.items.find(card => card.id === uploadCard.id)
  assert.equal(editedCard.sourceId, uploadedEdit.id)
  assert.equal(editedCard.imageNames[uploadNameKey], '首版商品图')
  assert.deepEqual(afterUploadEdit.imageVersions[uploadCard.id], [uploadSource])
  await owner(assetPath + '/' + uploaded.id, { method: 'DELETE', status: 409 })

  const editedNameKey = `TASK:${uploadedEdit.id}:0`
  const editNames = imageNames => afterUploadEdit.items.map(card => card.id === editedCard.id ? { ...card, imageNames } : card)
  const saveRejected = imageNames => owner(projectPath, { method: 'PUT', status: 400, body: {
    version: afterUploadEdit.version, title: afterUploadEdit.title, items: editNames(imageNames),
  } })
  await saveRejected({ [uploadNameKey]: '香'.repeat(11) })
  await saveRejected({ [editedNameKey]: '📦'.repeat(11) })
  await saveRejected({ [`TASK:${randomUUID()}:0`]: '未知版本' })
  const names = { [editedNameKey]: '📦'.repeat(10), [uploadNameKey]: '历史原图' }
  const renamed = await save(afterUploadEdit, editNames(names))
  const reread = await owner(projectPath)
  assert.deepEqual(reread.items.find(card => card.id === uploadCard.id).imageNames, names)
  assert.deepEqual(renamed.imageVersions[uploadCard.id], [uploadSource])
  const legacy = await save(reread, reread.items.map(({ imageNames, ...card }) => card))
  assert.deepEqual(legacy.items.find(card => card.id === uploadCard.id).imageNames, names)
  const uploadUndo = await owner(endpoint + '/undo', post({
    version: legacy.version, itemId: uploadCard.id, expectedTaskId: uploadedEdit.id,
  }))
  const restoredUpload = uploadUndo.items.find(card => card.id === uploadCard.id)
  assert.equal(restoredUpload.sourceId, uploadCard.sourceId)
  assert.equal(restoredUpload.label, uploadCard.label)
  assert.equal(restoredUpload.imageNames[uploadNameKey], '历史原图')

  await setPlan('BASIC')
  const blocked = await modelList('ECONOMY', speedItem)
  assert.equal(blocked.mode, 'HIGH_SPEED')
  assert.equal(blocked.modelLocked, true)
  assert.deepEqual(blocked.items, [])
  assert.equal((await requestQuote(speedRequest, 403)).code, 'MODE_NOT_ALLOWED')
  assert.equal((await submit(speedQuote, randomUUID(), 403)).code, 'MODE_NOT_ALLOWED')
  for (const draft of [basicDraft, alternateDraft, speedDraft, visionDraft]) {
    await admin('/model-revisions/' + draft.id + '/suspend', post({ reason }))
  }
}
