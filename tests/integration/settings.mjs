import assert from 'node:assert/strict'
import { randomBytes, randomUUID } from 'node:crypto'

const defaults = {
  imageRatio: null, imageQuality: null, videoRatio: null, videoQuality: null,
  autoSave: true, autoCleanup: true, completionSound: false, completionNotification: true,
  queueNotification: false, activityAnnouncement: false, marketingSms: false,
}

export async function verifySettingsAndDevices({ newClient, email, password, other }) {
  const user = newClient()
  const device = newClient()
  const spare = newClient()
  const login = (client, enteredPassword = password, browser = 'Mozilla/5.0') => client('/auth/login', {
    method: 'POST', body: { email, password: enteredPassword }, headers: { 'User-Agent': browser },
  })
  const patch = (body, status = 200) => user('/settings', { method: 'PATCH', body, status })
  const revoke = (id, status = 200) => user('/auth/devices/' + id, { method: 'DELETE', status })

  await user('/settings', { status: 401 })
  await user('/auth/devices', { status: 401 })
  await login(user, password, 'Mozilla/5.0 (Windows NT 10.0) Chrome/140.0 Safari/537.36')
  const initial = await user('/settings', { raw: true, status: 200 })
  assert.match(initial.headers.get('cache-control') || '', /no-store/i)
  assert.deepEqual(initial.value, defaults)
  for (const invalid of [{}, { imageQuality: '8K' }, { imageRatio: 'adaptive' }, { videoRatio: '9:21' }, { videoRatio: [] }, { autoSave: null },
    { queueNotification: 'true' }, { activityAnnouncement: 'true' }, { marketingSms: true }, { accountId: 'other' }]) {
    await patch(invalid, 400)
  }
  await Promise.all([
    patch({ imageRatio: '9:21', imageQuality: '4K', completionSound: true }),
    patch({ videoRatio: 'adaptive', videoQuality: '720P', autoCleanup: false, queueNotification: true, activityAnnouncement: true }),
  ])
  const expected = { ...defaults, imageRatio: '9:21', imageQuality: '4K', videoRatio: 'adaptive',
    videoQuality: '720P', autoCleanup: false, completionSound: true, queueNotification: true, activityAnnouncement: true }
  assert.deepEqual(await user('/settings'), expected)
  assert.deepEqual(await other('/settings'), defaults)

  await login(device, password, 'Mozilla/5.0 (X11; Linux x86_64) Gecko/20100101 Firefox/140.0')
  assert.deepEqual(await device('/settings'), expected)
  assert.deepEqual(await patch({ imageQuality: null, autoCleanup: true }), { ...expected, imageQuality: null, autoCleanup: true })
  const readDevices = await user('/auth/devices', { raw: true, status: 200 })
  assert.match(readDevices.headers.get('cache-control') || '', /no-store/i)
  assert.equal(readDevices.value.devices.length, 2)
  const current = readDevices.value.devices.find(item => item.current)
  const second = readDevices.value.devices.find(item => !item.current)
  assert.match(current.label, /Chrome/)
  assert.match(second.label, /Firefox/)
  assert.ok(Number.isFinite(Date.parse(current.signedInAt)))
  assert.ok(!JSON.stringify(readDevices.value).includes(user.cookie().split('=')[1]))
  const foreignId = (await other('/auth/devices')).devices.find(item => item.current).id
  await revoke(foreignId, 404)
  await revoke(current.id, 400)
  await revoke(second.id)
  await device('/me', { status: 401 })
  assert.equal((await user('/auth/devices')).devices.length, 1)

  await login(device)
  await login(spare)
  await user('/auth/devices/revoke-others', { method: 'POST', status: 200 })
  await device('/me', { status: 401 })
  await spare('/me', { status: 401 })
  await login(device)
  const replacement = randomBytes(23).toString('base64url') + '!aA7'
  const change = (currentPassword, newPassword, options = {}) => user('/auth/password',
    { method: 'PUT', body: { currentPassword, newPassword }, ...options })
  const rejected = await change('NotTheFixturePassword!', replacement, { raw: true })
  assert.ok(rejected.status >= 400 && rejected.status < 500)
  await change(password, replacement, { status: 403, headers: { Origin: 'https://untrusted.example.test' } })
  await device('/me', { status: 200 })
  const oldCookie = user.cookie()
  await change(password, replacement, { status: 200 })
  assert.notEqual(user.cookie(), oldCookie)
  await newClient()('/me', { headers: { Cookie: oldCookie }, status: 401 })
  await device('/me', { status: 401 })
  assert.equal((await user('/auth/devices')).devices.find(item => item.current).id, current.id)
  await spare('/auth/login', { method: 'POST', body: { email, password }, status: 401 })
  await login(spare, replacement)
  assert.equal((await spare('/settings')).videoQuality, '720P')
  return user
}

