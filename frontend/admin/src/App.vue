<script setup>
import { randomUuid } from '../../shared/random-uuid.mjs'
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import Icon from './Icon.vue'
import TaskTable from './TaskTable.vue'
import AiProviderSettings from './AiProviderSettings.vue'
import AnnouncementsView from './AnnouncementsView.vue'
import CommerceSkillPricingView from './CommerceSkillPricingView.vue'
import VoiceProvidersView from './VoiceProvidersView.vue'
import UserAccountsView from './UserAccountsView.vue'
import SupportAccountsView from './SupportAccountsView.vue'
import StaffRolesView from './StaffRolesView.vue'
import SupportTicketsView from './SupportTicketsView.vue'
import BillingReconciliationView from './BillingReconciliationView.vue'
import ImageSpecPrices from './ImageSpecPrices.vue'
import VideoSpecMatrix from './VideoSpecMatrix.vue'
import { api, post } from './api.js'
import { formatBalance, isBalanceAmount, parseBalanceInput, vBalanceInput } from './balance.js'
import { generationModeLabel, modelModes } from './generation-mode.js'
import { emptyImagePrices, imageSpecRows, providerImageQualities } from './image-specs.js'
import { emptyVideoPrices, modelPriceLabel, modelSpecPayload, providerVideoCombinations, videoSpecMatrix } from './video-specs.js'
import { findProviderModel, providerModels, providerModelTypes } from './provider-modes.js'

const pages = [
  { id: 'overview', label: '概览', icon: 'grid' },
  { id: 'queue', label: '任务队列', icon: 'queue', description: '跟踪图片和视频的排队、生成和结算状态。' },
  { id: 'models', label: '模型配置', icon: 'cube', description: '创建模型草稿，管理各档位可用的生成能力。' },
  { id: 'providers', label: 'AI 供应商', icon: 'link', description: '管理 API 密钥、接口地址和三类模型的用户访问档位。' },
  { id: 'voice-providers', label: '语音模型', icon: 'pulse', description: '配置口播模型、开放范围和每个模型的费用。' },
  { id: 'policies', label: '模型权限', icon: 'shield', description: '查看不同账号或任务可使用的模型档位。' },
  { id: 'skills', label: '技能管理', icon: 'grid', description: '编辑并发布电商增强费用。' },
  { id: 'user-accounts', label: '用户账号', icon: 'user', description: '查找和管理前台用户账号。' },
  { id: 'wallet', label: '账户余额', icon: 'user', description: '为内部用户增加余额或调整账户档位。' },
  { id: 'billing', label: '支付对账', icon: 'text', description: '核对充值订单、旧积分退款和企业开通。' },
  { id: 'announcements', label: '公告管理', icon: 'bell', description: '发布活动公告与系统维护通知。' },
  { id: 'support', label: '客服工单', icon: 'text', description: '查看用户反馈、回复并更新处理状态。' },
  { id: 'support-accounts', label: '客服账号', icon: 'shield', description: '为客服人员开通管理端账号。' },
  { id: 'staff-roles', label: '后台账号角色', icon: 'shield', description: '为已开通的后台人员分配管理员或发布员角色。' },
  { id: 'audit', label: '操作审计', icon: 'audit', description: '查看模型发布、任务取消和其他管理操作。' },
]
const publisherPages = [{ id: 'models', label: '模型发布', icon: 'cube', description: '查看待发布的模型版本并复核发布。' }]
const supportPages = [
  { id: 'queue', label: '生产队列', icon: 'queue', description: '查看图片和视频的生成状态。' },
  pages.find((item) => item.id === 'support'),
]
const endpoints = {
  tasks: '/scheduler/queue',
  models: '/model-catalog',
  providers: '/provider-connections',
  providerOptions: '/ai/providers/options',
  aliases: '/provider-aliases',
  policies: '/model-access-policies',
  audit: '/audit-logs',
}
const labels = {
  DRAFT: '草稿', PUBLISHED: '已发布', SUSPENDED: '已停用',
  ACTIVE: '已启用', ENABLED: '已启用', CONNECTED: '已连接', DISABLED: '已停用',
  VIDEO: '视频', IMAGE: '图片', PROMPT: '提示词优化',
  FREE: '免费', BASIC: '基础', PRO: '专业', FLAGSHIP: '旗舰',
  CANCEL: '取消任务', PUBLISH: '发布模型', SUSPEND: '停用模型',
  CREATE_MODEL_REVISION: '创建模型草稿', MODEL_DRAFT: '创建模型草稿',
  MODEL_PUBLISHED: '发布模型', MODEL_SUSPENDED: '停用模型', MODEL_DELETED: '删除模型', TASK_CANCEL: '取消任务',
  PROVIDER_CREATE: '登记供应商连接', POLICY_CREATE: '新增档位规则', POLICY_SUSPEND: '停用档位规则',
  WALLET_ADJUST: '调整账户余额', ANNOUNCEMENT_PUBLISHED: '发布公告', ANNOUNCEMENT_WITHDRAWN: '撤回公告',
  USER_ACCOUNT_CREATED: '开通用户账号', USER_ACCOUNT_ENABLED: '启用用户账号', USER_ACCOUNT_DISABLED: '停用用户账号', USER_PASSWORD_RESET: '重置用户密码',
  SUPPORT_ACCOUNT_CREATED: '开通客服账号',
  SKILL_PRICE_DRAFT_SAVED: '保存技能费用草稿', SKILL_PRICE_PUBLISHED: '发布技能费用',
  VOICE_PROVIDER_UPDATED: '保存语音通道配置', VOICE_PROVIDER_ACTIVATED: '设置默认口播模型',
  VOICE_PROVIDER_AVAILABILITY_CHANGED: '调整口播模型开放状态',
  VOICE_PROVIDER_PRICE_DRAFT_SAVED: '保存口播模型价格草稿', VOICE_PROVIDER_PRICE_PUBLISHED: '发布口播模型价格',
  ADMIN: '运营管理员', PUBLISHER: '发布员', SUPPORT: '客服', OPERATOR: '运营人员',
  PROVIDER_UPDATE: '修改供应商配置', PROVIDER_CREDENTIAL_UPDATE: '更新供应商密钥', PROVIDER_TEST: '检查供应商连接',
  PROVIDER_DELETED: '删除供应商连接', STAFF_ROLE_CHANGED: '变更后台账号角色',
  USER: '用户', TASK: '任务类型', GROUP: '会员档位或全体', DEFAULT: '默认规则', GLOBAL: '全局',
  OFFICIAL: '官方渠道', ALL_USERS: '全部用户', ALLOW: '允许', DENY: '拒绝',
}
const defaultModel = () => ({
  name: '', tier: 'BASIC', type: 'VIDEO', mode: 'ECONOMY', cost: 36, providerConnectionId: '',
  providerModel: '', quality: '480P', priority: 100, imageInput: false, reason: '',
  videoPrices: emptyVideoPrices(), videoDefaultsByMode: {}, imagePrices: emptyImagePrices(),
})
const modelForm = reactive(defaultModel())
const videoMatrix = computed(() => modelForm.type === 'VIDEO'
  ? videoSpecMatrix(modelForm.videoPrices[modelForm.mode], videoCombinations.value) : null)
