<script setup>
import { randomUuid } from '../../shared/random-uuid.mjs'
import { computed, ref, watch } from 'vue'
import { call } from './api'
import { formatBalance } from './balance'

const props = defineProps({
  tier: { type: String, required: true },
  accountId: { type: String, default: null },
  showOrders: Boolean,
})
const emit = defineEmits(['back', 'login', 'updated', 'show-orders'])
const data = ref(null)
const busy = ref(false)
const error = ref('')
const selected = ref(null)
const enterpriseSelected = ref(false)
const oldBalanceConsent = ref(false)
const requestKey = ref(null)
const orderType = ref('')
const orderStatus = ref('')
const from = ref('')
const through = ref('')
const pending = computed(() => data.value?.orders.find(order => order.status === 'PENDING'))
const active = computed(() => data.value?.enterprise)
const upgradeToSettle = computed(() => data.value?.orders.find(order =>
  order.kind === 'ENTERPRISE_OPEN' && order.status === 'PAID'
  && (data.value.lots.some(lot => lot.upgradeLocked) || data.value.refunds.some(refund =>
    refund.openingOrderId === order.id && refund.status === 'PENDING')),
))
const hasRefund = computed(() => upgradeToSettle.value && data.value.refunds.some(refund =>
  refund.openingOrderId === upgradeToSettle.value.id,
))
const hasOldBalance = computed(() => Number(data.value?.available) > 0)
const enterpriseOffer = computed(() => data.value?.offers?.find(offer => offer.kind === 'ENTERPRISE_OPEN'))
const enterpriseSection = ref(null)
const tierNames = { FREE: '普通用户', BASIC: '普通会员', PRO: '高级会员', FLAGSHIP: '旗舰会员' }
const kinds = { RECHARGE: '充值', ENTERPRISE_OPEN: '企业会员开通', ENTERPRISE_REFILL: '企业加油包' }
const states = { PENDING: '待支付', PAID: '已到账', CANCELED: '已关闭', REFUNDED: '已结清' }
const origins = { LEGACY: '历史余额', SIGNUP: '注册赠分', GRANT: '后台赠分', PURCHASE: '充值到账' }
const events = { RECHARGE: '充值到账', EXPIRE: '积分到期', UPGRADE_LOCK: '旧积分锁定', UPGRADE_RELEASE: '旧积分恢复', REFUND: '旧积分结清' }
const money = fen => '¥' + formatBalance(Number(fen) / 100)
const date = value => value ? new Date(value).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai' }) : '—'
const orderDate = new Intl.DateTimeFormat('sv-SE', { dateStyle: 'short', timeZone: 'Asia/Shanghai' })
const filteredOrders = computed(() => (data.value?.orders || []).filter(order => {
  if (orderType.value && order.kind !== orderType.value) return false
  if (orderStatus.value && order.status !== orderStatus.value) return false
  if (!from.value && !through.value) return true
  const day = order.createdAt ? orderDate.format(new Date(order.createdAt)) : ''
  return day && (!from.value || day >= from.value) && (!through.value || day <= through.value)
}))
const membershipCards = [
  { title: '普通会员', keys: ['BASIC'], description: '当前档位权益以账户配置为准。' },
  { title: '高级会员', keys: ['PRO', 'FLAGSHIP'], description: '按当前账户权限选择高速或特价模式。' },
  { title: '企业会员', keys: [], description: '企业开通与加油包按下方实际套餐结算。' },
]

async function refresh(account = props.accountId) {
  if (!account) return
  const result = await call('/billing')
  if (account === props.accountId) data.value = result
}

async function perform(action) {
  if (busy.value || !props.accountId) return
  busy.value = true
  error.value = ''
  try {
    await action()
    await refresh()
    emit('updated')
  } catch (failure) {
    error.value = failure.message
  } finally {
    busy.value = false
  }
}

function choose(offer) {
  selected.value = offer
  enterpriseSelected.value = false
  oldBalanceConsent.value = false
  requestKey.value = randomUuid()
}

function createOrder() {
  if (!selected.value) return
  return perform(async () => {
    await call('/billing/orders', { method: 'POST', body: {
      requestKey: requestKey.value, kind: selected.value.kind, amountYuan: selected.value.amountYuan,
      enterpriseSelected: enterpriseSelected.value, oldBalanceConsent: oldBalanceConsent.value,
    } })
    selected.value = null
  })
}

function orderAction(order, action) {
  return perform(() => call('/billing/orders/' + encodeURIComponent(order.id) + '/' + action, { method: 'POST' }))
}

watch(() => props.accountId, account => {
  data.value = null
  selected.value = null
  error.value = ''
  if (account) void refresh(account).catch(failure => {
    if (account === props.accountId) error.value = failure.message
  })
}, { immediate: true })
</script>

