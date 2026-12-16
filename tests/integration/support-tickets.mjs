import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'

const tickets = '/support/tickets'
const post = (body, status) => ({ method: 'POST', body, status })

export async function verifySupportTickets({ user, other, guest, admin, publisher, support, failed, png }) {
  assert.equal((await support('/me')).role, 'SUPPORT')
  const queue = await support('/scheduler/queue')
  assert.ok(queue.length)
  for (const task of queue) {
    assert.equal(task.cancellable, false)
    for (const key of ['prompt', 'user', 'email', 'resultUrl', 'resultUrls', 'errorCode']) {
      assert.equal(Object.hasOwn(task, key), false, 'Support queue disclosed ' + key)
    }
  }
  for (const endpoint of ['/model-catalog', '/audit-logs', '/ai/providers', '/user-accounts',
    '/announcements', '/provider-aliases', '/provider-connections', '/model-access-policies']) {
    await support(endpoint, { status: 403 })
  }
  await support('/tasks/' + queue[0].id + '/actions', post({ action: 'CANCEL', reason: 'Support cannot cancel' }, 403))
  await support('/wallet-adjustments', { ...post({ email: 'blocked@example.test', credits: 1, reason: 'Denied' }, 403),
    headers: { 'Idempotency-Key': randomUUID() } })
  await support('/model-revisions/' + randomUUID() + '/publish', post({ reason: 'Denied' }, 403))
  await publisher(tickets, { status: 403 })
  await guest(tickets, { status: 401 })

  const body = { category: 'GENERATION', subject: '商品视频生成失败', message: '请帮我确认积分是否已退回', taskId: failed }
  await other(tickets, post(body, 404))
  const results = await Promise.all([user(tickets, { ...post(body), raw: true }), user(tickets, { ...post(body), raw: true })])
  assert.deepEqual(results.map(item => item.status).sort(), [200, 201])
  const created = results.find(item => item.status === 201).value
  assert.equal(results[0].value.id, results[1].value.id)
  assert.equal(created.taskId, failed)
  assert.equal(created.status, 'OPEN')
  assert.equal(created.messages[0].message, body.message)
  assert.ok((await user(tickets)).some(item => item.id === created.id))
  assert.ok(!(await other(tickets)).some(item => item.id === created.id))
  const path = tickets + '/' + created.id
  await other(path, { status: 404 })
  await other(path + '/messages', post({ message: '跨账号访问' }, 404))
  await publisher(path, { status: 403 })
  const staffSummary = (await support(tickets + '?status=OPEN')).find(item => item.subject === body.subject)
  assert.ok(staffSummary)
  assert.notEqual(staffSummary.id, created.id)
  const staffPath = tickets + '/' + staffSummary.id
  await support(path, { status: 404 })
  const attachments = path + '/attachments'
  await user(attachments, post({ image: 'not binary' }, 415))
  await user(attachments, { method: 'POST', binaryBody: Buffer.alloc(5 * 1024 * 1024 + 1), status: 413 })
  await user(attachments, { method: 'POST', binaryBody: Buffer.from('<svg/>'), status: 400 })
  await other(attachments, { method: 'POST', binaryBody: png, status: 404 })
  const image = await user(attachments, { method: 'POST', binaryBody: png, status: 201 })
  const imageUrl = attachments + '/' + image.id
  await other(imageUrl, { status: 404 })
  const preview = await user(imageUrl, { status: 200, raw: true })
  assert.equal(preview.headers.get('content-disposition'), 'inline; filename="support-screenshot.png"')
  const downloadUrl = imageUrl + '?download=true'
  const download = await user(downloadUrl, { status: 200, raw: true })
  assert.equal(download.headers.get('content-disposition'), 'attachment; filename="support-screenshot.png"')
  assert.equal(download.headers.get('content-type'), 'image/png')
  assert.equal(download.headers.get('cache-control'), 'private, no-store')
  assert.deepEqual(download.bytes, png)
  await guest(downloadUrl, { status: 401 })
  await other(downloadUrl, { status: 404 })
  const secondTicket = await user(tickets, post({ category: 'OTHER', subject: '附件归属校验', message: '另一张工单' }, 201))
  await user(tickets + '/' + secondTicket.id + '/attachments/' + image.id + '?download=true', { status: 404 })
  const staffDetail = await support(staffPath)
  const staffImage = staffPath + '/attachments/' + staffDetail.attachments[0].id
  await publisher(staffImage, { status: 403 })
  const screenshot = await support(staffImage, { status: 200, raw: true })
  assert.equal(screenshot.headers.get('content-type'), 'image/png')
  assert.equal(screenshot.headers.get('cache-control'), 'private, no-store')
  assert.deepEqual(screenshot.bytes, png)
  assert.equal(staffDetail.task.status, 'FAILED')
  for (const key of ['prompt', 'resultUrl', 'resultUrls', 'referenceImageId']) {
    assert.equal(Object.hasOwn(staffDetail.task, key), false)
  }
  assert.ok((await admin(tickets + '?status=OPEN')).some(item => item.subject === body.subject))
  const reply = await support(staffPath + '/messages', post({ message: '请补充操作时间。', status: 'WAITING_USER' }))
  assert.equal(reply.status, 'WAITING_USER')
  assert.equal(reply.messages.at(-1).author, 'SUPPORT')
  const followup = await user(path + '/messages', post({ message: '刚才提交的任务。' }))
  assert.equal(followup.messages.at(-1).author, 'USER')
  const closed = await support(staffPath + '/status', post({ status: 'RESOLVED' }))
  assert.equal(closed.status, 'RESOLVED')
  const notices = await user('/notifications?category=SUPPORT')
  assert.ok(notices.items.filter(item => item.resourceId === created.id).length >= 2)
  assert.ok(!(await other('/notifications?category=SUPPORT')).items.some(item => item.resourceId === created.id))
}
