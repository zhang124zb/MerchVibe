import { computed, onScopeDispose, reactive, ref, shallowRef, watch } from 'vue'
import { call } from './api'
import { isBalanceAmount, sumBalances } from './balance'

const endpoint = '/generation/commerce'
const logoPath = endpoint + '/logo'
const logoId = /^[a-f\d]{8}(?:-[a-f\d]{4}){3}-[a-f\d]{12}$/i
const musicIds = ['BRIGHT', 'TECH', 'PREMIUM', 'WARM']
const styleIds = ['OUTLINE', 'CALLOUT', 'BRAND']
const brandStyleIds = ['BADGE', 'LIGHT', 'DARK']
const cornerIds = ['TOP_LEFT', 'TOP_RIGHT', 'BOTTOM_LEFT', 'BOTTOM_RIGHT']
const sizes = ['SMALL', 'MEDIUM', 'LARGE']
const priceKeys = ['captions', 'advancedStyle', 'logo', 'music']

export const captionLimit = 24
export const brandLimit = 18
export const maxCaptions = 3

const freshDraft = () => ({
  captionsEnabled: false, captions: ['', '', ''], captionStyle: 'OUTLINE',
  brandingEnabled: false, brandKind: 'text', brandText: '', brandStyle: 'BADGE', logo: null,
  logoPosition: 'TOP_RIGHT', logoSize: 'MEDIUM',
  musicEnabled: false, musicTrack: 'BRIGHT',
})
const limitText = (value, max) => Array.from(value).slice(0, max).join('')
export const commerceFailureMessage = task => ({
  COMMERCE_RENDER_UNAVAILABLE: '电商增强处理组件暂不可用，请稍后重试。',
  COMMERCE_RENDER_FAILED: '视频的字幕、品牌角标或配乐合成失败，本次任务未扣除余额。',
  COMMERCE_IMAGE_RENDER_UNAVAILABLE: '图片品牌角标暂时无法处理，本次任务未扣除余额。',
  COMMERCE_IMAGE_RENDER_FAILED: '图片品牌角标合成失败，本次任务未扣除余额。',
})[task?.errorCode]

export function draftCommerceCaptions(productNotes, explicitOnly = false) {
  const lines = productNotes.split(/[\r\n]+/)
  const marked = lines.filter(line => /^\s*(?:核心卖点|商品卖点|卖点|商品特点|商品亮点|亮点|特点)\s*[：:]/u.test(line))
  if (explicitOnly && !marked.length) return []
  const candidates = (marked.length ? marked : lines).flatMap(line => line
    .replace(/^\s*(?:核心卖点|商品卖点|卖点|商品特点|商品亮点|亮点|特点)\s*[：:]/u, '')
    .split(/[、，,；;。！？!?]+/u))
    .map(text => text.replace(/^\s*(?:[-*•]\s+|\d+[.、]\s*)/u, '').trim())
    .filter(text => text.length && Array.from(text).length <= captionLimit
      && (marked.length || !/^(?:为(?:一|这|该)|制作|生成|设计|镜头|先展示|再呈现|最后|画面|请)/u.test(text)))
  return [...new Set(candidates)].slice(0, maxCaptions)
}

