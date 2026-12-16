import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { largePng } from './reference-images.mjs'

export async function verifyCommerceSkill({ owner, other, complete, runWorker, ffmpeg }) {
  const createProject = title => owner('/canvas/projects', { method: 'POST', body: { title }, status: 201 })
  const project = await createProject('技能广场项目')
  const unrelated = await createProject('另一个项目')
  const projectPath = '/canvas/projects/' + project.id
  const balance = async () => (await owner('/me')).credits
  const post = (body, status, key) => ({ method: 'POST', body, status,
    ...(key ? { headers: { 'Idempotency-Key': key } } : {}) })
  const submit = (quoteId, status = 202, key = randomUUID(), canvasProjectId) =>
    owner('/generation/tasks', post({ quoteId, ...(canvasProjectId ? { canvasProjectId } : {}) }, status, key))
  const draft = async (type, model, options, index = 0) => owner('/generation/quotes', post({
    type, mode: model.mode, modelId: model.id, prompt: 'Skill fixture source ' + index,
    params: { ratio: model.specs.ratios[0], quality: model.specs.qualities[0], quantity: 1,
      ...(type === 'VIDEO' ? { duration: model.specs.durations[0] } : {}), ...(options ? { commerce: options } : {}) },
  }, 200))
  const brand = { brandText: 'Commerce', brandStyle: 'LIGHT', logoPosition: 'TOP_RIGHT', logoSize: 'SMALL' }
  const options = await owner('/generation/commerce/options')
  const types = ffmpeg ? ['IMAGE', 'VIDEO'] : ['IMAGE']
  for (const type of types) {
    const isImage = type === 'IMAGE'
    const modelName = isImage ? '图片清晰度报价测试' : '独立时长报价测试'
    const model = (await owner('/generation/models?type=' + type + '&mode=HIGH_SPEED')).find(entry => entry.name === modelName)
    assert.ok(model)
    const base = await draft(type, model)
    const sourceTask = await submit(base.quoteId, 202, randomUUID(), project.id)
    const sourceImage = isImage ? largePng(512, 512) : null
    await complete(sourceTask.id, type, sourceImage)
    const canvas = await owner(projectPath)
    const source = canvas.items.find(item => item.sourceId === sourceTask.id)
    assert.ok(source)

    const commerce = isImage ? brand : { musicTrack: 'WARM' }
    const request = { itemId: source.id, sourceId: source.sourceId, mediaIndex: 0, commerce }
    const quoteAt = (path, body, status = 200, account = owner) =>
      account(path + '/commerce/quotes', post(body, status))
    await quoteAt(projectPath, request, 404, other)
    await quoteAt('/canvas/projects/' + unrelated.id, request, 409)
    await quoteAt(projectPath, { ...request, sourceId: randomUUID() }, 409)
    const before = await balance()
    const quote = await quoteAt(projectPath, request)
    const fee = isImage ? options.prices.logo : options.prices.music
    assert.equal(quote.generationPoints, 0)
    assert.equal(quote.commercePoints, fee)
    assert.equal(quote.points, fee)
    assert.equal(quote.commerceRecompose, true)

    const key = randomUUID()
    const pending = await submit(quote.quoteId, 202, key)
    assert.equal((await submit(quote.quoteId, 202, key)).id, pending.id)
    assert.equal(await balance(), before - fee)
    assert.equal(pending.commerceSource.sourceId, sourceTask.id)
    assert.equal(pending.commerceSource.generationMode, 'HIGH_SPEED')
    const finished = await runWorker(owner, pending.id)
    assert.equal(finished.status, 'SUCCEEDED', finished.errorCode)
    assert.equal(await balance(), before - fee)
    const enhancedCanvas = await owner(projectPath)
    assert.deepEqual(enhancedCanvas.items.find(item => item.id === source.id), source)
    const enhanced = enhancedCanvas.items.find(item => item.sourceId === pending.id)
    assert.ok(enhanced)
    assert.equal(enhanced.label, '电商增强')
    assert.equal(finished.prompt, sourceTask.prompt)
    assert.deepEqual(enhancedCanvas.imageVersions[enhanced.id], [{
      sourceType: 'TASK', sourceId: sourceTask.id, mediaIndex: 0,
    }])
    assert.notEqual(enhanced.id, source.id)
    const result = await owner('/generation/tasks/' + pending.id + '/media/0', { raw: true, status: 200 })
    if (isImage) {
      assert.equal(result.headers.get('content-type'), 'image/png')
      assert.notDeepEqual(result.bytes, sourceImage)
    } else {
      assert.equal(result.headers.get('content-type'), 'video/mp4')
      assert.equal(finished.videoEditSupported, true)
      const editQuote = await owner(projectPath + '/video-edits/quotes', post({
        itemId: enhanced.id, sourceId: pending.id, startMs: 0, endMs: 4000,
        instruction: 'Adjust the lighting in the first shot',
      }, 200))
      assert.equal(editQuote.mode, 'HIGH_SPEED')
      assert.equal(editQuote.commercePoints ?? 0, 0)
      assert.ok(editQuote.generationPoints > 0)
    }
    await other('/generation/tasks/' + pending.id + '/media/0', { status: 404 })

    if (isImage) {
      const editModels = await owner(projectPath + '/image-edits/models?itemId=' + enhanced.id + '&mode=ECONOMY')
      assert.equal(editModels.mode, 'HIGH_SPEED')
      assert.equal(editModels.modelLocked, true)
      assert.deepEqual(editModels.items.map(item => item.id), [model.id])
      const changedRequest = { itemId: enhanced.id, sourceId: pending.id, mediaIndex: 0,
        commerce: { ...brand, brandStyle: 'DARK', logoPosition: 'BOTTOM_LEFT' } }
      const secondQuote = await quoteAt(projectPath, changedRequest)
      const second = await submit(secondQuote.quoteId)
      const replaced = await runWorker(owner, second.id)
      assert.equal(replaced.status, 'SUCCEEDED', replaced.errorCode)
      assert.equal(await balance(), before - 2 * fee)
      const versions = await owner(projectPath)
      assert.ok(versions.items.some(item => item.sourceId === second.id))
      assert.ok(versions.items.some(item => item.sourceId === pending.id))
    }
  }
}