const modelModeOptions = computed(() => modelModes(modelForm.type, modelForm.tier))
const defaultPolicy = () => ({ name: '', subjectType: 'USER', subject: '', tier: 'BASIC', effect: 'ALLOW', reason: '' })
const policyForm = reactive(defaultPolicy())
const data = reactive({ tasks: [], models: [], providers: [], providerOptions: null, aliases: [], policies: [], audit: [] })
const walletForm = reactive({ email: '', credits: '', plan: '', reason: '' })
const walletResult = ref(null)
let pendingWallet
const activeView = ref('overview')
const user = ref(null)
const loginEmail = ref('')
const loginPassword = ref('')
const passwordForm = reactive({ current: '', next: '', confirmation: '' })
const gatewayRequired = ref(false)
const checked = ref(false)
const refreshing = ref(false)
const busy = ref(false)
const error = ref('')
const search = ref('')
const statusFilter = ref('')
const modelTypeFilter = ref('')
const drawer = ref(false)
const activity = ref(false)
const dark = ref(false)
const flash = ref('')
const dialog = ref(null)
const confirm = ref(null)
const reason = ref('')
const minReasonLength = 1
const confirmationError = ref('')
let requestSequence = 0
let flashTimer

const isPublisher = computed(() => user.value?.role === 'PUBLISHER')
const isAdmin = computed(() => user.value?.role === 'ADMIN')
const passwordChangeRequired = computed(() => user.value?.mustChangePassword === true)
const isSupport = computed(() => user.value?.role === 'SUPPORT' && !passwordChangeRequired.value)
const visiblePages = computed(() => isSupport.value ? supportPages : isPublisher.value ? publisherPages : isAdmin.value ? pages : [])
const page = computed(() => visiblePages.value.find((item) => item.id === activeView.value) || visiblePages.value[0])
const isOverview = computed(() => isAdmin.value && activeView.value === 'overview')
const workspaceName = computed(() => isSupport.value ? '客服工作台' : isPublisher.value ? '模型发布' : '运营控制台')
const searchLabel = computed(() => {
  if (activeView.value === 'user-accounts') return '搜索用户邮箱或昵称'
  if (activeView.value === 'voice-providers') return '搜索语音厂商或模型'
  if (isOverview.value || activeView.value === 'queue') return '搜索任务编号或模型'
  return '搜索当前列表'
})
const taskTotals = computed(() => ({
  queued: data.tasks.filter(({ status }) => status === 'QUEUED').length,
  running: data.tasks.filter(({ status }) => status === 'RUNNING').length,
  complete: data.tasks.filter(({ status }) => status === 'SUCCEEDED').length,
}))
const stats = computed(() => [
  { title: '排队任务', value: taskTotals.value.queued, note: '等待分发', icon: 'queue', shade: 'blue', status: 'QUEUED' },
  { title: '生成中', value: taskTotals.value.running, note: '正在执行', icon: 'pulse', shade: 'green', status: 'RUNNING' },
  { title: '已完成', value: taskTotals.value.complete, note: '图片与视频任务', icon: 'check', shade: 'amber', status: 'SUCCEEDED' },
  { title: '已发布模型', value: data.models.filter(({ status, enabled }) => status === 'PUBLISHED' && enabled !== false).length, note: '当前可用', icon: 'cube', shade: 'violet' },
])

function matches(...values) {
  const term = search.value.trim().toLowerCase()
  return !term || values.some((value) => String(value ?? '').toLowerCase().includes(term))
}
const tasks = computed(() => [...data.tasks]
  .filter((t) => (!statusFilter.value || t.status === statusFilter.value) && matches(t.id, t.taskId, t.modelName, label(t.type), generationModeLabel(t.mode, t.type)))
  .sort((first, second) => new Date(second.createdAt) - new Date(first.createdAt)))
const models = computed(() => data.models.filter((m) => (!isPublisher.value || ['DRAFT', 'SUSPENDED'].includes(m.status))
  && (!modelTypeFilter.value || modelTypeFilter.value === m.type)
  && matches(m.id, m.modelId, m.name, label(m.tier), label(m.type), label(m.status), generationModeLabel(m.mode, m.type))))
const eligibleConnections = computed(() => data.providers.filter(connection => connection.enabled
  && providerModelTypes(data.providerOptions, connection).includes(modelForm.type)))
const modelProvider = computed(() => data.providers.find(item => item.id === modelForm.providerConnectionId))
const canConfigureImageInput = computed(() => modelForm.type === 'PROMPT' && modelProvider.value?.apiMode === 'OPENAI_COMPATIBLE')
const tokenPlanModel = computed(() => modelProvider.value?.apiMode === 'TOKEN_PLAN')
const modelSuggestions = computed(() => modelProvider.value ? providerModels(data.providerOptions, modelProvider.value.apiMode, modelForm.type) : [])
const detectedModel = computed(() => modelProvider.value
  ? findProviderModel(data.providerOptions, modelProvider.value.apiMode, modelForm.type, modelForm.providerModel) : null)
const videoCombinations = computed(() => providerVideoCombinations(modelProvider.value?.apiMode, detectedModel.value, modelForm.providerModel))
const imageQualities = computed(() => providerImageQualities(modelProvider.value?.apiMode, detectedModel.value))
const imageSpecs = computed(() => modelForm.type === 'IMAGE' && imageQualities.value.length
  ? imageSpecRows(modelForm.imagePrices[modelForm.mode], imageQualities.value) : null)
