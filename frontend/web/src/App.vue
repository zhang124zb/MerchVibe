<script setup>
import { randomUuid } from '../../shared/random-uuid.mjs'
import { exceedsBalance, formatBalance, isBalanceAmount } from './balance'
import { computed, defineAsyncComponent, nextTick, onMounted, onUnmounted, ref, shallowReactive, shallowRef, watch } from 'vue'
import { call } from './api'
import Icon from './Icon.vue'
import ComposerSelect from './ComposerSelect.vue'
import OutputSpecSelect from './OutputSpecSelect.vue'
import CommerceEnhancements from './CommerceEnhancements.vue'
import { qualityLabel, ratioAdaptationNotice, ratioLabel } from './media-specs'
import ReferenceImages from './ReferenceImages.vue'
import ToolGrid from './ToolGrid.vue'
import BrandLogo from './BrandLogo.vue'
import GenerationModeSwitch from './GenerationModeSwitch.vue'
import MembershipPlans from './MembershipPlans.vue'
import AccountAssets from './AccountAssets.vue'
import NotificationBell from './NotificationBell.vue'
import NotificationFeed from './NotificationFeed.vue'
import ProfileMenu from './ProfileMenu.vue'
import SettingsView from './SettingsView.vue'
import SupportCenter from './SupportCenter.vue'
import TemporaryPasswordView from './TemporaryPasswordView.vue'
import EmailAuthForm from './EmailAuthForm.vue'
import PublicLanding from './PublicLanding.vue'
import WorkspaceHome from './WorkspaceHome.vue'
import CasesLibrary from './CasesLibrary.vue'
import StandaloneWorkbenchSpecs from './StandaloneWorkbenchSpecs.vue'
import StandaloneVideoPreview from './StandaloneVideoPreview.vue'
import StandaloneImageEdit from './StandaloneImageEdit.vue'
import StandaloneVideoEdit from './StandaloneVideoEdit.vue'
import AccountOverview from './AccountOverview.vue'
import TaskRecords from './TaskRecords.vue'
import AssetProjectForm from './AssetProjectForm.vue'
import AssetReferencePicker from './AssetReferencePicker.vue'
import { assetProjectsPath, taskMediaReference } from './asset-library'
import UnavailableWorkspace from './UnavailableWorkspace.vue'
import WorkThumbnail from './WorkThumbnail.vue'
import ImageWorkbenchControls from './ImageWorkbenchControls.vue'
import ImageWorkbenchResults from './ImageWorkbenchResults.vue'
import ProjectCanvasPage from './ProjectCanvasPage.vue'
import SkillPlaza from './SkillPlaza.vue'
import { canvasImageUrl, projectAssetsPath } from './canvas-images'
import { imageFailureMessage, imageReferenceInput, useImageWorkbench } from './image-workbench'
import { imageVersionLabel } from './image-records'
import { videoFailureMessage, videoVersionLabel } from './video-records'
import { imagePoints, imageQualities } from './image-specs'
import { videoDurations, videoOutputInvalidMessage, videoPoints, videoQualities } from './video-specs'
import { commerceFailureMessage, useCommerce } from './video-commerce'
import { gallery } from './content'

const AssetLibrary = defineAsyncComponent(() => import('./AssetLibrary.vue'))
const canvasAvailable = true
const navigation = [
  ['home', '首页'], ['account', '账户总览'], ['create', '视频工作台'], ['image', '图片工作台'],
  ['upscale', '视频超分', true], ['canvas', '无限画布', !canvasAvailable], ['skills', '技能广场'], ['assets', '资产库'],
]
const accountNavigation = [
  ['account', '账户总览'], ['upgrade', '会员体系'], ['billing', '订单账单'], ['history', '作品总库'],
  ['invoices', '发票管理', true], ['team', '团队管理', true], ['support', '帮助与客服'],
  ['settings', '系统设置'], ['notifications', '消息通知'],
]
const unavailableViews = ['upscale', 'image-upscale', 'upscale-records', 'invoices', 'team']
if (!canvasAvailable) unavailableViews.push('canvas')
const recordViews = ['video-records', 'image-records']
const standaloneViews = ['create', 'image']
const extraViews = ['explore', 'tools', 'people', ...recordViews, ...unavailableViews, ...accountNavigation.map(([id]) => id)]
const tiers = [['BASIC', '基础'], ['PRO', '专业'], ['FLAGSHIP', '旗舰']]
const modeNames = { ECONOMY: '特价模式', HIGH_SPEED: '高速模式' }
const taskLabels = {
  PENDING: '等待生成', PENDING_DISPATCH: '等待派发', QUEUED: '排队中', SUBMITTED: '已提交',
  RUNNING: '生成中', DISPATCHING: '派发中', FINALIZING: '结果入库中', RECONCILING: '状态确认中',
  SUCCEEDED: '已完成', COMPLETED: '已完成', SUCCESS: '已完成', FAILED: '生成失败', CANCELED: '已取消',
}
const productionStages = { OPTIMIZING_PROMPT: '正在优化提示词', UNDERSTANDING: '理解商品素材中', GENERATING: '生成作品中' }
const taskStatus = task => {
  if (task.mode === 'HIGH_SPEED' && task.status === 'QUEUED') return '等待高速派发'
  if (task.status === 'RUNNING' && (task.stage === 'DELIVERING' || task.stage === 'FINALIZING')) {
    if (task.params?.commerce) return task.type === 'IMAGE' ? '正在添加品牌角标' : '合成电商成片'
    return '结果处理中'
  }
  if (task.status === 'RUNNING' && productionStages[task.stage]) return productionStages[task.stage]
  return taskLabels[task.status] || task.status
}
const terminalTask = status => ['SUCCEEDED', 'COMPLETED', 'SUCCESS', 'FAILED', 'CANCELED', 'CANCELLED'].includes(status)
const POSTER_REFRESH_INTERVAL_MS = 5000
const POSTER_REFRESH_WINDOW_MS = 120000
const readRoute = () => {
  const id = location.hash.slice(1)
  return extraViews.includes(id) || navigation.some(([route]) => route === id) ? id : 'landing'
}
const view = ref(readRoute())
const canvasDirty = ref(false)
const canvasIncoming = shallowRef(null)
const canvasTarget = shallowRef(null)
const canvasWorkspace = shallowRef(null)
const canvasGenerationUpdate = shallowRef(null)
const skillContext = shallowRef(null)
const skillRequest = shallowRef(null)
function emptyWorkbenchSession() {
  return { sessionId: '', prompt: '', reference: null, inputMode: 'text', taskId: '', task: null, mediaIndex: 0 }
}
const workbenchSessions = {
  image: shallowReactive({ ...emptyWorkbenchSession(), revision: 0 }),
  create: shallowReactive({ ...emptyWorkbenchSession(), revision: 0 }),
}
const activeWorkbenchSession = computed(() => workbenchSessions[view.value === 'image' ? 'image' : 'create'])
function workbenchField(session, field) {
  return computed({ get: () => session[field], set: value => { session[field] = value } })
}
const standaloneImageTaskId = workbenchField(workbenchSessions.image, 'taskId')
const standaloneImageSeed = workbenchField(workbenchSessions.image, 'task')
const standaloneImageMediaIndex = workbenchField(workbenchSessions.image, 'mediaIndex')
const imageSessionVersions = shallowRef([])
const imageSessionCursor = ref('')
const imageSessionLoading = ref(false)
const imageSessionError = ref('')
const imageEditSource = shallowRef(null)
const imageEditContext = shallowRef(null)
const imageEditMediaIndex = ref(0)
const imageEditRetryTask = shallowRef(null)
const imageEditBusy = ref(false)
const videoEditSource = shallowRef(null)
const videoEditContext = shallowRef(null)
const videoEditRetryTask = shallowRef(null)
const videoEditBusy = ref(false)
const standaloneVideoSeed = workbenchField(workbenchSessions.create, 'task')
const activeSessionId = computed({
  get: () => activeWorkbenchSession.value.sessionId,
  set: value => { activeWorkbenchSession.value.sessionId = value },
})
const assetTarget = ref('')
const assetItems = shallowRef([])
const assetSaving = ref(false)
const recordsRevision = ref(0)
const user = ref(null)
const showPublicLanding = computed(() => view.value === 'landing' || (!user.value && view.value !== 'home'))
const availableBalance = computed(() => user.value?.availableBalance ?? user.value?.credits)
const sessionChecked = ref(false)
const passwordChangeRequired = ref(false)
const accountSettings = shallowRef(null)
const settingsError = ref('')
const storageUsage = shallowRef(null)
const storageError = ref('')
const settingsPage = ref(null)
const walletAssets = ref(null)
const notificationHeading = ref(null)
const unreadNotifications = ref(0)
const notificationReadChange = shallowRef(null)
const publicLanding = ref(null)
const workspaceMain = ref(null)
const workspaceLogin = ref(null)
const workspaceProjectId = computed(() => view.value === 'canvas' ? canvasWorkspace.value?.projectId || '' : '')
const imageWorkspaceActive = computed(() => Boolean(workspaceProjectId.value && canvasWorkspace.value?.visible))
const type = computed(() => view.value === 'image' || imageWorkspaceActive.value ? 'IMAGE' : 'VIDEO')
const generationAccess = shallowRef(null)
const accessError = ref('')
const allowedModes = computed(() => generationAccess.value?.allowedModes ?? [])
const availableModes = computed(() => generationAccess.value?.availableModes ?? [])
const mode = computed(() => {
  const access = generationAccess.value
  const available = availableModes.value
  if (available.includes(access?.preferredMode)) return access.preferredMode
  if (available.includes(access?.defaultMode)) return access.defaultMode
  return available[0] || access?.defaultMode || 'ECONOMY'
})
const generationAvailable = computed(() => availableModes.value.includes(mode.value))
const alternateModelMode = computed(() => availableModes.value.find(value => value !== mode.value))
const emptyModelNotice = computed(() => user.value
  ? `当前${modeNames[mode.value]}暂无本账户可用的${type.value === 'IMAGE' ? '图片' : '视频'}模型。`
  : '登录后可查看账户可用的模型。')
const accountTier = computed(() => generationAccess.value?.tier || user.value?.plan || 'FREE')
const tier = ref('BASIC')
const models = ref([])
const modelId = ref('')
const selectedImageModels = shallowRef({})
const modelLoading = ref(false)
const modelError = ref('')
const quickReference = computed({
  get: () => activeWorkbenchSession.value.reference,
  set: value => { activeWorkbenchSession.value.reference = value },
})
const videoInputMode = workbenchField(workbenchSessions.create, 'inputMode')
const speedConfirmed = ref(false)
const imageReference = shallowRef(null)
const imageReferenceMode = ref('text')
const selectedReference = computed({
  get: () => imageWorkspaceActive.value ? imageReference.value : quickReference.value,
  set: value => { if (imageWorkspaceActive.value) imageReference.value = value; else quickReference.value = value },
})
const taskReference = computed(() => {
  if (imageWorkspaceActive.value && imageReferenceMode.value === 'text') return null
  if (type.value === 'VIDEO' && videoInputMode.value === 'text') return null
  return selectedReference.value
})
const projectReference = computed(() => imageReference.value?.projectId === workspaceProjectId.value ? imageReference.value : null)
const modelsForTier = computed(() => models.value.filter(model => model.tier === tier.value && model.enabled !== false))
const model = computed(() => modelsForTier.value.find(item => String(item.id) === modelId.value))
const availableTiers = computed(() => tiers.filter(([id]) =>
  models.value.some(model => model.tier === id && model.enabled !== false)))
const tierOptions = computed(() => availableTiers.value.map(([value, label]) => ({ value, label: `${label}档` })))
const activeComposerField = ref('')
const quickPrompt = computed({
  get: () => activeWorkbenchSession.value.prompt,
  set: value => { activeWorkbenchSession.value.prompt = value },
})
const imagePrompt = ref('')
const prompt = computed({
  get: () => imageWorkspaceActive.value ? imagePrompt.value : quickPrompt.value,
  set: value => { if (imageWorkspaceActive.value) imagePrompt.value = value; else quickPrompt.value = value },
})
const promptBox = ref(null)
const imageControls = ref(null)
const referenceImageUpload = ref(false)
const referenceBusy = ref(false)
const promptOptimizationEnabled = ref(false)
const referenceModelError = computed(() => taskReference.value && model.value && !modelLoading.value
  && model.value.referenceImageSupported !== true ? '当前模型不支持参考图，请切换模型或取消选图。' : '')
const referenceCompatibleModel = computed(() => modelsForTier.value.find(item => item.referenceImageSupported === true)
  || models.value.find(item => item.enabled !== false && item.referenceImageSupported === true))
const imageReferenceError = computed(() => {
  if (imageReferenceMode.value !== 'image') return ''
  const image = imageReference.value
  if (!image || (image.projectId ? !projectReference.value : !referenceImageUpload.value)) return '请选择一张参考图。'
  return referenceModelError.value
})
const ratio = ref('16:9')
const imagePreviewRatio = computed(() => {
  const [width, height] = ratio.value.split(':').map(Number)
  return width > 0 && height > 0 ? width / height : 1
})
const quality = ref('480P')
let ratioEdited = false
let qualityEdited = false
const duration = ref(4)
const specs = computed(() => model.value?.specs || {})
const ratios = computed(() => specs.value.ratios || [])
const qualities = computed(() => type.value === 'VIDEO' ? videoQualities(specs.value) : imageQualities(specs.value))
const videoLengths = computed(() => videoDurations(specs.value, quality.value))
const videoSpecUnavailable = computed(() => type.value === 'VIDEO' && Boolean(model.value)
  && (!qualities.value.includes(quality.value) || !videoLengths.value.includes(duration.value)))
const imageSpecUnavailable = computed(() => type.value === 'IMAGE' && Boolean(model.value)
  && !qualities.value.includes(quality.value))
const imageSpecError = computed(() => imageSpecUnavailable.value ? '当前模型暂无可用的图片清晰度。' : '')
const generationPoints = computed(() => {
  if (type.value === 'IMAGE') return imageSpecUnavailable.value ? null : imagePoints(model.value, quality.value)
  return videoSpecUnavailable.value ? null : videoPoints(model.value, quality.value, duration.value)
})
const standalonePricingQuery = computed(() => {
  if (!standaloneViews.includes(view.value) || !user.value || !generationAvailable.value || !model.value?.id
      || modelLoading.value || imageSpecUnavailable.value || videoSpecUnavailable.value || referenceModelError.value
      || (view.value === 'image' && referenceBusy.value)) return ''
  const video = type.value === 'VIDEO'
  if (video && videoInputMode.value === 'reference' && !taskReference.value) return ''
  return new URLSearchParams({
    type: type.value, mode: mode.value, modelId: model.value.id, quality: quality.value, optimizePrompt: 'true',
    ...(video ? { duration: duration.value } : {}), ...imageReferenceInput(taskReference.value),
  }).toString()
})
const standaloneGenerationPrice = ref(null)
const standalonePricePending = ref(false)
const standalonePriceError = ref('')
const standalonePriceReload = ref(0)
const standalonePriceLabel = computed(() => standalonePricePending.value ? '计算中…' : formatBalance(standaloneGenerationPrice.value))
const standaloneModels = computed(() => modelsForTier.value.map(item => {
  const price = type.value === 'VIDEO' ? videoPoints(item, quality.value, duration.value) : imagePoints(item, quality.value)
  return {
    value: String(item.id),
    label: taskReference.value ? `${item.name} · ${item.referenceImageSupported === true ? '支持参考图' : '不支持参考图'}` : item.name,
    detail: price == null ? '' : formatBalance(price) + (type.value === 'VIDEO' ? ' / 条' : ' / 张'),
  }
}))
const commerceOwner = computed(() => user.value?.id)
const canvasImageCommerce = useCommerce(commerceOwner, referenceSessionExpired, 'IMAGE')
const imageCommerceEnabled = computed(() => imageWorkspaceActive.value && canvasWorkspace.value?.commerceOpen === true)
const commerceBlocked = computed(() => imageCommerceEnabled.value && canvasImageCommerce.blocked.value)
const busy = ref(false)
const historyRetrying = ref(false)
const composeStatus = ref('')
const tasks = ref([])
const selectedVideoId = workbenchField(workbenchSessions.create, 'taskId')
const recentVideoTasks = computed(() => {
  const id = selectedVideoId.value
  if (!id) return []
  const seed = standaloneVideoSeed.value
  const selected = tasks.value.find(task => task.type === 'VIDEO' && taskKey(task) === id)
    || (taskKey(seed) === id ? seed : null)
  return selected ? [selected] : []
})
const previewVideoTask = computed(() => recentVideoTasks.value[0] || null)
const standaloneImageTask = computed(() => standaloneImageTaskId.value
  ? tasks.value.find(task => taskKey(task) === standaloneImageTaskId.value) || standaloneImageSeed.value : null)
