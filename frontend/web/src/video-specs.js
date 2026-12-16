export const videoOutputInvalidMessage = '视频画幅处理失败，已退回本次生成费用。'

function preferredFirst(options, preferred) {
  return options.includes(preferred) ? [preferred, ...options.filter(option => option !== preferred)] : options
}

export function videoQualities(specs) {
  const combinations = specs?.combinations ?? specs?.videoOptions
  const qualities = Array.isArray(combinations) ? [...new Set(combinations.map(option => option.quality))] : specs?.qualities ?? []
  return preferredFirst(qualities, specs?.defaults?.quality)
}

export function videoDurations(specs, quality) {
  const combinations = specs?.combinations ?? specs?.videoOptions
  const durations = Array.isArray(combinations)
    ? [...new Set(combinations.filter(option => option.quality === quality).map(option => option.duration))].sort((left, right) => left - right)
    : specs?.durations ?? []
  return preferredFirst(durations, specs?.defaults?.quality === quality ? specs.defaults.duration : undefined)
}

export function videoPoints(model, quality, duration) {
  const specs = model?.specs
  if (!Array.isArray(specs?.videoOptions)) return model?.cost ?? null
  return specs.videoOptions.find(option => option.quality === quality && option.duration === duration)?.points ?? null
}
