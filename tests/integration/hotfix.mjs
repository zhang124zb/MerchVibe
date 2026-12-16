import assert from 'node:assert/strict'
import { jpeg, largePng } from './reference-images.mjs'

const post = (body, status = 200) => ({ method: 'POST', body, status })

export async function verifyProductionUpload({ newClient, launch, wait, stop, email, otherEmail, password }) {
  const process = launch()
  try {
    const guest = newClient()
    await wait(async () => (await guest('/generation/capabilities', { raw: true })).status === 200, 'release reference upload startup')
    assert.equal((await guest('/generation/capabilities')).referenceImageUpload, true)

    const path = '/assets/reference-images'
    const upload = (client, bytes, mediaType, status = 201) => client(path, {
      method: 'POST', binaryBody: bytes, headers: { 'Content-Type': mediaType }, status,
    })
    const png = largePng(1500, 1500)
    assert.ok(png.length > 2 * 1024 * 1024, 'Production upload fixture must exceed 2 MiB')
    await upload(guest, png, 'image/png', 401)

    const owner = newClient()
    const other = newClient()
    await owner('/auth/login', post({ email, password }))
    await other('/auth/login', post({ email: otherEmail, password }))
    assert.match(owner.lastSetCookie, /;\s*Secure/i)
    await upload(owner, jpeg, 'text/plain', 415)
    await upload(owner, Buffer.alloc(5 * 1024 * 1024 + 1), 'image/png', 413)
    for (const [bytes, expectedType] of [[png, 'image/png'], [jpeg, 'image/jpeg']]) {
      const asset = await upload(owner, bytes, expectedType)
      const resource = path + '/' + asset.id
      const read = await owner(resource, { status: 200, raw: true })
      assert.equal(read.headers.get('content-type'), expectedType)
      assert.deepEqual(read.bytes, bytes)
      await other(resource, { status: 404 })
      await owner(resource, { method: 'DELETE', status: 204 })
    }
  } finally {
    await stop(process)
  }
}

export async function verifyStaffAndProviderManagement({ admin, publisher, adminEmail, publisherEmail, password }) {
  const path = '/admin-accounts'
  const account = async email => {
    const found = (await admin(path + '?q=' + encodeURIComponent(email))).find(item => item.email === email)
    assert.ok(found, 'Expected provisioned staff account')
    return found
  }
  const changeRole = (person, role, status = 200) => admin(path + '/' + person.id + '/role',
    post({ expectedRole: person.role, role, reason: 'Verify staff roles independently' }, status))
  await publisher(path, { status: 403 })
  const currentAdmin = await account(adminEmail)
  assert.equal(currentAdmin.editable, false)
  assert.equal((await changeRole(currentAdmin, 'PUBLISHER', 409)).code, 'STAFF_ROLE_CHANGE_CONFLICT')

  const editor = await account(publisherEmail)
  assert.equal(editor.role, 'PUBLISHER')
  assert.equal(editor.editable, true)
  await changeRole(editor, 'ADMIN')
  await publisher('/me', { status: 401 })
  const promoted = await publisher('/auth/login', post({ email: publisherEmail, password }))
  assert.equal(promoted.role, 'ADMIN')
  await publisher(path)
  await changeRole(await account(publisherEmail), 'PUBLISHER')
  await publisher('/me', { status: 401 })
  const restored = await publisher('/auth/login', post({ email: publisherEmail, password }))
  assert.equal(restored.role, 'PUBLISHER')
  await publisher(path, { status: 403 })

  const providers = '/ai/providers'
  const reason = 'Delete isolated unreferenced fixture'
  const removable = await admin(providers, post({ name: 'Disposable provider connection', apiMode: 'MINIMAX',
    baseUrl: 'https://api.minimax.cn', enabled: true, reason }))
  const deletion = (client, provider, status) => client(providers + '/' + provider.id, {
    method: 'DELETE', body: { version: provider.version, reason }, status,
  })
  await deletion(publisher, removable, 403)
  const referenced = (await admin(providers)).find(provider => provider.name === 'Billing MiniMax fixture')
  assert.ok(referenced, 'Expected an existing referenced MiniMax connection')
  assert.equal((await deletion(admin, referenced, 409)).code, 'PROVIDER_REFERENCED')
  await deletion(admin, removable, 204)
  assert.equal((await admin(providers)).some(provider => provider.name === removable.name), false)
}

