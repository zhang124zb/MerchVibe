const generationModeLabels = { ECONOMY: '特价模式', HIGH_SPEED: '高速模式' }

export function generationModeLabel(mode, type) {
  return type === 'PROMPT' ? '内部优化' : generationModeLabels[mode] || '—'
}

export function modelModes(type, tier) {
  if (type === 'PROMPT' || tier === 'FLAGSHIP') return ['HIGH_SPEED']
  return tier === 'BASIC' ? ['ECONOMY'] : ['ECONOMY', 'HIGH_SPEED']
}