<template>
  <section class="membership-plans reference-wrap" aria-labelledby="membership-title">
    <header class="reference-page-heading">
      <h1 id="membership-title">{{ showOrders ? '订单账单' : '会员体系' }}</h1>
      <button v-if="showOrders" type="button" class="secondary-btn" @click="emit('back')">会员体系</button>
      <button v-else type="button" class="secondary-btn" @click="emit('show-orders')">查看订单</button>
    </header>
    <template v-if="showOrders">
      <div class="reference-panel reference-filter">
        <select v-model="orderType" aria-label="订单类型"><option value="">全部类型</option><option v-for="(label, key) in kinds" :key="key" :value="key">{{ label }}</option></select>
        <select v-model="orderStatus" aria-label="订单状态"><option value="">全部状态</option><option v-for="(label, key) in states" :key="key" :value="key">{{ label }}</option></select>
        <label>开始日期 <input v-model="from" type="date"></label>
        <label>结束日期 <input v-model="through" type="date" :min="from || undefined"></label>
        <button type="button" class="secondary-btn" disabled>导出账单 · 未开放</button>
      </div>
      <div class="reference-table-shell">
        <table class="reference-table">
          <thead><tr><th scope="col">订单号</th><th scope="col">类型</th><th scope="col">金额</th><th scope="col">状态</th><th scope="col">下单时间</th></tr></thead>
          <tbody>
            <tr v-for="order in filteredOrders" :key="order.id"><td>{{ order.id }}</td><td>{{ kinds[order.kind] || order.kind }}</td><td>{{ money(order.amountFen) }}</td><td>{{ states[order.status] || order.status }}</td><td>{{ date(order.createdAt) }}</td></tr>
            <tr v-if="!filteredOrders.length"><td colspan="5" class="reference-table-empty">{{ error || (data ? '暂无匹配订单。' : '正在读取订单…') }}</td></tr>
          </tbody>
        </table>
      </div>
      <div v-if="data?.events?.length" class="billing-panel">
        <h2>余额变动</h2>
        <ul><li v-for="(event, index) in data.events" :key="index">{{ events[event.kind] || event.kind }} · {{ formatBalance(event.points) }} · {{ date(event.occurredAt) }}</li></ul>
      </div>
    </template>
    <template v-else>
    <div class="billing-panel plan-heading">
      <p>当前身份 <strong>{{ active ? '企业会员' : tierNames[data?.plan || tier] }}</strong>
        <span v-if="active"> · {{ date(active.endsAt) }} 到期 · 视频生成按原价 0.625 倍扣分</span></p>
    </div>
    <div class="reference-membership-grid">
      <article v-for="card in membershipCards" :key="card.title" class="billing-panel">
        <h2>{{ card.title }}</h2><p>{{ card.description }}</p>
        <span v-if="active ? !card.keys.length : card.keys.includes(data?.plan || tier)" class="availability-label">当前会员</span>
        <span v-else-if="card.keys.length" class="availability-label">在线开通 · 未开放</span>
        <button v-else-if="enterpriseOffer && !pending" type="button" class="text-btn" @click="enterpriseSection?.scrollIntoView()">查看企业方案</button>
        <span v-else class="availability-label">当前暂无可选套餐</span>
      </article>
    </div>
    <p v-if="error" class="form-error" role="alert">{{ error }} <button class="secondary-btn" type="button" @click="perform(() => Promise.resolve())">刷新</button></p>
    <div v-if="!accountId" class="billing-panel">
      <p>1 元兑换 10 积分。积分按笔入账，有效期一年。</p>
      <button class="primary-btn" type="button" @click="emit('login')">登录查看充值与会员</button>
    </div>
    <p v-else-if="!data && !error" role="status">正在载入积分与订单…</p>
    <template v-if="data">
      <div class="billing-panel">
        <h2>积分账户</h2>
        <div class="billing-totals">
          <span>可用 <strong>{{ formatBalance(data.available) }}</strong></span>
          <span>任务冻结 <strong>{{ formatBalance(Number(data.held) - Number(data.upgradeLocked)) }}</strong></span>
          <span>升级锁定 <strong>{{ formatBalance(data.upgradeLocked) }}</strong></span>
        </div>
        <p v-if="data.sandbox" role="status">沙箱支付环境。付款和退款均为模拟操作。</p>
        <p v-else>当前部署暂未开放支付。</p>
      </div>

      <div v-if="pending" class="billing-panel">
        <h2>待支付订单</h2>
        <p>{{ kinds[pending.kind] }} · {{ money(pending.amountFen) }} · {{ date(pending.expiresAt) }} 前支付</p>
        <div class="billing-actions">
          <button class="primary-btn" type="button" :disabled="busy || !data.sandbox" @click="orderAction(pending, 'sandbox-pay')">确认沙箱付款</button>
          <button class="secondary-btn" type="button" :disabled="busy || !data.sandbox" @click="orderAction(pending, 'cancel')">取消订单</button>
        </div>
      </div>

      <div v-else class="billing-panel">
        <h2>{{ active ? '企业加油包' : '积分充值' }}</h2>
        <div class="billing-offers">
          <button v-for="offer in data.offers.filter(entry => entry.kind !== 'ENTERPRISE_OPEN')"
            :key="offer.kind + offer.amountYuan" class="secondary-btn" type="button" :disabled="busy || !data.sandbox"
            @click="choose(offer)">
            <strong>{{ money(offer.amountYuan * 100) }}</strong>
            <span>{{ formatBalance(offer.basePoints) }} 积分<span v-if="Number(offer.giftPoints)"> + 赠 {{ formatBalance(offer.giftPoints) }}</span></span>
          </button>
        </div>
        <div v-if="enterpriseOffer" ref="enterpriseSection" class="enterprise-offer">
          <h3>企业会员开通</h3>
          <p>一次充值 ¥5,000.00，发放 50,000 积分，附赠企业权益。普通充值不触发开通。</p>
          <button class="secondary-btn" type="button" :disabled="busy || !data.sandbox" @click="choose(enterpriseOffer)">选择企业会员</button>
        </div>
        <div v-if="selected" class="checkout-confirm">
          <h3>确认{{ kinds[selected.kind] }} · {{ money(selected.amountYuan * 100) }}</h3>
          <p>到账 {{ formatBalance(Number(selected.basePoints) + Number(selected.giftPoints)) }} 积分，有效期一年。</p>
          <template v-if="selected.kind === 'ENTERPRISE_OPEN'">
            <label><input v-model="enterpriseSelected" type="checkbox"> 我确认开通企业会员并一次充值 5000 元</label>
            <label v-if="hasOldBalance"><input v-model="oldBalanceConsent" type="checkbox">
              我同意锁定旧积分。开通后可申请按原充值折算退款，当前预计 {{ money(data.estimatedRefundFen) }}，纯赠及无实付凭证的旧分结清时核销
            </label>
          </template>
          <div class="billing-actions">
            <button class="primary-btn" type="button" :disabled="busy || (selected.kind === 'ENTERPRISE_OPEN' &&
              (!enterpriseSelected || (hasOldBalance && !oldBalanceConsent)))" @click="createOrder">创建订单</button>
            <button class="secondary-btn" type="button" :disabled="busy" @click="selected = null">返回选档</button>
          </div>
        </div>
      </div>

      <div v-if="upgradeToSettle" class="billing-panel">
        <h2>旧积分结清</h2>
        <p>企业订单已付款。旧积分当前锁定 {{ formatBalance(data.upgradeLocked) }}。</p>
        <ul v-if="hasRefund">
          <li v-for="refund in data.refunds.filter(item => item.openingOrderId === upgradeToSettle.id)" :key="refund.id">
            {{ formatBalance(refund.points) }} 积分 · {{ money(refund.amountFen) }} · {{ states[refund.status] === '待支付' ? '待退款' : states[refund.status] }}
          </li>
        </ul>
        <button v-if="!hasRefund" class="primary-btn" type="button" :disabled="busy || !data.sandbox" @click="orderAction(upgradeToSettle, 'refund')">申请旧积分退款</button>
        <button v-else class="primary-btn" type="button" :disabled="busy || !data.sandbox" @click="orderAction(upgradeToSettle, 'sandbox-refund')">确认沙箱退款</button>
      </div>

      <div class="billing-panel">
        <h2>积分有效期</h2>
        <p v-if="!data.lots.length">暂无有效积分批次。</p>
        <ul v-else>
          <li v-for="(lot, index) in data.lots" :key="index">{{ origins[lot.origin] }} ·
            {{ formatBalance(lot.available) }} 积分{{ lot.upgradeLocked ? '（升级锁定）' : '' }} · {{ date(lot.expiresAt) }} 到期
          </li>
        </ul>
      </div>
    </template>
    </template>
  </section>
