import { formatBalance, isBalanceAmount, parseBalanceInput } from './balance.js'

const defaultQualities = ['480P', '720P', '1080P']
const defaultDurations = [5, 10, 15, 20, 25, 30]
export const videoQualities = ['480P', '720P', '768P', '1080P']
const defaultCombinations = defaultQualities.flatMap(quality => defaultDurations.map(duration => ({ quality, duration })))

export function videoSpecMatrix(entries = [], combinations = []) {
  return combinations.map(({ quality, duration }) => {
    const saved = entries.find(row => row.quality === quality && row.duration === duration)
    return {
      quality, duration,
      supported: saved?.supported === true,
      enabled: saved?.enabled === true,
      points: saved?.points ?? null,
    }
  })
}

export function emptyVideoPrices() {
  return { ECONOMY: [], HIGH_SPEED: [] }
}

export function providerVideoCombinations(mode, model, id) {
  if (model) return model.videoCombinations
  const upstream = id?.trim()
  if (mode !== 'ARK' || !/^(ep-|doubao-seedance-)[a-z0-9][a-z0-9-]*$/.test(upstream)) return []
  if (!upstream.startsWith('doubao-seedance-2-0-')) return defaultCombinations
  const qualities = /-(fast|mini)/.test(upstream) ? defaultQualities.slice(0, 2) : defaultQualities
  return qualities.flatMap(quality => [5, 10, 15].map(duration => ({ quality, duration })))
}

export function defaultVideoSpec(rows, preferred) {
  const open = rows.filter(row => row.enabled && row.supported)
  return open.find(row => row.quality === preferred?.quality && row.duration === preferred?.duration) ?? open[0]
}

function validateModelPrice(value, minimum) {
  const amount = parseBalanceInput(value)
  if (!isBalanceAmount(amount, minimum)) throw new Error('请输入最多两位小数的有效费用。')
  return amount
}

export function modelSpecPayload(form, { legacyVideo = false, imageSpecs, videoSpecs } = {}) {
  const { videoPrices, videoDefaultsByMode, imagePrices, ...payload } = form
  if (payload.type !== 'VIDEO') {
    delete payload.duration
  } else if (!legacyVideo) {
    payload.videoSpecs = videoSpecs ?? videoPrices[payload.mode]
    const preferred = defaultVideoSpec(payload.videoSpecs, videoDefaultsByMode?.[payload.mode])
    if (preferred) payload.videoDefaults = { quality: preferred.quality, duration: preferred.duration }
    delete payload.cost
    delete payload.quality
    delete payload.duration
  }
  if (payload.type === 'IMAGE' && imageSpecs) {
    payload.imageSpecs = imageSpecs
    delete payload.cost
    delete payload.quality
  }
  if (Object.hasOwn(payload, 'cost')) payload.cost = validateModelPrice(payload.cost, payload.type === 'PROMPT' ? 0 : 0.01)
  for (const key of ['imageSpecs', 'videoSpecs']) {
    if (payload[key]) {
      payload[key] = payload[key].map(row => ({
        ...row, points: row.points == null ? null : validateModelPrice(row.points, 0.01),
      }))
    }
  }
  return payload
}

export function modelPriceLabel(model) {
  const specs = model.imageSpecs ?? model.videoSpecs
  if (!Array.isArray(specs)) return formatBalance(model.cost ?? model.pricing)
  const prices = specs.filter(row => row.supported && row.enabled && isBalanceAmount(row.points))
    .map(row => row.points)
  if (!prices.length) return '未开放规格'
  const min = Math.min(...prices)
  const max = Math.max(...prices)
  return min === max ? formatBalance(min) : `${formatBalance(min)}–${formatBalance(max)}`
}