export async function verifyWorkStorage({ user, other, setPlan, quote, submit, complete, expire, clean }) {
  const patch = body => user('/settings', { method: 'PATCH', body })
  const get = id => user('/generation/tasks/' + id)
  const media = (client, id, options) => client('/generation/tasks/' + id + '/media/0', options)
  const remove = (client, id, status = 200) => client('/generation/tasks/' + id + '/media', { method: 'DELETE', status })
  const storage = () => user('/generation/storage')
  const savedIds = async () => (await user('/generation/tasks?storage=saved')).map(task => task.id).sort()
  const queue = async (expectedTemporaryReason) => {
    const quoted = await quote(user)
    if (expectedTemporaryReason) {
      assert.equal(quoted.storageState, 'TEMPORARY')
      assert.equal(quoted.storageReason, expectedTemporaryReason)
    }
    const response = await submit(quoted, randomUUID(), user)
    assert.equal(response.status, 202)
    return response.value.id
  }
  const lifespan = (task, days) => {
    const elapsed = Date.parse(task.mediaExpiresAt) - Date.parse(task.completedAt)
    assert.ok(Math.abs(elapsed - days * 24 * 60 * 60 * 1000) < 2_000)
  }

  for (const [tier, limit, retentionDays] of [['BASIC', 7, 30], ['PRO', 30, 30], ['FLAGSHIP', 60, 90], ['FREE', 2, 7]]) {
    await setPlan(tier, tier === 'FREE' ? 410 : undefined)
    assert.deepEqual(await storage(), { limit, used: 0, retentionDays })
  }
  await patch({ autoCleanup: false })
  const manual = await queue()
  await complete(manual)
  assert.equal((await get(manual)).storageState, 'SAVED')
  assert.equal((await get(manual)).mediaExpiresAt, null)
  assert.equal((await storage()).used, 1)

  await patch({ autoSave: false, autoCleanup: true })
  const autosaveOff = await queue('AUTO_SAVE_DISABLED')
  await patch({ autoSave: true })
  await complete(autosaveOff)
  const temporary = await get(autosaveOff)
  assert.equal(temporary.storageState, 'TEMPORARY')
  lifespan(temporary, 1)
  assert.equal((await storage()).used, 1)
  await media(user, autosaveOff, { status: 200, raw: true })

  const limited = await queue()
  await complete(limited)
  const overflow = await queue('CAPACITY_FULL')
  await complete(overflow)
  const limitedWork = await get(limited)
  assert.equal(limitedWork.storageState, 'SAVED')
  lifespan(limitedWork, 7)
  const overflowWork = await get(overflow)
  assert.equal(overflowWork.storageState, 'TEMPORARY')
  lifespan(overflowWork, 1)
  await media(user, overflow, { status: 200, raw: true })
  await media(other, overflow, { status: 404 })
  assert.equal((await storage()).used, 2)
  assert.deepEqual(await savedIds(), [manual, limited].sort())
  const fullQuote = await quote(user)
  assert.equal(fullQuote.storageState, 'TEMPORARY')
  assert.equal(fullQuote.storageReason, 'CAPACITY_FULL')

  await remove(other, manual, 404)
  const walletBefore = await user('/wallet')
  await remove(user, manual)
  await media(user, manual, { status: 404 })
  const removed = await get(manual)
  assert.equal(removed.storageState, 'DELETED')
  assert.equal(removed.status, 'SUCCEEDED')
  assert.deepEqual(removed.resultUrls, [])
  assert.equal((await storage()).used, 1)
  expire(limited)
  await media(user, limited, { status: 404 })
  assert.equal((await get(limited)).storageState, 'EXPIRED')
  assert.equal((await storage()).used, 0)
  assert.deepEqual(await savedIds(), [])
  await clean([manual, limited], [autosaveOff, overflow])
  assert.deepEqual(await user('/wallet'), walletBefore)
}