const standaloneImageResult = computed(() => {
  const urls = taskResults(standaloneImageTask.value)
  return urls.find(url => Number(url.slice(url.lastIndexOf('/') + 1)) === standaloneImageMediaIndex.value) || urls[0]
})
const standaloneImageVersions = computed(() => {
  if (!activeSessionId.value) return []
  const byId = new Map(imageSessionVersions.value.map(task => [taskKey(task), task]))
  for (const task of tasks.value) {
    if (task.type === 'IMAGE' && (task.sessionId || taskKey(task)) === activeSessionId.value) byId.set(taskKey(task), task)
  }
  const seed = standaloneImageSeed.value
  if (seed && !byId.has(taskKey(seed))) byId.set(taskKey(seed), seed)
  return [...byId.values()].sort((left, right) => Date.parse(left.createdAt) - Date.parse(right.createdAt))
})
const imageWorkbench = useImageWorkbench({ active: imageWorkspaceActive, projectId: workspaceProjectId,
  owner: computed(() => user.value?.id), mode,
  model, quality, reference: taskReference, prompt: imagePrompt, tasks, optimizationEnabled: promptOptimizationEnabled,
  refreshWallet: () => loadUser().catch(error => toast(error.message)), sessionExpired: verifySession })
const { tab: imageTab, task: imageTask, mediaSelection: workspaceMediaSelection, history: imageHistory, historyModels: imageHistoryModels,
  historyLoading: imageHistoryLoading, historyError: imageHistoryError, historyCursor: imageHistoryCursor,
  estimate: imageEstimate, estimatePending, estimateError, optimizationPrice, optimizationBusy,
  optimizationError, optimizedPrompt, promptHistory, eta: imageEta } = imageWorkbench
const imageSample = { src: gallery[0].image, title: gallery[0].title, copy: gallery[0].note }
const canGenerateImage = computed(() => Boolean(prompt.value.trim() && model.value && generationAvailable.value
  && !busy.value && !modelLoading.value && !imageReferenceError.value && !imageSpecUnavailable.value && !commerceBlocked.value))
const historyError = ref('')
const showSavedOnly = ref(false)
const savedTasks = shallowRef([])
const savedTasksLoading = ref(false)
const shownTasks = computed(() => showSavedOnly.value ? savedTasks.value : tasks.value)
const isAccountSubview = computed(() => view.value !== 'account' && accountNavigation.some(([id]) => id === view.value))
const activePrimaryView = computed(() => {
  if (view.value === 'video-records') return 'create'
  if (view.value === 'image-records') return 'image'
  if (['image-upscale', 'upscale-records'].includes(view.value)) return 'upscale'
  if (view.value === 'people') return 'assets'
  return isAccountSubview.value ? 'account' : view.value
})
const dialog = ref(null)
const modal = ref('')
const modalError = shallowRef(null)
const helpContext = shallowRef({})
const helpVersion = ref(0)
const helpBusy = ref(false)
const activeWork = ref(null)
const confirmingCancel = ref(false)
const confirmingMediaDelete = ref(false)
const previewError = ref(false)
const resultIndex = ref(0)
const recordResultAction = ref('')
const results = computed(() => taskResults(activeWork.value))
const activeResult = computed(() => results.value[resultIndex.value])
const quote = shallowRef(null)
const quoteStorageWarning = computed(() => {
  if (quote.value?.storageState !== 'TEMPORARY') return ''
  if (quote.value.storageReason === 'AUTO_SAVE_DISABLED') return '自动保存已关闭，结果生成后可预览和下载 24 小时。'
  if (quote.value.storageReason === 'CAPACITY_FULL') return '长期作品容量已满，本次结果预计仅保留 24 小时。可先管理作品腾出名额。'
  return '本次结果预计仅保留 24 小时。'
})
const requestedAfterLogin = ref('')
const email = ref('')
const password = ref('')
const loginEmail = ref(null)
const emailAuthForm = ref(null)
const emailAuthTabsVisible = computed(() => ['login', 'register'].includes(modal.value))
const emailAuthNotice = ref('')
const emailOptions = shallowRef(null)
const registrationEnabled = computed(() => emailOptions.value?.registrationEnabled === true)
const passwordResetEnabled = computed(() => emailOptions.value?.passwordResetEnabled === true)
let emailOptionsRequest
const flashMessage = ref('')
let flashTimer
let historyTimer
let posterRefreshUntil = 0
let nextPosterRefresh = 0
let modelRequest = 0
let accessRequest = 0
let modelLoad = Promise.resolve()
let tasksRequest = 0
let tasksLoading = false
let savedTasksRequest = 0
let preferencesRequest = 0
let storageRequest = 0
let accountEpoch = 0
let notificationTaskRequest = 0
let generationReuseRequest = 0
let imageEditOpenRequest = 0
let imageSessionRequest
let viewRevision = 0
let passwordRevision = 0
let passwordChanging = false
let recheckSession = false
let soundContext
const notified = new Map()

const dialogTitles = {
  account: '账户概览', quote: '确认生成', help: '帮助与客服', register: '注册账户', resetPassword: '找回密码',
  addAssets: '加入资产库',
  assetReference: '从资产库选择',
  imageEdit: '图片局部修改',
  videoEdit: '视频局部修改',
}
const planName = plan => plan === 'FREE' ? '免费' : tiers.find(([id]) => id === plan)?.[1] || '—'
const taskKey = task => task?.id || task?.taskId
const taskDate = (value) => value ? new Date(value).toLocaleString('zh-CN', { dateStyle: 'short', timeStyle: 'short', hour12: false }) : ''

function taskResults(task) {
  const urls = task?.resultUrls?.length ? task.resultUrls : (task?.resultUrl ? [task.resultUrl] : [])
  const id = task?.id || task?.taskId
  if (!id || task.status !== 'SUCCEEDED' || ['DELETED', 'EXPIRED'].includes(workStorageState(task))) return []
  const prefix = '/api/v1/generation/tasks/' + encodeURIComponent(id) + '/media/'
  return urls.filter(url => typeof url === 'string' && url.startsWith(prefix) && /^\d+$/.test(url.slice(prefix.length)))
}

function taskPoster(task) {
  if (task?.type !== 'VIDEO' || !task.posterUrl || !taskResults(task).length) return undefined
  const id = task.id || task.taskId
  const path = '/api/v1/generation/tasks/' + encodeURIComponent(id) + '/poster'
  return task.posterUrl === path ? path : undefined
}

function recordThumbnail(task) {
  return task.type === 'IMAGE' ? taskResults(task)[0] : taskPoster(task)
}

function workStorageState(task) {
  if (!task || task.storageState === 'DELETED') return task?.storageState
  if (task.mediaExpiresAt && Date.parse(task.mediaExpiresAt) <= Date.now()) return 'EXPIRED'
  return task.storageState
}

function workRetention(task) {
  const state = workStorageState(task)
  if (state === 'EXPIRED') return '作品文件已到期'
  if (state === 'DELETED') return '作品文件已删除'
  if (state === 'TEMPORARY') return `临时作品 · ${taskDate(task.mediaExpiresAt)} 到期`
  if (state === 'SAVED' && task.mediaExpiresAt) return `将于 ${taskDate(task.mediaExpiresAt)} 自动清理`
  return ''
}

function toast(message) {
  flashMessage.value = message
  clearTimeout(flashTimer)
  flashTimer = setTimeout(() => { flashMessage.value = '' }, 3700)
}

function canLeaveCanvas() {
  return view.value !== 'canvas' || !canvasDirty.value || window.confirm('项目画布有未保存的修改。确定离开？')
}

function warnAboutUnsavedCanvas(event) {
  if (view.value !== 'canvas' || !canvasDirty.value) return
  event.preventDefault()
  event.returnValue = ''
}

function resetWorkbenchSession(name) {
  const session = workbenchSessions[name]
  Object.assign(session, emptyWorkbenchSession(), { revision: session.revision + 1 })
}

function captureWorkbenchContext(name) {
  const session = workbenchSessions[name]
  return session ? { name, owner: user.value?.id, accountEpoch, revision: session.revision } : null
}

function rememberWorkbenchTask(task, context) {
  const session = context && workbenchSessions[context.name]
  if (!session || context.owner !== user.value?.id || context.accountEpoch !== accountEpoch
      || context.revision !== session.revision || !taskKey(task)
      || task.type !== (context.name === 'image' ? 'IMAGE' : 'VIDEO')) return false
  session.sessionId = task.sessionId || taskKey(task)
  session.taskId = taskKey(task)
  session.task = task
  session.mediaIndex = 0
  return true
}

function clearWorkbenchSessions() {
  resetWorkbenchSession('image')
  resetWorkbenchSession('create')
  referenceBusy.value = false
  imageEditOpenRequest += 1
  quote.value = null
  composeStatus.value = ''
  viewRevision += 1
}

function startGenerationSession() {
  resetWorkbenchSession(view.value === 'image' ? 'image' : 'create')
  referenceBusy.value = false
  imageEditOpenRequest += 1
  composeStatus.value = ''
  quote.value = null
  viewRevision += 1
}

function changeView(next) {
  quote.value = null
  if (modal.value === 'quote') dismissModal()
  if (next !== 'skills') skillContext.value = null
  if (next !== 'assets') assetTarget.value = ''
  if (next !== 'canvas') {
    canvasIncoming.value = null
    canvasTarget.value = null
    canvasWorkspace.value = null
    canvasGenerationUpdate.value = null
    skillRequest.value = null
  }
  viewRevision += 1
  canvasDirty.value = false
  composeStatus.value = ''
  view.value = next
}

function showView(next) {
  if (!user.value && next !== 'home' && next !== 'landing') {
    void showLogin()
    return false
  }
  const changed = view.value !== next
  if (changed) {
    if (!canLeaveCanvas()) return false
    changeView(next)
  }
  if (next === 'landing') {
    if (location.hash) history.replaceState(history.state, '', location.pathname + location.search)
    window.scrollTo(0, 0)
    return true
  }
  if (changed) {
    location.hash = next
    window.scrollTo(0, 0)
  }
  if (next === 'history') refreshWorkLists()
  if (next === 'account' || recordViews.includes(next)) void loadTasks()
  if (['settings', 'history'].includes(next)) void loadStorage()
  if (next === 'settings' && user.value && !accountSettings.value) void loadSettings()
  return true
}

async function enterWorkspace() {
  if (!user.value) return showLogin()
  if (!showView('home')) return
  await nextTick()
  window.scrollTo(0, 0)
  workspaceMain.value?.focus({ preventScroll: true })
}

function hashChanged() {
  const route = readRoute()
  if (route !== 'landing' && route !== 'home' && sessionChecked.value && !user.value && !passwordChangeRequired.value) {
    if (view.value === 'home') history.replaceState(history.state, '', '#home')
    else showView('landing')
    return
  }
  if (view.value === route) return
  if (!canLeaveCanvas()) {
    history.replaceState(history.state, '', '#canvas')
    return
  }
  changeView(route)
  if (passwordChangeRequired.value || !sessionChecked.value) return
  if (view.value === 'history') refreshWorkLists()
  if (view.value === 'account' || recordViews.includes(view.value)) void loadTasks()
  if (['settings', 'history'].includes(view.value)) void loadStorage()
  if (view.value === 'settings' && user.value && !accountSettings.value) void loadSettings()
}

async function openModal(next) {
  if (passwordChangeRequired.value || !sessionChecked.value) return
  modalError.value = null
  modal.value = next
  await nextTick()
  if (modal.value === next && dialog.value && !dialog.value.open) dialog.value.showModal()
}

function openHelp(context = {}) {
  if (busy.value || helpBusy.value) return
  helpContext.value = context
  helpVersion.value += 1
  void openModal('help')
}

function openTaskFeedback(task) {
  const id = taskKey(task)
  if (task?.status === 'FAILED' && id) openHelp({ tab: 'submit', taskId: id })
}

function openSupportTicket(id) {
  if (user.value && id) openHelp({ tab: 'tickets', ticketId: id })
}

function loginForSupport(tab) {
  helpContext.value = { ...helpContext.value, tab }
  showLogin('help')
}

function closeModal() {
  if (busy.value || assetSaving.value || imageEditBusy.value || videoEditBusy.value || (modal.value === 'help' && helpBusy.value)) return
  dismissModal()
}

function closeModalOnBackdrop() {
  if (modal.value !== 'login' && modal.value !== 'register') closeModal()
}

function dismissModal() {
  dialog.value?.close()
  modal.value = ''
  assetItems.value = []
  assetSaving.value = false
  imageEditSource.value = null
  imageEditContext.value = null
  imageEditRetryTask.value = null
  imageEditBusy.value = false
  videoEditSource.value = null
  videoEditContext.value = null
  videoEditRetryTask.value = null
  videoEditBusy.value = false
  modalError.value = null
  requestedAfterLogin.value = ''
  password.value = ''
  emailAuthNotice.value = ''
}

async function loadEmailOptions() {
  emailOptionsRequest?.abort()
  const request = new AbortController()
  emailOptionsRequest = request
  try {
    const options = await call('/auth/email-options', { signal: request.signal })
    if (!request.signal.aborted) {
      emailOptions.value = options
      return options
    }
  } catch {
    if (!request.signal.aborted) emailOptions.value = null
  } finally {
    if (emailOptionsRequest === request) emailOptionsRequest = undefined
  }
}

async function showLogin(next = '', register = false) {
  requestedAfterLogin.value = next
  emailAuthNotice.value = ''
  const opened = openModal('login')
  const options = await loadEmailOptions()
  await opened
  if (register && options?.registrationEnabled && modal.value === 'login') showEmailForm('register')
}

function showEmailForm(next) {
  const enabled = next === 'register' ? registrationEnabled.value : passwordResetEnabled.value
  if (busy.value || !enabled) return
  password.value = ''
  openModal(next)
}

async function returnToLogin(address, completed = false) {
  const registered = modal.value === 'register'
  email.value = address
  password.value = ''
  emailAuthNotice.value = completed ? (registered ? '注册成功，请登录。' : '密码已重置，请使用新密码登录。') : ''
  await openModal('login')
  loginEmail.value?.focus({ preventScroll: true })
}

function showAssetsFromOverview() {
  dismissModal()
  walletAssets.value?.openPanel()
}

function clearSession(requiresPasswordChange = false) {
  const wasSignedIn = Boolean(user.value || passwordChangeRequired.value)
  if (passwordChangeRequired.value !== requiresPasswordChange) accountEpoch += 1
  passwordChangeRequired.value = requiresPasswordChange
  skillContext.value = null
  skillRequest.value = null
  clearWorkbenchSessions()
  user.value = null
  canvasIncoming.value = null
  canvasDirty.value = false
  imageReference.value = null
  quickReference.value = null
  videoInputMode.value = 'text'
  tasksRequest += 1
  tasksLoading = false
  tasks.value = []
  savedTasksRequest += 1
  savedTasks.value = []
  savedTasksLoading.value = false
  showSavedOnly.value = false
  quote.value = null
  if ((requiresPasswordChange && modal.value) || ['task', 'account', 'quote', 'addAssets', 'assetReference', 'imageEdit', 'videoEdit'].includes(modal.value)) dismissModal()
  if (wasSignedIn && !requiresPasswordChange) {
    void loadCapabilities()
    void loadGenerationAccess()
  }
}

function verifySession() {
  const owner = user.value?.id
  if (!owner) return
  if (passwordChanging) {
    recheckSession = true
    return
  }
  const revision = passwordRevision
  void call('/me').then(account => {
    if (account?.mustChangePassword === true && user.value?.id === owner && revision === passwordRevision) {
      clearSession(true)
    }
  }).catch(error => {
    if (error.status !== 401 || user.value?.id !== owner) return
    // A background request may carry the previous cookie while the password update rotates it.
    if (revision === passwordRevision) clearSession()
    else verifySession()
  })
}

async function updatePassword(body) {
  if (busy.value) throw new Error('请等待当前操作完成。')
  busy.value = true
  passwordChanging = true
  passwordRevision += 1
  try {
    return await call('/auth/password', { method: 'PUT', body })
  } finally {
    passwordChanging = false
    busy.value = false
    if (recheckSession) {
      recheckSession = false
      verifySession()
    }
  }
}

function referenceSessionExpired() {
  const hadReference = !!selectedReference.value
  clearSession()
  showLogin()
  if (hadReference) toast('请登录后重新选择参考图。')
}

