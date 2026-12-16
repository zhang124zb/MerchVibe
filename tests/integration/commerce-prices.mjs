import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'

const skill = '/skills/commerce'
const post = (body, status = 200, headers) => ({ method: 'POST', body, status, headers })
const put = (body, status = 200) => ({ method: 'PUT', body, status })

export async function verifyCommercePrices({ owner, admin, publisher, guest }) {
  const options = async () => (await owner('/generation/commerce/options')).prices
  const initial = await admin(skill)
  assert.equal(initial.published.revision, 0)
  assert.deepEqual(initial.published.prices, await options())
  assert.equal(initial.draft, null)

  const prices = { captions: 2.25, advancedStyle: 3, logo: 4.5, music: 5, voiceover: 6 }
  const draftBody = { expectedPublishedRevision: initial.published.revision, expectedDraftRevision: null, prices }
  const reason = 'Publish fixture commerce rates ' + randomUUID()
  const review = (published, draft, explanation = reason) => ({
    expectedPublishedRevision: published, expectedDraftRevision: draft, reason: explanation,
  })
  await guest(skill, { status: 401 })
  await publisher(skill, { status: 403 })
  await publisher(skill + '/draft', put(draftBody, 403))
  await publisher(skill + '/publish', post(review(0, 1), 403))
  for (const logo of [0, 1.501, 1001, '4']) {
    await admin(skill + '/draft', put({ ...draftBody, prices: { ...prices, logo } }, 400))
  }

  const models = async type => owner('/generation/models?type=' + type + '&mode=ECONOMY')
  const model = (await models('VIDEO')).find(item => item.name === '独立时长报价测试')
  assert.ok(model)
  const generation = {
    type: 'VIDEO', mode: model.mode, modelId: model.id, prompt: '商品视频报价测试',
    params: { ratio: '16:9', quality: '480P', duration: 5, quantity: 1,
      commerce: { captions: ['随行好携带'], captionStyle: 'CALLOUT', brandText: '示例品牌', musicTrack: 'WARM' } },
  }
  const quote = (body = generation, status = 200) => owner('/generation/quotes', post(body, status))
  const submit = quoteId => owner('/generation/tasks', post({ quoteId }, 202, { 'Idempotency-Key': randomUUID() }))
  const cancel = id => owner('/generation/tasks/' + id + '/cancel', post({}))
  const balance = async () => (await owner('/me')).credits
  const breakdown = ({ commerceBreakdown }) =>
    Object.fromEntries(commerceBreakdown.map(item => [item.code, item.points]))
  const firstQuote = await quote()

  const saved = await admin(skill + '/draft', put(draftBody))
  assert.deepEqual(saved.published, initial.published)
  assert.deepEqual(saved.draft.prices, prices)
  assert.ok(saved.draft.revision > initial.published.revision)
  await admin(skill + '/draft', put(draftBody, 409))
  await admin(skill + '/publish', post(review(initial.published.revision, saved.draft.revision, ''), 400))
  assert.deepEqual(await options(), initial.published.prices)
  const quoteDuringDraft = await quote()
  assert.deepEqual(breakdown(quoteDuringDraft), breakdown(firstQuote))
  assert.equal(quoteDuringDraft.points, firstQuote.points)

  const before = await balance()
  const pending = await submit(firstQuote.quoteId)
  assert.equal(await balance(), before - firstQuote.points)
  const publish = review(initial.published.revision, saved.draft.revision)
  const published = await admin(skill + '/publish', post(publish))
  assert.equal(published.published.revision, saved.draft.revision)
  assert.deepEqual(published.published.prices, prices)
  assert.equal(published.draft, null)
  assert.deepEqual(await admin(skill), published)
  await admin(skill + '/publish', post(publish, 409))
  assert.deepEqual(await options(), prices)
  assert.equal((await owner('/generation/tasks/' + pending.id)).points, firstQuote.points)
  await cancel(pending.id)
  assert.equal(await balance(), before)

  const priorRate = await submit(quoteDuringDraft.quoteId)
  assert.equal(priorRate.points, firstQuote.points)
  assert.equal(await balance(), before - firstQuote.points)
  assert.ok(!Object.hasOwn(priorRate.params, 'commercePricing'))
  await cancel(priorRate.id)
  assert.equal(await balance(), before)

  const latest = await quote()
  assert.equal(latest.generationPoints, firstQuote.generationPoints)
  assert.deepEqual(breakdown(latest), { CAPTIONS: 2.25, CAPTION_STYLE: 3, BRAND_LOGO: 4.5, MUSIC: 5 })
  assert.equal(latest.points, latest.generationPoints + 14.75)
  await quote({ ...generation, params: { ...generation.params, commercePricing: { points: 1 } } }, 400)

  const imageModel = (await models('IMAGE')).find(item => item.name === '图片清晰度报价测试')
  assert.ok(imageModel)
  const imageRequest = {
    type: 'IMAGE', mode: imageModel.mode, modelId: imageModel.id, prompt: '商品图片报价测试',
    params: { ratio: '1:1', quality: '1K', quantity: 1, commerce: { brandText: '示例品牌' } },
  }
  const pricedImage = await quote(imageRequest)
  assert.deepEqual(breakdown(pricedImage), { BRAND_LOGO: 4.5 })
  const secondPrices = { ...prices, logo: 0.01 }
  const secondDraft = await admin(skill + '/draft', put({
    expectedPublishedRevision: published.published.revision, expectedDraftRevision: null, prices: secondPrices,
  }))
  await admin(skill + '/publish', post(review(published.published.revision, secondDraft.draft.revision, reason + ' again')))
  const secondImage = await quote(imageRequest)
  assert.deepEqual(breakdown(secondImage), { BRAND_LOGO: 0.01 })
  const protectedImageRate = await submit(pricedImage.quoteId)
  assert.equal(protectedImageRate.points, pricedImage.points)
  assert.equal(await balance(), before - pricedImage.points)
  await cancel(protectedImageRate.id)
  assert.equal(await balance(), before)

  const audit = (await admin('/audit-logs')).filter(entry => entry.reason === reason)
  assert.equal(audit.length, 1)
  assert.equal(audit[0].action, 'SKILL_PRICE_PUBLISHED')
  assert.deepEqual(audit[0].details, {
    previousRevision: initial.published.revision, previousPrices: initial.published.prices,
    revision: published.published.revision, prices,
  })
}