const policies = computed(() => data.policies.filter((item) => matches(item.name, item.subject, item.tier, label(item.subjectType))))
const audit = computed(() => data.audit.filter((item) => matches(item.actor, item.target, label(item.action), item.reason)))
const emptyTasks = computed(() => {
  if (!checked.value || refreshing.value) return '正在读取任务…'
  if (!user.value) return '登录管理端后查看任务。'
  if (error.value && !data.tasks.length) return '暂时无法读取任务，请重试。'
  if (search.value || statusFilter.value) return '没有符合筛选条件的任务。'
  return '暂无生成任务。创作端提交的任务会显示在这里。'
})

function label(value) {
  return labels[value] || value || '—'
}

function navigate(id, filter = '') {
  if (!visiblePages.value.some((item) => item.id === id)) return
  if (id !== activeView.value) window.history.pushState(null, '', '#' + id)
  activeView.value = id
  search.value = ''
  statusFilter.value = filter
  modelTypeFilter.value = ''
  drawer.value = false
  activity.value = false
  window.scrollTo(0, 0)
}

function readRoute() {
  const id = location.hash.slice(1)
  activeView.value = visiblePages.value.some((item) => item.id === id) ? id : visiblePages.value[0]?.id || ''
  if ((isPublisher.value || isSupport.value) && id !== activeView.value) window.history.replaceState(null, '', '#' + activeView.value)
  search.value = ''
  statusFilter.value = ''
  drawer.value = false
}

function openUserWallet(email) {
  if (!isAdmin.value || busy.value) return
  Object.assign(walletForm, { email, credits: '', plan: '', reason: '' })
  walletResult.value = null
  pendingWallet = undefined
  navigate('wallet')
}

function notify(message) {
  flash.value = message
  clearTimeout(flashTimer)
  flashTimer = setTimeout(() => { flash.value = '' }, 3200)
}

function clearData() {
  for (const key of Object.keys(endpoints)) data[key] = key === 'providerOptions' ? null : []
  walletResult.value = null
  pendingWallet = undefined
}

async function refresh() {
  const sequence = ++requestSequence
  refreshing.value = true
  error.value = ''
  try {
    const account = await api('/auth/me')
    if (sequence !== requestSequence) return
    const changedAccount = account.id !== user.value?.id || account.role !== user.value?.role
      || account.mustChangePassword !== user.value?.mustChangePassword
    user.value = account
    gatewayRequired.value = false
    if (changedAccount) {
      clearData()
      clearPasswordForm()
      activity.value = false
      if (dialog.value?.open) dialog.value.close()
      confirm.value = null
      readRoute()
    }
    const entries = isAdmin.value ? Object.entries(endpoints)
      : isPublisher.value ? [['models', endpoints.models]] : isSupport.value ? [['tasks', endpoints.tasks]] : []
    const results = await Promise.allSettled(entries.map(([, path]) => api(path)))
    if (sequence !== requestSequence) return
    const issues = []
    for (const [index, result] of results.entries()) {
      const [key] = entries[index]
      if (key === 'providerOptions' && result.reason?.status !== 401) {
        data.providerOptions = result.status === 'fulfilled' ? result.value : null
        continue
      }
      if (result.status === 'fulfilled') {
        data[key] = Array.isArray(result.value) ? result.value : []
      } else if (result.reason?.status === 401) {
        user.value = null
        clearData()
        gatewayRequired.value = result.reason.code === 'GATEWAY_REQUIRED'
        return
      } else {
        data[key] = []
        issues.push(result.reason.message)
      }
    }
    if (issues.length) error.value = '部分数据暂时不可用，请重试。'
  } catch (problem) {
    if (sequence !== requestSequence) return
    if (problem.status === 401) {
      user.value = null
      clearData()
      clearPasswordForm()
      gatewayRequired.value = problem.code === 'GATEWAY_REQUIRED'
    } else {
      error.value = problem.status ? problem.message : '暂时无法连接管理服务。'
    }
  } finally {
    if (sequence === requestSequence) {
      checked.value = true
      refreshing.value = false
    }
  }
}

async function login() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    await post('/auth/login', { email: loginEmail.value.trim(), password: loginPassword.value })
    loginPassword.value = ''
    await refresh()
    if (user.value && !passwordChangeRequired.value) notify('已进入' + workspaceName.value)
  } catch (problem) {
    if (problem.code === 'GATEWAY_REQUIRED') gatewayRequired.value = true
    error.value = problem.status ? problem.message : '暂时无法连接管理服务。'
  } finally {
    busy.value = false
  }
}

function clearPasswordForm() {
  Object.assign(passwordForm, { current: '', next: '', confirmation: '' })
}

async function changeTemporaryPassword() {
  if (busy.value || !passwordChangeRequired.value) return
  error.value = ''
  if (passwordForm.next !== passwordForm.confirmation) {
    error.value = '两次输入的新密码不一致。'
    return
  }
  busy.value = true
  try {
    await post('/auth/password/change', { currentPassword: passwordForm.current, newPassword: passwordForm.next })
    loginEmail.value = user.value?.email || loginEmail.value
    loginPassword.value = ''
    ++requestSequence
    user.value = null
    clearData()
    clearPasswordForm()
    notify('密码已修改，请使用新密码登录。')
  } catch (problem) {
    if (problem.status === 401) await refresh()
    error.value = problem.status ? problem.message : '暂时无法修改密码，请重试。'
  } finally {
    busy.value = false
  }
}

async function logout() {
  if (busy.value) return
  busy.value = true
  try {
    await post('/auth/logout')
    user.value = null
    clearData()
    clearPasswordForm()
    Object.assign(walletForm, { email: '', credits: '', plan: '', reason: '' })
    dialog.value.close()
    await refresh()
    activity.value = false
    notify('已退出登录')
  } catch (problem) {
    error.value = problem.message
  } finally {
    busy.value = false
  }
}

function resetModel() {
  Object.assign(modelForm, defaultModel())
}

function setTokenPlanDefaults() {
  const video = modelForm.type === 'VIDEO'
  Object.assign(modelForm, {
    name: video ? '测试生成视频ai' : '测试生成图片ai', providerModel: video ? 'wan3.0-video' : 'qwen-image-3.0-pro',
    quality: video ? '480P' : '1K',
  })
}