async function loadUser() {
  const previousId = user.value?.id
  const epoch = accountEpoch
  try {
    const account = await call('/me')
    if (epoch !== accountEpoch) return
    if (account?.mustChangePassword === true) {
      clearSession(true)
      return
    }
    if (passwordChangeRequired.value) accountEpoch += 1
    passwordChangeRequired.value = false
    user.value = account
    if (previousId && previousId === user.value?.id) void walletAssets.value?.refresh(true)
  } catch (error) {
    if (epoch !== accountEpoch) return
    if (error.status !== 401) throw error
    if (previousId) verifySession()
    else clearSession()
  }
}

function updateAvailableBalance(accountId, balance) {
  if (user.value?.id === accountId && typeof balance === 'string') user.value.availableBalance = balance
}

function refreshBillingAccount() {
  void Promise.allSettled([loadUser(), loadGenerationAccess()])
}

async function login() {
  if (busy.value) return
  busy.value = true
  modalError.value = null
  const next = requestedAfterLogin.value
  try {
    const account = await call('/auth/login', {
      method: 'POST',
      body: { email: email.value.trim(), password: password.value },
    })
    if (account?.mustChangePassword === true) {
      clearSession(true)
      return
    }
    await loadUser()
    if (passwordChangeRequired.value) return
    if (!user.value) throw new Error('登录会话未建立，请重试。')
    void loadCapabilities()
    const accessReady = loadGenerationAccess()
    if (next === 'quote') {
      await accessReady
      await nextTick()
      await modelLoad
      if (!user.value || passwordChangeRequired.value) return
    }
    dismissModal()
    toast('已登录，欢迎开始创作。')
    void loadTasks()
  } catch (error) {
    modalError.value = error
    return
  } finally {
    busy.value = false
  }
  if (next === 'quote') void requestQuote()
  else if (next === 'help') {
    if (view.value === 'landing') showView('home')
    openHelp(helpContext.value)
  } else await enterWorkspace()
}

async function resumeAfterPasswordChange() {
  if (!passwordChangeRequired.value) return
  await loadUser()
  if (passwordChangeRequired.value) throw new Error('暂时无法确认登录状态，请重试。')
  if (user.value) {
    showView('home')
    void loadCapabilities()
    void loadGenerationAccess()
    void loadTasks()
    toast('密码已更新，可以开始创作。')
  } else {
    toast('登录已失效，请重新登录。')
  }
}

function temporarySessionExpired() {
  clearSession()
  showLogin()
  toast('登录已失效，请使用有效密码重新登录。')
}

async function logout() {
  if (busy.value || !canLeaveCanvas()) return
  busy.value = true
  try {
    await call('/auth/logout', { method: 'POST' }).catch(error => {
      if (error.status !== 401) throw error
    })
    clearSession()
    showView('home')
    await nextTick()
    workspaceLogin.value?.focus({ preventScroll: true })
    toast('已退出登录。')
  } catch (error) {
    toast(error.message)
  } finally {
    busy.value = false
  }
}

async function loadGenerationAccess() {
  if (passwordChangeRequired.value || !sessionChecked.value) return
  const request = ++accessRequest
  accessError.value = ''
  try {
    const result = await call('/generation/access')
    if (request === accessRequest) generationAccess.value = result
  } catch (error) {
    if (request === accessRequest) accessError.value = error.message
  }
}

async function selectMode(next) {
  if (busy.value || next === mode.value || !availableModes.value.includes(next)) return
  if (!user.value) return showLogin()
  const request = ++accessRequest
  busy.value = true
  try {
    const access = await call('/generation/mode', { method: 'PUT', body: { mode: next } })
    if (request !== accessRequest) return
    const applyMode = async () => {
      if (request !== accessRequest) return
      generationAccess.value = access
      accessError.value = ''
      composeStatus.value = ''
      activeComposerField.value = ''
      await nextTick()
    }
    if (document.startViewTransition && document.visibilityState === 'visible'
      && !window.matchMedia('(prefers-reduced-motion: reduce)').matches
      && document.documentElement.dataset.reducedMotion !== 'true') {
      const transition = document.startViewTransition(applyMode)
      void transition.ready.catch(() => {})
      await transition.updateCallbackDone
    } else {
      await applyMode()
    }
    if (request !== accessRequest) return
    toast(`已切换为${modeNames[mode.value]}`)
  } catch (error) {
    if (request !== accessRequest) return
    if (error.status === 401) {
      clearSession()
      showLogin()
    } else {
      toast(error.message)
      void loadGenerationAccess()
    }
  } finally {
    busy.value = false
  }
}

function refreshAccessOnReturn() {
  if (document.hidden || busy.value) return
  if (passwordChangeRequired.value) {
    void resumeAfterPasswordChange().catch(() => {})
    return
  }
  void loadGenerationAccess()
  if (user.value && standaloneViews.includes(view.value)) void loadTasks(true)
  if (user.value && ['settings', 'history'].includes(view.value)) void loadStorage()
  if (user.value && view.value === 'history') refreshWorkLists()
}

async function loadSettings() {
  if (!user.value) return
  const request = ++preferencesRequest
  settingsError.value = ''
  try {
    const result = await call('/settings')
    if (request === preferencesRequest) accountSettings.value = result
  } catch (error) {
    if (request !== preferencesRequest) return
    if (error.status === 401) verifySession()
    else settingsError.value = error.message
  }
}

function setSettings(value) {
  preferencesRequest += 1
  accountSettings.value = value
}

async function loadStorage() {
  if (!user.value) return
  const request = ++storageRequest
  storageError.value = ''
  try {
    const usage = await call('/generation/storage')
    if (request === storageRequest) storageUsage.value = usage
  } catch (error) {
    if (request !== storageRequest) return
    if (error.status === 401) verifySession()
    else storageError.value = error.message
  }
}

async function resumeCompletionSound() {
  const Context = window.AudioContext || window.webkitAudioContext
  if (!Context) return null
  soundContext ||= new Context()
  if (soundContext.state !== 'running') await soundContext.resume()
  return soundContext
}

function armCompletionSound() {
  if (accountSettings.value?.completionSound && soundContext?.state !== 'running') {
    void resumeCompletionSound().catch(() => {})
  }
}

function playCompletionSound(context) {
  if (context?.state !== 'running') return
  const now = context.currentTime
  for (const [frequency, offset] of [[554, 0], [740, .12]]) {
    const oscillator = context.createOscillator()
    const volume = context.createGain()
    const start = now + offset
    oscillator.frequency.value = frequency
    volume.gain.setValueAtTime(0, start)
    volume.gain.linearRampToValueAtTime(.06, start + .02)
    volume.gain.linearRampToValueAtTime(0, start + .17)
    oscillator.connect(volume)
    volume.connect(context.destination)
    oscillator.start(start)
    oscillator.stop(start + .18)
  }
}

function previewCompletionSound() {
  void resumeCompletionSound().then(playCompletionSound).catch(() => {})
}

function focusSettings() {
  if (showView('settings')) void nextTick(() => settingsPage.value?.focusHeading())
}

function showNotifications() {
  if (showView('notifications')) void nextTick(() => notificationHeading.value?.focus({ preventScroll: true }))
}

async function openNotificationTask(id) {
  if (!user.value) return
  const epoch = accountEpoch
  const request = ++notificationTaskRequest
  try {
    const task = await call('/generation/tasks/' + encodeURIComponent(id))
    if (epoch === accountEpoch && request === notificationTaskRequest && !modal.value) openWork(task, 'task')
  } catch (error) {
    if (epoch !== accountEpoch || request !== notificationTaskRequest) return
    if (error.status === 401) verifySession()
    else if (error.status === 404) toast('这项生成记录已无法查看。')
    else toast(error.message)
  }
}

async function loadModels(keepLayout = false) {
  const request = ++modelRequest
  if (keepLayout !== true || !generationAvailable.value) models.value = []
  modelLoading.value = generationAvailable.value
  modelError.value = ''
  if (!generationAvailable.value) return
  try {
    const query = new URLSearchParams({ type: type.value, mode: mode.value })
    const result = await call('/generation/models?' + query)
    if (request !== modelRequest) return
    models.value = Array.isArray(result) ? result : (result?.models || [])
    if (!modelsForTier.value.length) {
      const firstTier = models.value.find(item => item.enabled !== false)?.tier
      if (firstTier) tier.value = firstTier
    }
  } catch (error) {
    if (request === modelRequest) {
      models.value = []
      if (error.status !== 401) modelError.value = error.message
    }
  } finally {
    if (request === modelRequest) modelLoading.value = false
  }
}

async function loadCapabilities() {
  if (passwordChangeRequired.value || !sessionChecked.value) return
  const epoch = accountEpoch
  try {
    const result = await call('/generation/capabilities')
    if (epoch === accountEpoch) {
      referenceImageUpload.value = result?.referenceImageUpload === true
      promptOptimizationEnabled.value = result?.promptOptimization?.enabled === true
    }
  } catch {
    if (epoch === accountEpoch) {
      referenceImageUpload.value = false
      promptOptimizationEnabled.value = false
    }
  }
}

function notifyTaskChanges(previous, next) {
  const before = new Map(previous.map(task => [task.id || task.taskId, task.status]))
  const seenIds = new Set(next.map(task => task.id || task.taskId))
  for (const id of notified.keys()) {
    if (!seenIds.has(id)) notified.delete(id)
  }

  const changes = next.filter(task => {
    const id = task.id || task.taskId
    const previousStatus = before.get(id)
    if (!previousStatus || terminalTask(previousStatus) || previousStatus === task.status) return false
    const seen = notified.get(id) || new Set()
    if (seen.has(task.status)) return false
    seen.add(task.status)
    notified.set(id, seen)
    return true
  })
  const completed = changes.filter(task => task.status === 'SUCCEEDED').length
  const failed = changes.filter(task => task.status === 'FAILED').length
  const started = changes.filter(task => task.mode === 'ECONOMY'
    && before.get(task.id || task.taskId) === 'QUEUED' && task.status === 'RUNNING').length
  const messages = []
  if (accountSettings.value?.completionNotification) {
    if (completed) messages.push(`${completed} 项生成完成，可在我的作品中查看`)
    if (failed) messages.push(`${failed} 项生成失败，可在我的作品中查看详情`)
  }
  if (accountSettings.value?.queueNotification && started) messages.push(`${started} 项任务已开始生成`)
  if (messages.length) toast(messages.join('。') + '。')
  if (completed && accountSettings.value?.completionSound) playCompletionSound(soundContext)
}

function updateActiveWork(next) {
  if (modal.value !== 'task' || !activeWork.value) return
  const activeId = activeWork.value.id || activeWork.value.taskId
  activeWork.value = next.find(task => (task.id || task.taskId) === activeId) || activeWork.value
}

function openGenerationProject(task) {
  if (!canvasAvailable || busy.value || !task?.canvasProjectId || task.status !== 'SUCCEEDED' || !showView('canvas')) return false
  canvasTarget.value = { projectId: task.canvasProjectId, taskId: taskKey(task) }
  closeModal()
  return true
}

function updateGenerationProjects(next, pending) {
  const projectId = workspaceProjectId.value
  if (projectId) {
    const taskIds = next.filter(task => ['IMAGE', 'VIDEO'].includes(task.type) && !task.videoEdit
      && (!task.imageEdit || task.imageEdit.autoReplace) && task.status === 'SUCCEEDED'
      && task.canvasProjectId === projectId && pending.has(taskKey(task))).map(taskKey)
    if (taskIds.length) canvasGenerationUpdate.value = { projectId, taskIds }
  }
}

function updateWorkbenchTasks(next) {
  for (const session of Object.values(workbenchSessions)) {
    const latest = next.find(task => taskKey(task) === session.taskId)
    if (latest) session.task = latest
  }
}

async function loadTasks(quiet = false) {
  if (!user.value || (quiet && tasksLoading)) return
  const request = ++tasksRequest
  const owner = user.value.id
  const epoch = accountEpoch
  tasksLoading = true
  try {
    const result = await call('/generation/tasks')
    if (request !== tasksRequest || owner !== user.value?.id || epoch !== accountEpoch) return
    const next = Array.isArray(result) ? result : (result?.tasks || [])
    const tracked = Object.values(workbenchSessions).filter(session => session.taskId && session.task
      && !terminalTask(session.task.status) && !next.some(task => taskKey(task) === session.taskId))
      .map(session => session.taskId)
    const extra = await Promise.all(tracked.map(async id => {
      try { return await call('/generation/tasks/' + encodeURIComponent(id)) }
      catch (error) {
        if (error.status === 401) throw error
        return { unavailableId: error.status === 404 ? id : null }
      }
    }))
    if (request !== tasksRequest || owner !== user.value?.id || epoch !== accountEpoch) return
    for (const task of extra) {
      if (taskKey(task)) next.push(task)
      else if (task?.unavailableId) {
        for (const session of Object.values(workbenchSessions)) {
          if (session.taskId === task.unavailableId) {
            session.taskId = ''
            session.task = null
          }
        }
      }
    }
    const seeds = Object.values(workbenchSessions).map(session => session.task).filter(Boolean)
    const previous = [...new Map([...seeds, ...tasks.value].map(task => [taskKey(task), task])).values()]
    const pending = new Set(previous.filter(task => !terminalTask(task.status)).map(taskKey))
    notifyTaskChanges(previous, next)
    tasks.value = next
    updateWorkbenchTasks(next)
    updateGenerationProjects(next, pending)
    if (next.some(task => pending.has(task.id || task.taskId) && terminalTask(task.status))) {
      posterRefreshUntil = 0
      void loadUser().catch(() => {})
      if (['settings', 'history'].includes(view.value)) void loadStorage()
      if (view.value === 'history' && showSavedOnly.value) void loadSavedTasks()
    }
    updateActiveWork(next)
    historyError.value = ''
  } catch (error) {
    if (request !== tasksRequest) return
    if (error.status === 401) verifySession()
    else if (!quiet) historyError.value = error.message
  } finally {
    if (request === tasksRequest) tasksLoading = false
  }
}

function refreshImageEditAccount(task) {
  if (taskKey(task) && !tasks.value.some(item => taskKey(item) === taskKey(task))) {
    tasks.value = [task, ...tasks.value]
  }
  void loadTasks()
  void loadUser().catch(error => toast(error.message))
}

async function loadSavedTasks(quiet = false) {
  if (!user.value || (quiet && savedTasksLoading.value)) return
  const request = ++savedTasksRequest
  savedTasksLoading.value = true
  try {
    const result = await call('/generation/tasks?storage=saved')
    if (request !== savedTasksRequest) return
    savedTasks.value = Array.isArray(result) ? result : (result?.tasks || [])
    if (showSavedOnly.value) updateActiveWork(savedTasks.value)
  } catch (error) {
    if (request !== savedTasksRequest) return
    if (error.status === 401) verifySession()
  } finally {
    if (request === savedTasksRequest) savedTasksLoading.value = false
  }
}

function refreshWorkLists() {
  posterRefreshUntil = 0
  void loadTasks()
  if (showSavedOnly.value) void loadSavedTasks()
}

function toggleSavedWorks() {
  showSavedOnly.value = !showSavedOnly.value
  if (showSavedOnly.value) void loadSavedTasks()
}

function refreshPendingPosters(pollingActiveTasks) {
  const pending = view.value === 'history' && user.value && shownTasks.value.some(task =>
    task.type === 'VIDEO' && task.posterPending === true && !taskPoster(task) && taskResults(task).length)
  if (!pending) {
    posterRefreshUntil = 0
    return
  }
  const now = Date.now()
  if (!posterRefreshUntil) {
    posterRefreshUntil = now + POSTER_REFRESH_WINDOW_MS
    nextPosterRefresh = now
  }
  if (now >= posterRefreshUntil || now < nextPosterRefresh) return
  nextPosterRefresh = now + POSTER_REFRESH_INTERVAL_MS
  if (showSavedOnly.value) void loadSavedTasks(true)
  else if (!pollingActiveTasks) void loadTasks(true)
}

function manageSavedWorks() {
  if (showView('history') && !showSavedOnly.value) toggleSavedWorks()
}

function showAllWorks() {
  showSavedOnly.value = false
  showView('history')
}

function showGenerationHistory(mediaType) {
  showView(mediaType === 'IMAGE' ? 'image-records' : 'video-records')
}

async function usePrompt(item) {
  if (!showView((item.kind || item.mode) === 'image' ? 'image' : 'create')) return
  closeModal()
  prompt.value = item.prompt
  await nextTick()
  promptBox.value?.focus()
}

function selectComposerModel(item) {
  if (!models.value.some(candidate => String(candidate.id) === String(item.id) && candidate.enabled !== false)) return
  tier.value = item.tier
  modelId.value = String(item.id)
  composeStatus.value = ''
}

