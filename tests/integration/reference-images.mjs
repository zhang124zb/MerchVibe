import assert from 'node:assert/strict'
import { createHash, randomBytes, randomUUID } from 'node:crypto'
import { crc32, deflateSync } from 'node:zlib'
import { verifyReferenceCanvas } from './canvas-projects.mjs'

const path = '/assets/reference-images'
const maxBytes = 5 * 1024 * 1024
export const jpeg = Buffer.from([
  '/9j/4AAQSkZJRgABAQEAYABgAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/',
  '2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAACAAIDASIAAhEBAxEB/',
  '8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/',
  '8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/',
  '9oADAMBAAIRAxEAPwDwKWWSeZ5ppGklkYs7uclieSSe5oooqKfwIqXxM//Z',
].join(''), 'base64')

function pngChunk(type, data) {
  const contents = Buffer.concat([Buffer.from(type, 'ascii'), data])
  const length = Buffer.alloc(4)
  const checksum = Buffer.alloc(4)
  length.writeUInt32BE(data.length)
  checksum.writeUInt32BE(crc32(contents))
  return Buffer.concat([length, contents, checksum])
}

export function largePng(width = 260, height = 260, alpha = false) {
  const header = Buffer.alloc(13)
  header.writeUInt32BE(width, 0)
  header.writeUInt32BE(height, 4)
  header[8] = 8
  header[9] = alpha ? 6 : 0
  const rowBytes = width * (alpha ? 4 : 1)
  const scanlines = Buffer.alloc(height * (rowBytes + 1))
  for (let row = 0; row < height; row++) randomBytes(rowBytes).copy(scanlines, row * (rowBytes + 1) + 1)
  return Buffer.concat([Buffer.from('89504e470d0a1a0a', 'hex'), pngChunk('IHDR', header),
    pngChunk('IDAT', deflateSync(scanlines)), pngChunk('IEND', Buffer.alloc(0))])
}

export async function verifyLocalReferenceImages({ newClient, launch, wait, stop, email, otherEmail, password }) {
  const png = largePng()
  assert.ok(png.length > 64 * 1024, 'Reference image fixture must exceed the ordinary JSON body limit')
  const guest = newClient()
  const owner = newClient()
  const other = newClient()
  const upload = (client, bytes, status = 201) => client(path, { method: 'POST', binaryBody: bytes, status })
  const login = (client, address) => client('/auth/login', { method: 'POST', body: { email: address, password } })
  const ready = () => wait(async () => (await guest('/generation/capabilities', { raw: true })).status === 200,
    'local reference image API startup')

  let api = launch()
  try {
    await ready()
    assert.equal((await guest('/generation/capabilities')).referenceImageUpload, true)
    await guest(path, { status: 401 })
    await upload(guest, png, 401)
    await login(owner, email)
    await login(other, otherEmail)
    assert.deepEqual(await owner(path), [])
    await upload(owner, Buffer.from('This file is not an image.'), 400)
    await upload(owner, Buffer.alloc(maxBytes + 1), 413)
    await owner('/generation/prompt-optimize', { method: 'POST', body: { prompt: 'x'.repeat(64 * 1024) }, status: 413 })
    const image = await upload(owner, png)
    const photo = await upload(owner, jpeg)
    for (const [asset, contentType, bytes] of [[image, 'image/png', png], [photo, 'image/jpeg', jpeg]]) {
      assert.match(asset.id, /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i)
      assert.equal(asset.url, `/api/v1${path}/${asset.id}`)
      assert.equal(asset.contentType, contentType)
      const preview = await owner(`${path}/${asset.id}`, { raw: true, status: 200 })
      assert.equal(preview.headers.get('content-type'), contentType)
      assert.equal(preview.headers.get('cache-control'), 'private, no-store')
      assert.deepEqual(preview.bytes, bytes)
    }
    assert.deepEqual(await other(path), [])
    await other(`${path}/${image.id}`, { status: 404 })
    await other(`${path}/${image.id}`, { method: 'DELETE', status: 404 })
    for (let index = 2; index < 9; index++) await upload(owner, jpeg)
    const finalSlots = await Promise.all([jpeg, png].map(bytes => owner(path, { method: 'POST', binaryBody: bytes, raw: true })))
    assert.deepEqual(finalSlots.map(response => response.status).sort((a, b) => a - b), [201, 409])

    await stop(api)
    api = launch()
    await ready()
    const persisted = await owner(path)
    assert.equal(persisted.length, 10)
    assert.ok(persisted.some(asset => asset.id === image.id), 'Owner image must survive a local API restart')
    const preview = await owner(`${path}/${image.id}`, { raw: true, status: 200 })
    assert.deepEqual(preview.bytes, png)
    await verifyReferenceCanvas({ owner, other, imageId: image.id,
      removeImage: status => owner(`${path}/${image.id}`, { method: 'DELETE', status }) })
    await owner(`${path}/${image.id}`, { status: 404 })
    assert.equal((await owner(path)).length, 9)
    await upload(owner, jpeg)
    for (const remaining of await owner(path)) {
      await owner(path + '/' + remaining.id, { method: 'DELETE', status: 204 })
    }
    assert.deepEqual(await owner(path), [])
  } finally {
    await stop(api)
  }
}