function selectModelProvider() {
  modelForm.imageInput = false
  // Fill a new blank form only; selecting a connection preserves an existing draft.
  if (tokenPlanModel.value && !modelForm.name.trim() && !modelForm.providerModel.trim()) {
    setTokenPlanDefaults()
    modelForm.cost = 1
  }
}

watch(() => modelForm.type, (value) => {
  modelForm.imageInput = false
  if (tokenPlanModel.value && value !== 'PROMPT') setTokenPlanDefaults()
  else modelForm.quality = value === 'PROMPT' ? 'TEXT' : value === 'IMAGE' ? imageQualities.value[0] : '480P'
  if (value === 'PROMPT') modelForm.cost = 0
  else if (modelForm.cost < 0.01) modelForm.cost = 1
}, { flush: 'sync' })
watch(imageQualities, (value) => {
  if (modelForm.type === 'IMAGE') modelForm.quality = value[0]
})
watch(modelModeOptions, (modes) => {
  if (!modes.includes(modelForm.mode)) modelForm.mode = modes[0]
})

watch(eligibleConnections, (items) => {
  if (!items.some((item) => item.id === modelForm.providerConnectionId)) modelForm.providerConnectionId = ''
})

async function createModel() {
  if (!isAdmin.value || !modelForm.name.trim() || busy.value || !modelForm.providerConnectionId) return
  if (videoMatrix.value && !videoMatrix.value.some(row => row.enabled)) {
    error.value = '请至少勾选一个要开放的视频规格并填写费用。'
    return
  }
  if (modelForm.type === 'IMAGE' && !imageSpecs.value?.some(row => row.supported)) {
    error.value = '请至少标记一个供应商支持的图片清晰度。'
    return
  }
  busy.value = true
  error.value = ''
  try {
    const payload = { ...modelSpecPayload(modelForm, { imageSpecs: imageSpecs.value, videoSpecs: videoMatrix.value }), name: modelForm.name.trim(),
      priority: Number(modelForm.priority) }
    payload.providerModel = modelForm.providerModel.trim()
    payload.reason = modelForm.reason.trim()
    if (!canConfigureImageInput.value) delete payload.imageInput
    if (modelForm.type === 'PROMPT') payload.quality = 'TEXT'
    await post('/model-revisions', payload)
    resetModel()
    await refresh()
    navigate('models')
    notify('模型草稿已创建')
  } catch (problem) {
    error.value = problem.message
  } finally {
    busy.value = false
  }
}

function setPolicySubject() {
  policyForm.subject = { USER: '', TASK: 'VIDEO', GROUP: 'FREE' }[policyForm.subjectType]
}

async function createPolicy() {
  const name = policyForm.name.trim()
  const subject = policyForm.subject.trim()
  if (!isAdmin.value || !name || !subject || busy.value) return
  busy.value = true
  error.value = ''
  try {
    await post('/model-access-policies', { ...policyForm, name, subject, reason: policyForm.reason.trim() })
    Object.assign(policyForm, defaultPolicy())
    await refresh()
    notify('档位规则已保存')
  } catch (problem) {
    error.value = problem.message
  } finally {
    busy.value = false
  }
}

async function adjustWallet() {
  if (!isAdmin.value || busy.value || (walletForm.credits === '' && !walletForm.plan)) return
  busy.value = true
  error.value = ''
  walletResult.value = null
  try {
    const payload = {
      email: walletForm.email.trim(),
      credits: walletForm.credits === '' ? undefined : parseBalanceInput(walletForm.credits),
      plan: walletForm.plan || undefined,
      reason: walletForm.reason.trim(),
    }
    if (payload.credits !== undefined && !isBalanceAmount(payload.credits, 0.01, Number.MAX_SAFE_INTEGER)) {
      throw new Error('请输入最多两位小数的有效金额，最小为 0.01。')
    }
    const signature = JSON.stringify(payload)
    if (pendingWallet?.signature !== signature) pendingWallet = { signature, key: randomUuid() }
    const result = await post('/wallet-adjustments', payload, { 'Idempotency-Key': pendingWallet.key })
    pendingWallet = undefined
    walletResult.value = { ...result, email: payload.email }
    Object.assign(walletForm, { email: '', credits: '', plan: '', reason: '' })
    await refresh()
    notify('账户余额已更新')
  } catch (problem) {
    error.value = problem.message
    if (problem.status === 401) void refresh()
  } finally {
    busy.value = false
  }
}

async function ask(action, record) {
  if (!(action === '发布模型' ? isPublisher.value : isAdmin.value)) return
  confirm.value = { action, record }
  reason.value = ''
  confirmationError.value = ''
  await nextTick()
  dialog.value.showModal()
  dialog.value.querySelector('textarea').focus()
}

function closeConfirmation() {
  if (!busy.value) dialog.value.close()
}

async function commitAction() {
  const { action, record } = confirm.value
  const finalReason = reason.value.trim()
  if (!(action === '发布模型' ? isPublisher.value : isAdmin.value) || finalReason.length < minReasonLength || busy.value) return
  busy.value = true
  confirmationError.value = ''
  try {
    const key = encodeURIComponent(record.id)
    if (action === '取消任务') await post('/tasks/' + key + '/actions', { action: 'CANCEL', reason: finalReason })
    else if (action === '停用规则') await post('/model-access-policies/' + key + '/suspend', { reason: finalReason })
    else if (action === '删除模型') await api('/model-revisions/' + key, {
      method: 'DELETE',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ reason: finalReason }),
    })
    else await post('/model-revisions/' + key + '/' + (action === '发布模型' ? 'publish' : 'suspend'), { reason: finalReason })
    dialog.value.close()
    await refresh()
    notify(action + '成功')
  } catch (problem) {
    confirmationError.value = problem.message
  } finally {
    busy.value = false
  }
}

