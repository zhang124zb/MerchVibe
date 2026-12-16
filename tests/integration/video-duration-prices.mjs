import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'

export const economyFiveSecondPrice = 3.5

const durations = [5, 10, 15, 20, 25, 30]
const post = (body, status, headers) => ({ method: 'POST', body, status, headers })
const option = (quality, duration, points, enabled = true, supported = true) => ({ quality, duration, points, supported, enabled })

export async function verifyVideoDurationPrices({ admin, publisher, customer, providerId }) {
  const modelDraft = {
    name: '独立时长报价测试', type: 'VIDEO', mode: 'ECONOMY', tier: 'PRO',
    providerModel: 'wan3.0-video', providerConnectionId: providerId,
    cost: 2, quality: '480P', duration: 5, reason: 'Verify video duration pricing',
  }
  const longPrice = 12.5
  const economy = [
    option('480P', 5, economyFiveSecondPrice),
    ...durations.slice(1, -1).map((duration, i) => option('480P', duration, (i + 2) * 2)),
    option('480P', 30, longPrice),
    option('720P', 10, 14),
    option('720P', 30, 25, false),
    option('1080P', 5, null, false, false),
  ]
  for (const videoSpecs of [
    [option('480P', 25, 10, true, false)],
    [option('480P', 25, null)],
    [option('480P', 5, 2), option('480P', 5, 3)],
    [option('480P', 5, 2.501)],
    [option('480P', 5, JSON.rawJSON('3.500'))],
    [option('480P', 5.5, 2)],
    [option('480P', 31, 10)],
    [option('480P', 60, 10)],
  ]) {
    await admin('/model-revisions', post({ ...modelDraft, videoSpecs }, 400))
  }
  const ratios = ['16:9', 'adaptive', '1:1', '9:16', '4:3', '3:4', '21:9']
  const low = await admin('/model-revisions', post({
    ...modelDraft, videoSpecs: [{ ...economy[0], points: JSON.rawJSON(economyFiveSecondPrice.toFixed(2)) }, ...economy.slice(1)],
    videoDefaults: { quality: '720P', duration: 10 },
  }))
  await admin('/model-revisions', post({ ...modelDraft, videoSpecs: economy,
    videoDefaults: { quality: '720P', duration: 30 } }, 400))
  assert.ok(low.videoSpecs.some(item => item.quality === '720P' && item.duration === 30 && item.supported && !item.enabled))
  const fast = await admin('/model-revisions', post({
    ...modelDraft, mode: 'HIGH_SPEED', videoSpecs: [option('480P', 5, 7), option('480P', 30, 31)],
  }))
  const legacy = await admin('/model-revisions', post({ ...modelDraft, name: '原有视频规格测试', duration: 4, cost: 9 }))
  for (const draft of [low, fast, legacy]) {
    await publisher('/model-revisions/' + draft.id + '/publish', post({ reason: 'Review duration pricing' }))
  }

  const models = (mode) => customer('/generation/models?type=VIDEO&mode=' + mode)
  const economyModels = await models('ECONOMY')
  const economyModel = economyModels.find(item => item.name === modelDraft.name)
  const legacyModel = economyModels.find(item => item.name === '原有视频规格测试')
  const fastModel = (await models('HIGH_SPEED')).find(item => item.name === modelDraft.name)
  assert.ok(economyModel && fastModel)
  assert.deepEqual(economyModel.specs.ratios, ratios)
  assert.deepEqual(new Set(economyModel.specs.nativeRatios), new Set(ratios))
  assert.deepEqual(fastModel.specs.ratios, ratios)
  assert.deepEqual(legacyModel.specs.ratios, ratios)
  assert.notEqual(economyModel.id, fastModel.id)
  assert.deepEqual(economyModel.specs.videoOptions.map(item => [item.quality, item.duration, item.points]).sort(),
    economy.filter(item => item.enabled).map(item => [item.quality, item.duration, item.points]).sort())
  assert.deepEqual(economyModel.specs.combinations, economyModel.specs.videoOptions.map(({ quality, duration }) => ({ quality, duration })))
  assert.deepEqual(economyModel.specs.defaults, { quality: '720P', duration: 10 })
  assert.deepEqual(legacyModel.specs.defaults, { quality: '480P', duration: 4 })
  assert.deepEqual(fastModel.specs.videoOptions.map(item => [item.duration, item.points]).sort((a, b) => a[0] - b[0]), [[5, 7], [30, 31]])

  const quote = (model, quality, duration, raw = false, ratio = '16:9') => customer('/generation/quotes', {
    ...post({ type: 'VIDEO', mode: model.mode, modelId: model.id, prompt: 'Synthetic short product clip',
      params: { ratio, quality, duration, quantity: 1 } }),
    raw,
  })
  for (const [i, duration] of durations.entries()) {
    const price = await quote(economyModel, '480P', duration)
    assert.equal(price.points, economy[i].points)
    assert.equal(price.generationPoints, economy[i].points)
  }
  assert.equal((await quote(economyModel, '720P', 10)).points, 14)
  assert.equal((await quote(fastModel, '480P', 30)).points, 31)
  assert.equal((await quote(economyModel, '480P', 30, false, 'adaptive')).points, longPrice)
  assert.equal((await quote(economyModel, '480P', 30, false, '21:9')).points, longPrice)
  assert.equal((await quote(fastModel, '480P', 30, false, 'adaptive')).points, 31)
  assert.equal((await quote(fastModel, '480P', 30, true, '9:21')).status, 400)
  assert.deepEqual(legacyModel.specs.durations, [4])
  assert.equal((await quote(legacyModel, '480P', 4)).points, 9)
  const estimatePath = '/generation/pricing?type=VIDEO&mode=ECONOMY&modelId=' + economyModel.id
  assert.equal((await customer(estimatePath + '&quality=720P&duration=10')).points, 14)
  await customer(estimatePath + '&quality=720P&duration=30', { status: 400 })
  for (const [quality, duration] of [['720P', 30], ['1080P', 5], ['480P', 12]]) {
    const rejected = await quote(economyModel, quality, duration, true)
    assert.equal(rejected.status, 400)
    assert.equal(rejected.value.code, 'MODEL_SPEC_NOT_SUPPORTED')
    assert.match(rejected.value.message, /可用组合/)
  }

  const quote30 = await quote(economyModel, '480P', 30, false, '21:9')
  const credits = (await customer('/me')).credits
  const queued = await customer('/generation/tasks', post({ quoteId: quote30.quoteId }, 202, { 'Idempotency-Key': randomUUID() }))
  assert.equal(queued.points, longPrice)
  assert.equal(queued.params.duration, 30)
  assert.equal(queued.params.ratio, '21:9')
  assert.equal((await customer('/me')).credits, credits - longPrice)
  await customer('/generation/tasks/' + queued.id + '/cancel', post({}))
  assert.equal((await customer('/me')).credits, credits)
}

