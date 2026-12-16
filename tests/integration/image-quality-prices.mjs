import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'

const post = (body, status, headers) => ({ method: 'POST', body, status, headers })
const option = (quality, points, enabled = true, supported = true) => ({ quality, points, enabled, supported })
const ratios = ['1:1', '3:2', '2:3', '4:3', '3:4', '5:4', '4:5', '16:9', '9:16', '21:9', '9:21']

export async function verifyImageQualityPrices({ admin, publisher, customer, providerId }) {
  const draft = {
    name: '图片清晰度报价测试', type: 'IMAGE', mode: 'ECONOMY', tier: 'PRO',
    providerModel: 'qwen-image-3.0-pro', providerConnectionId: providerId,
    reason: 'Verify image quality pricing',
  }
  for (const imageSpecs of [
    [option('1K', 3, true, false)],
    [option('1K', null)],
    [option('1K', 3.501)],
    [option('1K', 3), option('1K', 7)],
    [option('8K', 12)],
  ]) {
    await admin('/model-revisions', post({ ...draft, imageSpecs }, 400))
  }

  const economy = [option('1K', 3), option('2K', 8.25), option('4K', 16)]
  const fast = [option('1K', 6), option('2K', 19)]
  const limited = [option('1K', 2), option('2K', 5, false)]
  const revisions = [
    { ...draft, imageSpecs: economy },
    { ...draft, mode: 'HIGH_SPEED', imageSpecs: fast },
    { ...draft, name: '部分开放的图片模型', imageSpecs: limited },
    { ...draft, name: '暂未开放的图片模型', imageSpecs: [option('1K', null, false)] },
    { ...draft, name: '原有图片规格', quality: '2K', cost: 11, ratio: '16:9', ratios: ['16:9'] },
  ]
  for (const config of revisions) {
    const model = await admin('/model-revisions', post(config))
    if (config.imageSpecs) assert.deepEqual(model.imageSpecs, config.imageSpecs)
    await publisher('/model-revisions/' + model.id + '/publish', post({ reason: 'Review image pricing' }))
  }

  const compatible = await admin('/ai/providers', post({
    name: 'Square format fixture', apiMode: 'OPENAI_COMPATIBLE', baseUrl: 'https://api.openai.com/v1',
    enabled: true, reason: 'Test automatic framing for a square upstream output',
  }))
  await admin('/ai/providers/' + compatible.id + '/credential', post({
    apiKey: 'synthetic-fixture-credential', version: compatible.version, reason: 'Configure synthetic image credential',
  }))
  const squareDraft = await admin('/model-revisions', post({
    ...draft, name: '固定正方形上游图片', providerConnectionId: compatible.id, providerModel: 'fixture-image',
    imageSpecs: [option('1K', 3)],
  }))
  await publisher('/model-revisions/' + squareDraft.id + '/publish', post({ reason: 'Review square upstream image' }))

  const models = mode => customer('/generation/models?type=IMAGE&mode=' + mode)
  const economyModels = await models('ECONOMY')
  const low = economyModels.find(item => item.name === draft.name)
  const fastModel = (await models('HIGH_SPEED')).find(item => item.name === draft.name)
  const restricted = economyModels.find(item => item.name === '部分开放的图片模型')
  const legacy = economyModels.find(item => item.name === '原有图片规格')
  const square = economyModels.find(item => item.name === '固定正方形上游图片')
  const publicOptions = items => items.filter(item => item.enabled).map(({ quality, points }) => ({ quality, points }))
  assert.deepEqual(low.specs.imageOptions, publicOptions(economy))
  assert.deepEqual(low.specs.ratios, ratios)
  assert.deepEqual(low.specs.nativeRatios, ratios)
  assert.deepEqual(low.specs.durations, [])
  assert.deepEqual(fastModel.specs.imageOptions, publicOptions(fast))
  assert.deepEqual(fastModel.specs.ratios, ratios)
  assert.deepEqual(restricted.specs.imageOptions, publicOptions(limited))
  assert.deepEqual(restricted.specs.qualities, ['1K'])
  assert.deepEqual(legacy.specs.qualities, ['2K'])
  assert.deepEqual(legacy.specs.ratios, ['16:9', ...ratios.filter(ratio => ratio !== '16:9')])
  assert.deepEqual(square.specs.ratios, ratios)
  assert.deepEqual(square.specs.nativeRatios, ['1:1'])
  assert.equal(economyModels.some(item => item.name === '暂未开放的图片模型'), false)

  const quote = (model, quality, status, ratio = '1:1') => customer('/generation/quotes', post({
    type: 'IMAGE', mode: model.mode, modelId: model.id, prompt: 'Synthetic product photograph',
    params: { ratio, quality, quantity: 1 },
  }, status))
  assert.equal((await quote(low, '1K')).generationPoints, 3)
  assert.equal((await quote(low, '2K')).generationPoints, 8.25)
  assert.equal((await quote(low, '4K', 200, '9:21')).generationPoints, 16)
  assert.equal((await quote(low, '4K', 200, '21:9')).generationPoints, 16)
  await quote(low, '4K', 400, 'adaptive')
  assert.equal((await quote(fastModel, '2K', 200, '21:9')).generationPoints, 19)
  assert.equal((await quote(fastModel, '2K')).generationPoints, 19)
  assert.equal((await quote(legacy, '2K')).generationPoints, 11)
  await quote(restricted, '2K', 400)
  await customer('/generation/quotes', post({ type: 'IMAGE', mode: low.mode, modelId: low.id,
    prompt: 'Synthetic product photograph', params: { ratio: '1:1', quality: '2K', quantity: 2 } }, 400))
  const estimate = '/generation/pricing?type=IMAGE&mode=ECONOMY&modelId='
  assert.equal((await customer(estimate + low.id + '&quality=2K')).points, 8.25)
  await customer(estimate + restricted.id + '&quality=2K', { status: 400 })

  const quote2K = await quote(low, '2K')
  const available = (await customer('/me')).credits
  const task = await customer('/generation/tasks', post({ quoteId: quote2K.quoteId }, 202, { 'Idempotency-Key': randomUUID() }))
  assert.equal(task.points, 8.25)
  assert.equal(task.params.quality, '2K')
  assert.equal(task.params.quantity, 1)
  assert.equal((await customer('/me')).credits, available - 8.25)
  await customer('/generation/tasks/' + task.id + '/cancel', post({}))
  assert.equal((await customer('/me')).credits, available)

  const squareQuote = await quote(square, '1K', 200, '9:21')
  assert.equal(squareQuote.generationPoints, 3)
  const portraitTask = await customer('/generation/tasks', post({ quoteId: squareQuote.quoteId }, 202, { 'Idempotency-Key': randomUUID() }))
  assert.deepEqual(portraitTask.params, { ratio: '9:21', quality: '1K', quantity: 1 })
  await customer('/generation/tasks/' + portraitTask.id + '/cancel', post({}))
  assert.equal((await customer('/me')).credits, available)

  const route = await admin('/ai/providers', post({
    name: 'Image spec provider route', apiMode: 'ARK', baseUrl: 'https://ark.cn-beijing.volces.com',
    enabled: true, reason: 'Test image model protocol validation',
  }))
  const credentialed = await admin('/ai/providers/' + route.id + '/credential', post({
    apiKey: 'synthetic-fixture-credential', version: route.version, reason: 'Configure synthetic image credential',
  }))
  const arkDraft = await admin('/model-revisions', post({
    ...draft, name: 'Ark image draft for a changed route', providerConnectionId: route.id,
    providerModel: 'ep-fixture-image', imageSpecs: [option('2K', 10)],
  }))
  await admin('/ai/providers/' + route.id + '/update', post({
    name: route.name, apiMode: 'TOKEN_PLAN', baseUrl: 'https://token-plan.maas.qianwenaiapi.com',
    enabled: true, version: credentialed.version, reason: 'Verify old model cannot publish to incompatible protocol',
  }))
  await publisher('/model-revisions/' + arkDraft.id + '/publish', post({ reason: 'Review changed image provider route' }, 400))
}
