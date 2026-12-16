import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { largePng } from './reference-images.mjs'
import { economyFiveSecondPrice } from './video-duration-prices.mjs'

const uploadPath = '/generation/commerce/logo'
const post = (body, status, headers) => ({ method: 'POST', body, status, headers })

export async function verifyVideoCommerce({ owner, other, guest }) {
  const options = await owner('/generation/commerce/options')
  assert.deepEqual(options.prices, { captions: 1, advancedStyle: 1, logo: 1, music: 1, voiceover: 1 })
  assert.deepEqual(new Set(options.musicTracks.map(track => track.id)), new Set(['BRIGHT', 'TECH', 'PREMIUM', 'WARM']))
  for (const track of options.musicTracks) {
    assert.ok(track.previewUrl.startsWith('/api/v1/generation/commerce/music/'))
    const path = track.previewUrl.slice('/api/v1'.length)
    const preview = await owner(path, { raw: true, status: 200 })
    assert.equal(preview.headers.get('content-type'), 'audio/mpeg')
    assert.ok(preview.bytes.length > 10000)
    const partial = await owner(path, { raw: true, status: 206, headers: { Range: 'bytes=0-119' } })
    assert.deepEqual(partial.bytes, preview.bytes.subarray(0, 120))
  }
  await owner('/generation/commerce/music/unknown', { status: 404 })

  const png = largePng(250, 250, true)
  const upload = (account, bytes, status) => account(uploadPath, { method: 'POST', binaryBody: bytes, status })
  await upload(guest, png, 401)
  await upload(owner, Buffer.from('Not an image'), 400)
  const logo = await upload(owner, png, 201)
  assert.equal(logo.thumbnailUrl, '/api/v1' + uploadPath + '/' + logo.id)
  const logoPath = uploadPath + '/' + logo.id
  const shown = await owner(logoPath, { raw: true, status: 200 })
  assert.equal(shown.headers.get('content-type'), 'image/png')
  assert.deepEqual(shown.bytes.subarray(0, 8), png.subarray(0, 8))
  assert.equal(shown.bytes.readUInt32BE(16), 250)
  assert.equal(shown.bytes.readUInt32BE(20), 250)
  assert.equal(shown.bytes[25], 6)
  await other(logoPath, { status: 404 })
  await other(logoPath, { method: 'DELETE', status: 404 })

  const models = async (mode, type = 'VIDEO') => owner('/generation/models?type=' + type + '&mode=' + mode)
  const [economy, fast, image] = await Promise.all([
    models('ECONOMY'), models('HIGH_SPEED'), models('ECONOMY', 'IMAGE'),
  ])
  const lowModel = economy.find(model => model.name === '独立时长报价测试')
  const fastModel = fast.find(model => model.name === '独立时长报价测试')
  const imageModel = image.find(model => model.name === '图片清晰度报价测试')
  assert.ok(lowModel && fastModel && imageModel)
  const draft = (model, commerce, type = 'VIDEO') => ({
    type, mode: model.mode, modelId: model.id, prompt: '带真实卖点的广告',
    params: { ratio: type === 'VIDEO' ? '16:9' : '1:1',
      quality: type === 'VIDEO' ? '480P' : imageModel.specs.qualities[0], quantity: 1,
      ...(type === 'VIDEO' ? { duration: 5 } : {}), ...(commerce === undefined ? {} : { commerce }) },
  })
  const quote = (model, commerce, status, type) => owner('/generation/quotes', post(draft(model, commerce, type), status))
  const configuration = {
    captions: ['单手开盖', '随行好携带'], captionStyle: 'CALLOUT', logoImageId: logo.id,
    logoPosition: 'TOP_RIGHT', logoSize: 'LARGE', musicTrack: 'WARM',
  }
  const plain = await quote(lowModel)
  assert.equal(plain.points, economyFiveSecondPrice)
  const outline = await quote(lowModel, { captions: ['便携'], captionStyle: 'OUTLINE' })
  assert.equal(outline.commercePoints, 1)
  assert.equal(outline.points, economyFiveSecondPrice + 1)
  assert.deepEqual(outline.commerceBreakdown.map(item => item.code), ['CAPTIONS'])
  const configured = await quote(lowModel, configuration)
  assert.equal(configured.generationPoints, economyFiveSecondPrice)
  assert.equal(configured.commercePoints, 4)
  const configuredPrice = economyFiveSecondPrice + 4
  assert.equal(configured.points, configuredPrice)
  assert.deepEqual(Object.fromEntries(configured.commerceBreakdown.map(item => [item.code, item.points])),
    { CAPTIONS: 1, CAPTION_STYLE: 1, BRAND_LOGO: 1, MUSIC: 1 })
  assert.ok(configured.commerceBreakdown.every(item => typeof item.label === 'string' && item.label.length > 0))
  const branded = await quote(fastModel, { brandText: '试验品牌', logoPosition: 'BOTTOM_LEFT' })
  assert.equal(branded.generationPoints, 7)
  assert.equal(branded.commercePoints, 1)
  assert.equal(branded.points, 8)
  await quote(lowModel, { captions: ['a'.repeat(25)] }, 400)
  await quote(lowModel, { brandText: 'a'.repeat(19) }, 400)
  await quote(lowModel, { musicTrack: 'unknown' }, 400)
  await quote(lowModel, { ...configuration, points: 0 }, 400)
  await quote(imageModel, { musicTrack: 'BRIGHT' }, 400, 'IMAGE')
  const forbidden = await other('/generation/quotes', { ...post(draft(lowModel, configuration)), raw: true })
  assert.equal(forbidden.status, 404)

  const before = (await owner('/me')).credits
  const idempotency = { 'Idempotency-Key': randomUUID() }
  const submit = () => owner('/generation/tasks', post({ quoteId: configured.quoteId }, 202, idempotency))
  const queued = await submit()
  assert.equal(queued.points, configuredPrice)
  assert.deepEqual(queued.params.commerce.captions, configuration.captions)
  assert.equal(queued.params.commerce.logoSize, 'LARGE')
  assert.equal(queued.params.commerce.musicTrack, configuration.musicTrack)
  assert.equal((await submit()).id, queued.id)
  assert.equal((await owner('/me')).credits, before - configuredPrice)
  await owner(logoPath, { method: 'DELETE', status: 204 })
  await owner(logoPath, { status: 404 })
  await owner('/generation/tasks/' + queued.id + '/cancel', post({}))
  assert.equal((await owner('/me')).credits, before)
}