</template>

<style scoped>
.membership-plans { padding-bottom: 44px; }
.plan-heading { margin-bottom: 20px; }
.plan-heading h1 { margin: 20px 0 8px; font-size: clamp(27px, 4vw, 42px); }
.plan-heading p, .billing-panel p { color: var(--hint); }
.billing-panel { padding: clamp(15px, 2vw, 24px); margin: 14px 0; border: 1px solid var(--theme-line); border-radius: 14px; background: var(--theme-surface); }
.billing-panel h2 { margin: 0 0 12px; font-size: 20px; }
.billing-panel h3 { margin: 12px 0 6px; }
.billing-totals, .billing-actions { display: flex; flex-wrap: wrap; gap: 12px; }
.billing-offers { display: grid; grid-template-columns: repeat(auto-fit, minmax(135px, 1fr)); gap: 9px; }
.billing-offers button { display: grid; gap: 4px; text-align: left; }
.enterprise-offer, .checkout-confirm { margin-top: 18px; border-top: 1px solid var(--theme-line); padding-top: 10px; }
.checkout-confirm label { display: block; margin: 8px 0; }
.billing-panel li + li { margin-top: 5px; }
.reference-membership-grid { display: grid; grid-template-columns: repeat(3,minmax(0,1fr)); gap: 14px; }
.reference-membership-grid .billing-panel { margin: 0; }
@media (max-width: 670px) { .reference-membership-grid { grid-template-columns: 1fr; } }
</style>