export async function verifyProductQuote({ admin, publisher, newClient, launch, wait, stop, email, otherEmail,
  password, mediaName, syntheticCredential, verifyClaim, verifyVideoClaim, verifyOptimizedClaim, launchOptimizerFailureWorker }) {
  const api = launch()
  const owner = newClient()
  const other = newClient()
  const post = (body, status = 200) => ({ method: 'POST', body, status })
  try {
    await wait(async () => (await owner('/generation/capabilities', { raw: true })).status === 200, 'local product generation API')
    await owner('/auth/login', post({ email, password }))
    await other('/auth/login', post({ email: otherEmail, password }))
    const media = (await owner('/generation/models?type=IMAGE')).find(model => model.name === mediaName)
    assert.equal(media.referenceImageSupported, true)
    const video = (await owner('/generation/models?type=VIDEO')).find(model => model.name === '测试生成视频ai')
    assert.equal(video.referenceImageSupported, true)
    const description = 'Synthetic product photo: preserve the shape and place it on a plain blue background.'
    const upload = (bytes = jpeg) => owner(path, { method: 'POST', binaryBody: bytes, status: 201 })
    const asset = await upload()
    const quote = (id = asset.id, status = 200, account = owner) => account('/generation/quotes', post({
      type: 'IMAGE', mode: 'ECONOMY', modelId: media.id, prompt: description,
      params: { ratio: '1:1', quality: '1K', quantity: 1 }, referenceImageId: id,
    }, status))
    const quoteVideo = (id, status = 200, optimizePrompt = false, account = owner) => account('/generation/quotes', post({
      type: 'VIDEO', mode: 'ECONOMY', modelId: video.id, prompt: description,
      params: { ratio: '16:9', quality: '480P', quantity: 1, duration: 4 }, referenceImageId: id, optimizePrompt,
    }, status))
    const videoPricingPath = `/generation/pricing?type=VIDEO&mode=ECONOMY&modelId=${video.id}&quality=480P&duration=4`
    const videoPricing = (id, optimizePrompt = false, status = 200, account = owner) => account(
      `${videoPricingPath}&referenceImageId=${id}&optimizePrompt=${optimizePrompt}`, { status })
    const pricingPath = `/generation/pricing?type=IMAGE&mode=ECONOMY&modelId=${media.id}`
    const pricing = (id, status = 200, account = owner) => account(
      pricingPath + (id ? `&referenceImageId=${id}` : ''), { status })
    assert.equal((await quote(asset.id, 404, other)).code, 'REFERENCE_IMAGE_NOT_FOUND')
    assert.equal((await pricing(asset.id, 404, other)).code, 'REFERENCE_IMAGE_NOT_FOUND')
    assert.equal((await quote(asset.id, 409)).code, 'VISION_MODEL_UNAVAILABLE')
    assert.equal((await pricing(asset.id, 409)).code, 'VISION_MODEL_UNAVAILABLE')
    assert.equal((await quoteVideo(asset.id, 400)).code, 'INVALID_VIDEO_REFERENCE')
    for (const bytes of [largePng(260, 260, true), largePng(240, 1921)]) {
      const invalid = await upload(bytes)
      assert.equal((await quoteVideo(invalid.id, 400)).code, 'INVALID_VIDEO_REFERENCE')
      await owner(path + '/' + invalid.id, { method: 'DELETE', status: 204 })
    }
    const firstFrameBytes = largePng()
    const firstFrame = await upload(firstFrameBytes)
    assert.equal((await quoteVideo(firstFrame.id, 404, true, other)).code, 'REFERENCE_IMAGE_NOT_FOUND')
    assert.equal((await videoPricing(firstFrame.id, true, 404, other)).code, 'REFERENCE_IMAGE_NOT_FOUND')
    const directVideo = await quoteVideo(firstFrame.id, 200, true)
    assert.equal(directVideo.referenceAnalysis, false)
    assert.equal(directVideo.points, 1)
    assert.equal(directVideo.referenceAnalysisPoints, 0)
    assert.deepEqual(await videoPricing(firstFrame.id, true), { points: 1, generationPoints: 1, referenceAnalysisPoints: 0 })
    let provider = await admin('/ai/providers', post({ name: 'Synthetic vision provider', apiMode: 'OPENAI_COMPATIBLE',
      baseUrl: 'https://api.openai.com/v1', chatPath: '/chat/completions', modelsPath: '/models', enabled: true,
      reason: 'Isolated product quote fixture' }))
    provider = await admin('/ai/providers/' + provider.id + '/credential', post({ apiKey: syntheticCredential,
      version: provider.version, reason: 'Synthetic metadata only; do not call providers' }))
    let preferred
    for (const [name, tier, cost, priority] of [
      ['Vision basic', 'BASIC', 2, 1], ['Vision professional fallback', 'PRO', 3, 100], ['Vision professional preferred', 'PRO', 4, 2],
    ]) {
      const model = await admin('/model-revisions', post({ name, tier, type: 'PROMPT', mode: 'HIGH_SPEED', cost, priority,
        imageInput: true, providerConnectionId: provider.id, providerModel: 'fixture-vision',
        ratio: '1:1', quality: 'TEXT', reason: 'Synthetic product quote fixture' }))
      await publisher('/model-revisions/' + model.id + '/publish', post({ reason: 'Review synthetic product model metadata' }))
      if (priority === 2) preferred = model
    }
    await admin('/wallet-adjustments', { ...post({ email, credits: 20, reason: 'Product workflow fixture balance' }),
      headers: { 'Idempotency-Key': randomUUID() } })
    const balance = (await owner('/me')).credits
    const submit = (value, status = 202, key = randomUUID()) => owner('/generation/tasks', {
      ...post({ quoteId: value.quoteId }, status), headers: { 'Idempotency-Key': key },
    })
    // A quote without an analyzer stays at its quoted price even after an analyzer becomes available.
    const directKey = randomUUID()
    const directTask = await submit(directVideo, 202, directKey)
    assert.equal(directTask.points, 1)
    assert.equal((await submit(directVideo, 202, directKey)).id, directTask.id)
    assert.equal((await owner('/me')).credits, balance - 1)
    verifyVideoClaim(directTask.id, createHash('sha256').update(firstFrameBytes).digest('hex'))
    assert.equal((await owner('/generation/tasks/' + directTask.id)).status, 'FAILED')
    assert.equal((await owner('/me')).credits, balance)
    const pinned = await quote()
    assert.equal(pinned.points, 5)
    assert.deepEqual(await pricing(), { points: 1, generationPoints: 1, referenceAnalysisPoints: 0 })
    assert.deepEqual(await pricing(asset.id), { points: pinned.points, generationPoints: 1, referenceAnalysisPoints: 4 })
    assert.equal(pinned.generationPoints, 1)
    assert.equal(pinned.referenceAnalysisPoints, 4)
    assert.equal((await quoteVideo(firstFrame.id)).points, 1)
    const pinnedVideo = await quoteVideo(firstFrame.id, 200, true)
    assert.equal(pinnedVideo.points, 5)
    assert.equal(pinnedVideo.referenceAnalysis, true)
    assert.equal(pinnedVideo.referenceAnalysisPoints, 4)
    assert.deepEqual(await videoPricing(firstFrame.id, true), { points: 5, generationPoints: 1, referenceAnalysisPoints: 4 })
    assert.deepEqual(Object.keys(pinned).sort(), ['expiresAt', 'generationPoints', 'id', 'mode', 'points', 'quoteId',
      'referenceAnalysis', 'referenceAnalysisPoints', 'storageState'])
    assert.equal(pinned.storageState, 'SAVED')
    assert.equal(pinned.mode, 'ECONOMY')
    await admin('/model-revisions/' + preferred.id + '/suspend', post({ reason: 'Verify pinned quote invalidation' }))
    assert.equal((await submit(pinned, 409)).code, 'VISION_MODEL_UNAVAILABLE')
    assert.equal((await submit(pinnedVideo, 409)).code, 'VISION_MODEL_UNAVAILABLE')
    assert.equal((await quote()).points, 4)
    await publisher('/model-revisions/' + preferred.id + '/publish', post({ reason: 'Review product route again' }))
    assert.equal((await submit(pinned, 409)).code, 'VISION_MODEL_UNAVAILABLE')
    assert.equal((await submit(pinnedVideo, 409)).code, 'VISION_MODEL_UNAVAILABLE')
    await owner(path + '/' + firstFrame.id, { method: 'DELETE', status: 204 })
    const removed = await upload()
    const staleAsset = await quote(removed.id)
    await owner(path + '/' + removed.id, { method: 'DELETE', status: 204 })
    assert.equal((await submit(staleAsset, 404)).code, 'REFERENCE_IMAGE_NOT_FOUND')
    assert.equal((await owner('/me')).credits, balance)

    const current = await quote()
    const key = randomUUID()
    const task = await submit(current, 202, key)
    assert.equal(task.points, 5)
    assert.equal(task.prompt, description)
    assert.equal(task.referenceImageId, asset.id)
    assert.deepEqual(task.params, { ratio: '1:1', quality: '1K', quantity: 1 })
    assert.ok(!('optimizerId' in task) && !('bytes' in task))
    const historyPath = '/generation/image-history?q=SYNTHETIC%20product%20photo&model=' + encodeURIComponent(media.name)
    const queue = await owner(historyPath + '&status=active')
    assert.ok(queue.items.some(item => item.id === task.id))
    assert.ok(queue.models.includes(media.name))
    assert.ok(!(await other(historyPath)).items.some(item => item.id === task.id))
    assert.deepEqual((await owner('/generation/image-history?q=%25')).items, [])
    assert.equal((await owner('/me')).credits, balance - 5)
    await owner(path + '/' + asset.id, { method: 'DELETE', status: 204 })
    await owner(path + '/' + asset.id, { status: 404 })
    assert.equal((await submit(current, 202, key)).id, task.id)
    assert.equal((await owner('/me')).credits, balance - 5)
    await other('/generation/tasks/' + task.id, { status: 404 })
    verifyClaim(task.id, createHash('sha256').update(jpeg).digest('hex'))
    const finished = await owner('/generation/tasks/' + task.id)
    assert.equal(finished.status, 'FAILED')
    assert.equal(finished.errorCode, 'FIXTURE_PRODUCT_FAILURE')
    assert.equal(finished.prompt, description)
    assert.ok((await owner(historyPath + '&status=FAILED')).items.some(item => item.id === task.id))
    assert.equal((await owner('/me')).credits, balance)

    const textOptimizerModel = 'fixture-image-prompt'
    const textOptimizer = await admin('/model-revisions', post({ name: 'Synthetic text-only image optimizer',
      tier: 'PRO', type: 'PROMPT', mode: 'HIGH_SPEED', cost: 6, priority: 1, imageInput: false,
      providerConnectionId: provider.id, providerModel: textOptimizerModel, ratio: '1:1', quality: 'TEXT',
      reason: 'Isolated image prompt optimization fixture' }))
    const publishOptimizer = () => publisher('/model-revisions/' + textOptimizer.id + '/publish',
      post({ reason: 'Review synthetic text optimizer metadata' }))
    await publishOptimizer()

    const optimizedQuote = () => owner('/generation/quotes', post({
      type: 'IMAGE', mode: 'ECONOMY', modelId: media.id, prompt: description, optimizePrompt: true,
      params: { ratio: '1:1', quality: '1K', quantity: 1 },
    }))
    const optimizedPrice = await owner(pricingPath + '&quality=1K&optimizePrompt=true')
    assert.deepEqual(optimizedPrice, { points: 7, generationPoints: 1, referenceAnalysisPoints: 6 })
    assert.deepEqual(await pricing(), { points: 1, generationPoints: 1, referenceAnalysisPoints: 0 })
    const preparedQuote = await optimizedQuote()
    assert.equal(preparedQuote.promptOptimization, true)
    assert.equal(preparedQuote.points, optimizedPrice.points)
    assert.equal(preparedQuote.generationPoints, optimizedPrice.generationPoints)
    assert.equal(preparedQuote.referenceAnalysisPoints, optimizedPrice.referenceAnalysisPoints)
    await admin('/model-revisions/' + textOptimizer.id + '/suspend',
      post({ reason: 'Verify pinned text quote invalidation' }))
    assert.equal((await submit(preparedQuote, 409)).code, 'OPTIMIZER_UNAVAILABLE')
    await publishOptimizer()

    const preparedTask = await submit(await optimizedQuote())
    assert.equal(preparedTask.prompt, description)
    assert.equal(preparedTask.points, optimizedPrice.points)
    assert.equal((await owner('/me')).credits, balance - preparedTask.points)
    verifyOptimizedClaim(preparedTask.id, textOptimizerModel)
    assert.equal((await owner('/me')).credits, balance)

    const failedTask = await submit(await optimizedQuote())
    const worker = launchOptimizerFailureWorker()
    try {
      const failed = await wait(async () => {
        const result = await owner('/generation/tasks/' + failedTask.id)
        return ['SUCCEEDED', 'FAILED'].includes(result.status) ? result : null
      }, 'image prompt optimization failure in real worker')
      assert.equal(failed.status, 'FAILED')
      assert.equal(failed.errorCode, 'PROMPT_OPTIMIZATION_FAILED')
      assert.equal(failed.prompt, description)
      assert.equal((await owner('/me')).credits, balance)
    } finally {
      await stop(worker)
      await admin('/model-revisions/' + textOptimizer.id + '/suspend',
        post({ reason: 'Restore fixture optimizer configuration' }))
    }
  } finally {
    await stop(api)
  }
}