async function restoreGenerationSettings(task, isCurrent, notices) {
  const originalMode = task.commerceSource?.generationMode || task.mode
  if (originalMode && originalMode !== mode.value) {
    if (availableModes.value.includes(originalMode)) await selectMode(originalMode)
    if (!isCurrent()) return
    if (mode.value !== originalMode) notices.push('原生成模式当前不可用，请核对已选模式。')
  }
  await nextTick()
  await modelLoad
  if (!isCurrent()) return
  const originalModel = models.value.find(item => String(item.id) === String(task.modelId) && item.enabled !== false)
  if (!originalModel) {
    notices.push('原模型当前不可用，请核对已选模型。')
    return
  }
  selectComposerModel(originalModel)
  await nextTick()
  if (!isCurrent()) return
  const parameters = task.params || {}
  const hasRatio = specs.value.ratios?.includes(parameters.ratio)
  const hasQuality = qualities.value.includes(parameters.quality)
  if (hasRatio) {
    ratioEdited = true
    ratio.value = parameters.ratio
  }
  if (hasQuality) {
    qualityEdited = true
    quality.value = parameters.quality
  }
  await nextTick()
  if (!isCurrent()) return
  const hasDuration = type.value === 'VIDEO' && videoLengths.value.includes(parameters.duration)
  if (hasDuration) duration.value = parameters.duration
  if ((parameters.ratio && !hasRatio) || (parameters.quality && !hasQuality) ||
      (type.value === 'VIDEO' && parameters.duration && !hasDuration)) {
    notices.push('部分原参数当前不可用，请核对参数设置。')
  }
}

async function restoreUploadedReference(id, isCurrent, notices) {
  try {
    const images = referenceImageUpload.value ? await call('/assets/reference-images') : []
    if (!isCurrent()) return null
    const original = images.find(item => item.id === id)
    if (original) return { id, url: '/api/v1/assets/reference-images/' + encodeURIComponent(id) }
    notices.push('原参考图已不可用，请重新选择。')
  } catch (error) {
    if (!isCurrent()) return null
    if (error.status === 401) verifySession()
    notices.push('无法读取原参考图，请重新选择。')
  }
  return null
}

function assetLibraryReference(item, project) {
  const url = canvasImageUrl(item)
  if (item?.type !== 'IMAGE' || !item.id || !project?.id || !url || item.url !== url) return null
  return {
    id: item.id, projectId: project.id, url, label: item.label || '参考图',
    libraryProjectId: project.id, libraryItemId: item.id,
    libraryTitle: project.title, libraryKind: project.kind,
  }
}

function openAssetReferencePicker() {
  if (busy.value || !standaloneViews.includes(view.value) || (view.value === 'image' && referenceBusy.value)) return
  if (!user.value) return void showLogin()
  void openModal('assetReference')
}

function selectWorkbenchReference(reference) {
  generationReuseRequest += 1
  selectedReference.value = reference
}

function selectAssetReference({ item, project }) {
  if (!user.value || modal.value !== 'assetReference' || !standaloneViews.includes(view.value)) return
  if (view.value === 'image' && referenceBusy.value) return
  const reference = assetLibraryReference(item, project)
  if (!reference) return toast('这张图片已无法使用，请重新选择。')
  selectWorkbenchReference(reference)
  closeModal()
}

async function restoreLibraryReference(task, isCurrent, notices) {
  try {
    const project = await call(assetProjectsPath + '/' + encodeURIComponent(task.referenceAssetProjectId))
    if (!isCurrent()) return null
    const item = project.items?.find(item => item.id === task.referenceAssetId)
    const reference = item && assetLibraryReference(item, project)
    if (reference) return reference
    notices.push('原资产库参考图已不可用，请重新选择。')
  } catch (error) {
    if (!isCurrent()) return null
    if (error.status === 401) verifySession()
    notices.push('无法读取原资产库参考图，请重新选择。')
  }
  return null
}

function isStandaloneImageEdit(task) {
  return task?.type === 'IMAGE' && task.imageEdit?.sourceType === 'TASK' && !task.imageEdit.projectId
}

function isStandaloneVideoEdit(task) {
  return task?.type === 'VIDEO' && task.videoEdit && !task.videoEdit.projectId && !task.videoEdit.itemId
}

async function openVideoEdit(task, retryTask = null) {
  if (busy.value || videoEditBusy.value || task?.type !== 'VIDEO') return
  if (!taskResults(task)[0]) return toast('这个视频已不可用，请选择其他版本。')
  const owner = user.value?.id
  if (!owner) return void showLogin()
  await resumeGenerationSession(task)
  if (owner !== user.value?.id || view.value !== 'create' || taskKey(previewVideoTask.value) !== taskKey(task)) return
  videoEditSource.value = task
  videoEditContext.value = captureWorkbenchContext('create')
  videoEditRetryTask.value = retryTask
  void openModal('videoEdit')
}

function finishStandaloneVideoEdit(task) {
  if (!videoEditSource.value || !rememberWorkbenchTask(task, videoEditContext.value)) return
  generationReuseRequest += 1
  tasksRequest += 1
  tasksLoading = false
  tasks.value = [task, ...tasks.value.filter(item => taskKey(item) !== taskKey(task))]
  recordsRevision.value += 1
  closeModal()
  void loadUser().catch(error => toast(error.message))
  toast('片段修改已提交，完成后在预览区显示新版本，原版本保留在生成记录。')
}

function selectImageVersion(task, index = 0) {
  standaloneImageTaskId.value = taskKey(task)
  standaloneImageSeed.value = task
  standaloneImageMediaIndex.value = index
}

async function loadImageSessionVersions(append = false) {
  const session = activeSessionId.value
  const owner = user.value?.id
  if (!owner || view.value !== 'image' || !session || (append && (!imageSessionCursor.value || imageSessionLoading.value))) return
  imageSessionRequest?.abort()
  const request = new AbortController()
  imageSessionRequest = request
  imageSessionLoading.value = true
  imageSessionError.value = ''
  const query = new URLSearchParams({ type: 'IMAGE' })
  if (append) query.set('before', imageSessionCursor.value)
  try {
    const page = await call('/generation/sessions/' + encodeURIComponent(session) + '/tasks?' + query, { signal: request.signal })
    if (request.signal.aborted || owner !== user.value?.id || session !== activeSessionId.value || view.value !== 'image') return
    if (!Array.isArray(page?.items)) throw new Error('暂时无法读取会话版本，请重试。')
    const byId = new Map((append ? imageSessionVersions.value : []).map(task => [taskKey(task), task]))
    for (const task of page.items) byId.set(taskKey(task), task)
    imageSessionVersions.value = [...byId.values()]
    imageSessionCursor.value = page.nextCursor || ''
  } catch (error) {
    if (request.signal.aborted) return
    if (error.status === 401) verifySession()
    else imageSessionError.value = error.message
  } finally {
    if (!request.signal.aborted) imageSessionLoading.value = false
  }
}

async function openImageEdit(task, mediaIndex = 0, retryTask = null) {
  if (busy.value || imageEditBusy.value || task?.type !== 'IMAGE') return
  const url = '/api/v1/generation/tasks/' + encodeURIComponent(taskKey(task)) + '/media/' + mediaIndex
  if (!taskResults(task).includes(url)) return toast('这张图片已不可用，请选择其他版本。')
  const owner = user.value?.id
  if (!owner) return void showLogin()
  if (!showView('image')) return
  const request = ++imageEditOpenRequest
  await reuseImageTask(task)
  if (request !== imageEditOpenRequest || owner !== user.value?.id || view.value !== 'image'
      || taskKey(standaloneImageTask.value) !== taskKey(task)) return
  standaloneImageMediaIndex.value = mediaIndex
  imageEditSource.value = task
  imageEditContext.value = captureWorkbenchContext('image')
  imageEditMediaIndex.value = mediaIndex
  imageEditRetryTask.value = retryTask
  void openModal('imageEdit')
}

function finishStandaloneImageEdit(task) {
  if (!imageEditSource.value || !rememberWorkbenchTask(task, imageEditContext.value)) return
  tasksRequest += 1
  tasksLoading = false
  tasks.value = [task, ...tasks.value.filter(item => taskKey(item) !== taskKey(task))]
  recordsRevision.value += 1
  closeModal()
  void loadUser().catch(error => toast(error.message))
  toast('修改任务已提交，可在当前预览和生成记录中查看。')
}

async function reuseImageTask(task, setSection = null, retrying = false) {
  const owner = user.value?.id
  if (!owner || busy.value || (view.value === 'image' && referenceBusy.value)) return
  const projectId = setSection ? workspaceProjectId.value : ''
  if (setSection) {
    if (!imageWorkspaceActive.value) return
    setSection('compose')
  } else if (!showView('image')) return
  if (!setSection) {
    activeSessionId.value = task.sessionId || taskKey(task)
    standaloneImageTaskId.value = taskKey(task)
    standaloneImageSeed.value = task
    standaloneImageMediaIndex.value = 0
  }
  const request = ++generationReuseRequest
  const revision = viewRevision
  const isCurrent = () => request === generationReuseRequest && owner === user.value?.id && revision === viewRevision
    && (projectId ? workspaceProjectId.value === projectId && imageWorkspaceActive.value : view.value === 'image')
  closeModal()
  prompt.value = task.prompt || ''
  if (imageCommerceEnabled.value) canvasImageCommerce.restore(task.params?.commerce)
  selectedReference.value = null
  if (projectId) imageReferenceMode.value = task.referenceAssetId || task.referenceImageId ? 'image' : 'text'
  const notices = []
  await restoreGenerationSettings(task, isCurrent, notices)
  if (!isCurrent()) return
  if (task.referenceAssetId && !projectId) {
    const restored = await restoreLibraryReference(task, isCurrent, notices)
    if (!isCurrent()) return
    selectedReference.value = restored
  } else if (task.referenceAssetId) {
    const url = task.referenceAssetProjectId === projectId
      ? canvasImageUrl({ sourceType: 'UPLOAD', sourceId: task.referenceAssetId }, projectId) : ''
    if (url) {
      try {
        const available = await call(projectAssetsPath(projectId))
        if (!isCurrent()) return
        if (available.some(asset => asset.id === task.referenceAssetId)) {
          imageReference.value = { id: task.referenceAssetId, projectId, url, label: '项目图片' }
        } else notices.push('原项目素材已不可用，请重新选择。')
      } catch (error) {
        if (!isCurrent()) return
        if (error.status === 401) verifySession()
        notices.push('无法读取原项目素材，请重新选择。')
      }
    } else notices.push(projectId ? '请在当前画布中选择一张项目素材。' : '请重新选择本次生成的参考图。')
  } else if (task.referenceImageId) {
    const original = await restoreUploadedReference(task.referenceImageId, isCurrent, notices)
    if (!isCurrent()) return
    selectedReference.value = original
  }
  composeStatus.value = notices.join(' ') || (retrying ? '已带入原任务设置，请确认后重新生成。' : '')
  if (projectId) imageControls.value?.focusPrompt()
  else promptBox.value?.focus()
}

function changeCanvasWorkspace(context) {
  if (view.value !== 'canvas') return
  canvasWorkspace.value = context
}

function openSkillPlaza(context) {
  if (showView('skills')) skillContext.value = context
}

function openSkillWorkbench(request) {
  if (canvasAvailable && user.value && showView('canvas')) skillRequest.value = request
}

function consumeSkillRequest(token) {
  if (skillRequest.value?.token === token) skillRequest.value = null
}

function selectProjectReference(reference) {
  if (reference.projectId !== workspaceProjectId.value || !user.value) return
  imageReference.value = reference
  imageReferenceMode.value = 'image'
}

function clearRemovedProjectReference({ id, projectId }) {
  if (projectReference.value?.projectId === projectId && projectReference.value.id === id) imageReference.value = null
}

function finishCanvasTarget(id) {
  if (canvasTarget.value?.projectId === id) canvasTarget.value = null
}

function addMediaToCanvas(items) {
  if (!canvasAvailable || !user.value || !items.length || !showView('canvas')) return
  canvasIncoming.value = { items }
  closeModal()
}

function addWorkToCanvas(task, source) {
  if (!taskResults(task).includes(source)) return toast('这项作品已无法添加，请查看作品状态。')
  addMediaToCanvas([taskMediaReference(task, source)])
}

function openAssetProject(id) {
  if (showView('assets')) assetTarget.value = id
}

function addMediaToAssets(items) {
  if (!user.value || !items.length) return
  if (items.length > 100) return toast('一个资产库项目最多可存放 100 项素材，请减少本次选择。')
  assetItems.value = items
  void openModal('addAssets')
}

function finishAddingAssets(project) {
  closeModal()
  void loadTasks(true)
  toast(`已保存到资产库项目「${project.title}」。`)
}

async function resumeGenerationSession(task, retrying = false) {
  if (task.type === 'IMAGE') return reuseImageTask(task, null, retrying)
  const owner = user.value?.id
  if (task.type !== 'VIDEO' || !owner || busy.value || !showView('create')) return
  const request = ++generationReuseRequest
  const id = taskKey(task)
  activeSessionId.value = task.sessionId || id
  standaloneVideoSeed.value = task
  selectedVideoId.value = id
  quickPrompt.value = task.prompt || ''
  quickReference.value = null
  const usesReference = task.referenceTaskId || task.referenceImageId || task.referenceAssetId
  videoInputMode.value = usesReference ? 'reference' : 'text'
  closeModal()
  if (task.videoEdit) {
    quickPrompt.value = ''
    videoInputMode.value = 'text'
    composeStatus.value = '已载入这个视频版本，可在预览区继续修改。'
    return
  }
  const revision = viewRevision
  const isCurrent = () => owner === user.value?.id && view.value === 'create' && viewRevision === revision
    && request === generationReuseRequest
  const notices = []
  await restoreGenerationSettings(task, isCurrent, notices)
  if (!isCurrent()) return
  if (task.referenceAssetId) {
    const restored = await restoreLibraryReference(task, isCurrent, notices)
    if (!isCurrent()) return
    quickReference.value = restored
  } else if (task.referenceTaskId && !task.referenceAssetProjectId) {
    try {
      const source = tasks.value.find(item => taskKey(item) === task.referenceTaskId)
        || await call('/generation/tasks/' + encodeURIComponent(task.referenceTaskId))
      const index = task.referenceTaskMediaIndex ?? 0
      const url = `/api/v1/generation/tasks/${encodeURIComponent(task.referenceTaskId)}/media/${index}`
      if (!isCurrent()) return
      if (taskResults(source).includes(url)) {
        quickReference.value = { id: task.referenceTaskId, taskId: task.referenceTaskId, mediaIndex: index, url }
      } else notices.push('原首帧已不可用，请重新选择。')
    } catch (error) {
      if (!isCurrent()) return
      if (error.status === 401) verifySession()
      notices.push('暂时无法载入原首帧，请重新选择。')
    }
  } else if (task.referenceImageId) {
    const original = await restoreUploadedReference(task.referenceImageId, isCurrent, notices)
    if (!isCurrent()) return
    quickReference.value = original
  } else if (usesReference) {
    notices.push('请重新选择本次生成的视频首帧。')
  }
  composeStatus.value = notices.join(' ') || (retrying ? '已带入原任务设置，请确认后重新生成。' : '')
  await nextTick()
  if (isCurrent()) promptBox.value?.focus()
}

async function useImageForVideo(task, source) {
  if (busy.value || task.type !== 'IMAGE' || !taskResults(task).includes(source) || !showView('create')) return
  const item = taskMediaReference(task, source)
  activeSessionId.value = task.sessionId || item.sourceId
  quickPrompt.value = ''
  quickReference.value = { id: item.sourceId, taskId: item.sourceId, mediaIndex: item.mediaIndex, url: source }
  videoInputMode.value = 'reference'
  closeModal()
  await nextTick()
  promptBox.value?.focus()
}

const quoteInput = computed(() => {
  const commerce = imageCommerceEnabled.value ? canvasImageCommerce.settings.value : null
  return {
    type: type.value,
    mode: mode.value,
    modelId: model.value?.id,
    prompt: prompt.value.trim(),
    ...(standaloneViews.includes(view.value) ? { optimizePrompt: true } : {}),
    ...imageReferenceInput(taskReference.value),
    params: { ratio: ratio.value, quality: quality.value, quantity: 1,
      ...(type.value === 'VIDEO' ? { duration: duration.value } : {}), ...(commerce ? { commerce } : {}) },
  }
})

function quoteIsCurrent(current) {
  return current.input === quoteInput.value && current.sourceView === view.value
    && current.projectId === workspaceProjectId.value && current.owner === user.value?.id
    && current.ownerEpoch === accountEpoch
    && current.viewRevision === viewRevision && (!current.expiresAt || Date.parse(current.expiresAt) > Date.now())
}

