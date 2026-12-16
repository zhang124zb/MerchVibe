import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'

const projects = '/canvas/projects'
const assetProjects = '/assets/projects'
const assetReference = ({ type, sourceType, sourceId, mediaIndex, label }) => ({ type, sourceType, sourceId, mediaIndex, label })
const create = (client, title) => client(projects, { method: 'POST', body: { title }, status: 201 })
const update = (client, project, items, status) => client(`${projects}/${project.id}`, {
  method: 'PUT', body: { title: project.title, version: project.version, items }, status,
})

export async function verifyCanvasProjects({ owner, other, guest, taskId }) {
  await guest(projects, { status: 401 })
  await guest(projects, { method: 'POST', body: { title: 'Private canvas' }, status: 401 })
  const project = await create(owner, '  商品上新  ')
  const path = `${projects}/${project.id}`
  assert.equal(project.title, '商品上新')
  assert.equal(project.version, 1)
  assert.ok(Number.isFinite(Date.parse(project.updatedAt)))
  assert.deepEqual(project.items, [])
  assert.ok((await owner(projects)).some(entry => entry.id === project.id && !Object.hasOwn(entry, 'items')))
  assert.ok(!(await other(projects)).some(entry => entry.id === project.id))
  await other(path, { status: 404 })
  await update(other, project, [], 404)

  const image = { id: randomUUID(), type: 'IMAGE', sourceType: 'TASK', sourceId: taskId, x: -24, y: 200, label: '商品图' }
  const note = { id: randomUUID(), type: 'TEXT', x: 120, y: 200, text: '用于详情页\n尝试两种文案' }
  const foreign = await create(other, 'Other project')
  await update(other, foreign, [image], 404)
  await update(owner, project, [{ ...image, mediaIndex: 42 }], 404)
  await update(owner, project, [note, note], 400)
  await update(owner, project, [{ ...note, x: 1.25 }], 400)

  const requests = [note, { ...note, x: 999 }].map(change => owner(path, {
    method: 'PUT', body: { title: project.title, version: project.version, items: [image, change] }, raw: true,
  }))
  const answers = await Promise.all(requests)
  assert.deepEqual(answers.map(result => result.status).sort((a, b) => a - b), [200, 409])
  assert.equal(answers.find(result => result.status === 409).value.code, 'CANVAS_VERSION_CONFLICT')
  const saved = answers.find(result => result.status === 200).value
  assert.equal(saved.version, 2)
  assert.deepEqual(saved.items[0], { ...image, mediaIndex: 0 })
  assert.deepEqual(await owner(path), saved)
  const archive = await owner(assetProjects, { method: 'POST', body: { title: '生成素材', items: [assetReference(image)] }, status: 201 })
  assert.equal(archive.items[0].url, `/api/v1/generation/tasks/${taskId}/media/0`)
  await owner(`/generation/tasks/${taskId}/media`, { method: 'DELETE', status: 409 })
  const updated = await update(owner, { ...saved, title: '第 2 轮主图' }, [], 200)
  assert.equal(updated.title, '第 2 轮主图')
  assert.equal(updated.version, 3)
  assert.deepEqual((await owner(path)).items, [])
  await owner(`/generation/tasks/${taskId}/media`, { method: 'DELETE', status: 409 })
  await owner(`${assetProjects}/${archive.id}`, { method: 'DELETE', status: 204 })
}

export async function verifyReferenceCanvas({ owner, other, imageId, removeImage }) {
  const project = await create(owner, '参考图画布')
  const foreign = await create(other, '其他账号画布')
  const image = { id: randomUUID(), type: 'IMAGE', sourceType: 'REFERENCE', sourceId: imageId, x: 80, y: 20 }
  await update(other, foreign, [image], 404)
  const saved = await update(owner, project, [image], 200)
  assert.deepEqual(saved.items, [image])
  await removeImage(409)
  const moved = await update(owner, saved, [{ ...image, x: -200 }], 200)
  assert.equal(moved.items[0].x, -200)
  const archived = await owner(assetProjects, { method: 'POST', body: { title: '参考图资产', items: [assetReference(image)] }, status: 201 })
  const cleared = await update(owner, moved, [], 200)
  await removeImage(409)
  await owner(`${assetProjects}/${archived.id}/items/${archived.items[0].id}`, { method: 'DELETE', status: 204 })
  await removeImage(204)
  await update(owner, cleared, [{ ...image, id: randomUUID() }], 404)
}

