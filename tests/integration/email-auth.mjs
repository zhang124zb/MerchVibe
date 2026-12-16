import assert from 'node:assert/strict'
import { randomBytes, randomUUID } from 'node:crypto'
import { createServer } from 'node:net'

const request = (body, status = 200) => ({ method: 'POST', body, status })
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms))

async function mailbox() {
  const received = []
  const sockets = new Set()
  const server = createServer(socket => {
    sockets.add(socket)
    socket.setEncoding('utf8')
    socket.setTimeout(8_000, () => socket.destroy())
    socket.on('error', () => socket.destroy())
    socket.on('close', () => sockets.delete(socket))
    socket.write('220 fixture ESMTP\r\n')
    let input = ''
    let recipient
    let message = null
    socket.on('data', chunk => {
      input += chunk
      if (input.length > 64 * 1024) return socket.destroy()
      let end
      while ((end = input.indexOf('\n')) !== -1) {
        const line = input.slice(0, end).replace(/\r$/, '')
        input = input.slice(end + 1)
        if (message !== null) {
          if (line === '.') {
            received.push({ recipient, message })
            message = null
            socket.write('250 Accepted\r\n')
          } else {
            message += line + '\r\n'
          }
        } else if (/^(EHLO|HELO) /i.test(line)) socket.write('250 fixture\r\n')
        else if (/^MAIL FROM:/i.test(line)) socket.write('250 OK\r\n')
        else if (/^RCPT TO:</i.test(line)) {
          recipient = line.match(/^RCPT TO:<([^>]+)>/i)?.[1]
          socket.write('250 OK\r\n')
        } else if (/^DATA$/i.test(line)) {
          message = ''
          socket.write('354 Send message\r\n')
        } else if (/^QUIT$/i.test(line)) socket.end('221 Closing connection\r\n')
        else if (/^RSET$/i.test(line)) socket.write('250 OK\r\n')
        else socket.write('502 Unsupported\r\n')
      }
    })
  })
  await new Promise((resolve, reject) => {
    server.once('error', reject)
    server.listen(0, '127.0.0.1', resolve)
  })
  return {
    port: server.address().port,
    async code(email, occurrence = 0) {
      for (let attempt = 0; attempt < 240; attempt++) {
        const message = received.filter(entry => entry.recipient === email)[occurrence]?.message
        if (message) {
          const boundary = message.indexOf('\r\n\r\n')
          const headers = message.slice(0, boundary)
          const raw = message.slice(boundary + 4)
          const body = /^Content-Transfer-Encoding: base64/m.test(headers)
            ? Buffer.from(raw, 'base64').toString('utf8')
            : raw.replace(/=\r\n/g, '').replace(/=([0-9a-f]{2})/gi, (_, hex) => String.fromCharCode(parseInt(hex, 16)))
          const code = body.match(/(?<!\d)\d{6}(?!\d)/)?.[0]
          assert.ok(code, 'Fixture mail must contain a six-digit code')
          return code
        }
        await sleep(50)
      }
      assert.fail('Expected a verification email in the local mailbox')
    },
    hasMail(email, occurrence = 0) {
      return received.filter(entry => entry.recipient === email).length > occurrence
    },
    async close() {
      for (const socket of sockets) socket.destroy()
      await new Promise(resolve => server.close(resolve))
    }
  }
}

