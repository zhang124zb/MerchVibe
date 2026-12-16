import { formatBalance } from './balance'

export function imageQualities(specs) {
  if (!Array.isArray(specs?.imageOptions)) return specs?.qualities || []
  return specs.imageOptions.map(option => option.quality)
}

export function imagePoints(model, quality) {
  const options = model?.specs?.imageOptions
  if (!Array.isArray(options)) return model?.cost ?? null
  return options.find(option => option.quality === quality)?.points ?? null
}

export function imagePriceRange(model) {
  const options = model?.specs?.imageOptions
  if (!Array.isArray(options)) return formatBalance(model?.cost)
  if (!options.length) return '—'
  const prices = options.map(option => option.points)
  const minimum = Math.min(...prices)
  const maximum = Math.max(...prices)
  return minimum === maximum ? formatBalance(minimum) : `${formatBalance(minimum)}–${formatBalance(maximum)}`
}
