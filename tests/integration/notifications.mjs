import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'

const minutesFromNow = minutes => new Date(Date.now() + minutes * 60_000).toISOString()
const post = (body, status = 200, key) => ({
  method: 'POST', body, status, ...(key ? { headers: { 'Idempotency-Key': key } } : {}),
})

export async function verifyNotifications({ user, other, guest, admin, publisher, queued, succeeded, failed, highSpeed, moveWindow }) {
  const feed = (account = user, category, suffix = '') => account('/notifications' + (category ? '?category=' + category + suffix : suffix))
  const unread = (account = user) => account('/notifications/unread')
  const read = (account, id, status = 200) => account('/notifications/' + id + '/read', post(undefined, status))
  const readAll = account => account('/notifications/read-all', post())
  const publish = (body, key = randomUUID(), status = 200) => admin('/announcements', post(body, status, key))
  const withdraw = id => admin('/announcements/' + id + '/withdraw', post())

  await guest('/notifications', { status: 401 })
  await guest('/notifications/unread', { status: 401 })
  await guest('/notifications/read-all', post(undefined, 401))
  await user('/notifications?category=UNKNOWN_CATEGORY', { status: 400 })
  await user('/notifications?limit=0', { status: 400 })
  await user('/notifications?before=bad-cursor', { status: 400 })
  const page = await user('/notifications?limit=1', { raw: true, status: 200 })
  assert.match(page.headers.get('cache-control') || '', /no-store/i)
  assert.equal(page.value.items.length, 1)
  assert.ok(page.value.nextCursor)
  const older = await user('/notifications?limit=1&before=' + encodeURIComponent(page.value.nextCursor))
  assert.notEqual(older.items[0].id, page.value.items[0].id)

  const queuedEvent = (await feed(user, 'QUEUE')).items.filter(message => message.taskId === queued)
  assert.equal(queuedEvent.length, 1, 'Idempotent submission should only create one enqueue event')
  const generation = (await feed(user, 'GENERATION', '&limit=50')).items
  assert.ok(generation.some(message => message.taskId === succeeded))
  assert.ok(generation.some(message => message.taskId === failed))
  assert.ok((await feed(other, 'GENERATION', '&limit=50')).items.some(message => message.taskId === highSpeed))
  assert.ok(!(await feed(other, 'QUEUE', '&limit=50')).items.some(message => message.taskId === highSpeed))
  assert.ok((await feed(user, 'POINTS')).items.some(message =>
    message.title === '余额入账' && /^已到账 \d+\.\d{2}。$/.test(message.body)))
  assert.ok(!(await feed(other, 'QUEUE', '&limit=50')).items.some(message => message.id === queuedEvent[0].id))
  await read(other, queuedEvent[0].id, 404)
  const original = (await unread()).unreadCount
  await read(user, queuedEvent[0].id)
  await read(user, queuedEvent[0].id)
  assert.equal((await unread()).unreadCount, original - 1)
  assert.equal((await feed(user, 'QUEUE')).items.find(message => message.id === queuedEvent[0].id).read, true)

  await publisher('/announcements', { status: 403 })
  await publisher('/announcements', post({ kind: 'ACTIVITY', title: 'Forbidden', body: 'Fixture' }, 403, randomUUID()))
  await publish({ kind: 'MAINTENANCE', title: 'Missing maintenance times', body: 'Fixture' }, randomUUID(), 400)
  await publish({ kind: 'ACTIVITY', title: 'Past cutoff', body: 'Fixture', expiresAt: minutesFromNow(-1) }, randomUUID(), 400)
  const announcement = { kind: 'ACTIVITY', title: 'Synthetic activity message', body: 'Visible to both fixture accounts' }
  const activityKey = randomUUID()
  const [a, duplicate] = await Promise.all([publish(announcement, activityKey), publish(announcement, activityKey)])
  assert.equal(a.status, 'PUBLISHED')
  assert.equal(duplicate.title, a.title)
  assert.equal((await admin('/announcements')).filter(item => item.title === a.title).length, 1)
  await publish({ ...announcement, body: 'Changed payload' }, activityKey, 409)
  const [ownNotice] = (await feed(user, 'ACTIVITY')).items.filter(item => item.title === a.title)
  const [otherNotice] = (await feed(other, 'ACTIVITY')).items.filter(item => item.title === a.title)
  assert.ok(ownNotice && otherNotice)
  assert.equal(otherNotice.id, ownNotice.id)
  assert.equal((await unread()).latestActivity.id, ownNotice.id)
  await publisher('/announcements/' + a.id + '/withdraw', post(undefined, 403))
  await read(user, ownNotice.id)
  assert.equal((await feed(user, 'ACTIVITY')).items.find(item => item.id === ownNotice.id).read, true)
  assert.equal((await feed(other, 'ACTIVITY')).items.find(item => item.id === ownNotice.id).read, false)

  const maintenance = { kind: 'MAINTENANCE', title: 'Scheduled maintenance fixture', body: 'Video maintenance',
    publishAt: minutesFromNow(5), maintenanceStartsAt: minutesFromNow(10), maintenanceEndsAt: minutesFromNow(30),
    expiresAt: minutesFromNow(60), affectedFeatures: '视频生成' }
  const scheduled = await publish(maintenance)
  assert.equal(scheduled.status, 'SCHEDULED')
  assert.ok(!(await feed(user, 'MAINTENANCE')).items.some(item => item.title === scheduled.title))
  const otherUnread = (await unread(other)).unreadCount
  await readAll(user)
  assert.equal((await unread()).unreadCount, 0)
  assert.equal((await unread(other)).unreadCount, otherUnread)
  moveWindow(scheduled.title, 'visible')
  const [maintenanceNotice] = (await feed(user, 'MAINTENANCE')).items.filter(item => item.title === scheduled.title)
  assert.equal(maintenanceNotice.affectedFeatures, maintenance.affectedFeatures)
  assert.equal(Date.parse(maintenanceNotice.maintenanceStartsAt), Date.parse(maintenance.maintenanceStartsAt))
  assert.equal(Date.parse(maintenanceNotice.maintenanceEndsAt), Date.parse(maintenance.maintenanceEndsAt))
  assert.equal(maintenanceNotice.read, false, 'Publishing after bulk read makes a new unread notice')
  assert.equal((await unread()).unreadCount, 1)
  moveWindow(scheduled.title, 'expired')
  assert.equal((await unread()).unreadCount, 0)
  assert.ok(!(await feed(user, 'MAINTENANCE')).items.some(item => item.id === maintenanceNotice.id))

  assert.equal((await withdraw(a.id)).status, 'WITHDRAWN')
  assert.equal((await withdraw(duplicate.id)).status, 'WITHDRAWN')
  assert.ok(!(await feed(other, 'ACTIVITY')).items.some(item => item.id === ownNotice.id))
  const audit = await admin('/audit-logs')
  assert.equal(audit.filter(item => item.action === 'ANNOUNCEMENT_PUBLISHED').length, 2)
  assert.equal(audit.filter(item => item.action === 'ANNOUNCEMENT_WITHDRAWN').length, 1)
}

