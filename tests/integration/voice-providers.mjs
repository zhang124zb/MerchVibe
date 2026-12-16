import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'

const catalogPath = '/voice-providers'

export async function verifyVoiceProviders({ owner, admin, publisher, guest, audio }) {
  const token = 'synthetic-speech-key-' + randomUUID()
  const workspace = 'llm-fixture'
  const reason = 'Isolated speech provider test ' + randomUUID()
  const getProvider = (catalog, id) => {
    const provider = catalog.providers.find(item => item.id === id)
    assert.ok(provider, id + ' is missing from the speech provider catalog')
    return provider
  }
  const getCatalog = async () => {
    const catalog = await admin(catalogPath)
    assert.ok(!JSON.stringify(catalog).includes(token), 'The credential must stay out of the admin response')
    return catalog
  }
  const put = (client, id, body, status = 200) =>
    client(catalogPath + '/' + id, { method: 'PUT', body, status })
  const activate = (client, id, body, status = 200) =>
    client(catalogPath + '/' + id + '/activate', { method: 'POST', body, status })
  const skillPrice = (client, id, body, publish = false, status = 200) =>
    client(catalogPath + '/' + id + (publish ? '/price-publish' : '/price-draft'),
      { method: publish ? 'POST' : 'PUT', body, status })
  const availability = (id, version, enabled) =>
    admin(catalogPath + '/' + id + '/availability', { method: 'PUT', body: { version, reason, enabled } })
  const revisions = item => ({
    expectedPublishedRevision: item.publishedPrice?.revision ?? null,
    expectedDraftRevision: item.draftPrice?.revision ?? null,
  })

  const project = await owner('/canvas/projects', { method: 'POST', body: { title: '语音线路配置验证' }, status: 201 })
  const options = () => owner('/canvas/projects/' + project.id + '/audio/options')
  const initial = await getCatalog()
  const cosy = getProvider(initial, 'cosyvoice')
  const qwen = getProvider(initial, 'qwen-direct')
  const tokenPlan = getProvider(initial, 'qwen-token-plan')
  assert.equal(initial.activeId, null)
  assert.equal((await options()).voiceEnabled, false)
  assert.ok(cosy.implemented && qwen.implemented)
  assert.equal(tokenPlan.implemented, false)
  const next = getProvider(initial, 'qwen-audio-3.1-tts-next')
  assert.equal(next.implemented, false)
  assert.ok(initial.providers.filter(item => !item.implemented).length >= 6)
  assert.equal(qwen.model, 'qwen-audio-3.0-tts-plus')
  assert.match(qwen.endpoint, /^https:\/\/maas\.qianwenaiapi\.com\//)

  await guest(catalogPath, { status: 401 })
  await publisher(catalogPath, { status: 403 })
  await put(publisher, cosy.id, { version: cosy.version, apiKey: token, workspaceId: workspace, reason }, 403)
  await activate(publisher, cosy.id, { version: cosy.version, reason }, 403)
  await put(admin, cosy.id, { version: cosy.version, apiKey: token, workspaceId: workspace, reason: '' }, 400)
  const saved = await put(admin, cosy.id, { version: cosy.version, apiKey: token, workspaceId: workspace, reason })
  assert.ok(!JSON.stringify(saved).includes(token))
  await put(admin, cosy.id, { version: cosy.version, apiKey: token, workspaceId: workspace, reason }, 409)
  const configuredCosy = getProvider(await getCatalog(), cosy.id)
  assert.equal(configuredCosy.configured, true)
  assert.equal(configuredCosy.workspaceId, workspace)
  assert.equal((await options()).voiceEnabled, false)
  await activate(admin, cosy.id, { version: configuredCosy.version, reason })
  const first = await options()
  assert.equal(first.voiceEnabled, true)
  assert.equal(first.defaultModelId, cosy.id)
  assert.deepEqual(first.voices.map(item => item.id), ['longanyang', 'longanhuan'])
  assert.equal((await getCatalog()).activeId, cosy.id)

  await put(admin, qwen.id, { version: qwen.version, apiKey: 'sk-sp-' + token, reason }, 400)
  await put(admin, qwen.id, { version: qwen.version, apiKey: token, reason })
  const configuredQwen = getProvider(await getCatalog(), qwen.id)
  assert.equal(configuredQwen.configured, true)
  assert.deepEqual((await options()).voices, first.voices)
  await activate(admin, qwen.id, { version: configuredQwen.version, reason })
  const both = await options()
  assert.equal(both.defaultModelId, qwen.id)
  assert.deepEqual(both.models.map(item => item.id), [qwen.id, cosy.id])
  assert.deepEqual(both.voices.map(item => item.id), ['longanlufeng', 'longanlingxin'])
  assert.equal((await getCatalog()).activeId, qwen.id)
  const audit = (await admin('/audit-logs')).filter(event => event.reason === reason)
  assert.equal(audit.length, 4)
  assert.ok(!JSON.stringify(audit).includes(token))

  const preview = (modelId, voice, status) => owner('/canvas/projects/' + project.id + '/audio/voice/previews',
    { method: 'POST', body: { modelId, voice, rate: 1, text: '现在开始试音。' }, status })
  await preview(next.id, 'longanyang', 503)
  await preview(qwen.id, 'longanyang', 400)
  const priceFor = async id => (await options()).models.find(item => item.id === id).points
  const savePrice = async (id, points) => {
    const current = getProvider(await getCatalog(), id)
    const body = { ...revisions(current), points }
    await skillPrice(publisher, id, body, false, 403)
    const saved = getProvider(await skillPrice(admin, id, body), id)
    assert.equal(saved.draftPrice.points, points)
    assert.deepEqual(saved.publishedPrice, current.publishedPrice)
    await skillPrice(admin, id, body, false, 409)
    return { ...revisions(saved), reason }
  }
  const beforeDraft = await priceFor(cosy.id)
  const cosyPrice = 3.5
  const qwenPrice = 5.25
  await skillPrice(admin, cosy.id, { ...revisions(cosy), points: 3.501 }, false, 400)
  const cosyDraft = await savePrice(cosy.id, cosyPrice)
  assert.equal(await priceFor(cosy.id), beforeDraft)
  await skillPrice(publisher, cosy.id, cosyDraft, true, 403)
  await skillPrice(admin, cosy.id, cosyDraft, true)
  await skillPrice(admin, qwen.id, await savePrice(qwen.id, qwenPrice), true)
  assert.equal(await priceFor(cosy.id), cosyPrice)
  assert.equal(await priceFor(qwen.id), qwenPrice)

  if (audio) {
    const cosyVoice = await audio.seedModelVoice(cosy.id, 920)
    const qwenVoice = await audio.seedModelVoice(qwen.id, 970)
    const locked = await audio.quote(cosyVoice)
    assert.equal(locked.points, cosyPrice)
    const mixed = await audio.quote(qwenVoice, 'WARM')
    assert.equal(mixed.points, qwenPrice + audio.musicPoints)
    assert.deepEqual(mixed.commerceBreakdown.map(line => [line.code, line.points]),
      [['VOICEOVER', qwenPrice], ['MUSIC', audio.musicPoints]])
    await skillPrice(admin, cosy.id, await savePrice(cosy.id, 4), true)
    assert.equal((await audio.quote(cosyVoice)).points, 4)
    const balance = await audio.credits()
    const charged = await audio.submit(locked.quoteId)
    assert.equal(charged.points, cosyPrice)
    assert.equal(await audio.credits(), balance - cosyPrice)
    await audio.cancel(charged.id)
    assert.equal(await audio.credits(), balance)
  }

  await availability(qwen.id, getProvider(await getCatalog(), qwen.id).version, false)
  assert.deepEqual((await options()).models.map(item => item.id), [cosy.id])
  assert.equal((await options()).defaultModelId, cosy.id)
  await preview(qwen.id, 'longanlingxin', 503)
  await availability(cosy.id, getProvider(await getCatalog(), cosy.id).version, false)
  assert.deepEqual((await options()).models, [])
  assert.equal((await options()).voiceEnabled, false)
}