async function requestQuote(showWorkspaceResults) {
  composeStatus.value = ''
  if (!prompt.value.trim()) return
  if (busy.value || historyRetrying.value || modelLoading.value || !generationAvailable.value || commerceBlocked.value
    || (view.value === 'image' && referenceBusy.value)) return
  if (view.value === 'create' && ((mode.value === 'HIGH_SPEED' && !speedConfirmed.value)
    || (videoInputMode.value === 'reference' && !taskReference.value))) return
  if (!user.value) return showLogin('quote')
  if (!model.value || videoSpecUnavailable.value || imageSpecUnavailable.value
    || (imageWorkspaceActive.value ? imageReferenceError.value : referenceModelError.value)) return
  if (quote.value?.blockedByTaskLimit && quoteIsCurrent(quote.value)) {
    openModal('quote')
    return
  }
  const input = quoteInput.value
  const sourceView = view.value
  const owner = user.value.id
  const projectId = workspaceProjectId.value
  const sessionId = standaloneViews.includes(sourceView) ? activeSessionId.value : ''
  const workbenchContext = captureWorkbenchContext(sourceView)
  const ownerEpoch = accountEpoch
  const revision = viewRevision
  const referenceImage = taskReference.value
  const modelName = model.value.name
  busy.value = true
  try {
    const result = await call('/generation/quotes', { method: 'POST', body: input })
    if (input !== quoteInput.value || owner !== user.value?.id || ownerEpoch !== accountEpoch || sourceView !== view.value
        || revision !== viewRevision || projectId !== workspaceProjectId.value) return
    const adaptationNotice = ratioAdaptationNotice(specs.value.nativeRatios, input.params.ratio,
      input.type === 'VIDEO' && Boolean(referenceImage))
    quote.value = { ...result, input, referenceImage, modelName, owner, ownerEpoch, sourceView, projectId, sessionId, adaptationNotice, workbenchContext,
      viewRevision: revision, showWorkspaceResults: typeof showWorkspaceResults === 'function' ? showWorkspaceResults : null,
      idempotencyKey: randomUuid() }
    openModal('quote')
  } catch (error) {
    if (owner !== user.value?.id || ownerEpoch !== accountEpoch || sourceView !== view.value || revision !== viewRevision) return
    if (error.status === 401) {
      clearSession()
      showLogin(referenceImage ? '' : 'quote')
      if (referenceImage) toast('请登录后重新选择参考图。')
    } else {
      composeStatus.value = error.message
      if (error.status === 403) void loadGenerationAccess()
    }
  } finally {
    busy.value = false
  }
}

async function confirmGeneration() {
  if (busy.value || !quote.value) return
  const current = quote.value
  if (modelLoading.value || !generationAvailable.value || commerceBlocked.value || !quoteIsCurrent(current)) {
    closeModal()
    composeStatus.value = '报价已失效，请重新获取。'
    return
  }
  busy.value = true
  modalError.value = null
  let submitted
  try {
    const destination = current.projectId ? { canvasProjectId: current.projectId } : {}
    submitted = await call('/generation/tasks', {
      method: 'POST',
      body: { quoteId: current.quoteId || current.id, ...destination, ...(current.sessionId ? { sessionId: current.sessionId } : {}) },
      headers: { 'Idempotency-Key': current.idempotencyKey },
    })
    if (current.owner !== user.value?.id || current.ownerEpoch !== accountEpoch) return
    const id = taskKey(submitted)
    if (id && !tasks.value.some(task => taskKey(task) === id)) {
      // An older poll may have started before the new task was committed.
      tasksRequest += 1
      tasksLoading = false
      tasks.value = [submitted, ...tasks.value]
    }
  } catch (error) {
    if (current.owner !== user.value?.id || current.ownerEpoch !== accountEpoch) return
    if (error.status === 401) {
      clearSession()
      showLogin(current.referenceImage ? '' : 'quote')
      if (current.referenceImage) toast('请登录后重新选择参考图。')
    } else {
      modalError.value = error
      if (error.code === 'ACTIVE_TASK_LIMIT' && quote.value === current) {
        quote.value = { ...current, blockedByTaskLimit: true }
      }
      if (error.status === 403) void loadGenerationAccess()
    }
    return
  } finally {
    busy.value = false
  }
  if (quote.value === current) {
    quote.value = null
    closeModal()
  }
  const stillHere = current.sourceView === view.value && current.viewRevision === viewRevision
    && current.projectId === workspaceProjectId.value
  if (stillHere) resetSpecOverrides()
  const id = taskKey(submitted)
  const remembered = rememberWorkbenchTask(submitted, current.workbenchContext)
  if (current.projectId && stillHere && id) {
    imageWorkbench.showTask(submitted)
    current.showWorkspaceResults?.()
    if (submitted.status === 'SUCCEEDED') canvasGenerationUpdate.value = { projectId: current.projectId, taskId: id }
    toast('图片任务已提交，生成后会放入当前项目。')
  } else if (current.input.type === 'IMAGE' && remembered) {
    toast('图片任务已提交，可在本次会话和作品总库查看。')
  } else if (current.input.type === 'VIDEO' && remembered) {
    toast('视频任务已提交，可在预览区查看生成状态。')
  } else {
    toast('任务已提交，可在我的作品中查看。')
  }
  void loadUser().catch(error => toast(error.message))
}

function openWork(work, kind, selectedUrl) {
  activeWork.value = work
  resultIndex.value = Math.max(0, taskResults(work).indexOf(selectedUrl))
  recordResultAction.value = ''
  previewError.value = false
  confirmingCancel.value = false
  confirmingMediaDelete.value = false
  openModal(kind)
}

function previewVideo(task) {
  if (taskResults(task).length) selectedVideoId.value = taskKey(task)
  else openWork(task, 'task')
}

async function retryRecord(task) {
  if (historyRetrying.value) return
  historyRetrying.value = true
  try {
    if (isStandaloneImageEdit(task)) {
      const sourceId = task.imageEdit.sourceId
      const source = tasks.value.find(item => taskKey(item) === sourceId)
        || await call('/generation/tasks/' + encodeURIComponent(sourceId))
      await openImageEdit(source, task.imageEdit.mediaIndex ?? 0, task)
    } else if (isStandaloneVideoEdit(task)) {
      const sourceId = task.videoEdit.sourceId
      const source = tasks.value.find(item => taskKey(item) === sourceId)
        || await call('/generation/tasks/' + encodeURIComponent(sourceId))
      await openVideoEdit(source, task)
    } else await resumeGenerationSession(task, true)
  } catch (error) {
    if (error.status === 401) verifySession()
    else toast(error.message)
  } finally {
    historyRetrying.value = false
  }
}

function handleRecordAction(action, task, url) {
  if (busy.value || !taskKey(task)) return
  if (action === 'return-workbench') return void resumeGenerationSession(task)
  if (task.status === 'FAILED') {
    if (action === 'retry') void retryRecord(task)
    if (action === 'feedback') openTaskFeedback(task)
    return
  }
  const files = taskResults(task)
  if (!files.length || (action === 'canvas' && !canvasAvailable)
      || (action === 'first-frame' && task.type !== 'IMAGE')) return
  if (action === 'delete') {
    openWork(task, 'task')
    confirmingMediaDelete.value = true
    return
  }
  const labels = { download: '下载', assets: '加入资产库', canvas: '导入无限画布', 'first-frame': '用作视频首帧', 'edit-image': '继续修改', 'edit-video': '继续修改' }
  if (!labels[action]) return
  if (!url && files.length > 1) {
    openWork(task, 'task')
    recordResultAction.value = labels[action]
    return
  }
  if (!files.includes(url)) return
  if (action === 'edit-image') void openImageEdit(task, taskMediaReference(task, url).mediaIndex)
  if (action === 'edit-video') void openVideoEdit(task)
  if (action === 'assets') addMediaToAssets([taskMediaReference(task, url)])
  if (action === 'canvas') addWorkToCanvas(task, url)
  if (action === 'first-frame') void useImageForVideo(task, url)
}

async function deleteWorkMedia() {
  const task = activeWork.value
  const id = task?.id || task?.taskId
  if (!id || !confirmingMediaDelete.value || busy.value || !taskResults(task).length) return
  modalError.value = null
  busy.value = true
  try {
    await call(`/generation/tasks/${encodeURIComponent(id)}/media`, { method: 'DELETE' })
    const removed = { ...task, storageState: 'DELETED', resultUrl: null, resultUrls: [] }
    tasks.value = tasks.value.map(item => (item.id || item.taskId) === id ? removed : item)
    savedTasks.value = savedTasks.value.filter(item => (item.id || item.taskId) !== id)
    if (taskKey(standaloneImageSeed.value) === id) standaloneImageSeed.value = removed
    imageSessionVersions.value = imageSessionVersions.value.map(item => taskKey(item) === id ? removed : item)
    if (taskKey(standaloneVideoSeed.value) === id) {
      standaloneVideoSeed.value = removed
      if (selectedVideoId.value === id) selectedVideoId.value = ''
    }
    if ((activeWork.value?.id || activeWork.value?.taskId) === id) activeWork.value = removed
    confirmingMediaDelete.value = false
    recordsRevision.value++
    toast('作品文件已删除。')
    await Promise.all([loadTasks(), loadStorage(), showSavedOnly.value ? loadSavedTasks() : undefined])
  } catch (error) {
    if (error.status === 401) {
      clearSession()
      showLogin()
    } else {
      modalError.value = error
      void loadTasks(true)
    }
  } finally {
    busy.value = false
  }
}

async function cancelTask(task = activeWork.value) {
  const fromDialog = modal.value === 'task'
  if (!task?.cancellable || (fromDialog && !confirmingCancel.value) || busy.value) return
  modalError.value = null
  busy.value = true
  try {
    const id = encodeURIComponent(task.id || task.taskId)
    const canceled = await call('/generation/tasks/' + id + '/cancel', { method: 'POST' })
    if (task.type === 'IMAGE' && canceled) imageWorkbench.updateTask(canceled)
    confirmingCancel.value = false
    await loadTasks()
    recordsRevision.value++
    await loadUser()
    toast('任务已取消。')
  } catch (error) {
    if (error.status === 401) {
      clearSession()
      showLogin()
    } else {
      if (fromDialog) modalError.value = error
      else toast(error.message)
      void loadTasks(true)
    }
  } finally {
    busy.value = false
  }
}

function syncSpecs(next) {
  const availableQualities = qualities.value
  if (!next.ratios?.length || !availableQualities.length) return
  const saved = accountSettings.value
  const preferredRatio = type.value === 'VIDEO' ? saved?.videoRatio : saved?.imageRatio
  const preferredQuality = type.value === 'VIDEO' ? saved?.videoQuality : saved?.imageQuality
  if (!ratioEdited) ratio.value = next.ratios.includes(preferredRatio) ? preferredRatio : next.ratios[0]
  else if (!next.ratios.includes(ratio.value)) ratio.value = next.ratios[0]
  if (!qualityEdited) quality.value = availableQualities.includes(preferredQuality) ? preferredQuality : availableQualities[0]
  else if (!availableQualities.includes(quality.value)) quality.value = availableQualities[0]
}

function resetSpecOverrides() {
  ratioEdited = false
  qualityEdited = false
  syncSpecs(specs.value)
  if (type.value === 'VIDEO' && specs.value.defaults?.quality === quality.value) {
    duration.value = specs.value.defaults.duration
  }
}

watch([() => view.value === 'image' ? activeSessionId.value : '', () => user.value?.id], ([session]) => {
  imageSessionRequest?.abort()
  imageSessionVersions.value = []
  imageSessionCursor.value = ''
  imageSessionLoading.value = false
  imageSessionError.value = ''
  if (session && user.value) void loadImageSessionVersions()
})
watch(view, next => {
  if (user.value && standaloneViews.includes(next)) void loadTasks(true)
})
watch(type, resetSpecOverrides)
watch(() => user.value?.id, (next, previous) => {
  accountEpoch += 1
  selectedImageModels.value = {}
  unreadNotifications.value = 0
  notificationReadChange.value = null
  quickReference.value = null
  imageReference.value = null
  if (previous) {
    imagePrompt.value = ''
    imageReferenceMode.value = 'text'
    canvasIncoming.value = null
    canvasTarget.value = null
    canvasWorkspace.value = null
    canvasGenerationUpdate.value = null
    canvasDirty.value = false
  }
  clearWorkbenchSessions()
  assetTarget.value = ''
  accessRequest += 1
  generationAccess.value = null
  preferencesRequest += 1
  accountSettings.value = null
  settingsError.value = ''
  storageRequest += 1
  storageUsage.value = null
  storageError.value = ''
  notified.clear()
  if (soundContext) void soundContext.close().catch(() => {})
  soundContext = null
  resetSpecOverrides()
  if (user.value) {
    void loadSettings()
    if (['settings', 'history'].includes(view.value)) void loadStorage()
  }
}, { flush: 'sync' })
watch(workspaceProjectId, () => {
  imagePrompt.value = ''
  imageReference.value = null
  imageReferenceMode.value = 'text'
  canvasImageCommerce.reset()
  composeStatus.value = ''
}, { flush: 'sync' })
watch(imageCommerceEnabled, enabled => {
  if (!enabled) canvasImageCommerce.reset()
})
watch(() => imageWorkspaceActive.value ? canvasWorkspace.value?.selectedImage : null, async (selection, _, onCleanup) => {
  if (!selection?.taskId || !user.value) return
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  const owner = user.value.id
  try {
    const task = tasks.value.find(item => taskKey(item) === selection.taskId)
      || await call(`/generation/tasks/${encodeURIComponent(selection.taskId)}`, { signal: controller.signal })
    if (!controller.signal.aborted && user.value?.id === owner && task?.type === 'IMAGE') {
      imageWorkbench.showTask(task, selection.mediaIndex)
    }
  } catch (error) {
    if (controller.signal.aborted) return
    if (error.status === 401) verifySession()
    else toast(error.message)
  }
})
watch([modelId, selectedReference], () => { composeStatus.value = '' })
watch([quality, duration], () => { composeStatus.value = '' })
watch(model, current => {
  if (type.value !== 'IMAGE' || current?.type !== 'IMAGE' || !current.mode) return
  selectedImageModels.value = { ...selectedImageModels.value, [current.mode]: String(current.id) }
})
watch(showSavedOnly, () => { posterRefreshUntil = 0 })
watch([standalonePricingQuery, () => user.value?.id, standalonePriceReload], ([query], _, onCleanup) => {
  standaloneGenerationPrice.value = null
  standalonePriceError.value = ''
  standalonePricePending.value = Boolean(query)
  if (!query) return
  const controller = new AbortController()
  const { signal } = controller
  const timer = setTimeout(async () => {
    try {
      const result = await call('/generation/pricing?' + query, { signal })
      if (!isBalanceAmount(result?.points)) throw new Error('暂时无法读取预计费用。')
      if (!signal.aborted) standaloneGenerationPrice.value = result.points
    } catch (error) {
      if (signal.aborted) return
      if (error.status === 401) verifySession()
      else standalonePriceError.value = error.message
    } finally {
      if (!signal.aborted) standalonePricePending.value = false
    }
  }, 170)
  onCleanup(() => { clearTimeout(timer); controller.abort() })
}, { immediate: true })
watch([view, mode, modelId, ratio, quality, duration, videoInputMode, taskReference], () => { speedConfirmed.value = false })
watch([type, mode, accountTier, generationAvailable, () => user.value?.id], (current, previous) => {
  const [nextType, nextMode, nextTier, nextAvailable, nextOwner] = current
  const [oldType, oldMode, oldTier, oldAvailable, oldOwner] = previous
  const switchingMode = nextMode !== oldMode
  const sameCatalogScope = nextType === oldType && nextTier === oldTier
    && nextAvailable === oldAvailable && nextOwner === oldOwner
  modelLoad = loadModels(switchingMode && sameCatalogScope)
}, { immediate: true })
watch(modelsForTier, (next) => {
  if (!next.some(item => String(item.id) === modelId.value)) modelId.value = String(next[0]?.id || '')
})
watch(modelId, resetSpecOverrides)
watch([specs, accountSettings], ([next]) => syncSpecs(next))
watch(videoLengths, next => {
  if (type.value === 'VIDEO' && next.length && !next.includes(duration.value)) duration.value = next[0]
})
watch(canvasDirty, dirty => {
  if (dirty) window.addEventListener('beforeunload', warnAboutUnsavedCanvas)
  else window.removeEventListener('beforeunload', warnAboutUnsavedCanvas)
})
onMounted(async () => {
  window.addEventListener('hashchange', hashChanged)
  window.addEventListener('pointerdown', armCompletionSound)
  window.addEventListener('keydown', armCompletionSound)
  document.addEventListener('visibilitychange', refreshAccessOnReturn)
  try {
    await loadUser()
    if (user.value) void loadTasks()
  } catch (error) {
    toast(error.message)
  } finally {
    sessionChecked.value = true
  }
  void loadCapabilities()
  await loadGenerationAccess()
  historyTimer = setInterval(() => {
    if (document.hidden) return
    const pollingActiveTasks = tasks.value.some(task => !terminalTask(task.status))
      || Object.values(workbenchSessions).some(session => session.task && !terminalTask(session.task.status))
    if (pollingActiveTasks) void loadTasks(true)
    refreshPendingPosters(pollingActiveTasks)
  }, 2200)
})
onUnmounted(() => {
  imageSessionRequest?.abort()
  emailOptionsRequest?.abort()
  window.removeEventListener('hashchange', hashChanged)
  window.removeEventListener('beforeunload', warnAboutUnsavedCanvas)
  window.removeEventListener('pointerdown', armCompletionSound)
  window.removeEventListener('keydown', armCompletionSound)
  document.removeEventListener('visibilitychange', refreshAccessOnReturn)
  if (soundContext) void soundContext.close().catch(() => {})
  clearInterval(historyTimer)
  clearTimeout(flashTimer)
})
</script>

