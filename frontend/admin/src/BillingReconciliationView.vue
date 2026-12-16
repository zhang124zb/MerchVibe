<script setup>
import { onMounted, ref } from 'vue'
import { api } from './api.js'
import { formatBalance } from './balance.js'

const emit = defineEmits(['unauthorized'])
const data = ref(null)
const page = ref(0)
const busy = ref(false)
const error = ref('')
const labels = { RECHARGE: '积分充值', ENTERPRISE_OPEN: '企业开通', ENTERPRISE_REFILL: '企业加油包',
  PAID: '已到账', PENDING: '待处理', CANCELED: '已关闭', REFUNDED: '已结清' }
const money = fen => '¥' + formatBalance(Number(fen) / 100)
const date = value => new Date(value).toLocaleString('zh-CN')

async function load(target = page.value) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    data.value = await api('/billing?page=' + target)
    page.value = target
  } catch (failure) {
    error.value = failure.message
    if (failure.status === 401 || failure.status === 403) emit('unauthorized')
  } finally {
    busy.value = false
  }
}
onMounted(() => load())
</script>

<template>
  <section class="panel list-panel">
    <header class="panel-heading"><div><h2>支付与退款对账</h2><p>当前记录来自沙箱支付。</p></div>
      <button class="button secondary" type="button" :disabled="busy" @click="load()">刷新</button></header>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="data">
      <p>累计模拟收款 {{ money(data.totals.paidFen) }} · 已退 {{ money(data.totals.refundedFen) }}
        · {{ data.totals.pendingRefunds }} 笔待退款 · {{ data.totals.pendingUpgrades }} 个待结清升级</p>
      <h3>业务订单</h3>
      <div class="table-scroll"><table>
        <thead><tr><th>类型</th><th>订单状态</th><th>金额</th><th>升级结清</th><th>创建时间</th></tr></thead>
        <tbody><tr v-for="order in data.orders" :key="order.id">
          <td>{{ labels[order.kind] }}</td><td>{{ labels[order.status] }}</td><td>{{ money(order.amountFen) }}</td>
          <td>{{ order.oldBalanceSettled == null ? '—' : (order.oldBalanceSettled ? '已结清' : '待结清') }}</td>
          <td>{{ date(order.createdAt) }}</td></tr></tbody>
      </table></div>
      <h3>退款记录</h3>
      <div class="table-scroll"><table>
        <thead><tr><th>状态</th><th>金额</th><th>创建时间</th></tr></thead>
        <tbody><tr v-for="refund in data.refunds" :key="refund.id">
          <td>{{ labels[refund.status] }}</td><td>{{ money(refund.amountFen) }}</td><td>{{ date(refund.createdAt) }}</td>
        </tr></tbody>
      </table></div>
      <button class="button secondary" type="button" :disabled="busy || page === 0" @click="load(page - 1)">上一页</button>
      <button class="button secondary" type="button" :disabled="busy || (data.orders.length < 50 && data.refunds.length < 50)" @click="load(page + 1)">下一页</button>
    </template>
  </section>
</template>