export async function verifyMembershipNotifications({ user, other, admin, otherEmail }) {
  const feed = (account, category) => account('/notifications?limit=50' + (category ? '&category=' + category : ''))
  const unread = async account => (await account('/notifications/unread')).unreadCount
  const adjust = (changes, key = randomUUID()) => admin('/wallet-adjustments', post({
    email: otherEmail, reason: 'Membership notification fixture', ...changes,
  }, 200, key))

  assert.equal((await other('/me')).plan, 'FREE')
  const previousMembership = await feed(other, 'MEMBERSHIP')
  const previousPoints = await feed(other, 'POINTS')
  const previousUnread = await unread(other)
  const userUnread = await unread(user)
  const key = randomUUID()
  const change = { plan: 'PRO', credits: 7 }
  const [updated, repeated] = await Promise.all([adjust(change, key), adjust(change, key)])
  assert.equal(updated.plan, 'PRO')
  assert.deepEqual(repeated, updated)

  const afterUpgrade = await feed(other, 'MEMBERSHIP')
  assert.equal(afterUpgrade.items.length, previousMembership.items.length + 1)
  const notice = afterUpgrade.items.find(item => !previousMembership.items.some(prior => prior.id === item.id))
  assert.ok(notice)
  assert.equal(notice.title, '会员等级已变更')
  assert.match(notice.body, /免费.*专业/)
  assert.equal(notice.read, false)
  assert.ok(!notice.taskId)
  assert.ok((await feed(other)).items.some(item => item.id === notice.id))
  const afterPoints = await feed(other, 'POINTS')
  assert.equal(afterPoints.items.length, previousPoints.items.length + 1)
  assert.match(afterPoints.items.find(item => !previousPoints.items.some(prior => prior.id === item.id)).body, /7/)
  assert.equal(await unread(other), previousUnread + 2)
  assert.equal(await unread(user), userUnread)
  assert.ok(!(await feed(user, 'MEMBERSHIP')).items.some(item => item.id === notice.id))
  const readPath = '/notifications/' + notice.id + '/read'
  await user(readPath, post(undefined, 404))
  await other(readPath, post())
  assert.equal(await unread(other), previousUnread + 1)
  assert.equal((await feed(other, 'MEMBERSHIP')).items.find(item => item.id === notice.id).read, true)

  await adjust({ plan: 'PRO' })
  await adjust({ credits: 1 })
  assert.equal((await feed(other, 'MEMBERSHIP')).items.length, afterUpgrade.items.length)
  await adjust({ plan: 'FREE' })
  const afterDowngrade = await feed(other, 'MEMBERSHIP')
  assert.equal(afterDowngrade.items.length, afterUpgrade.items.length + 1)
  const downgrade = afterDowngrade.items.find(item => !afterUpgrade.items.some(prior => prior.id === item.id))
  assert.ok(downgrade)
  assert.match(downgrade.body, /专业.*免费/)
}