export async function verifyDecimalVideoSettlement({ customer, finish }) {
  const models = await customer('/generation/models?type=VIDEO&mode=ECONOMY')
  const model = models.find(item => item.name === '独立时长报价测试')
  assert.ok(model)

  async function verifyWallet(available, held) {
    const wallet = await customer('/wallet')
    assert.equal(wallet.available, available)
    assert.equal(wallet.held, held)
    assert.equal((await customer('/me')).credits, Number(available))
    return wallet.entries.filter(entry => entry.kind === 'CONSUMPTION')
  }

  assert.deepEqual(await verifyWallet('10', '0'), [])
  for (const status of ['CANCELED', 'FAILED', 'SUCCEEDED']) {
    const quote = await customer('/generation/quotes', post({
      type: 'VIDEO', mode: model.mode, modelId: model.id, prompt: 'Synthetic balance settlement',
      params: { ratio: '16:9', quality: '480P', duration: 5, quantity: 1 },
    }))
    assert.equal(quote.points, 3.5)
    const request = post({ quoteId: quote.quoteId }, 202, { 'Idempotency-Key': randomUUID() })
    const task = await customer('/generation/tasks', request)
    assert.equal(task.points, 3.5)
    assert.equal((await customer('/generation/tasks', request)).id, task.id)
    assert.deepEqual(await verifyWallet('6.5', '3.5'), [])

    if (status === 'CANCELED') {
      const cancel = '/generation/tasks/' + task.id + '/cancel'
      assert.equal((await customer(cancel, post({}))).status, status)
      assert.equal((await customer(cancel, post({}))).status, status)
    } else {
      await finish(task.id, status === 'FAILED')
    }
    assert.equal((await customer('/generation/tasks/' + task.id)).status, status)
    const captured = status === 'SUCCEEDED'
    const entries = await verifyWallet(captured ? '6.5' : '10', '0')
    assert.deepEqual(entries.map(({ points, generationType }) => [points, generationType]),
      captured ? [['3.5', 'VIDEO']] : [])
  }
}
