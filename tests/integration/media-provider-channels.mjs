import assert from 'node:assert/strict'

const post = (body, status) => ({ method: 'POST', body, status })
const providers = '/ai/providers'
const configurations = [
  ['QWEN_METERED', 'https://maas.qianwenaiapi.com', 'sk-ws-fixture-metered-key', 'IMAGE', 'qwen-image-3.0', '2K'],
  ['TOKEN_PLAN', 'https://token-plan.maas.qianwenaiapi.com', 'sk-sp-fixture-subscription-key', 'VIDEO', 'happyhorse-1.1-t2v', '720P', 5],
  ['ARK_AGENT_PLAN', 'https://ark.cn-beijing.volces.com/api/plan/v3', 'fixture-ark-plan-key', 'IMAGE', 'doubao-seedream-5.0-pro', '2K'],
  ['MINIMAX', 'https://api.minimax.cn', 'fixture-minimax-key', 'VIDEO', 'MiniMax-Hailuo-2.3', '768P', 6],
  ['KLING', 'https://api-beijing.klingai.com', 'fixture-access:fixture-secret', 'VIDEO', 'kling-v2-6', '1080P', 5],
  ['ZHIPU_IMAGE', 'https://open.bigmodel.cn/api/paas/v4', 'fixture-zhipu-key', 'IMAGE', 'glm-image', '1K'],
  ['OPENROUTER_MEDIA', 'https://openrouter.ai/api/v1', 'fixture-openrouter-key', 'VIDEO', 'bytedance/seedance-2.5', '720P', 5],
  ['TOKENDANCE_ARK', 'https://tokendance.space/gateway/ark/v3', 'fixture-tokendance-key', 'IMAGE', 'seedream-5.0-pro', '2K'],
  ['TOKENDANCE_MINIMAX', 'https://tokendance.space/gateway/minimax', 'fixture-tokendance-key', 'VIDEO', 'minimax-h3', '768P', 6],
]

export async function verifyMediaProviderChannels({ admin, publisher, customer }) {
  const options = await admin(providers + '/options')
  const wrongHosts = ['https://token-plan.maas.qianwenaiapi.com', 'https://maas.qianwenaiapi.com']
  for (const [index, [apiMode, baseUrl, apiKey, type, providerModel, quality, duration]] of configurations.entries()) {
    const mode = options.apiModes.find(option => option.apiMode === apiMode)
    assert.equal(mode.defaultBaseUrl, baseUrl)
    assert.equal(mode.baseUrlFixed, true)
    const capabilities = mode.models.find(item => item.id === providerModel && item.type === type)
    assert.ok(capabilities)
    const settings = { name: 'Provider fixture ' + apiMode, apiMode, baseUrl, enabled: true, reason: 'Verify isolated provider channel' }
    if (index < 2) await admin(providers, post({ ...settings, baseUrl: wrongHosts[index] }, 400))
    const connection = await admin(providers, post(settings))
    const credentialPath = `${providers}/${connection.id}/credential`
    const credential = { version: connection.version, reason: 'Save offline fixture credential' }
    if (index < 2) await admin(credentialPath, post({ ...credential, apiKey: configurations[1 - index][2] }, 400))
    if (apiMode === 'KLING') await admin(credentialPath, post({ ...credential, apiKey: 'invalid-alone' }, 400))
    const saved = await admin(credentialPath, post({ ...credential, apiKey }))
    assert.equal(saved.keyConfigured, true)
    assert.ok(!JSON.stringify(saved).includes(apiKey))
    assert.equal(saved.channel, /^(OPENROUTER|TOKENDANCE)/.test(apiMode) ? 'AGGREGATOR' : 'OFFICIAL')

    const option = { quality, supported: true, enabled: true, points: 4 + index, ...(type === 'VIDEO' ? { duration } : {}) }
    const specField = type === 'VIDEO' ? 'videoSpecs' : 'imageSpecs'
    const draft = { name: settings.name, type, mode: 'ECONOMY', tier: 'BASIC', providerModel,
      providerConnectionId: connection.id, reason: settings.reason, [specField]: [option] }
    if (apiMode === 'MINIMAX') {
      assert.deepEqual(capabilities.videoCombinations, [
        { quality: '768P', duration: 6 }, { quality: '768P', duration: 10 }, { quality: '1080P', duration: 6 },
      ])
      for (const [quality, duration] of [['720P', 5], ['720P', 10], ['1080P', 10], ['768P', 60]]) {
        const rejected = await admin('/model-revisions', {
          ...post({ ...draft, videoSpecs: [{ ...option, quality, duration }] }, 400), raw: true,
        })
        assert.equal(rejected.value.code, 'MODEL_SPEC_NOT_SUPPORTED')
        assert.match(rejected.value.message, /供应商不支持.+768P/)
      }
    }
    if (index < 2) await admin('/model-revisions', post({ ...draft, providerModel: 'unknown-model-fixture' }, 400))
    const revision = await admin('/model-revisions', post(apiMode === 'MINIMAX' ? {
      ...draft, videoSpecs: [option, { ...option, duration: 10 }], videoDefaults: { quality, duration: 10 },
    } : draft))
    await publisher(`/model-revisions/${revision.id}/publish`, post({ reason: 'Review offline provider fixture' }))
    const allowed = (await customer(`/generation/models?type=${type}&mode=ECONOMY`)).find(item => item.name === settings.name)
    assert.ok(allowed)
    assert.equal(allowed.specs.ratios.length, type === 'IMAGE' ? 11 : 7)
    if (apiMode === 'MINIMAX') {
      assert.deepEqual(allowed.specs.qualities, ['768P'])
      assert.deepEqual(allowed.specs.durations, [6, 10])
      assert.deepEqual(allowed.specs.defaults, { quality: '768P', duration: 10 })
      const quote = await customer('/generation/quotes', post({ type, mode: 'ECONOMY', modelId: allowed.id,
        prompt: 'Offline product fixture', params: { ratio: '9:16', quality, duration, quantity: 1 } }))
      assert.equal(quote.points, option.points)
      const replacement = await admin('/model-revisions', post({ ...draft, replacesModelId: revision.id,
        videoSpecs: [{ ...option, quality: '1080P' }], videoDefaults: { quality: '1080P', duration: 6 } }))
      assert.ok((await customer('/generation/models?type=VIDEO&mode=ECONOMY')).some(item => item.id === allowed.id))
      await publisher(`/model-revisions/${replacement.id}/publish`, post({ reason: 'Review revised video specifications' }))
      const active = (await customer('/generation/models?type=VIDEO&mode=ECONOMY')).filter(item => item.name === settings.name)
      assert.equal(active.length, 1)
      assert.notEqual(active[0].id, allowed.id)
      assert.deepEqual(active[0].specs.combinations, [{ quality: '1080P', duration: 6 }])
    }
  }
}