function exportTasks() {
  if (!isAdmin.value) return
  const csvCell = (value) => {
    const text = String(value ?? '')
    const escaped = /^[ =+\-@\t\r\n]/.test(text) ? "'" + text : text
    return '"' + escaped.replaceAll('"', '""') + '"'
  }
  const rows = [['任务编号', '模型', '类型', '状态', '任务费用', '创建时间']]
  for (const t of tasks.value) rows.push([t.taskId || t.id, t.modelName, t.type, t.status, formatBalance(t.points, ''), t.createdAt])
  const blob = new Blob(['\ufeff', rows.map((row) => row.map(csvCell).join(',')).join('\r\n')], { type: 'text/csv;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.download = 'MerchVibe-生成任务.csv'
  link.href = url
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}

function toggleTheme() {
  dark.value = !dark.value
  try { localStorage.setItem('guangxu.admin.theme', dark.value ? 'dark' : 'light') } catch {}
}

onMounted(() => {
  try { dark.value = localStorage.getItem('guangxu.admin.theme') === 'dark' } catch {}
  readRoute()
  window.addEventListener('hashchange', readRoute)
  window.addEventListener('popstate', readRoute)
  void refresh()
})
onBeforeUnmount(() => {
  window.removeEventListener('hashchange', readRoute)
  window.removeEventListener('popstate', readRoute)
  clearTimeout(flashTimer)
})
</script>

<template>
  <div class="layout" :class="{ dark }">
    <button v-if="drawer" class="drawer-overlay" @click="drawer = false" aria-label="关闭导航"/>
    <aside class="rail" :class="{ 'drawer-open': drawer }">
      <button class="brand" :aria-label="'MerchVibe ' + workspaceName + '首页'" @click="page && navigate(visiblePages[0].id)"><svg class="brand-mark" viewBox="282 112 625 520" aria-hidden="true" focusable="false" xmlns="http://www.w3.org/2000/svg"><image href="/assets/brand-logo.png" width="1176" height="993" /></svg><span>MerchVibe<small>{{ workspaceName }}</small></span></button>
      <p v-if="user && !passwordChangeRequired" class="rail-label">工作区</p>
      <nav v-if="user && !passwordChangeRequired" aria-label="管理导航">
        <button v-for="item in visiblePages" :key="item.id" :class="{ active: activeView === item.id }" :aria-current="activeView === item.id ? 'page' : undefined" @click="navigate(item.id)">
          <Icon :name="item.icon" :size="19"/>{{ item.label }}
        </button>
      </nav>
      <div class="rail-footer">
        <span class="avatar"><Icon name="user" :size="17"/></span>
        <span><strong>{{ user?.name || '管理端' }}</strong><small>{{ user ? label(user.role) : '会话未登录' }}</small></span>
        <button v-if="user" class="footer-exit" @click="logout" :disabled="busy">退出</button>
      </div>
    </aside>

    <main class="workspace">
      <header class="topbar">
        <div class="heading-group">
          <button class="icon-button mobile-menu" @click="drawer = true" aria-label="打开导航"><Icon name="menu"/></button>
          <div><h1>{{ page?.label || (passwordChangeRequired ? '首次登录' : '运营控制台') }}</h1><p v-if="page">{{ isOverview ? taskTotals.queued + ' 个等待分发 · ' + taskTotals.running + ' 个任务执行中' : page.description }}</p></div>
        </div>
        <div class="top-actions">
          <label v-if="page && !['wallet', 'billing', 'support', 'support-accounts', 'skills'].includes(activeView)" class="search"><Icon name="search" :size="17"/><input v-model="search" type="search" :maxlength="activeView === 'user-accounts' ? 254 : undefined" :placeholder="searchLabel + '…'" :aria-label="searchLabel"></label>
          <button class="icon-button" @click="toggleTheme" :aria-label="dark ? '切换浅色模式' : '切换深色模式'"><Icon :name="dark ? 'sun' : 'moon'"/></button>
          <div v-if="isAdmin" class="activity-anchor">
            <button class="icon-button" @click="activity = !activity" :aria-expanded="activity" aria-label="最近操作"><Icon name="bell"/></button>
            <div v-if="activity" class="activity-popover">
              <strong>最近操作</strong>
              <div v-for="item in data.audit.slice(0, 3)" :key="item.id">{{ label(item.action) }} <small>{{ item.target }}</small></div>
              <p v-if="!data.audit.length">暂无操作记录。</p>
              <button class="text-action" @click="navigate('audit')">查看操作审计 <Icon name="arrow" :size="15"/></button>
            </div>
          </div>
          <button v-if="user" class="avatar avatar-button" @click="logout" title="退出登录" aria-label="退出管理端" :disabled="busy">{{ isSupport ? '客' : isPublisher ? '发' : '管' }}</button>
        </div>
      </header>

      <div v-if="error" class="error-banner" role="alert"><span>{{ error }}</span><button v-if="user" class="text-action" @click="refresh" :disabled="refreshing">刷新</button></div>
      <section v-if="!user" class="panel form-panel admin-login" aria-labelledby="login-title">
        <header class="panel-heading"><div><h2 id="login-title">管理员登录</h2><p v-if="!checked">正在检查会话…</p></div><span class="panel-icon"><Icon name="shield" :size="19"/></span></header>
        <p v-if="gatewayRequired" class="empty-note" role="status">请从管理网关进入控制台，通过身份验证后刷新此页。</p>
        <form v-else @submit.prevent="login">
          <label class="field"><span>邮箱</span><input v-model.trim="loginEmail" type="email" maxlength="254" autocomplete="username" required></label>
          <label class="field"><span>密码</span><input v-model="loginPassword" type="password" autocomplete="current-password" required></label>
          <button class="button primary" type="submit" :disabled="busy || !checked">登录</button>
        </form>
      </section>
      <section v-if="passwordChangeRequired" class="panel form-panel admin-login" aria-labelledby="admin-password-title">
        <header class="panel-heading"><div><h2 id="admin-password-title">设置客服账号密码</h2><p>首次登录需修改临时密码。新密码至少 12 个字符，最多 72 个 UTF-8 字节。</p></div><span class="panel-icon"><Icon name="shield" :size="19"/></span></header>
        <form @submit.prevent="changeTemporaryPassword">
          <label class="field"><span>临时密码</span><input v-model="passwordForm.current" type="password" autocomplete="current-password" required :disabled="busy"></label>
          <label class="field"><span>新密码</span><input v-model="passwordForm.next" type="password" autocomplete="new-password" minlength="12" maxlength="72" required :disabled="busy"></label>
          <label class="field"><span>确认新密码</span><input v-model="passwordForm.confirmation" type="password" autocomplete="new-password" minlength="12" maxlength="72" required :disabled="busy"></label>
          <button class="button primary" type="submit" :disabled="busy">保存新密码</button>
        </form>
      </section>
      <template v-if="user && !passwordChangeRequired">
      <section v-if="isOverview" class="metrics" aria-label="运行指标">
        <button v-for="card in stats" :key="card.title" class="metric-card" :class="card.shade" @click="card.status ? navigate('queue', card.status) : navigate('models')">
          <span class="metric-caption"><Icon :name="card.icon" :size="18"/>{{ card.title }}</span>
          <strong>{{ user ? card.value : '—' }}</strong>
          <span class="metric-note">{{ card.note }}</span>
        </button>
      </section>

      <div v-if="isAdmin && (isOverview || activeView === 'models')" class="mid-grid" :class="{ 'single-form': !isOverview }">
        <section class="panel form-panel">
          <header class="panel-heading"><div><h2>新建模型草稿</h2><p>设置模型规格、档位、生成模式和费用。草稿由发布员复核发布。</p></div><span class="panel-icon"><Icon name="cube" :size="19"/></span></header>
          <form @submit.prevent="createModel">
            <label class="field"><span>模型名称</span><input v-model="modelForm.name" required maxlength="100" placeholder="例如 MerchVibe 商品场景 2.0"></label>
            <div class="field-row">
              <label class="field"><span>模型档位</span><select v-model="modelForm.tier"><option v-for="tier in ['BASIC','PRO','FLAGSHIP']" :key="tier" :value="tier">{{ label(tier) }}</option></select></label>
              <label class="field"><span>模型分类</span><select v-model="modelForm.type"><option value="VIDEO">视频</option><option value="IMAGE">图片</option><option value="PROMPT">提示词优化</option></select></label>
            </div>
            <label v-if="modelForm.type !== 'PROMPT'" class="field"><span>生成模式</span><select v-model="modelForm.mode"><option v-for="mode in modelModeOptions" :key="mode" :value="mode">{{ generationModeLabel(mode) }}</option></select></label>
            <div class="field-row">
              <label v-if="modelForm.type === 'PROMPT'" class="field"><span>每次优化费用</span><input :value="modelForm.cost" v-balance-input required type="number" min="0" max="10000" step="0.01" @input="modelForm.cost = $event.target.value"></label>
              <label class="field"><span>供应商连接</span><select v-model="modelForm.providerConnectionId" required @change="selectModelProvider"><option value="">请选择连接</option><option v-for="connection in eligibleConnections" :key="connection.id" :value="connection.id">{{ connection.name }}</option></select></label>
            </div>
              <label class="field"><span>供应商模型 ID</span><input v-model.trim="modelForm.providerModel" required maxlength="120" :list="modelSuggestions.length ? 'catalog-model-suggestions' : undefined"
                :placeholder="modelForm.type === 'PROMPT' ? '例如 deepseek-flash' : '填写对应通道的模型 ID'"></label>
              <datalist id="catalog-model-suggestions" v-if="modelSuggestions.length"><option v-for="item in modelSuggestions" :key="item.id" :value="item.id"/></datalist>
              <template v-if="modelForm.type === 'PROMPT'">
                <p class="empty-note">用于生成任务的后台提示词处理。服务端按用户档位和优先级选择。</p>
                <label v-if="canConfigureImageInput" class="provider-enabled">
                  <input v-model="modelForm.imageInput" type="checkbox">
                  <span><strong>支持图片输入</strong><small>确认供应商模型支持聊天接口接收图片后启用。</small></span>
                </label>
              </template>
              <p v-else class="empty-note">画面比例由平台统一开放，按需自动适配。</p>
              <VideoSpecMatrix v-if="videoMatrix" v-model="modelForm.videoPrices[modelForm.mode]"
                v-model:default-spec="modelForm.videoDefaultsByMode[modelForm.mode]" :combinations="videoCombinations"/>
              <ImageSpecPrices v-else-if="imageSpecs" v-model="modelForm.imagePrices[modelForm.mode]" :qualities="imageQualities"/>
              <div class="field-row">
                <label class="field"><span>优先级（数值越小越优先）</span><input v-model.number="modelForm.priority" required type="number" min="0" max="10000" step="1"></label>
                <label class="field"><span>操作原因</span><input v-model.trim="modelForm.reason" required maxlength="200"></label>
              </div>
              <p v-if="!eligibleConnections.length" class="empty-note">请先<button type="button" class="text-action" @click="navigate('providers')">登记供应商连接</button>。</p>
            <div class="form-actions"><button class="button primary" type="submit" :disabled="busy || !user || !modelForm.providerConnectionId"><Icon name="plus" :size="17"/>创建草稿</button><button type="button" class="button secondary" :disabled="busy" @click="resetModel">重置</button></div>
          </form>
        </section>
        <section v-if="isOverview" class="panel access-panel">
          <header class="panel-heading"><div><h2>调度中心</h2><p>快速查看当前任务和最新状态。</p></div><span class="panel-icon green-tint"><Icon name="shield" :size="19"/></span></header>
          <div class="access-info">
            <div><span><i class="dot wait"/>等待分发</span><strong>{{ taskTotals.queued }}</strong></div>
            <div><span><i class="dot live"/>正在生成</span><strong>{{ taskTotals.running }}</strong></div>
          </div>
          <button class="button success wide" @click="navigate('queue')">查看任务队列<Icon name="arrow" :size="17"/></button>
        </section>
      </div>

      <section v-if="isOverview || ((isAdmin || isSupport) && activeView === 'queue')" class="panel list-panel">
        <header class="panel-heading"><div><h2>{{ isOverview ? '最近生成任务' : '生成任务列表' }}</h2><p>{{ isOverview ? '查看最近提交的图片与视频任务。' : isSupport ? '查看最近 100 条任务的生成状态。' : '显示最近 100 条任务。派发前可取消排队任务。' }}</p></div><div class="list-actions">
          <label v-if="!isOverview"><span class="sr-only">任务状态</span><select v-model="statusFilter"><option value="">全部状态</option><option value="QUEUED">排队中</option><option value="RUNNING">生成中</option><option value="SUCCEEDED">已完成</option><option value="FAILED">失败</option><option value="CANCELED">已取消</option></select></label>
          <button class="button secondary compact" @click="refresh" :disabled="refreshing"><Icon name="refresh" :size="15"/>刷新</button>
          <button v-if="isAdmin" class="button secondary compact" @click="exportTasks" :disabled="!tasks.length"><Icon name="download" :size="15"/>导出</button>
        </div></header>
        <TaskTable :tasks="isOverview ? tasks.slice(0, 6) : tasks" :empty="emptyTasks" :controls="isAdmin && !isOverview" @cancel="ask('取消任务', $event)"/>
      </section>

      <section v-if="activeView === 'models' && (isAdmin || isPublisher)" class="panel list-panel">
        <header class="panel-heading"><div><h2>{{ isPublisher ? '待发布模型' : '模型目录' }}</h2><p>{{ models.length }} 项模型<span v-if="!isPublisher"> · 草稿与停用版本由发布员复核发布。</span></p></div><div class="list-actions"><label><span class="sr-only">筛选模型分类</span><select v-model="modelTypeFilter"><option value="">全部分类</option><option value="IMAGE">图片</option><option value="VIDEO">视频</option><option value="PROMPT">提示词优化</option></select></label><button class="button secondary compact" @click="refresh" :disabled="refreshing"><Icon name="refresh" :size="15"/>刷新</button></div></header>
        <div class="table-scroll"><table>
          <thead><tr><th>名称</th><th>模型档位</th><th>分类</th><th>生成模式</th><th>优先级</th><th>费用</th><th>状态</th><th>操作</th></tr></thead>
          <tbody>
            <tr v-for="m in models" :key="m.id">
              <td class="task-descriptor"><strong>{{ m.name }}</strong><small>{{ m.providerModel }}</small></td>
              <td>{{ label(m.tier) }}</td><td>{{ label(m.type) }}</td><td>{{ generationModeLabel(m.mode, m.type) }}</td>
              <td>{{ m.priority ?? 100 }}</td><td>{{ modelPriceLabel(m) }}</td>
              <td><span class="pill" :class="m.status === 'PUBLISHED' ? 'success' : m.status === 'DRAFT' ? 'running' : 'stopped'">{{ label(m.status) }}</span></td>
              <td>
                <button v-if="isPublisher" type="button" class="text-action" :disabled="busy" @click="ask('发布模型', m)">发布</button>
                <button v-else-if="m.status === 'PUBLISHED'" type="button" class="text-action danger" :disabled="busy" @click="ask('停用模型', m)">停用</button>
                <span v-else class="muted">由发布员复核</span>
              </td>
            </tr>
          </tbody>
        </table><div v-if="!models.length" class="empty"><Icon name="cube" :size="25"/><span>{{ refreshing ? '正在读取模型…' : '没有符合条件的模型。' }}</span></div></div>
      </section>

      <AiProviderSettings v-if="activeView === 'providers' && isAdmin" :models="data.models" :query="search" :provider-options="data.providerOptions" @changed="refresh" @unauthorized="refresh" @model-action="(action, record) => ask(action, record)"/>

      <VoiceProvidersView v-if="activeView === 'voice-providers' && isAdmin" :key="user.id" :query="search" @changed="refresh" @unauthorized="refresh"/>

      <CommerceSkillPricingView v-if="activeView === 'skills' && isAdmin" :key="user.id" @unauthorized="refresh"/>

      <AnnouncementsView v-if="activeView === 'announcements' && isAdmin" :key="user.id" :query="search" @changed="refresh" @unauthorized="refresh"/>

      <UserAccountsView v-if="activeView === 'user-accounts' && isAdmin" :key="user.id" :query="search"
        @wallet="openUserWallet" @changed="refresh" @unauthorized="refresh"/>

      <SupportTicketsView v-if="activeView === 'support' && (isSupport || isAdmin)" :key="user.id + ':' + user.role" @unauthorized="refresh"/>
      <SupportAccountsView v-if="activeView === 'support-accounts' && isAdmin" :key="user.id" @changed="refresh" @unauthorized="refresh"/>
      <StaffRolesView v-if="activeView === 'staff-roles' && isAdmin" :key="user.id" :query="search" @unauthorized="refresh"/>
      <BillingReconciliationView v-if="activeView === 'billing' && isAdmin" :key="user.id" @unauthorized="refresh"/>

      <section v-if="activeView === 'policies' && isAdmin" class="panel form-panel standalone-form">
        <header class="panel-heading"><div><h2>新增档位规则</h2><p>按用户、任务类型或会员档位设置模型权限。未获允许的请求默认拒绝，拒绝规则优先。</p></div><span class="panel-icon"><Icon name="shield" :size="19"/></span></header>
        <form @submit.prevent="createPolicy">
          <div class="field-row">
            <label class="field"><span>规则名称</span><input v-model="policyForm.name" required maxlength="80" placeholder="例如 图片任务开放 PRO"></label>
            <label class="field"><span>适用类型</span><select v-model="policyForm.subjectType" @change="setPolicySubject"><option value="USER">用户</option><option value="TASK">任务类型</option><option value="GROUP">会员档位或全体</option></select></label>
            <label class="field" v-if="policyForm.subjectType === 'USER'"><span>用户邮箱</span><input v-model="policyForm.subject" type="email" required maxlength="254" placeholder="creator@example.com"></label>
            <label class="field" v-else><span>对象</span><select v-model="policyForm.subject"><template v-if="policyForm.subjectType === 'TASK'"><option value="VIDEO">视频</option><option value="IMAGE">图片</option><option value="PROMPT">提示词优化</option></template><template v-else><option v-for="plan in ['FREE','BASIC','PRO','FLAGSHIP','ALL_USERS']" :key="plan" :value="plan">{{ label(plan) }}</option></template></select></label>
            <label class="field"><span>模型档位</span><select v-model="policyForm.tier"><option v-for="tier in ['BASIC','PRO','FLAGSHIP']" :key="tier" :value="tier">{{ label(tier) }}</option></select></label>
            <label class="field"><span>权限</span><select v-model="policyForm.effect"><option value="ALLOW">允许</option><option value="DENY">拒绝</option></select></label>
            <label class="field"><span>操作原因</span><input v-model.trim="policyForm.reason" required maxlength="200"></label>
          </div>
          <button type="submit" class="button primary" :disabled="busy"><Icon name="plus" :size="17"/>保存规则</button>
        </form>
      </section>

      <section v-if="activeView === 'wallet' && isAdmin" class="panel form-panel standalone-form">
        <header class="panel-heading"><div><h2>调整账户余额</h2><p>余额调整与档位变更会记录在操作审计中。</p></div><span class="panel-icon"><Icon name="user" :size="19"/></span></header>
        <form @submit.prevent="adjustWallet">
          <div class="field-row">
            <label class="field"><span>用户邮箱</span><input v-model.trim="walletForm.email" type="email" required maxlength="254" :disabled="busy"></label>
            <label class="field"><span>增加余额</span><input :value="walletForm.credits" v-balance-input type="number" min="0.01" :max="Number.MAX_SAFE_INTEGER" step="0.01" :required="!walletForm.plan" :disabled="busy" @input="walletForm.credits = $event.target.value"></label>
            <label class="field"><span>账户档位</span><select v-model="walletForm.plan" :required="walletForm.credits === ''" :disabled="busy"><option value="">保留当前档位</option><option v-for="tier in ['FREE','BASIC','PRO','FLAGSHIP']" :key="tier" :value="tier">{{ label(tier) }}</option></select></label>
            <label class="field"><span>操作原因</span><input v-model.trim="walletForm.reason" required maxlength="200" :disabled="busy"></label>
          </div>
          <button type="submit" class="button primary" :disabled="busy || (walletForm.credits === '' && !walletForm.plan)">保存调整</button>
        </form>
        <p v-if="walletResult" class="wallet-result" role="status">{{ walletResult.email }} 已更新为{{ label(walletResult.plan) }}档，可用余额 {{ formatBalance(walletResult.availableBalance ?? walletResult.available) }}。</p>
      </section>

      <section v-if="isAdmin && ['policies','audit'].includes(activeView)" class="panel list-panel">
        <header class="panel-heading"><div><h2>{{ page.label }}</h2><p>{{ page.description }}</p></div><button class="button secondary compact" @click="refresh" :disabled="refreshing"><Icon name="refresh" :size="15"/>刷新</button></header>
        <div v-if="activeView === 'policies'" class="table-scroll"><table><thead><tr><th>规则</th><th>适用类型</th><th>对象</th><th>档位</th><th>效果</th><th>状态</th><th>操作</th></tr></thead><tbody><tr v-for="item in policies" :key="item.id"><td>{{ item.name }}</td><td>{{ label(item.subjectType) }}</td><td>{{ label(item.subject) }}</td><td>{{ label(item.tier) }}</td><td>{{ label(item.effect) }}</td><td><span class="pill" :class="item.enabled ? 'success' : 'stopped'">{{ label(item.status) }}</span></td><td><button v-if="item.enabled" class="text-action danger" @click="ask('停用规则', item)">停用</button><span v-else class="muted">—</span></td></tr></tbody></table><div v-if="!policies.length" class="empty">暂无可显示的权限规则。</div></div>
        <div v-if="activeView === 'audit'" class="table-scroll"><table><thead><tr><th>操作</th><th>对象</th><th>原因</th><th>操作者</th><th>时间</th></tr></thead><tbody><tr v-for="item in audit" :key="item.id"><td>{{ label(item.action) }}</td><td>{{ item.target }}</td><td>{{ item.reason }}</td><td>{{ item.actor }}</td><td>{{ item.createdAt ? new Date(item.createdAt).toLocaleString('zh-CN') : '—' }}</td></tr></tbody></table><div v-if="!audit.length" class="empty">暂无可显示的审计记录。</div></div>
      </section>
      </template>
    </main>

    <dialog ref="dialog" class="modal" :class="{ 'video-matrix-modal': confirm?.action === '发布模型' && Array.isArray(confirm.record.videoSpecs) }"
      aria-labelledby="action-title" @cancel="busy && $event.preventDefault()">
      <form v-if="confirm" @submit.prevent="commitAction">
        <div class="panel-heading"><div><h2 id="action-title">{{ confirm.action }}</h2><p>{{ confirm.record.name || confirm.record.taskId || confirm.record.id }}</p></div><button type="button" class="icon-button" aria-label="关闭操作确认" @click="closeConfirmation"><Icon name="close"/></button></div>
        <p v-if="confirm.action === '发布模型'" class="empty-note">
          {{ confirm.record.providerAlias }} / {{ confirm.record.providerModel }}<br>
          <template v-if="confirm.record.type !== 'PROMPT'">{{ generationModeLabel(confirm.record.mode, confirm.record.type) }} · {{ label(confirm.record.tier) }}档</template><template v-else>内部提示词优化 · {{ label(confirm.record.tier) }}档 · 优先级 {{ confirm.record.priority ?? 100 }}<template v-if="confirm.record.imageInput"> · 支持图片理解</template></template>
          <template v-if="!Array.isArray(confirm.record.videoSpecs) && !Array.isArray(confirm.record.imageSpecs)">
            {{ confirm.record.type !== 'PROMPT' ? ' · ' + confirm.record.specs?.qualities?.[0] : '' }}
            {{ confirm.record.specs?.durations?.[0] ? ' · ' + confirm.record.specs.durations[0] + ' 秒' : '' }} · {{ modelPriceLabel(confirm.record) }}
          </template>
        </p>
        <p v-if="confirm.action === '发布模型' && confirm.record.type !== 'PROMPT'" class="empty-note">
          发布后，用户可选择此类型的全部画面比例。平台按需自动适配。
        </p>
        <VideoSpecMatrix v-if="confirm.action === '发布模型' && Array.isArray(confirm.record.videoSpecs)"
          :model-value="confirm.record.videoSpecs" :default-spec="confirm.record.specs?.defaults" readonly/>
        <ImageSpecPrices v-if="confirm.action === '发布模型' && Array.isArray(confirm.record.imageSpecs)" :model-value="confirm.record.imageSpecs"
          :qualities="confirm.record.imageSpecs.map(row => row.quality)" readonly/>
        <p v-if="confirm.action === '删除模型'" class="empty-note">删除后，该版本会从模型列表移除。历史任务和已生成作品会保留。</p>
        <label class="field"><span>操作原因</span><textarea v-model="reason" required :minlength="minReasonLength" maxlength="200" rows="3" placeholder="填写原因，供审计追溯"></textarea></label>
        <p v-if="confirmationError" class="inline-error" role="alert">{{ confirmationError }}</p>
        <div class="form-actions"><button type="button" class="button secondary" @click="closeConfirmation" :disabled="busy">返回</button><button type="submit" class="button" :class="confirm.action === '删除模型' ? 'destructive' : 'primary'" :disabled="busy || reason.trim().length < minReasonLength">确认{{ confirm.action }}</button></div>
      </form>
    </dialog>
    <div v-if="flash" class="toast" role="status"><Icon name="check" :size="17"/>{{ flash }}</div>
  </div>
</template>
