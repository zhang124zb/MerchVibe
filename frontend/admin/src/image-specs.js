const imageQualities = ['1K', '2K', '4K']

export function providerImageQualities(apiMode, model) {
  if (Array.isArray(model?.imageQualities)) return model.imageQualities
  if (apiMode === 'TOKEN_PLAN') return imageQualities
  if (apiMode === 'OPENAI_COMPATIBLE') return ['1K']
  if (['ARK', 'ARK_AGENT_PLAN', 'TOKENDANCE_ARK'].includes(apiMode)) return ['2K']
  return []
}

export function imageSpecRows(entries, qualities = imageQualities) {
  return qualities.map(quality => {
    const saved = entries.find(row => row.quality === quality)
    return {
      quality,
      supported: saved?.supported === true,
      enabled: saved?.enabled === true,
      points: saved?.points ?? null,
    }
  })
}

export function emptyImagePrices() {
  return { ECONOMY: [], HIGH_SPEED: [] }
}
