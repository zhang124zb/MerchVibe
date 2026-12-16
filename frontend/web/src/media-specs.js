export const imageRatios = ['1:1', '3:2', '2:3', '4:3', '3:4', '5:4', '4:5', '16:9', '9:16', '21:9', '9:21']
export const videoRatios = ['adaptive', '1:1', '16:9', '9:16', '4:3', '3:4', '21:9']

export function ratioLabel(ratio) {
  return ratio === 'adaptive' ? '自适应' : ratio
}

export function qualityLabel(quality) {
  return quality === '4K' ? '4K（放大）' : quality
}

export function ratioAdaptationNotice(nativeRatios, ratio, firstFrame = false) {
  if (!ratio || !Array.isArray(nativeRatios)) return ''
  if (!nativeRatios.includes(ratio) || (firstFrame && ratio !== 'adaptive')) {
    return '将适配画幅。必要时等比缩放并补边，保留完整画面。'
  }
  return ''
}