export async function verifyProjectAssets({ owner, other, guest, png, jpeg }) {
  const project = await create(owner, '项目素材')
  const sibling = await create(owner, '同账号的另一个项目')
  const path = `${projects}/${project.id}/assets`
  const upload = (client, binaryBody, status = 201, headers) =>
    client(path, { method: 'POST', binaryBody, status, headers })
  const remove = (client, id, status) => client(`${path}/${id}`, { method: 'DELETE', status })
  const wallet = await owner('/wallet')
  assert.ok(png.length > 64 * 1024, 'Use a file larger than the JSON request limit')
  await guest(path, { status: 401 })
  await upload(guest, png, 401)
  await upload(other, png, 404)
  await upload(owner, png, 403, { Origin: 'https://untrusted.example.test' })
  await owner(path, { method: 'POST', body: {}, status: 415 })
  await upload(owner, Buffer.from('<svg/>'), 400)
  await upload(owner, Buffer.alloc(5 * 1024 * 1024 + 1), 413)
  assert.deepEqual(await owner(path), [])

  const image = await upload(owner, png)
  const photo = await upload(owner, jpeg)
  for (const [asset, bytes, type] of [[image, png, 'image/png'], [photo, jpeg, 'image/jpeg']]) {
    assert.equal(asset.url, `/api/v1${path}/${asset.id}`)
    assert.equal(asset.contentType, type)
    assert.equal(asset.size, bytes.length)
    const read = await owner(`${path}/${asset.id}`, { status: 200, raw: true })
    assert.equal(read.headers.get('content-type'), type)
    assert.equal(read.headers.get('cache-control'), 'private, no-store')
    assert.deepEqual(read.bytes, bytes)
    await other(`${path}/${asset.id}`, { status: 404 })
    await remove(other, asset.id, 404)
  }
  assert.deepEqual((await owner(path)).map(asset => asset.id).sort(), [image.id, photo.id].sort())
  await other(path, { status: 404 })
  assert.deepEqual(await owner(`${projects}/${sibling.id}/assets`), [])
  await owner(`${projects}/${sibling.id}/assets/${image.id}`, { status: 404 })
  const card = { id: randomUUID(), type: 'IMAGE', sourceType: 'UPLOAD', sourceId: image.id, x: 0, y: 0 }
  const second = await update(owner, sibling, [card], 200)
  const globalUrl = '/assets/canvas-media/' + image.id
  assert.deepEqual((await owner(globalUrl, { raw: true, status: 200 })).bytes, png)
  await other(globalUrl, { status: 404 })
  assert.deepEqual((await owner(`${projects}/${sibling.id}/assets`)).map(asset => asset.id), [image.id])
  const archived = await owner(assetProjects, { method: 'POST', body: { title: '商品资产', items: [] }, status: 201 })
  const archivePath = `${assetProjects}/${archived.id}`
  await other(archivePath, { status: 404 })
  const reference = assetReference(card)
  await other(archivePath + '/items', { method: 'POST', body: { items: [reference] }, status: 404 })
  const wrongType = { ...reference, sourceId: photo.id, type: 'VIDEO' }
  await owner(archivePath + '/items', { method: 'POST', body: { items: [reference, wrongType] }, status: 404 })
  assert.equal((await owner(archivePath)).itemCount, 0)
  const add = () => owner(archivePath + '/items', { method: 'POST', body: { items: [reference, reference] } })
  const [firstAdd, secondAdd] = await Promise.all([add(), add()])
  assert.deepEqual(firstAdd, secondAdd)
  assert.equal(firstAdd.itemCount, 1)
  assert.equal(firstAdd.items[0].url, '/api/v1' + globalUrl)
  assert.equal((await owner(assetProjects)).find(row => row.id === archived.id).itemCount, 1)
  const saved = await update(owner, project, [card], 200)
  assert.deepEqual((await owner(`${projects}/${project.id}`)).items, [card])
  await remove(owner, image.id, 409)
  await remove(owner, photo.id, 204)
  await update(owner, saved, [], 200)
  await remove(owner, image.id, 409)
  await update(owner, second, [], 200)
  await remove(owner, image.id, 409)
  await owner(archivePath + '/items/' + firstAdd.items[0].id, { method: 'DELETE', status: 204 })
  assert.equal((await owner(archivePath)).itemCount, 0)
  await remove(owner, image.id, 204)
  assert.deepEqual(await owner(path), [])
  assert.deepEqual(await owner('/wallet'), wallet)
}

