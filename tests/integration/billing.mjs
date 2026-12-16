import assert from 'node:assert/strict'
import { createHmac, randomUUID } from 'node:crypto'

export async function verifyBilling({ buyer, other, anonymous, secret }) {
  const billing = '/billing'
  const send = (path, body, status) => buyer(billing + path, { method: 'POST', body, status })
  const create = (kind, amountYuan, extra, status) => send('/orders', {
    requestKey: randomUUID(), kind, amountYuan, ...extra,
  }, status)
  const current = () => buyer(billing)
  const orderAction = (order, action, status) => send('/orders/' + order.id + '/' + action, undefined, status)
  const callback = (order, amountFen, paymentRef, status, valid = true) => {
    const message = [order.id, amountFen, paymentRef].join('\n')
    const signature = createHmac('sha256', secret).update(message).digest('hex')
    return anonymous(billing + '/sandbox/callback', { method: 'POST', status, body: {
      orderId: order.id, amountFen, paymentRef,
    }, headers: { 'X-Studio-Sandbox-Signature': valid ? signature : '0'.repeat(64) } })
  }

  const initial = await current()
  assert.equal(initial.sandbox, true)
  assert.equal(initial.available, 0)
  assert.deepEqual(initial.offers.filter(item => item.kind === 'RECHARGE').map(item => item.amountYuan), [10, 50, 100, 500, 1000])
  await create('RECHARGE', 5000, {}, 400)
  const recharge = await create('RECHARGE', 100)
  assert.equal(recharge.basePoints, 1000)
  assert.equal(recharge.giftPoints, 200)
  await other(billing + '/orders/' + recharge.id + '/sandbox-pay', { method: 'POST', status: 404 })
  const event = 'signed:' + recharge.id
  await callback(recharge, 10000, event, 403, false)
  await callback(recharge, 9999, event, 400)
  assert.equal((await current()).available, 0)
  await callback(recharge, 10000, event, 200)
  await callback(recharge, 10000, event, 200)
  assert.equal((await current()).available, 1200)
  assert.equal((await current()).estimatedRefundFen, 10000)
  await create('ENTERPRISE_OPEN', 5000, {}, 400)
  await create('ENTERPRISE_OPEN', 5000, { enterpriseSelected: true }, 409)

  const first = await create('ENTERPRISE_OPEN', 5000, { enterpriseSelected: true, oldBalanceConsent: true })
  assert.equal((await current()).available, 0)
  assert.equal((await current()).upgradeLocked, 1200)
  await orderAction(first, 'refund', 409)
  await orderAction(first, 'cancel', 200)
  assert.equal((await current()).available, 1200)

  const opening = await create('ENTERPRISE_OPEN', 5000, { enterpriseSelected: true, oldBalanceConsent: true })
  await orderAction(opening, 'sandbox-pay', 200)
  await orderAction(opening, 'sandbox-pay', 200)
  const enterprise = await current()
  assert.equal(enterprise.enterprise.oldBalanceSettled, false)
  assert.equal(enterprise.available, 50000)
  assert.equal(enterprise.upgradeLocked, 1200)
  assert.equal((await buyer('/me')).plan, 'FLAGSHIP')
  await orderAction(opening, 'sandbox-refund', 409)
  const refunds = await orderAction(opening, 'refund', 200)
  assert.equal(refunds.length, 1)
  assert.equal(refunds[0].amountFen, 10000)
  assert.equal(refunds[0].status, 'PENDING')
  await orderAction(opening, 'sandbox-refund', 200)
  await orderAction(opening, 'sandbox-refund', 200)
  assert.equal((await current()).enterprise.oldBalanceSettled, true)
  assert.equal((await current()).upgradeLocked, 0)
  assert.equal((await current()).available, 50000)

  await create('RECHARGE', 100, {}, 400)
  const refill = await create('ENTERPRISE_REFILL', 500)
  assert.equal(refill.giftPoints, 0)
  await orderAction(refill, 'sandbox-pay', 200)
  assert.equal((await current()).available, 55000)
  assert.equal((await current()).lots.filter(lot => lot.origin === 'PURCHASE').length, 2)
}

export async function verifyEnterpriseVideoQuote({ buyer, other, admin, publisher }) {
  const post = (body, status, headers) => ({ method: 'POST', body, status, headers })
  const reason = 'Offline enterprise quote fixture'
  const provider = await admin('/ai/providers', post({ name: 'Billing MiniMax fixture',
    apiMode: 'MINIMAX', baseUrl: 'https://api.minimax.cn', enabled: true, reason }))
  await admin('/ai/providers/' + provider.id + '/credential', post({
    version: provider.version, apiKey: 'fixture-billing-only-key', reason,
  }))
  const base = { name: 'Enterprise Video Quote', type: 'VIDEO', mode: 'ECONOMY',
    tier: 'BASIC', providerModel: 'MiniMax-Hailuo-2.3', providerConnectionId: provider.id, reason }
  const pair = { quality: '768P', duration: 10, supported: true, enabled: true, points: 100 }
  const modelPath = '/model-revisions'
  const unsupported = await admin(modelPath, post({ ...base, videoSpecs: [{ ...pair, quality: '720P' }] }, 400))
  assert.equal(unsupported.code, 'MODEL_SPEC_NOT_SUPPORTED')
  const revision = await admin(modelPath, post({ ...base, videoSpecs: [pair],
    videoDefaults: { quality: pair.quality, duration: pair.duration } }))
  await publisher(modelPath + '/' + revision.id + '/publish', post({ reason }))
  const models = client => client('/generation/models?type=VIDEO&mode=ECONOMY')
  const [model] = await models(buyer)
  assert.deepEqual(model.specs.combinations, [{ quality: '768P', duration: 10 }])
  assert.deepEqual(await models(other), [])
  const rule = { name: 'Free basic fixture', subjectType: 'GROUP', subject: 'FREE', tier: 'BASIC', reason }
  await admin('/model-access-policies', post({ ...rule, effect: 'ALLOW' }))
  assert.equal((await models(other))[0].id, model.id)
  const quote = (client, duration, status) => client('/generation/quotes', post({
    type: 'VIDEO', mode: 'ECONOMY', modelId: model.id, prompt: 'Offline price check',
    params: { ratio: '16:9', quality: '768P', duration, quantity: 1 },
  }, status))
  assert.equal((await quote(other, 10, 200)).points, 100)
  const rejected = await quote(buyer, 6, 400)
  assert.equal(rejected.code, 'MODEL_SPEC_NOT_SUPPORTED')
  assert.match(rejected.message, /768P.*10/)
  const discounted = await quote(buyer, 10, 200)
  assert.equal(discounted.listPoints, 100)
  assert.equal(discounted.points, 62.5)
  const submitted = await buyer('/generation/tasks', post({ quoteId: discounted.quoteId }, 202,
    { 'Idempotency-Key': randomUUID() }))
  const reserved = await buyer('/wallet')
  assert.equal(reserved.held, '62.5')
  assert.equal(reserved.available, '54937.5')
  await buyer('/generation/tasks/' + submitted.id + '/cancel', post({}, 200))
  assert.equal((await buyer('/wallet')).available, '55000')
  await admin('/model-access-policies', post({ ...rule, effect: 'DENY' }))
  assert.deepEqual(await models(other), [])
  assert.equal((await models(buyer))[0].id, model.id)
  const reconciled = await admin('/billing')
  assert.equal(reconciled.totals.paidFen, 560000)
  assert.equal(reconciled.totals.refundedFen, 10000)
  assert.equal(reconciled.totals.pendingRefunds, 0)
  await publisher('/billing', { status: 403 })
}

