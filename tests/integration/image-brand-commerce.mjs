import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { jpeg, largePng } from './reference-images.mjs'

const logoEndpoint = '/generation/commerce/logo'

export async function verifyImageBrandCommerce({ owner, other, recoverImage }) {
  const options = await owner('/generation/commerce/options')
  const points = options.prices.logo
  const modelFor = async mode => (await owner(`/generation/models?type=IMAGE&mode=${mode}`))
    .find(model => model.name === '图片清晰度报价测试')
  const economy = await modelFor('ECONOMY')
  const highSpeed = await modelFor('HIGH_SPEED')
  assert.ok(economy && highSpeed)

  const quote = (model, commerce, status = 200, account = owner) => account('/generation/quotes', {
    method: 'POST', status,
    body: { type: 'IMAGE', mode: model.mode, modelId: model.id, prompt: '商品主图',
      params: { ratio: '1:1', quality: '1K', quantity: 1, ...(commerce === undefined ? {} : { commerce }) } },
  })
  const textLogo = { brandText: '品牌示例', brandStyle: 'DARK', logoPosition: 'BOTTOM_LEFT', logoSize: 'LARGE' }
  const base = await quote(economy)
  const result = await quote(economy, textLogo)
  const fast = await quote(highSpeed, { ...textLogo, brandStyle: 'LIGHT' })
  assert.equal(result.generationPoints, base.points)
  assert.equal(result.points, base.points + points)
  assert.equal(fast.points, fast.generationPoints + points)
  for (const priced of [result, fast]) {
    assert.equal(priced.commercePoints, points)
    assert.deepEqual(priced.commerceBreakdown, [{ code: 'BRAND_LOGO', label: '品牌角标', points }])
  }
  await quote(economy, { ...textLogo, brandStyle: 'INVALID' }, 400)
  await quote(economy, { ...textLogo, captions: [] }, 400)
  await quote(economy, { ...textLogo, musicTrack: 'BRIGHT' }, 400)

  const upload = await owner(logoEndpoint, { method: 'POST', binaryBody: jpeg, status: 201 })
  const imageLogo = { logoImageId: upload.id, logoPosition: 'BOTTOM_RIGHT', logoSize: 'SMALL' }
  await quote(economy, imageLogo, 404, other)
  await quote(economy, { ...imageLogo, brandText: textLogo.brandText }, 400)
  await quote(economy, { ...imageLogo, brandStyle: textLogo.brandStyle }, 400)
  const imagePrice = await quote(economy, imageLogo)
  assert.equal(imagePrice.points, base.points + points)

  const balance = (await owner('/me')).credits
  const submit = quoteId => owner('/generation/tasks', { method: 'POST', body: { quoteId }, status: 202,
    headers: { 'Idempotency-Key': randomUUID() } })
  const cancel = id => owner(`/generation/tasks/${id}/cancel`, { method: 'POST', body: {} })
  const textTask = await submit(result.quoteId)
  assert.deepEqual(textTask.params.commerce, textLogo)
  assert.equal((await owner('/me')).credits, balance - result.points)
  await cancel(textTask.id)
  const logoTask = await submit(imagePrice.quoteId)
  assert.deepEqual(logoTask.params.commerce, imageLogo)
  await owner(logoEndpoint + '/' + upload.id, { method: 'DELETE', status: 204 })
  await cancel(logoTask.id)
  assert.equal((await owner('/me')).credits, balance)

  const transparentLogo = await owner(logoEndpoint, { method: 'POST', binaryBody: largePng(64, 64, true), status: 201 })
  const recoveredQuote = await quote(economy, { ...imageLogo, logoImageId: transparentLogo.id })
  const pending = await submit(recoveredQuote.quoteId)
  await owner(logoEndpoint + '/' + transparentLogo.id, { method: 'DELETE', status: 204 })
  const original = largePng(512, 512)
  const finished = await recoverImage(pending.id, original)
  assert.equal(finished.status, 'SUCCEEDED', finished.errorCode)
  assert.equal((await owner('/me')).credits, balance - recoveredQuote.points)
  const mediaPath = `/generation/tasks/${pending.id}/media/0`
  const image = await owner(mediaPath, { raw: true, status: 200 })
  assert.equal(image.headers.get('content-type'), 'image/png')
  assert.deepEqual(image.bytes.subarray(0, 8), original.subarray(0, 8))
  assert.equal(image.bytes.readUInt32BE(16), 512)
  assert.equal(image.bytes.readUInt32BE(20), 512)
  assert.notDeepEqual(image.bytes, original)
  await other(mediaPath, { status: 404 })
}