export async function verifyCanvasGeneration({ owner, other, quote, complete }) {
  const task = id => `/generation/tasks/${id}`
  const history = id => '/generation/image-history?projectId=' + id
  const submit = (quoted, destination, key = randomUUID(), status = 202) => owner('/generation/tasks', {
    method: 'POST', body: { quoteId: quoted.quoteId, ...destination }, headers: { 'Idempotency-Key': key }, status,
  })
  const newProject = { createCanvasProject: true }
  const foreign = await create(other, '其他用户产品')
  const invalidQuote = await quote()
  await submit(invalidQuote, { ...newProject, canvasProjectId: foreign.id }, randomUUID(), 400)
  await submit(invalidQuote, { canvasProjectId: foreign.id }, randomUUID(), 404)
  await owner(history(foreign.id), { status: 404 })

  const canceled = await submit(invalidQuote, newProject)
  assert.equal(canceled.canvasRequested, true)
  assert.equal(canceled.canvasProjectId, undefined)
  await owner(task(canceled.id) + '/cancel', { method: 'POST', body: {}, status: 200 })
  assert.deepEqual(await owner(projects), [])

  const quoted = await quote()
  const key = randomUUID()
  const queued = await Promise.all([submit(quoted, newProject, key), submit(quoted, newProject, key)])
  assert.equal(queued[0].id, queued[1].id)
  assert.equal((await submit(quoted, {}, key, 409)).code, 'IDEMPOTENCY_CONFLICT')
  assert.deepEqual(await owner(projects), [])
  await complete(queued[0].id)
  const succeeded = await owner(task(queued[0].id))
  assert.equal(succeeded.status, 'SUCCEEDED')
  assert.ok(succeeded.canvasProjectId)
  assert.equal((await submit(quoted, newProject, key)).canvasProjectId, succeeded.canvasProjectId)
  assert.deepEqual((await owner(projects)).map(project => project.id), [succeeded.canvasProjectId])
  const projectUrl = `${projects}/${succeeded.canvasProjectId}`
  const created = await owner(projectUrl)
  await other(projectUrl, { status: 404 })
  assert.equal(created.version, 1)
  assert.equal(created.items.length, 1)
  const original = created.items[0]
  assert.deepEqual([original.type, original.sourceType, original.sourceId, original.mediaIndex], [
    'IMAGE', 'TASK', succeeded.id, 0,
  ])

  const existing = await submit(await quote(), { canvasProjectId: created.id })
  assert.equal(existing.canvasProjectId, created.id)
  assert.equal((await owner(history(created.id))).items[0].id, existing.id)
  // V58 allows 200 nodes; one existing node plus a pending generation reserves two slots.
  const notes = Array.from({ length: 199 }, () => ({ id: randomUUID(), type: 'TEXT', x: 280, y: 50, text: '广告卖点' }))
  assert.equal((await update(owner, created, [original, ...notes], 409)).code, 'CANVAS_ITEM_LIMIT')
  const edited = await update(owner, { ...created, title: '香氛主图对比' }, [original, notes[0]], 200)
  await complete(existing.id)
  const appended = await owner(projectUrl)
  assert.equal(appended.title, edited.title)
  assert.equal(appended.version, edited.version + 1)
  assert.deepEqual(appended.items.slice(0, 2), edited.items)
  assert.equal(appended.items.length, 3)
  assert.equal(appended.items[2].sourceId, existing.id)
  assert.notDeepEqual([appended.items[2].x, appended.items[2].y], [original.x, original.y])
  assert.equal((await update(owner, edited, edited.items, 409)).code, 'CANVAS_VERSION_CONFLICT')
  const matching = await owner(history(created.id) + '&status=SUCCEEDED')
  assert.deepEqual(matching.items.map(item => item.id), [existing.id, succeeded.id])
  assert.deepEqual((await owner(history(created.id) + '&before=' + existing.id)).items.map(item => item.id), [succeeded.id])
  assert.equal((await owner(projects)).length, 1)

  for (let count = 1; count < 29; count++) await create(owner, '容量测试 ' + count)
  const reserved = await submit(await quote(), newProject)
  assert.equal((await owner(projects, { method: 'POST', body: { title: '名额已预留' }, status: 409 })).code, 'CANVAS_PROJECT_LIMIT')
  await owner(task(reserved.id) + '/cancel', { method: 'POST', body: {}, status: 200 })
  await create(owner, '取消释放的项目名额')
  const full = await submit(await quote(), newProject, randomUUID(), 409)
  assert.equal(full.code, 'CANVAS_PROJECT_LIMIT')
  assert.equal((await owner('/wallet')).held, '0')
}
