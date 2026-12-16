import assert from 'node:assert/strict'
import { randomBytes, randomUUID } from 'node:crypto'

const accounts = '/support-accounts'
const post = (body, status) => ({ method: 'POST', body, status })

export async function verifySupportAccounts({ admin, publisher, support, guest, newClient, newLocalClient, expire }) {
  const email = `support-${randomUUID()}@example.test`
  const name = '客服账号测试'
  const reason = 'Provision restricted customer support'
  const input = { email, name, reason }
  await guest(accounts, { status: 401 })
  for (const denied of [publisher, support]) {
    await denied(accounts, { status: 403 })
    await denied(accounts, post(input, 403))
  }
  await admin(accounts, post({ ...input, role: 'ADMIN' }, 400))
  await admin(accounts, post({ ...input, reason: '' }, 400))

  const response = await admin(accounts, { ...post({ ...input, email: email.toUpperCase() }), raw: true })
  assert.equal(response.status, 201)
  assert.match(response.headers.get('cache-control') || '', /no-store/i)
  const { account, temporaryPassword, temporaryPasswordExpiresAt } = response.value
  assert.ok(typeof temporaryPassword === 'string' && temporaryPassword.length >= 24)
  assert.ok(Date.parse(temporaryPasswordExpiresAt) > Date.now() + 23 * 60 * 60_000)
  assert.equal(account.email, email)
  assert.equal(account.name, name)
  assert.equal(account.enabled, true)
  assert.equal(account.mustChangePassword, true)
  assert.equal(account.temporaryPasswordExpiresAt, temporaryPasswordExpiresAt)
  assert.doesNotMatch(account.id, /^[0-9a-f-]{36}$/)
  assert.equal((await admin(accounts, post(input, 409))).code, 'SUPPORT_ACCOUNT_EXISTS')
  const found = await admin(accounts + '?q=' + encodeURIComponent(email))
  assert.equal(found.items.length, 1)
  assert.equal(found.items[0].email, email)
  assert.ok(!JSON.stringify(found).includes(temporaryPassword))
  assert.ok(!Object.keys(found.items[0]).some(key => /hash|^temporaryPassword$/i.test(key)))
  const page = await admin(accounts + '?limit=1')
  assert.ok(page.nextCursor)
  assert.equal(page.items.length, 1)
  const older = await admin(accounts + '?limit=1&cursor=' + encodeURIComponent(page.nextCursor))
  assert.equal(older.items.length, 1)
  assert.notEqual(older.items[0].email, page.items[0].email)
  await admin(accounts + '?cursor=invalid', { status: 400 })

  const first = newClient(email)
  const second = newClient(email)
  const local = newLocalClient()
  const login = (client, password, status) => client('/auth/login', post({ email, password }, status))
  for (const browser of [first, second]) {
    const signedIn = await login(browser, temporaryPassword)
    assert.equal(signedIn.role, 'SUPPORT')
    assert.equal(signedIn.mustChangePassword, true)
  }
  const localPending = await login(local, temporaryPassword)
  assert.equal(localPending.role, 'SUPPORT')
  assert.equal(localPending.mustChangePassword, true)
  assert.equal((await local('/scheduler/queue', { status: 403 })).code, 'PASSWORD_CHANGE_REQUIRED')
  for (const path of ['/scheduler/queue', '/support/tickets', '/support-accounts', '/ai/providers']) {
    assert.equal((await first(path, { status: 403 })).code, 'PASSWORD_CHANGE_REQUIRED')
  }
  const newPassword = randomBytes(24).toString('base64url')
  const changed = await first('/auth/password/change', { ...post({ currentPassword: temporaryPassword, newPassword }), raw: true })
  assert.equal(changed.status, 200)
  assert.equal(changed.value.changed, true)
  await first('/me', { status: 401 })
  await second('/me', { status: 401 })
  await local('/me', { status: 401 })
  await login(second, temporaryPassword, 401)
  const confirmed = await login(second, newPassword)
  assert.equal(confirmed.role, 'SUPPORT')
  assert.equal(confirmed.mustChangePassword, false)
  assert.equal((await login(local, newPassword)).mustChangePassword, false)
  await local('/scheduler/queue')
  await local('/support-accounts', { status: 403 })
  await second('/scheduler/queue')
  await second('/support/tickets')
  await second(accounts, { status: 403 })
  await second(accounts, post(input, 403))
  await second('/user-accounts', { status: 403 })
  await second('/ai/providers', { status: 403 })
  await second('/audit-logs', { status: 403 })

  const expiredEmail = `expired-${email}`
  const expiring = await admin(accounts, { ...post({ ...input, email: expiredEmail, reason: 'Support expiry test' }), raw: true })
  assert.equal(expiring.status, 201)
  const expired = newClient(expiredEmail)
  await expired('/auth/login', post({ email: expiredEmail, password: expiring.value.temporaryPassword }))
  expire(expiredEmail)
  await expired('/me', { status: 401 })
  await expired('/auth/login', post({ email: expiredEmail, password: expiring.value.temporaryPassword }, 401))
  const audits = (await admin('/audit-logs')).filter(entry => entry.reason === reason)
  assert.equal(audits.filter(entry => entry.action === 'SUPPORT_ACCOUNT_CREATED').length, 1)
  assert.ok(![temporaryPassword, newPassword, expiring.value.temporaryPassword].some(value => JSON.stringify(audits).includes(value)))
}
