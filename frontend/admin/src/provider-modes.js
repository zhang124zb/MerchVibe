const legacyModes = [
  { apiMode: 'OPENAI_COMPATIBLE', label: 'OpenAI API 兼容', defaultBaseUrl: 'https://api.deepseek.com', supportedTypes: ['IMAGE', 'PROMPT'], connectionTestSupported: true },
  { apiMode: 'ARK', label: '火山方舟', defaultBaseUrl: 'https://ark.cn-beijing.volces.com/api/v3', supportedTypes: ['IMAGE', 'VIDEO', 'PROMPT'], connectionTestSupported: true },
  { apiMode: 'TOKEN_PLAN', label: '千问 Token Plan', defaultBaseUrl: 'https://token-plan.maas.qianwenaiapi.com', supportedTypes: ['IMAGE', 'VIDEO'], connectionTestSupported: true },
]

export function providerModes(options) {
  return options?.apiModes?.length ? options.apiModes : legacyModes
}

export function providerMode(options, mode) {
  const key = mode || 'ARK'
  return providerModes(options).find(item => item.apiMode === key) ?? legacyModes.find(item => item.apiMode === key)
}

export function providerModelTypes(options, connection) {
  if (!connection) return []
  return connection.supportedTypes ?? providerMode(options, connection.apiMode)?.supportedTypes ?? []
}

export function providerModels(options, mode, type) {
  const models = providerMode(options, mode)?.models ?? []
  return type ? models.filter(model => model.type === type) : models
}

export function findProviderModel(options, mode, type, id) {
  return providerModels(options, mode, type).find(model => model.id === id?.trim())
}

export function presetConnection(definition) {
  const qwen = ['TOKEN_PLAN', 'QWEN_METERED'].includes(definition.apiMode)
  return {
    apiMode: definition.apiMode,
    baseUrl: definition.defaultBaseUrl,
    chatPath: qwen ? '/compatible-mode/v1/chat/completions' : '/chat/completions',
    modelsPath: qwen ? '/compatible-mode/v1/models' : '/models',
  }
}