export async function verifyEmailAuth({ launch, wait, stop, newClient, admin, expire, internalEmail, internalPassword }) {
  const smtp = await mailbox()
  const newEmail = `signup-${randomUUID()}@example.test`
  const expiredEmail = `expired-${randomUUID()}@example.test`
  const lockedEmail = `locked-${randomUUID()}@example.test`
  const unknownEmail = `missing-${randomUUID()}@example.test`
  const newPassword = randomBytes(18).toString('base64url')
  const nextPassword = randomBytes(18).toString('base64url')
  const adminPassword = randomBytes(18).toString('base64url')
  let process
  try {
    process = launch({
      STUDIO_REGISTRATION_ENABLED: 'true', STUDIO_PASSWORD_RESET_ENABLED: 'true',
      STUDIO_EMAIL_VERIFICATION_KEY: randomBytes(32).toString('base64'),
      STUDIO_MAIL_HOST: '127.0.0.1', STUDIO_MAIL_PORT: String(smtp.port),
      STUDIO_MAIL_SECURITY: 'LOCAL_FIXTURE', STUDIO_MAIL_FROM: 'accounts@fixture.example.test',
    })
    const first = newClient()
    const second = newClient()
    const third = newClient()
    const register = (account, email, code, status) => account('/auth/register',
      request({ email, code, password: newPassword, name: '邮箱测试注册' }, status))
    const reset = (account, email, code, status) => account('/auth/password/reset',
      request({ email, code, password: nextPassword }, status))
    const login = (account, email, password, status) => account('/auth/login', request({ email, password }, status))
    await wait(async () => (await first('/auth/email-options', { raw: true })).status === 200, 'public registration API')
    assert.deepEqual(await first('/auth/email-options'), { registrationEnabled: true, passwordResetEnabled: true })
    const getCode = (path, email, status) => first(path + '/code', request({ email }, status))

    assert.deepEqual(await getCode('/auth/register', newEmail.toUpperCase()), { ok: true })
    const code = await smtp.code(newEmail)
    await getCode('/auth/register', newEmail, 429)
    const wrong = code === '000000' ? '999999' : '000000'
    assert.equal((await register(first, newEmail, wrong, 400)).code, 'EMAIL_CODE_INVALID')
    assert.equal((await reset(first, newEmail, code, 400)).code, 'EMAIL_CODE_INVALID')
    const parallel = await Promise.all([first, second].map(account => account('/auth/register', {
      method: 'POST', body: { email: newEmail, code, password: newPassword, name: '邮箱测试注册' }, raw: true
    })))
    assert.equal(parallel.filter(result => result.status === 200).length, 1, 'Only one concurrent registration may complete')
    assert.equal(parallel.filter(result => result.status === 400).length, 1, 'Consumed code cannot be reused')
    assert.ok(parallel.every(result => !result.headers.get('set-cookie')), 'Registration must not populate the login cookie')
    await login(first, newEmail, newPassword, 200)
    await login(second, newEmail, newPassword, 200)
    assert.equal((await first('/me')).plan, 'FREE')
    assert.deepEqual(await first('/generation/models?type=IMAGE&mode=ECONOMY'), [])
    assert.deepEqual(await first('/generation/models?type=VIDEO&mode=ECONOMY'), [])
    const wallet = await first('/wallet')
    assert.equal(wallet.available, '1')
    assert.deepEqual(wallet.entries.map(({ kind, points }) => ({ kind, points })), [{ kind: 'CREDIT', points: '1' }])
    const points = (await first('/notifications?category=POINTS')).items
    assert.equal(points.length, 1)
    assert.match(points[0].title + points[0].body, /注册赠送.*1/)
    assert.equal(points[0].read, false)
    const accounts = (await admin('/user-accounts?q=' + encodeURIComponent(newEmail))).items
    assert.equal(accounts.length, 1)
    assert.equal(accounts[0].registrationSource, 'EMAIL')
    assert.ok(Date.parse(accounts[0].emailVerifiedAt) > 0)

    assert.deepEqual(await getCode('/auth/password/reset', unknownEmail), { ok: true })
    assert.deepEqual(await getCode('/auth/register', internalEmail), { ok: true })
    assert.deepEqual(await getCode('/auth/password/reset', newEmail), { ok: true })
    const resetCode = await smtp.code(newEmail, 1)
    assert.deepEqual(await reset(third, newEmail, resetCode), { ok: true })
    await first('/me', { status: 401 })
    await second('/me', { status: 401 })
    await login(first, newEmail, newPassword, 401)
    await login(first, newEmail, nextPassword, 200)
    assert.equal((await first('/wallet')).available, '1')
    assert.equal((await first('/notifications?category=POINTS')).items.length, 1)
    assert.equal((await reset(third, newEmail, resetCode, 400)).code, 'EMAIL_CODE_INVALID')
    assert.ok(!smtp.hasMail(internalEmail) && !smtp.hasMail(unknownEmail), 'Ineligible requests must not send email')

    await getCode('/auth/register', expiredEmail)
    const expiredCode = await smtp.code(expiredEmail)
    expire(expiredEmail, 'REGISTER')
    assert.equal((await register(third, expiredEmail, expiredCode, 400)).code, 'EMAIL_CODE_INVALID')

    await getCode('/auth/register', lockedEmail)
    const lockedCode = await smtp.code(lockedEmail)
    const wrongLocked = lockedCode === '000000' ? '999999' : '000000'
    for (let attempt = 0; attempt < 5; attempt++) {
      assert.equal((await register(third, lockedEmail, wrongLocked, 400)).code, 'EMAIL_CODE_INVALID')
    }
    assert.equal((await register(third, lockedEmail, lockedCode, 400)).code, 'EMAIL_CODE_INVALID')

    assert.deepEqual(await getCode('/auth/password/reset', internalEmail), { ok: true })
    const internalCode = await smtp.code(internalEmail)
    await login(second, internalEmail, internalPassword, 200)
    await second('/auth/password', { method: 'PUT', body: { currentPassword: internalPassword, newPassword: adminPassword }, status: 200 })
    assert.equal((await reset(third, internalEmail, internalCode, 400)).code, 'EMAIL_CODE_INVALID')
    await login(third, internalEmail, adminPassword, 200)
    await third('/auth/password', { method: 'PUT', body: { currentPassword: adminPassword, newPassword: internalPassword }, status: 200 })
  } finally {
    await Promise.all([stop(process), smtp.close()])
  }
}