<template>
  <p v-if="!sessionChecked" class="session-loading" role="status">正在确认登录状态…</p>
  <TemporaryPasswordView v-else-if="passwordChangeRequired" :busy="busy" :update-password="updatePassword"
    :resume-session="resumeAfterPasswordChange" @logout="logout" @session-expired="temporarySessionExpired" />
  <PublicLanding v-else-if="showPublicLanding" ref="publicLanding" :signed-in="Boolean(user)"
    @enter="enterWorkspace" @register="showLogin('', true)" @help="openHelp($event)" />
  <div v-else class="shell workspace-shell" :data-generation-mode="mode">
    <main ref="workspaceMain" class="main" tabindex="-1">
      <header v-show="!canvasAvailable || view !== 'canvas'" class="workspace-header">
        <nav class="workspace-navigation" aria-label="主导航">
          <a v-for="[id, label, unavailable] in navigation" :key="id" :href="'#' + id"
            :aria-current="activePrimaryView === id ? 'page' : undefined" @click.prevent="showView(id)">
            {{ label }}<small v-if="unavailable" class="availability-label">未开放</small>
          </a>
        </nav>
        <div class="workspace-account topbar-actions">
          <template v-if="user">
            <NotificationBell :key="'notice-' + user.id" :unread-count="unreadNotifications"
              :read-change="notificationReadChange" :activity-push="accountSettings?.activityAnnouncement === true"
              @summary="unreadNotifications = $event" @read-change="notificationReadChange = $event"
              @show-all="showNotifications" @task="openNotificationTask" @support-ticket="openSupportTicket"
              @activity="title => toast('活动公告 · ' + title)"
              @session-expired="verifySession" />
            <AccountAssets :key="'wallet-' + user.id" ref="walletAssets" :account-id="user.id" :available="availableBalance"
              @balance-update="updateAvailableBalance" @session-expired="verifySession" @billing="showView('upgrade')" />
            <ProfileMenu :key="'profile-' + user.id" :name="user.name" :tier="planName(accountTier)" :busy="busy"
              @overview="showView('account')" @benefits="showView('upgrade')" @works="showAllWorks()"
              @billing="showView('billing')" @invoices="showView('invoices')" @team="showView('team')"
              @support="showView('support')" @notifications="showNotifications()" @settings="focusSettings" @logout="logout" />
          </template>
          <button v-else ref="workspaceLogin" type="button" class="topbar-btn workspace-login" @click="showLogin()">登录</button>
        </div>
      </header>

      <div class="workspace-layout" :class="{ 'has-account-side': isAccountSubview }">
      <nav v-if="isAccountSubview" class="reference-side reference-account-nav" aria-label="个人中心">
        <a v-for="[id, name, unavailable] in accountNavigation" :key="id" :href="'#' + id" :aria-current="view === id ? 'page' : undefined"
          @click.prevent="id === 'history' ? showAllWorks() : showView(id)">{{ name }}<small v-if="unavailable" class="availability-label">未开放</small></a>
      </nav>
      <div class="workspace-view">
      <WorkspaceHome v-if="view === 'home'" :account-id="user?.id || ''" :tasks="tasks" :canvas-available="canvasAvailable"
        @navigate="showView" @select-example="work => openWork(work, 'gallery')" />
      <AccountOverview v-else-if="view === 'account'" :tasks="tasks" :balance="availableBalance"
        :thumbnail="recordThumbnail" :status="taskStatus" :results="taskResults" :date="taskDate" :canvas-available="canvasAvailable"
        @navigate="showView" @wallet="walletAssets?.openPanel()" @select="task => openWork(task, 'task')" @record-action="handleRecordAction" />
      <UnavailableWorkspace v-else-if="unavailableViews.includes(view)" :view="view" @navigate="showView" />
      <section v-else-if="view === 'create' || view === 'image'" class="standalone-workbench"
        :class="{ 'standalone-video': type === 'VIDEO', 'standalone-image': type === 'IMAGE' }" aria-labelledby="create-title">
        <h1 id="create-title" class="sr-only">{{ type === 'VIDEO' ? '视频工作台' : '图片工作台' }}</h1>
        <header class="standalone-wsbar">
          <GenerationModeSwitch :mode="mode" :allowed="allowedModes" :available="availableModes"
            :busy="busy" @select="selectMode" @upgrade="showView('upgrade')" />
          <div class="reference-inline">
            <button type="button" class="standalone-button" :disabled="busy || referenceBusy" @click="startGenerationSession">新建会话</button>
            <button type="button" class="standalone-button" @click="showGenerationHistory(type)">生成记录</button>
          </div>
        </header>
        <div :key="type" class="standalone-workspace">
          <form class="standalone-card standalone-composer" @submit.prevent="requestQuote">
            <div v-if="type === 'VIDEO'" class="standalone-options standalone-input-modes" role="group" aria-label="视频输入方式">
              <button type="button" :aria-pressed="videoInputMode === 'text'" @click="videoInputMode = 'text'">文生视频</button>
              <button type="button" :aria-pressed="videoInputMode === 'reference'" @click="videoInputMode = 'reference'">参考图生视频</button>
              <button type="button" disabled>首尾帧 <small>未开放</small></button>
            </div>
            <section v-if="type === 'VIDEO' && videoInputMode === 'reference'" class="standalone-references" aria-label="视频参考图">
              <h2 class="standalone-label">参考图</h2>
              <div v-if="taskReference?.taskId || taskReference?.libraryProjectId" class="reference-inline"
                role="group" aria-label="已选视频首帧">
                <a class="quote-reference" :href="taskReference.url" target="_blank" rel="noopener" aria-label="预览所选首帧">
                  <img :src="taskReference.url" alt="">
                </a>
                <span>{{ taskReference.libraryProjectId ? '来自资产库 · ' + taskReference.libraryTitle : '已从创作会话选入首帧' }}</span>
                <button v-if="taskReference.libraryProjectId" type="button" class="standalone-button" @click="openAssetReferencePicker">更换</button>
                <button type="button" class="standalone-button" @click="selectWorkbenchReference(null)">取消首帧</button>
              </div>
              <ReferenceImages v-if="referenceImageUpload" :model-value="selectedReference" :owner="user?.id || ''"
                @update:model-value="selectWorkbenchReference"
                @login="showLogin()" @session-expired="referenceSessionExpired" />
              <p v-else-if="!taskReference" class="standalone-muted">参考图上传 · 未开放</p>
              <button type="button" class="standalone-button" :disabled="busy" @click="openAssetReferencePicker">从资产库选择</button>
            </section>

            <div v-if="type === 'IMAGE'" class="standalone-chat" aria-labelledby="image-activity-title">
              <h2 id="image-activity-title" class="standalone-label">创作动态</h2>
              <template v-for="task in standaloneImageVersions" :key="taskKey(task)">
                <div class="standalone-bubble standalone-bubble-user">{{ task.prompt }}</div>
                <div class="standalone-bubble" role="status">
                  <small>{{ imageVersionLabel(task, standaloneImageVersions) }}</small>
                  {{ task.status === 'FAILED' ? imageFailureMessage(task) : taskStatus(task) }}
                  <button v-if="taskResults(task).length" type="button" class="text-btn"
                    @click="selectImageVersion(task)">预览这一版</button>
                  <button v-if="taskResults(task).length" type="button" class="text-btn"
                    @click="handleRecordAction('edit-image', task, taskResults(task).length === 1 ? taskResults(task)[0] : undefined)">继续修改</button>
                  <button v-if="isStandaloneImageEdit(task) && task.status === 'FAILED'" type="button" class="text-btn"
                    :disabled="historyRetrying" @click="retryRecord(task)">重新生成</button>
                  <button v-else-if="task.status === 'FAILED' || task.cancellable"
                    type="button" class="text-btn" @click="openWork(task, 'task')">查看任务</button>
                </div>
              </template>
              <p v-if="!standaloneImageVersions.length" class="standalone-muted">提交生成后，这里显示本次会话的提示词和生成版本。</p>
              <p v-if="imageSessionError" class="standalone-muted" role="alert">{{ imageSessionError }}
                <button type="button" class="text-btn" @click="loadImageSessionVersions()">重试</button>
              </p>
              <button v-if="imageSessionCursor" type="button" class="standalone-button" :disabled="imageSessionLoading"
                @click="loadImageSessionVersions(true)">{{ imageSessionLoading ? '读取中…' : '加载更早版本' }}</button>
            </div>

            <div class="standalone-model" :aria-busy="modelLoading">
              <div class="standalone-model-heading">
                <h2 class="standalone-label">模型</h2>
                <ComposerSelect v-model="tier" v-model:active-field="activeComposerField"
                  field="tier" variant="field" label="模型分档" placeholder="档位" :options="tierOptions" :disabled="modelLoading" />
              </div>
              <ComposerSelect v-model="modelId" v-model:active-field="activeComposerField"
                field="model" variant="field" label="选择模型" :placeholder="modelLoading ? '加载中…' : '暂无可用模型'"
                :options="standaloneModels" :disabled="modelLoading" />
            </div>

            <div class="standalone-prompt">
              <div class="standalone-prompt-heading">
                <label class="standalone-label" for="prompt">提示词</label>
                <span class="standalone-muted">{{ prompt.length }}/4000</span>
              </div>
              <div class="standalone-input-box">
                <textarea id="prompt" ref="promptBox" v-model="prompt" rows="5" maxlength="4000"
                  :placeholder="type === 'IMAGE' ? '描述想生成的图片。可以写上商品、场景和光线。' : '描述你想要的画面，写明主体、镜头、光线和商品卖点。'"
                  @keydown.ctrl.enter.prevent="$event.currentTarget.form.requestSubmit()"
                  @keydown.meta.enter.prevent="$event.currentTarget.form.requestSubmit()"></textarea>
                <div v-if="type === 'IMAGE'" class="standalone-price">
                  <span>预计消耗 <strong>{{ standalonePriceLabel }}</strong></span>
                  <button type="submit" class="standalone-primary"
                    :disabled="!prompt.trim() || !generationAvailable || !model || modelLoading || busy || historyRetrying
                      || referenceBusy || !!referenceModelError || imageSpecUnavailable">{{ referenceBusy ? '正在读取参考图…' : taskReference ? '参考图生图' : '发送' }}</button>
                </div>
              </div>
              <div class="standalone-task-actions">
                <button type="button" class="standalone-button" @click="showGenerationHistory(type)">历史</button>
                <button type="button" class="standalone-button" @click="showView('tools')">模板</button>
              </div>
            </div>

            <StandaloneWorkbenchSpecs :type="type" v-model:ratio="ratio" v-model:quality="quality" v-model:duration="duration"
              :ratios="ratios" :qualities="qualities" :durations="type === 'VIDEO' ? videoLengths : []"
              :native-ratios="specs.nativeRatios" :first-frame="type === 'VIDEO' && Boolean(taskReference)"
              :disabled="modelLoading" @update:ratio="ratioEdited = true" @update:quality="qualityEdited = true" />

            <div v-if="type === 'VIDEO'" class="standalone-submit">
              <p class="standalone-notice">{{ mode === 'HIGH_SPEED'
                ? '高速版 · 提交前可核对正式报价及余额。' : '特价版 · 任务进入队列，实际耗时取决于模型和队列。' }}</p>
              <div class="standalone-price">
                <span>预计消耗</span>
                <strong>{{ standalonePriceLabel }}</strong>
              </div>
              <label v-if="mode === 'HIGH_SPEED'" class="standalone-speed-confirm">
                <input v-model="speedConfirmed" type="checkbox">
                <span>我已了解当前高速版的预估费用，提交前会再次核对正式报价。</span>
              </label>
              <button type="submit" class="standalone-primary"
                :disabled="!prompt.trim() || !generationAvailable || !model || modelLoading || busy || historyRetrying || !!referenceModelError
                  || videoSpecUnavailable || (videoInputMode === 'reference' && !taskReference)
                  || (mode === 'HIGH_SPEED' && !speedConfirmed)">
                {{ mode === 'HIGH_SPEED' ? (speedConfirmed ? '立即生成 · 高速版' : '高速生成 · 需先确认价格') : '立即生成 · 特价版' }}
              </button>
            </div>
            <div v-if="exceedsBalance(standaloneGenerationPrice, availableBalance)" class="standalone-notice" role="status">
              余额不足。<button type="button" class="text-btn" @click="showView('upgrade')">查看账户权益</button>
            </div>
            <div class="standalone-status" role="status">
              {{ historyRetrying ? '正在恢复原任务参数…' : composeStatus || accessError || modelError || referenceModelError }}
              <button v-if="referenceModelError && referenceCompatibleModel" type="button" class="text-btn"
                :disabled="busy || referenceBusy" @click="selectComposerModel(referenceCompatibleModel)">切换到支持参考图的模型</button>
              <button v-if="accessError" type="button" class="text-btn" @click="loadGenerationAccess">重试加载生成权限</button>
              <button v-else-if="modelError" type="button" class="text-btn" @click="loadModels()">重试加载模型</button>
              <template v-else-if="!composeStatus && standalonePriceError">
                <span>{{ standalonePriceError }}</span>
                <button type="button" class="text-btn" @click="standalonePriceReload++">重试预计费用</button>
              </template>
              <span v-else-if="!generationAccess">正在加载生成权限…</span>
              <span v-else-if="!generationAvailable">当前生成模式暂不可用。</span>
              <template v-else-if="!composeStatus && !modelLoading && !model">
                <span>{{ emptyModelNotice }}</span>
                <button v-if="user && alternateModelMode" type="button" class="text-btn" :disabled="busy"
                  @click="selectMode(alternateModelMode)">切换到{{ modeNames[alternateModelMode] }}查看</button>
              </template>
              <span v-else-if="!composeStatus && !modelLoading && videoSpecUnavailable">当前规格暂无可用时长，请切换清晰度或模型。</span>
              <span v-else-if="!composeStatus && !modelLoading && imageSpecUnavailable">{{ imageSpecError }}</span>
              <span v-else-if="type === 'VIDEO' && videoInputMode === 'reference' && referenceImageUpload && !taskReference">选择一张图片作为视频首帧。</span>
            </div>
          </form>

          <section v-if="type === 'VIDEO'" class="standalone-card standalone-recent" aria-labelledby="recent-video-title">
            <div class="standalone-recent-heading">
              <h2 id="recent-video-title">预览</h2>
              <span class="standalone-muted">共 {{ recentVideoTasks.length }} 条</span>
            </div>
            <div class="standalone-recent-list" tabindex="0" role="region" aria-label="当前视频任务">
              <div v-if="historyError" class="standalone-empty">
                <p>{{ historyError }}</p><button type="button" class="standalone-button" @click="loadTasks()">重试</button>
              </div>
              <template v-else>
                <article v-for="task in recentVideoTasks" :key="taskKey(task)" class="standalone-task"
                  :class="{ 'standalone-task-selected': taskKey(task) === taskKey(previewVideoTask) }">
                  <button type="button" class="standalone-task-preview" @click="previewVideo(task)"
                    :aria-pressed="taskResults(task).length ? taskKey(task) === taskKey(previewVideoTask) : undefined"
                    :aria-controls="taskResults(task).length ? 'standalone-video-player' : undefined"
                    :aria-label="(taskResults(task).length ? '预览视频：' : '查看视频任务：') + (task.prompt || task.modelName || taskKey(task))">
                    <WorkThumbnail :src="taskPoster(task)" video :status="taskStatus(task)" />
                  </button>
                  <div class="standalone-task-copy">
                    <button class="standalone-task-title" type="button" @click="previewVideo(task)">{{ task.prompt || task.modelName || '视频任务' }}</button>
                    <small class="standalone-muted">{{ [task.modelName, task.params?.sourceDurationMs ? (task.params.sourceDurationMs / 1000).toFixed(2) + ' 秒' : task.params?.duration ? task.params.duration + ' 秒' : '',
                      task.params?.quality, task.params?.ratio].filter(Boolean).join(' · ') }}</small>
                    <small v-if="task.videoEdit" class="standalone-muted">{{ videoVersionLabel(task, tasks) }}</small>
                    <span :class="{ 'standalone-failed': task.status === 'FAILED' }">{{ taskStatus(task) }}</span>
                    <small v-if="task.status === 'FAILED'" class="standalone-muted">{{ videoFailureMessage(task) }}</small>
                    <progress v-if="task.status === 'RUNNING'" class="standalone-task-progress" aria-hidden="true"></progress>
                  </div>
                  <div class="standalone-task-actions">
                    <button v-if="taskResults(task)[0]" type="button" class="standalone-button"
                      @click="openWork(task, 'task')">详情</button>
                    <a v-if="taskResults(task)[0]" class="standalone-button" :href="taskResults(task)[0] + '?download=true'" download>下载</a>
                    <button v-if="taskResults(task)[0]" type="button" class="standalone-button" disabled>超分 · 未开放</button>
                    <button v-if="taskResults(task)[0]" type="button" class="standalone-button"
                      @click="openWork(task, 'task'); confirmingMediaDelete = true">删除</button>
                    <button v-if="task.status === 'FAILED'" type="button" class="standalone-button"
                      :disabled="historyRetrying" @click="retryRecord(task)">重新生成</button>
                  </div>
                </article>
              </template>
            </div>
            <div id="standalone-video-player" class="standalone-preview-area">
              <StandaloneVideoPreview :src="taskResults(previewVideoTask)[0]" :poster="taskPoster(previewVideoTask)"
                :label="previewVideoTask?.prompt || previewVideoTask?.modelName" :edit-disabled="busy || videoEditBusy"
                :edit-label="previewVideoTask?.videoEdit ? '继续修改' : '局部修改'" @edit="openVideoEdit(previewVideoTask)" />
            </div>
            <div id="standalone-specs-target"></div>
          </section>
          <template v-else>
            <section class="standalone-card standalone-image-reference standalone-references" aria-label="图片参考图">
              <div class="standalone-reference-heading">
                <h2 class="standalone-label">参考图</h2>
                <span v-if="taskReference" class="standalone-reference-selected">当前使用 1 张</span>
              </div>
              <p class="standalone-muted">{{ taskReference ? '已选图片将用于本次生成，点击其他缩略图可更换。' : '上传商品图，再描述希望调整的场景、背景或光线。' }}</p>
              <div v-if="taskReference?.libraryProjectId" class="standalone-library-reference" role="group" aria-label="已选资产参考图">
                <a class="quote-reference" :href="taskReference.url" target="_blank" rel="noopener" aria-label="预览所选资产库参考图">
                  <img :src="taskReference.url" alt="">
                </a>
                <span>{{ taskReference.libraryTitle }}<small>{{ taskReference.label }}</small></span>
                <button type="button" class="standalone-button" :disabled="busy || referenceBusy" @click="openAssetReferencePicker">更换</button>
                <button type="button" class="standalone-button" :disabled="busy || referenceBusy" @click="selectWorkbenchReference(null)">移除</button>
              </div>
              <ReferenceImages v-if="referenceImageUpload" :model-value="selectedReference" :owner="user?.id || ''" workbench :disabled="busy"
                @update:model-value="selectWorkbenchReference"
                @busy-change="referenceBusy = $event"
                @login="showLogin()" @session-expired="referenceSessionExpired">
                <template #toolbar><button type="button" class="standalone-button" :disabled="busy || referenceBusy" @click="openAssetReferencePicker">从资产库选择</button></template>
              </ReferenceImages>
              <template v-else>
                <p class="standalone-muted">参考图上传 · 未开放</p>
                <button type="button" class="standalone-button" :disabled="busy" @click="openAssetReferencePicker">从资产库选择</button>
              </template>
              <div id="standalone-specs-target"></div>
            </section>
            <section class="standalone-card standalone-image-preview" aria-labelledby="standalone-image-preview-title">
              <h2 id="standalone-image-preview-title" class="standalone-label">图片预览</h2>
              <div class="standalone-image-stage">
                <template v-if="standaloneImageResult">
                  <button type="button" class="standalone-result-image" @click="openWork(standaloneImageTask, 'task', standaloneImageResult)">
                    <img :src="standaloneImageResult" :alt="isStandaloneImageEdit(standaloneImageTask) ? '查看修改后的图片' : '查看生成图片'">
                  </button>
                </template>
                <div v-else-if="standaloneImageTask" class="standalone-image-empty" :style="{ '--preview-ratio': imagePreviewRatio }">
                  <Icon name="image" aria-hidden="true" />
                  <span>{{ taskStatus(standaloneImageTask) }}</span>
                  <span v-if="standaloneImageTask.status === 'FAILED'">{{ imageFailureMessage(standaloneImageTask) }}</span>
                  <button v-if="standaloneImageTask.status === 'FAILED'" type="button" class="standalone-button"
                    :disabled="historyRetrying" @click="retryRecord(standaloneImageTask)">重新生成</button>
                </div>
                <div v-else class="standalone-image-empty" :style="{ '--preview-ratio': imagePreviewRatio }">
                  <Icon name="image" aria-hidden="true" />
                  <span>生成的图片将在这里预览</span>
                </div>
              </div>
              <div v-if="taskResults(standaloneImageTask).length > 1" class="standalone-options" role="group" aria-label="选择图片结果">
                <button v-for="(url, index) in taskResults(standaloneImageTask)" :key="url" type="button"
                  :aria-pressed="url === standaloneImageResult"
                  @click="standaloneImageMediaIndex = taskMediaReference(standaloneImageTask, url).mediaIndex">结果 {{ index + 1 }}</button>
              </div>
              <div class="standalone-image-tools" aria-label="预览工具">
                <button type="button" class="standalone-primary" :disabled="!standaloneImageResult"
                  @click="openWork(standaloneImageTask, 'task', standaloneImageResult)">查看大图</button>
                <button type="button" class="standalone-button" :disabled="!standaloneImageResult || busy"
                  @click="openImageEdit(standaloneImageTask, taskMediaReference(standaloneImageTask, standaloneImageResult).mediaIndex)">
                  {{ isStandaloneImageEdit(standaloneImageTask) ? '继续修改' : '局部修改' }}
                </button>
                <button type="button" class="standalone-button" disabled>移动 · 未开放</button>
                <button type="button" class="standalone-button" disabled>评论 · 未开放</button>
                <button type="button" class="standalone-button" disabled>涂鸦 · 未开放</button>
              </div>
            </section>
          </template>
        </div>
      </section>

      <ProjectCanvasPage v-else-if="view === 'canvas'" :key="user?.id || 'guest'" :owner="user?.id || ''"
        :generation-mode="mode" :image-model-id="selectedImageModels[mode]" :available-credits="availableBalance"
        :reference-available="referenceImageUpload" :incoming="canvasIncoming" :target-project-id="canvasTarget?.projectId"
        :target-task-id="canvasTarget?.taskId" :project-update="canvasGenerationUpdate" :skill-request="skillRequest"
        @image-edit-submitted="refreshImageEditAccount" @image-edit-settled="refreshImageEditAccount"
        @dirty-change="canvasDirty = $event" @workspace-change="changeCanvasWorkspace"
        @use-project-reference="selectProjectReference" @project-asset-removed="clearRemovedProjectReference"
        @incoming-done="canvasIncoming = null" @open-task="openNotificationTask" @feedback="openTaskFeedback"
        @login="showLogin()" @session-expired="verifySession"
        @open-skills="openSkillPlaza" @skill-consumed="consumeSkillRequest" @back="showView('home')"
        @open-asset-project="openAssetProject"
        @target-opened="finishCanvasTarget" @target-canceled="finishCanvasTarget">
        <template #mode-control>
          <GenerationModeSwitch :mode="mode" :allowed="allowedModes" :available="availableModes"
            :busy="busy" @select="selectMode" @upgrade="showView('upgrade')" />
        </template>
        <template #image-workspace="{ projectId, section, setSection }">
          <ImageWorkbenchControls v-show="section === 'compose'" :key="`controls-${projectId}`" ref="imageControls"
            v-model:prompt="imagePrompt" v-model:reference-mode="imageReferenceMode"
            v-model:ratio="ratio" v-model:quality="quality" :models="models" :model-id="modelId"
            :loading="modelLoading || (!generationAccess && !accessError)" :model-error="modelError || accessError"
            :empty-model-message="emptyModelNotice"
            :logged-in="Boolean(user)" :busy="busy" :can-generate="canGenerateImage"
            reference-available :status="composeStatus || imageReferenceError || imageSpecError"
            :prompt-history="promptHistory" :generation-points="imageEstimate?.generationPoints ?? generationPoints"
            :commerce-points="imageCommerceEnabled ? canvasImageCommerce.surcharge.value : 0"
            :analysis-points="imageEstimate?.referenceAnalysisPoints ?? null" :estimate-pending="estimatePending"
            :estimate-error="estimateError" :optimization-enabled="promptOptimizationEnabled && !taskReference?.projectId"
            :optimization-busy="optimizationBusy"
            :optimization-price="optimizationPrice" :optimization-error="optimizationError" :optimized-prompt="optimizedPrompt"
            @select-model="selectComposerModel" @retry-models="accessError ? loadGenerationAccess() : loadModels()"
            @update:ratio="ratioEdited = true" @update:quality="qualityEdited = true"
            @login="showLogin()" @generate="requestQuote(() => setSection('results'))"
            @request-optimization-price="imageWorkbench.loadOptimizationPrice()"
            @optimize="imageWorkbench.optimize" @dismiss-optimization="optimizedPrompt = ''">
            <template v-if="user && alternateModelMode" #empty-model-action>
              <button type="button" class="text-btn" :disabled="busy" @click="selectMode(alternateModelMode)">
                切换到{{ modeNames[alternateModelMode] }}查看
              </button>
            </template>
            <template v-if="imageCommerceEnabled" #commerce>
              <CommerceEnhancements :commerce="canvasImageCommerce" :owner="user?.id || ''" :disabled="busy"
                open-on-mount @login="showLogin()" />
            </template>
            <template #references>
              <div v-if="projectReference" class="project-reference-preview">
                <a :href="projectReference.url" target="_blank" rel="noopener" aria-label="预览项目参考图（新标签页）">
                  <img :src="projectReference.url" alt="">
                  <span>{{ projectReference.label }}</span>
                </a>
                <button class="text-btn" type="button" :disabled="busy" @click="imageReference = null">取消选图</button>
              </div>
              <ReferenceImages v-else-if="referenceImageUpload" v-model="imageReference" :owner="user?.id || ''"
                @login="showLogin()" @session-expired="referenceSessionExpired" />
              <p v-else class="project-reference-hint">在画布上点击图片的「用作参考图」。</p>
            </template>
          </ImageWorkbenchControls>
          <ImageWorkbenchResults v-show="section === 'results'" :key="`results-${projectId}`" v-model:tab="imageTab"
            :task="imageTask" :media-selection="workspaceMediaSelection" :history="imageHistory"
            :history-models="imageHistoryModels" :history-loading="imageHistoryLoading" :history-error="imageHistoryError"
            :history-has-more="Boolean(imageHistoryCursor)" :server-history="true" :busy="busy" :sample="imageSample"
            :eta="imageEta" :signed-in="Boolean(user)" :describe-task="taskStatus" :describe-retention="workRetention"
            :get-image-urls="taskResults" @select="task => imageWorkbench.showTask(task)" @reuse="task => reuseImageTask(task, setSection)"
            @cancel="cancelTask" @refresh="imageWorkbench.loadHistory()" @filter="imageWorkbench.filterHistory"
            @load-more="imageWorkbench.loadHistory(true)" @login="showLogin()" @feedback="openTaskFeedback" />
        </template>
      </ProjectCanvasPage>
      <SkillPlaza v-else-if="view === 'skills'" :owner="user?.id || ''" :context="skillContext"
        :canvas-available="canvasAvailable" :parent-modal-open="Boolean(modal)"
        @login="showLogin()" @session-expired="verifySession" @use-skill="openSkillWorkbench" />
      <AssetLibrary v-else-if="view === 'assets' || view === 'people'" :key="user.id" :target="assetTarget"
        :initial-kind="view === 'people' ? 'PERSON' : 'PRODUCT'" @session-expired="verifySession" />
      <CasesLibrary v-else-if="view === 'explore'" @back="showView('home')" @select="work => openWork(work, 'gallery')" />
      <section v-else-if="view === 'tools'" class="secondary-view content-wrap">
        <div class="page-heading"><h1>提示词模板</h1><p>选择产品广告、品牌宣传或电商展示模板，带到工作台继续编辑。</p></div>
        <ToolGrid class="tools-page-grid" @select="usePrompt" />
      </section>
      <MembershipPlans v-else-if="view === 'upgrade' || view === 'billing'" :tier="accountTier" :account-id="user?.id" :show-orders="view === 'billing'"
        @back="showView('upgrade')" @show-orders="showView('billing')" @login="showLogin()" @updated="refreshBillingAccount" />
      <section v-else-if="view === 'support'" class="reference-wrap" aria-labelledby="support-title">
        <header class="reference-page-heading"><h1 id="support-title">帮助与客服</h1></header>
        <SupportCenter page-layout :key="user.id" signed-in @session-expired="verifySession" />
      </section>
      <section v-else-if="view === 'notifications'" class="reference-wrap" aria-labelledby="notification-title">
        <div class="page-heading">
          <h1 id="notification-title" ref="notificationHeading" tabindex="-1">消息通知</h1>
          <p v-if="!user">登录后可查看账户通知。</p>
        </div>
        <NotificationFeed v-if="user" :key="user.id" :unread-count="unreadNotifications" :read-change="notificationReadChange"
          @read-change="notificationReadChange = $event" @task="openNotificationTask" @support-ticket="openSupportTicket"
          @session-expired="verifySession" />
        <button v-else type="button" class="primary-btn" @click="showLogin()">登录账户</button>
      </section>
      <template v-else-if="view === 'settings'">
        <SettingsView v-if="user" ref="settingsPage" :key="user.id" :settings="accountSettings" :settings-error="settingsError"
          :usage="storageUsage" :usage-error="storageError" :mode="mode" :allowed-modes="availableModes" :mode-busy="busy"
          :update-password="updatePassword"
          @works="manageSavedWorks" @mode="selectMode" @updated="setSettings"
          @retry-settings="loadSettings" @retry-usage="loadStorage" @session-expired="verifySession" @preview-sound="previewCompletionSound" />
        <section v-else class="secondary-view content-wrap">
          <div class="page-heading"><h1>系统设置</h1><p>登录后可管理账号和生成偏好。</p></div>
          <button type="button" class="primary-btn" @click="showLogin()">登录账户</button>
        </section>
      </template>
      <TaskRecords v-else :key="`${user.id}-${view}`" :type="view === 'video-records' ? 'VIDEO' : view === 'image-records' ? 'IMAGE' : ''"
        :tasks="tasks" :saved="view === 'history' && showSavedOnly" :revision="recordsRevision" :canvas-available="canvasAvailable"
        :thumbnail="recordThumbnail" :status="taskStatus" :results="taskResults" :date="taskDate"
        @back="showView(view === 'image-records' ? 'image' : 'create')" @select="task => openWork(task, 'task')"
        @refresh="view === 'history' ? refreshWorkLists() : loadTasks()" @saved="toggleSavedWorks"
        @resume="resumeGenerationSession" @add-assets="addMediaToAssets" @add-canvas="addMediaToCanvas"
        @record-action="handleRecordAction" @session-expired="verifySession">
        <template #assets>
          <AssetLibrary embedded @session-expired="verifySession" />
        </template>
      </TaskRecords>
      </div>
      </div>
    </main>
  </div>

  <button v-if="user && !showPublicLanding && !passwordChangeRequired" class="icon-btn help-btn" type="button" aria-label="帮助与客服" title="帮助与客服" @click="openHelp()"><Icon name="help" /></button>
  <dialog v-if="sessionChecked && !passwordChangeRequired" ref="dialog" class="modal"
    :class="{ 'modal-wide': ['gallery', 'task', 'help', 'assetReference', 'imageEdit', 'videoEdit'].includes(modal), 'image-edit-modal': modal === 'imageEdit', 'video-edit-modal': modal === 'videoEdit', 'auth-modal': ['login', 'register', 'resetPassword'].includes(modal) }"
    :data-overview-mode="modal === 'account' ? mode : null"
    aria-labelledby="modal-title" @cancel.prevent="closeModal" @click.self="closeModalOnBackdrop">
    <div class="modal-head">
      <div>
        <BrandLogo v-if="['login', 'register', 'resetPassword'].includes(modal)" class="auth-brand" />
        <h2 id="modal-title" class="modal-title" :class="{ 'sr-only': emailAuthTabsVisible }">{{ modal === 'login' ? '邮箱登录' : dialogTitles[modal] || (modal === 'gallery' ? activeWork?.title : '生成详情') }}</h2>
      </div>
      <button type="button" class="modal-close" aria-label="关闭" :disabled="busy || assetSaving || imageEditBusy || videoEditBusy || (modal === 'help' && helpBusy)" @click="closeModal"><Icon name="close" /></button>
    </div>
    <div class="modal-body">
      <StandaloneImageEdit v-if="modal === 'imageEdit' && imageEditSource" :key="taskKey(imageEditSource) + '-' + imageEditMediaIndex"
        :task="imageEditSource" :media-index="imageEditMediaIndex" :retry-task="imageEditRetryTask" :available-credits="availableBalance"
        @submitted="finishStandaloneImageEdit" @busy-change="imageEditBusy = $event" @cancel="closeModal" @session-expired="verifySession" />
      <StandaloneVideoEdit v-if="modal === 'videoEdit' && videoEditSource" :key="taskKey(videoEditSource)"
        :task="videoEditSource" :retry-task="videoEditRetryTask" :available-credits="availableBalance"
        @submitted="finishStandaloneVideoEdit" @busy-change="videoEditBusy = $event" @cancel="closeModal" @session-expired="verifySession" />
      <AssetReferencePicker v-if="modal === 'assetReference'" :key="user?.id || 'guest'" :selected="selectedReference"
        @select="selectAssetReference" @session-expired="verifySession" />
      <nav v-if="emailAuthTabsVisible" class="auth-tabs" aria-label="邮箱账户">
        <button type="button" :aria-current="modal === 'login' ? 'page' : undefined" :disabled="busy"
          @click="modal === 'register' && emailAuthForm?.back()">登录</button>
        <button type="button" :aria-current="modal === 'register' ? 'page' : undefined" :disabled="busy || !registrationEnabled"
          @click="modal !== 'register' && showEmailForm('register')">
          注册 <small v-if="!registrationEnabled">未开放</small>
        </button>
      </nav>
      <form v-if="modal === 'login'" @submit.prevent="login()">
        <p v-if="emailAuthNotice" class="modal-copy" role="status">{{ emailAuthNotice }}</p>
        <label class="field">邮箱<input ref="loginEmail" v-model.trim="email" type="email" maxlength="254" autocomplete="username" autofocus required placeholder="name@example.com"></label>
        <label class="field">密码<input v-model="password" type="password" required autocomplete="current-password"></label>
        <div class="account-actions">
          <button class="primary-btn" type="submit" :disabled="busy">{{ busy ? '登录中…' : '登录' }}</button>
          <button v-if="passwordResetEnabled" class="secondary-btn" type="button" :disabled="busy" @click="showEmailForm('resetPassword')">找回密码</button>
        </div>
      </form>
      <EmailAuthForm v-if="modal === 'register' || modal === 'resetPassword'" :key="modal" ref="emailAuthForm"
        :register="modal === 'register'" :initial-email="email" @back="returnToLogin" @complete="address => returnToLogin(address, true)" />
      <div v-if="emailAuthTabsVisible" class="auth-divider" aria-hidden="true">或</div>
      <section v-if="emailAuthTabsVisible" class="auth-alternatives" aria-label="其他登录和注册方式">
        <button type="button" class="secondary-btn" disabled>手机号注册 <small>未开放</small></button>
        <button type="button" class="secondary-btn" disabled>微信登录 <small>未开放</small></button>
        <button type="button" class="secondary-btn" disabled>企业微信登录 <small>未开放</small></button>
      </section>
      <template v-if="modal === 'account' && user">
        <div class="account-identity"><span class="account-avatar" aria-hidden="true">{{ [...(user.name || 'M')][0] }}</span><div class="account-info"><strong>{{ user.name }}</strong><span>{{ user.email }}</span></div></div>
        <div class="account-line"><span>账户档位</span><strong>{{ planName(accountTier) }}</strong></div>
        <div class="account-actions">
          <button class="secondary-btn" type="button" @click="showAssetsFromOverview"><Icon name="spark" />查看余额明细</button>
        </div>
      </template>
      <template v-if="modal === 'quote' && quote">
        <p class="modal-copy">提交任务后将冻结与本次报价等额的余额。</p>
        <div class="account-line"><span>模型</span><strong>{{ quote.modelName }}</strong></div>
        <div class="account-line"><span>生成模式</span><strong>{{ modeNames[quote.input.mode] }}</strong></div>
        <div class="account-line"><span>规格</span><strong>{{ ratioLabel(quote.input.params.ratio) }} · {{ qualityLabel(quote.input.params.quality) }}<template v-if="quote.input.params.duration"> · {{ quote.input.params.duration }} 秒</template></strong></div>
        <div v-if="quote.referenceImage" class="account-line">
          <span>{{ quote.input.type === 'VIDEO' ? '商品首帧图' : '商品参考图' }}</span>
          <a class="quote-reference" :href="quote.referenceImage.url" target="_blank" rel="noopener" aria-label="查看本次使用的商品图（新标签页）">
            <img :src="quote.referenceImage.url" alt="本次使用的商品图">
          </a>
        </div>
        <template v-if="quote.commerceBreakdown?.length || quote.promptOptimization === true
            || quote.referenceAnalysis === true || quote.referenceAnalysisPoints > 0">
          <div class="account-line"><span>{{ quote.input.type === 'IMAGE' ? '图片生成' : '视频生成' }}</span><strong>{{ formatBalance(quote.generationPoints) }}</strong></div>
          <div v-if="quote.promptOptimization === true || quote.referenceAnalysis === true || quote.referenceAnalysisPoints > 0" class="account-line">
            <span>{{ quote.promptOptimization === true ? 'AI 提示词优化' : '参考图分析' }}</span><strong>{{ formatBalance(quote.referenceAnalysisPoints) }}</strong>
          </div>
          <div v-for="item in quote.commerceBreakdown" :key="item.code" class="account-line">
            <span>{{ item.label }}</span><strong>{{ formatBalance(item.points) }}</strong>
          </div>
        </template>
        <div class="account-line"><span>本次总价</span><strong>{{ formatBalance(quote.points) }}</strong></div>
        <p v-if="quote.input.type === 'VIDEO' && quote.referenceImage && quote.referenceAnalysis === false" class="modal-note">将使用首帧和你的提示词直接生成视频，本次不收取参考图分析费用。</p>
        <p v-if="quote.adaptationNotice" class="modal-note">{{ quote.adaptationNotice }}</p>
        <div class="account-line"><span>可用余额</span><strong>{{ formatBalance(availableBalance) }}</strong></div>
        <p v-if="quoteStorageWarning" class="work-storage-warning" role="status">
          {{ quoteStorageWarning }}
          <button v-if="quote.storageReason === 'CAPACITY_FULL'" class="text-btn" type="button" @click="closeModal(); manageSavedWorks()">管理作品</button>
        </p>
        <div class="account-actions">
          <button type="button" class="secondary-btn" :disabled="busy" @click="closeModal">返回</button>
          <button type="button" class="primary-btn" :disabled="busy || !generationAvailable || commerceBlocked || quote.input !== quoteInput || exceedsBalance(quote.points, availableBalance)" @click="confirmGeneration">确认生成</button>
        </div>
        <p v-if="quote.input !== quoteInput" class="form-error" role="status">生成配置已更新，请返回后重新报价。</p>
        <p v-if="exceedsBalance(quote.points, availableBalance)" class="form-error" role="status">可用余额不足。</p>
      </template>
      <template v-if="modal === 'gallery' && activeWork">
        <div class="case-detail">
          <img class="modal-visual" :src="activeWork.src" :alt="activeWork.title">
          <div>
            <p class="modal-copy">{{ [activeWork.section, activeWork.ratio, activeWork.note].filter(Boolean).join(' · ') }}</p>
            <p class="modal-prompt">{{ activeWork.prompt }}</p>
            <button type="button" class="primary-btn" @click="usePrompt(activeWork)">使用同款提示词</button>
          </div>
        </div>
      </template>
      <template v-if="modal === 'task' && activeWork">
        <video v-if="activeResult && activeWork.type === 'VIDEO'" :key="activeResult" class="modal-visual" controls playsinline preload="metadata"
          :src="activeResult" :poster="taskPoster(activeWork)" @error="previewError = true"></video>
        <img v-else-if="activeResult" class="modal-visual" :src="activeResult" alt="生成图片" @error="previewError = true">
        <p v-if="previewError" class="modal-note" role="status">暂时无法预览。可尝试下载或重新打开作品。</p>
        <p v-if="recordResultAction" class="modal-note">请先选择要{{ recordResultAction }}的结果。</p>
        <div v-if="results.length > 1" class="account-actions" aria-label="选择生成结果">
          <button v-for="(_, index) in results" :key="index" class="category-tab" :class="{ active: resultIndex === index }"
            :aria-pressed="resultIndex === index" type="button" @click="resultIndex = index; previewError = false">结果 {{ index + 1 }}</button>
        </div>
        <p class="modal-copy">{{ taskStatus(activeWork) }}</p>
        <p v-if="activeWork.status === 'FAILED' && activeWork.errorCode === 'VIDEO_OUTPUT_INVALID'" class="modal-note">{{ videoOutputInvalidMessage }}</p>
        <p v-if="activeWork.status === 'FAILED' && activeWork.errorCode === 'PROMPT_OPTIMIZATION_FAILED'" class="modal-note">{{ imageFailureMessage(activeWork) }}</p>
        <p v-else-if="activeWork.errorHint" class="modal-note">{{ activeWork.errorHint }}</p>
        <p v-if="activeWork.status === 'FAILED' && commerceFailureMessage(activeWork)" class="modal-note">{{ commerceFailureMessage(activeWork) }}</p>
        <p v-if="workRetention(activeWork)" class="work-storage-warning">{{ workRetention(activeWork) }}</p>
        <p class="modal-prompt">{{ activeWork.prompt }}</p>
        <p v-if="activeWork.type === 'IMAGE' && activeWork.imageEdit" class="modal-note">{{ imageVersionLabel(activeWork, tasks) }}</p>
        <p v-if="activeWork.type === 'VIDEO' && activeWork.videoEdit" class="modal-note">{{ videoVersionLabel(activeWork, tasks) }}</p>
        <p v-if="activeWork.type === 'VIDEO' && activeWork.status === 'FAILED'" class="modal-note">{{ videoFailureMessage(activeWork) }}</p>
        <div class="account-actions">
          <a v-if="activeResult" class="primary-btn" :href="activeResult + '?download=true'" download>下载结果</a>
          <button v-if="canvasAvailable && ['IMAGE', 'VIDEO'].includes(activeWork.type) && !activeWork.videoEdit && activeWork.canvasProjectId && activeWork.status === 'SUCCEEDED'" type="button"
            class="secondary-btn" :disabled="busy" @click="openGenerationProject(activeWork)">打开项目画布</button>
          <button v-if="activeResult" type="button" class="secondary-btn" :disabled="busy"
            @click="addMediaToAssets([taskMediaReference(activeWork, activeResult)])">加入资产库</button>
          <button v-if="canvasAvailable && activeResult" type="button" class="secondary-btn" :disabled="busy"
            @click="addWorkToCanvas(activeWork, activeResult)">导入无限画布</button>
          <button v-if="activeResult && activeWork.type === 'IMAGE'" type="button" class="secondary-btn" :disabled="busy"
            @click="useImageForVideo(activeWork, activeResult)">用作视频首帧</button>
          <button v-if="activeResult && activeWork.type === 'IMAGE'" type="button" class="secondary-btn" :disabled="busy"
            @click="openImageEdit(activeWork, taskMediaReference(activeWork, activeResult).mediaIndex)">继续修改</button>
          <button v-if="activeResult && activeWork.type === 'VIDEO'" type="button" class="secondary-btn" :disabled="busy"
            @click="openVideoEdit(activeWork)">继续修改</button>
          <button type="button" class="secondary-btn" :disabled="busy" @click="resumeGenerationSession(activeWork)">
            {{ standaloneViews.includes(view) ? '继续创作' : '返回工作台' }}
          </button>
          <button v-if="activeWork.status === 'FAILED' && (isStandaloneImageEdit(activeWork) || isStandaloneVideoEdit(activeWork))" type="button" class="secondary-btn"
            :disabled="busy || historyRetrying" @click="retryRecord(activeWork)">重新生成</button>
          <button v-if="activeWork.status === 'FAILED'" type="button" class="secondary-btn" :disabled="busy"
            @click="openTaskFeedback(activeWork)">反馈此问题</button>
          <button v-if="activeWork.cancellable && !confirmingCancel" type="button" class="secondary-btn" :disabled="busy" @click="confirmingCancel = true">取消任务</button>
          <button v-if="results.length && !confirmingMediaDelete" type="button" class="secondary-btn work-delete" :disabled="busy"
            @click="confirmingMediaDelete = true">删除作品文件</button>
        </div>
        <div v-if="activeWork.cancellable && confirmingCancel">
          <p class="modal-copy">确定取消这项生成任务？</p>
          <div class="account-actions">
            <button type="button" class="secondary-btn" :disabled="busy" @click="confirmingCancel = false">继续等待</button>
            <button type="button" class="primary-btn" :disabled="busy" @click="cancelTask()">确认取消</button>
          </div>
        </div>
        <div v-if="results.length && confirmingMediaDelete">
          <p class="modal-copy">将删除该记录的全部生成文件。生成记录和余额明细仍可查看。</p>
          <div class="account-actions">
            <button type="button" class="secondary-btn" :disabled="busy" @click="confirmingMediaDelete = false">保留文件</button>
            <button type="button" class="secondary-btn work-delete" :disabled="busy" @click="deleteWorkMedia">确认删除</button>
          </div>
        </div>
      </template>
      <AssetProjectForm v-if="modal === 'addAssets'" :items="assetItems" @saved="finishAddingAssets"
        @busy="assetSaving = $event" @session-expired="verifySession" />
      <SupportCenter v-if="modal === 'help'" :key="`${user?.id || 'guest'}-${helpVersion}`" :signed-in="Boolean(user)"
        :initial-tab="helpContext.tab" :task-id="helpContext.taskId" :ticket-id="helpContext.ticketId"
        @login="loginForSupport" @session-expired="verifySession" @busy-change="helpBusy = $event" />
      <p v-if="modalError" class="form-error" role="alert">
        {{ modalError.message }}
        <button v-if="modal === 'quote' && modalError.code === 'ACTIVE_TASK_LIMIT'" class="text-btn" type="button"
          :disabled="busy" @click="closeModal(); showAllWorks()">查看我的作品</button>
      </p>
    </div>
  </dialog>
  <div v-if="flashMessage" class="toasts" role="status"><div class="toast">{{ flashMessage }}</div></div>
