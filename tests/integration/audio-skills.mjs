import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'

function wavTone(hertz, durationMs, startMs = 0) {
  const sampleRate = 24_000
  const samples = durationMs * 24
  const waveform = Buffer.alloc(44 + samples * 2)
  waveform.write('RIFF', 0)
  waveform.writeUInt32LE(waveform.length - 8, 4)
  waveform.write('WAVEfmt ', 8)
  waveform.writeUInt32LE(16, 16)
  waveform.writeUInt16LE(1, 20)
  waveform.writeUInt16LE(1, 22)
  waveform.writeUInt32LE(sampleRate, 24)
  waveform.writeUInt32LE(sampleRate * 2, 28)
  waveform.writeUInt16LE(2, 32)
  waveform.writeUInt16LE(16, 34)
  waveform.write('data', 36)
  waveform.writeUInt32LE(samples * 2, 40)
  for (let index = startMs * 24; index < samples; index++) {
    waveform.writeInt16LE(Math.round(4_000 * Math.sin(2 * Math.PI * hertz * index / sampleRate)), 44 + index * 2)
  }
  return waveform
}

export async function verifyAudioSkills({ owner, other, admin, complete, runWorker, ffmpeg, seedVoice }) {
  if (!ffmpeg) {
    console.log('SKIP audio skill composition fixture (full FFmpeg is unavailable)')
    return
  }
  const post = (body, status = 200, key) => ({
    method: 'POST', body, status, ...(key ? { headers: { 'Idempotency-Key': key } } : {}),
  })
  const create = title => owner('/canvas/projects', post({ title }, 201))
  const project = await create('配乐和口播项目')
  const sibling = await create('另一个音频项目')
  const projectPath = '/canvas/projects/' + project.id
  const audioPath = projectPath + '/audio'
  const account = await owner('/me')
  const credits = async () => (await owner('/me')).credits
  const catalog = await owner('/generation/models?type=VIDEO&mode=HIGH_SPEED')
  const model = catalog.find(entry => entry.name === '独立时长报价测试')
  assert.ok(model)
  const originalQuote = await owner('/generation/quotes', post({
    type: 'VIDEO', mode: model.mode, modelId: model.id, prompt: 'Audio tools fixture video',
    params: { ratio: model.specs.ratios[0], quality: '480P', duration: 5, quantity: 1 },
  }))
  const submit = (quoteId, key = randomUUID(), canvasProjectId) =>
    owner('/generation/tasks', post({ quoteId, ...(canvasProjectId ? { canvasProjectId } : {}) }, 202, key))
  const original = await submit(originalQuote.quoteId, randomUUID(), project.id)
  await complete(original.id, 'VIDEO', null, 4.6)
  const firstCanvas = await owner(projectPath)
  const first = firstCanvas.items.find(item => item.sourceId === original.id)
  assert.ok(first)

  const initialPricing = await admin('/skills/commerce')
  const prices = { ...initialPricing.published.prices, music: 2, voiceover: 3 }
  const draftPricing = await admin('/skills/commerce/draft', {
    method: 'PUT', body: { expectedPublishedRevision: initialPricing.published.revision,
      expectedDraftRevision: initialPricing.draft?.revision ?? null, prices },
  })
  assert.equal((await owner('/generation/commerce/options')).prices.voiceover, initialPricing.published.prices.voiceover)
  await admin('/skills/commerce/publish', post({
    expectedPublishedRevision: initialPricing.published.revision,
    expectedDraftRevision: draftPricing.draft.revision,
    reason: 'Audio skill quote fixture pricing',
  }))
  assert.equal((await owner('/generation/commerce/options')).prices.voiceover, prices.voiceover)
  const voiceOptions = await owner(audioPath + '/options')
  assert.equal(voiceOptions.previewDailyLimit, 5)
  assert.equal(voiceOptions.voiceEnabled, false)
  const draftPath = audioPath + '/voice/draft'
  const draftInput = { itemId: first.id, sourceId: original.id, productInfo: '', rate: 1 }
  await owner(draftPath, post({ productInfo: '旧请求', durationMs: 5_000 }, 400))
  await other(draftPath, post(draftInput, 404))
  await owner(draftPath, post({ ...draftInput, sourceId: randomUUID() }, 409))
  await owner(draftPath, post({ ...draftInput, rate: 3 }, 400))
  const balanceBeforeDraft = await credits()
  for (let index = 0; index < 5; index++) {
    const unavailable = await owner(draftPath, post(draftInput, 503))
    assert.equal(unavailable.code, 'VOICE_DRAFT_MODEL_UNAVAILABLE')
  }
  assert.equal((await owner(draftPath, post(draftInput, 429))).code, 'VOICE_DRAFT_LIMIT')
  assert.equal(await credits(), balanceBeforeDraft)
  const preview = await owner(audioPath + '/voice/previews', post({ text: '轻巧随行。', voice: voiceOptions.voices[0].id, rate: 1 }, 503))
  assert.equal(preview.code, 'VOICE_PREVIEW_UNAVAILABLE')
  await other(audioPath + '/options', { status: 404 })

  const upload = (bytes, path = audioPath, status = 200, client = owner) =>
    client(path + '/music', { method: 'POST', binaryBody: bytes, status })
  const musicBytes = wavTone(320, 1_800)
  await upload(Buffer.from('not audio'), audioPath, 400)
  await upload(musicBytes, audioPath, 404, other)
  const music = await upload(musicBytes)
  assert.equal(music.durationMs, 1_800)
  assert.equal(music.url, '/api/v1' + audioPath + '/assets/' + music.id)
  assert.equal((await upload(musicBytes)).id, music.id)
  const musicPath = audioPath + '/assets/' + music.id
  const loaded = await owner(musicPath, { raw: true, status: 200 })
  assert.equal(loaded.headers.get('content-type'), 'audio/wav')
  assert.deepEqual(loaded.bytes, musicBytes)
  const part = await owner(musicPath, { raw: true, status: 206, headers: { Range: 'bytes=0-43' } })
  assert.deepEqual(part.bytes, musicBytes.subarray(0, 44))
  await other(musicPath, { status: 404 })
  const siblingAudio = '/canvas/projects/' + sibling.id + '/audio'
  const foreignMusic = await upload(musicBytes, siblingAudio)

  const quote = (item, body, status = 200, client = owner) =>
    client(audioPath + '/quotes', post({ itemId: item.id, sourceId: item.sourceId, ...body }, status))
  const musicRequest = { operation: 'MUSIC', musicAssetId: music.id, muteOriginal: true }
  await quote(first, musicRequest, 404, other)
  await quote(first, { ...musicRequest, sourceId: randomUUID() }, 409)
  await quote(first, { ...musicRequest, musicAssetId: foreignMusic.id }, 404)
  await quote(first, { ...musicRequest, musicTrack: 'WARM' }, 400)
  const before = await credits()
  let spent = 0

  const apply = async (source, request, price, code, label) => {
    const offer = await quote(source, request)
    assert.equal(offer.generationPoints, 0)
    assert.equal(offer.points, price)
    assert.equal(offer.commercePoints, price)
    assert.deepEqual(offer.commerceBreakdown.map(line => [line.code, line.points]), [[code, price]])
    const key = randomUUID()
    const queued = await submit(offer.quoteId, key)
    assert.equal((await submit(offer.quoteId, key)).id, queued.id)
    spent += price
    assert.equal(await credits(), before - spent)
    const result = await runWorker(owner, queued.id)
    assert.equal(result.status, 'SUCCEEDED', result.errorCode)
    assert.equal(result.commerceSource.sourceId, source.sourceId)
    assert.equal(result.commerceSource.generationMode, model.mode)
    assert.equal(await credits(), before - spent)
    const canvas = await owner(projectPath)
    assert.deepEqual(canvas.items.find(item => item.id === source.id), source)
    const current = canvas.items.find(item => item.sourceId === result.id)
    assert.ok(current)
    assert.equal(current.label, label)
    assert.ok(canvas.imageVersions[current.id].some(version => version.sourceId === source.sourceId))
    const path = '/generation/tasks/' + result.id + '/media/0'
    const bytes = await owner(path, { raw: true, status: 200 })
    assert.equal(bytes.headers.get('content-type'), 'video/mp4')
    await other(path, { status: 404 })
    return { current, result, bytes: bytes.bytes }
  }

  const mixed = await apply(first, musicRequest, prices.music, 'MUSIC', '背景音乐')
  assert.deepEqual(mixed.result.params.videoAudio, { musicAssetId: music.id, muteOriginal: true })

  const voiceBytes = wavTone(810, 2_400, 400)
  const cues = [{ text: 'Confirmed product line', startMs: 400, endMs: 1_200 },
    { text: 'Second line', startMs: 1_450, endMs: 2_300 }]
  const seed = async (durationMs, bytes, caption, dest = project.id) => {
    const seeded = await seedVoice({ ownerId: account.id, projectId: dest, bytes, durationMs, cues: caption })
    return typeof seeded === 'string' ? seeded : seeded.id
  }
  const voiceId = await seed(2_400, voiceBytes, cues)
  const overlong = await seed(4_900, wavTone(810, 4_900), cues)
  const wrongProjectVoice = await seed(2_400, voiceBytes, cues, sibling.id)
  const speech = { operation: 'VOICE', voiceAssetId: voiceId }
  await quote(mixed.current, { ...speech, voiceAssetId: wrongProjectVoice }, 404)
  await quote(mixed.current, { ...speech, voiceAssetId: music.id }, 404)
  const rejected = await quote(mixed.current, { ...speech, voiceAssetId: overlong }, 409)
  assert.equal(rejected.code, 'VOICE_TOO_LONG')
  const voiced = await apply(mixed.current, speech, prices.voiceover, 'VOICEOVER', '商品口播')
  assert.deepEqual(voiced.result.params.videoAudio, { musicAssetId: music.id, voiceAssetId: voiceId, muteOriginal: true })
  assert.notDeepEqual(voiced.bytes, mixed.bytes)

  const changed = await apply(voiced.current, { operation: 'MUSIC', musicTrack: 'WARM' }, prices.music, 'MUSIC', '背景音乐')
  assert.deepEqual(changed.result.params.videoAudio, { voiceAssetId: voiceId, muteOriginal: true })
  assert.equal(changed.result.params.commerce.musicTrack, 'WARM')
  assert.notDeepEqual(changed.bytes, voiced.bytes)
  return {
    musicPoints: prices.music,
    quote: (voiceAssetId, musicTrack) => quote(first, { operation: 'VOICE', voiceAssetId, musicTrack }),
    seedModelVoice: async (modelId, frequency) => {
      const seeded = await seedVoice({ ownerId: account.id, projectId: project.id,
        bytes: wavTone(frequency, 2_400, 400), durationMs: 2_400, cues, modelId })
      return typeof seeded === 'string' ? seeded : seeded.id
    },
    submit,
    cancel: id => owner('/generation/tasks/' + id + '/cancel', post({})),
    credits,
  }
}
