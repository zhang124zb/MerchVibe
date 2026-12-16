import assert from 'node:assert/strict'
import { randomBytes, randomUUID } from 'node:crypto'

const accounts = '/user-accounts'
const post = (body, status, key) => ({ method: 'POST', body, status, headers: key ? { 'Idempotency-Key': key } : undefined })

async function credentialResponse(admin, path, request, status) {
  // Avoid including a credential response body in failed assertion diagnostics.
  const result = await admin(path, { ...request, raw: true })
  assert.equal(result.status, status, 'Account credential issuance status')
  assert.match(result.headers.get('cache-control') || '', /no-store/i)
  const receipt = result.value
  assert.ok(typeof receipt.temporaryPassword === 'string' && receipt.temporaryPassword.length >= 24)
  const validity = Date.parse(receipt.temporaryPasswordExpiresAt) - Date.now()
  assert.ok(validity > 23 * 60 * 60_000 && validity < 25 * 60 * 60_000)
  return receipt
}

export async function verifyUserAccounts({ admin, publisher, newClient, expire }) {
  const firstBrowser = newClient()
  const secondBrowser = newClient()
  const thirdBrowser = newClient()
  const login = (browser, password, status) => browser('/auth/login', post({ email, password }, status))
  const email = `managed-${randomUUID()}@example.test`
  const name = 'Internal account fixture'
  const reason = 'Internal account lifecycle test'

  await publisher(accounts, { status: 403 })
  await publisher(accounts, post({ email, name, reason }, 403))
  await admin(accounts, post({ email, name, reason: '' }, 400))
  const receipt = await credentialResponse(admin, accounts, post({ email: email.toUpperCase(), name, reason }), 201)
  const { account, temporaryPassword } = receipt
  assert.equal(account.email, email)
  assert.equal(account.plan, 'FREE')
  assert.equal(account.available, '0')
  assert.equal(account.enabled, true)
  assert.equal(account.mustChangePassword, true)
  assert.match(account.id, /^[A-Za-z0-9_-]+$/)
  const target = accounts + '/' + encodeURIComponent(account.id)
  const duplicate = await admin(accounts, { ...post({ email, name, reason }), raw: true })
  assert.equal(duplicate.status, 409, 'Canonical account emails must be unique')
  await publisher(target + '/status', post({ enabled: false, reason }, 403))
  await publisher(target + '/reset-password', post({ reason }, 403))
  await admin(target + '/status', post({ enabled: false, reason: '' }, 400))

  const exact = await admin(accounts + '?status=ACTIVE&plan=FREE&q=' + encodeURIComponent(email))
  assert.equal(exact.items.length, 1)
  assert.equal(exact.items[0].email, email)
  assert.ok(!Object.keys(exact.items[0]).some(key => /password|token|hash/i.test(key) && key !== 'mustChangePassword'))
  const page = await admin(accounts + '?limit=1')
  assert.equal(page.items.length, 1)
  assert.ok(page.nextCursor)
  const older = await admin(accounts + '?limit=1&before=' + encodeURIComponent(page.nextCursor))
  assert.equal(older.items.length, 1)
  assert.notEqual(older.items[0].email, page.items[0].email)
  await admin(accounts + '?before=not-a-cursor', { status: 400 })

  assert.equal((await login(firstBrowser, temporaryPassword)).mustChangePassword, true)
  assert.equal((await login(secondBrowser, temporaryPassword)).mustChangePassword, true)
  const limited = await firstBrowser('/me')
  assert.equal(limited.mustChangePassword, true)
  assert.equal(limited.credits, 0)
  for (const endpoint of ['/wallet', '/generation/tasks', '/notifications', '/auth/devices', '/settings']) {
    assert.equal((await firstBrowser(endpoint, { status: 403 })).code, 'PASSWORD_CHANGE_REQUIRED')
  }
  assert.equal((await firstBrowser('/auth/devices/revoke-others', post({}, 403))).code, 'PASSWORD_CHANGE_REQUIRED')
  const chosen = randomBytes(18).toString('base64url')
  await firstBrowser('/auth/password', { method: 'PUT', body: { currentPassword: temporaryPassword, newPassword: chosen }, status: 200 })
  assert.equal((await firstBrowser('/me')).mustChangePassword, false)
  assert.equal((await firstBrowser('/wallet')).available, '0')
  await secondBrowser('/me', { status: 401 })
  await login(secondBrowser, temporaryPassword, 401)
  await login(secondBrowser, chosen, 200)
  await admin('/wallet-adjustments', post({ email, credits: 9, plan: 'PRO', reason }, 200, randomUUID()))
  assert.equal((await admin(accounts + '?plan=PRO&q=' + encodeURIComponent(email))).items[0].available, '9')

  assert.equal((await admin(target + '/status', post({ enabled: false, reason }))).account.enabled, false)
  await admin(target + '/status', post({ enabled: false, reason }))
  await firstBrowser('/me', { status: 401 })
  await secondBrowser('/me', { status: 401 })
  await login(thirdBrowser, chosen, 401)
  const disabled = await admin(accounts + '?status=DISABLED&plan=PRO&q=' + encodeURIComponent(email))
  assert.equal(disabled.items.length, 1)
  assert.equal(disabled.items[0].available, '9')
  assert.equal((await admin(target + '/status', post({ enabled: true, reason }))).account.enabled, true)
  await firstBrowser('/me', { status: 401 })
  await login(firstBrowser, chosen, 200)
  const reset = await credentialResponse(admin, target + '/reset-password', post({ reason }), 200)
  assert.ok(reset.temporaryPassword !== temporaryPassword)
  await firstBrowser('/me', { status: 401 })
  await login(secondBrowser, chosen, 401)
  assert.equal((await login(thirdBrowser, reset.temporaryPassword)).mustChangePassword, true)
  const resetSession = await thirdBrowser('/me')
  assert.equal(resetSession.credits, 0, 'Limited sessions must not expose even existing points')
  expire(resetSession.id)
  await thirdBrowser('/me', { status: 401 })
  await login(thirdBrowser, reset.temporaryPassword, 401)

  const audits = (await admin('/audit-logs')).filter(entry => entry.reason === reason)
  for (const code of ['USER_ACCOUNT_CREATED', 'USER_ACCOUNT_DISABLED', 'USER_ACCOUNT_ENABLED', 'USER_PASSWORD_RESET']) {
    assert.equal(audits.filter(entry => entry.action === code).length, 1)
  }
  const auditOutput = JSON.stringify(audits)
  assert.ok(![temporaryPassword, chosen, reset.temporaryPassword].some(secret => auditOutput.includes(secret)),
    'Credential must not appear in account audit')
}