</template>

<style scoped>
.session-loading { margin: 0; padding: 34px 20px; color: var(--hint); text-align: center; }
.image-edit-modal { height: min(760px, calc(100dvh - 28px)); }
.video-edit-modal { max-height: calc(100dvh - 28px); }
.standalone-library-reference { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin: 8px 0 12px; }
.standalone-library-reference > span { flex: 1 1 120px; min-width: 0; overflow-wrap: anywhere; }
.standalone-library-reference small { display: block; color: var(--hint); }
.work-storage-warning { color: #ffd79a; background: #ffc47112; border: 1px solid #ffc47130; padding: 8px 10px; border-radius: 8px; line-height: 1.55; }
.work-delete { color: #f6a7ac; }
.saved-work-filter { display: inline-flex; align-items: center; gap: 5px; }
.saved-work-filter .icon { width: 14px; height: 14px; }
.project-reference-preview { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.project-reference-preview a { min-width: 0; display: flex; align-items: center; gap: 8px; color: inherit; }
.project-reference-preview img { flex: none; width: 50px; height: 50px; object-fit: cover; border-radius: 7px; }
.project-reference-preview span { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.project-reference-preview button { flex-shrink: 0; }
.project-reference-hint { margin: 0; color: var(--hint); font-size: 12px; }
</style>