export function useCommerce(owner, sessionExpired, type = 'VIDEO') {
  const imageOnly = type === 'IMAGE'
  const draft = reactive(freshDraft())
  const options = shallowRef(null)
  const loading = ref(false)
  const optionsError = ref('')
  const operation = ref(false)
  const logoError = ref('')
  let optionsRequest
  let assetRequest

  const captions = computed(() => draft.captions.map(line => line.trim()).filter(Boolean))
  const enabled = computed(() => draft.brandingEnabled || (!imageOnly && (draft.captionsEnabled || draft.musicEnabled)))
  const validation = computed(() => {
    if (!imageOnly && draft.captionsEnabled && captions.value.length === 0) return '请填写至少一条卖点字幕。'
    if (draft.brandingEnabled && draft.brandKind === 'text' && !draft.brandText.trim()) return '请输入品牌名。'
    if (draft.brandingEnabled && draft.brandKind === 'image' && !draft.logo) return '请先上传品牌 Logo。'
    if (!imageOnly && draft.musicEnabled && !options.value?.musicTracks.some(track => track.id === draft.musicTrack)) return '请确认背景音乐。'
    return ''
  })
  const blocked = computed(() => operation.value || (enabled.value && (!options.value || Boolean(validation.value))))
  const surcharge = computed(() => {
    if (!enabled.value) return 0
    const prices = options.value?.prices
    if (!prices) return null
    const branding = draft.brandingEnabled ? prices.logo : 0
    if (imageOnly) return branding
    return sumBalances(
      branding,
      draft.captionsEnabled ? prices.captions : 0,
      draft.captionsEnabled && draft.captionStyle !== 'OUTLINE' ? prices.advancedStyle : 0,
      draft.musicEnabled ? prices.music : 0,
    )
  })
  const settings = computed(() => {
    if (!enabled.value) return null
    const branding = {
      brandText: draft.brandingEnabled && draft.brandKind === 'text' ? draft.brandText.trim() : null,
      logoImageId: draft.brandingEnabled && draft.brandKind === 'image' ? draft.logo?.id ?? null : null,
      logoPosition: draft.logoPosition,
      logoSize: draft.logoSize,
    }
    if (imageOnly) return branding.brandText ? { ...branding, brandStyle: draft.brandStyle } : branding
    return {
      ...branding,
      captions: draft.captionsEnabled ? captions.value : [],
      captionStyle: draft.captionsEnabled ? draft.captionStyle : 'OUTLINE',
      musicTrack: draft.musicEnabled ? draft.musicTrack : null,
    }
  })

  async function loadOptions() {
    if (loading.value) return
    const request = new AbortController()
    optionsRequest = request
    loading.value = true
    optionsError.value = ''
    try {
      const data = await call(endpoint + '/options', { signal: request.signal })
      if (request.signal.aborted) return
      if (!priceKeys.every(key => isBalanceAmount(data?.prices?.[key]))
          || !Array.isArray(data?.musicTracks)) throw new Error('暂时无法读取电商增强配置。')
      const musicTracks = data.musicTracks.filter(track => track && musicIds.includes(track.id)
        && typeof track.label === 'string' && track.label.trim())
        .map(track => ({
          id: track.id, label: track.label,
          previewUrl: '/api/v1' + endpoint + '/music/' + track.id.toLowerCase(),
        }))
      options.value = { prices: data.prices, musicTracks }
      if (!musicTracks.some(track => track.id === draft.musicTrack)) draft.musicTrack = musicTracks[0]?.id || ''
    } catch (reason) {
      if (!request.signal.aborted) optionsError.value = reason.message
    } finally {
      if (!request.signal.aborted) loading.value = false
    }
  }

  function parseLogo(id) {
    if (typeof id !== 'string' || !logoId.test(id)) return null
    return { id, url: '/api/v1' + logoPath + '/' + id }
  }

  async function changeLogo(action) {
    if (operation.value || !owner.value) return
    const request = new AbortController()
    assetRequest = request
    operation.value = true
    logoError.value = ''
    try {
      await action(request.signal)
    } catch (reason) {
      if (request.signal.aborted) return
      if (reason.status === 401) sessionExpired()
      else logoError.value = reason.message
    } finally {
      if (!request.signal.aborted) operation.value = false
    }
  }

  function uploadLogo(file) {
    if (!file || operation.value || !owner.value) return
    if (file.type ? !['image/jpeg', 'image/png'].includes(file.type) : !/\.(jpe?g|png)$/iu.test(file.name)) {
      logoError.value = '请选择 JPG 或 PNG 格式的图片。'
      return
    }
    if (!file.size || file.size > 5 * 1024 * 1024) {
      logoError.value = 'Logo 图片须大于 0 字节且不超过 5 MiB。'
      return
    }
    return changeLogo(async signal => {
      const previous = draft.logo
      const result = await call(logoPath, { method: 'POST', body: file, signal })
      if (signal.aborted) return
      const logo = parseLogo(result?.id)
      if (!logo) throw new Error('无法确认 Logo 上传结果，请重试。')
      draft.logo = { ...logo, uploadedHere: true }
      if (previous?.uploadedHere && previous.id !== logo.id) {
        await call(logoPath + '/' + previous.id, { method: 'DELETE', signal }).catch(reason => {
          if (reason.status !== 404) throw reason
        })
      }
    })
  }

  function removeLogo() {
    const logo = draft.logo
    if (!logo) return
    return changeLogo(async signal => {
      await call(logoPath + '/' + logo.id, { method: 'DELETE', signal }).catch(reason => {
        if (reason.status !== 404) throw reason
      })
      if (!signal.aborted) draft.logo = null
    })
  }

  function reset() {
    assetRequest?.abort()
    operation.value = false
    Object.assign(draft, freshDraft())
    logoError.value = ''
  }

  function restore(value) {
    reset()
    if (!value || typeof value !== 'object') return
    const lines = !imageOnly && Array.isArray(value.captions)
      ? value.captions.filter(line => typeof line === 'string' && line.trim()).slice(0, maxCaptions) : []
    draft.captionsEnabled = lines.length > 0
    lines.forEach((line, index) => { draft.captions[index] = limitText(line, captionLimit) })
    draft.captionStyle = styleIds.includes(value.captionStyle) ? value.captionStyle : 'OUTLINE'
    draft.logo = parseLogo(value.logoImageId)
    draft.brandText = typeof value.brandText === 'string' ? limitText(value.brandText.trim(), brandLimit) : ''
    draft.brandStyle = brandStyleIds.includes(value.brandStyle) ? value.brandStyle : 'BADGE'
    draft.brandingEnabled = Boolean(draft.logo || draft.brandText)
    draft.brandKind = draft.logo ? 'image' : 'text'
    draft.logoPosition = cornerIds.includes(value.logoPosition) ? value.logoPosition : 'TOP_RIGHT'
    draft.logoSize = sizes.includes(value.logoSize) ? value.logoSize : 'MEDIUM'
    draft.musicEnabled = !imageOnly && musicIds.includes(value.musicTrack)
    if (draft.musicEnabled) draft.musicTrack = value.musicTrack
    if (enabled.value) void loadOptions()
  }

  watch(owner, (current, previous) => {
    if (current === previous || !previous) return
    reset()
  }, { flush: 'sync' })

  onScopeDispose(() => {
    optionsRequest?.abort()
    assetRequest?.abort()
  })

  return { imageOnly, draft, options, loading, optionsError, operation, logoError, enabled, validation,
    blocked, surcharge, settings, loadOptions, uploadLogo, removeLogo, reset, restore }
}
