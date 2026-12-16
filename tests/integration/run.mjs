import assert from 'node:assert/strict'
import { createHash, generateKeyPairSync, randomBytes, randomUUID, sign } from 'node:crypto'
import { appendFileSync, copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, statSync, writeFileSync } from 'node:fs'
import { createServer } from 'node:net'
import { tmpdir } from 'node:os'
import { delimiter, dirname, join, resolve } from 'node:path'
import { spawn, spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import { jpeg, largePng, verifyLocalReferenceImages, verifyProductQuote } from './reference-images.mjs'
import { verifySettingsAndDevices, verifyWorkStorage } from './settings.mjs'
import { verifyAccountTaskLimit } from './account-task-limit.mjs'
import { posterFixtureAvailable, syntheticVideo, verifyVideoPosters, videoSegmentFfmpeg } from './video-posters.mjs'
import { verifyMembershipNotifications, verifyNotifications } from './notifications.mjs'
import { verifyUserAccounts } from './user-accounts.mjs'
import { verifyEmailAuth } from './email-auth.mjs'
import { verifyCanvasGeneration, verifyCanvasProjects, verifyProjectAssets } from './canvas-projects.mjs'
import { verifyCanvasImageEdits } from './canvas-image-edits.mjs'
import { verifyCanvasVideoEdits } from './canvas-video-edits.mjs'
import { verifySupportTickets } from './support-tickets.mjs'
import { verifySupportAccounts } from './support-accounts.mjs'
import { verifyDecimalVideoSettlement, verifyVideoDurationPrices } from './video-duration-prices.mjs'
import { verifyVideoCommerce } from './video-commerce.mjs'
import { verifyImageBrandCommerce } from './image-brand-commerce.mjs'
import { verifyCommerceSkill } from './commerce-skill.mjs'
import { verifyCommercePrices } from './commerce-prices.mjs'
import { verifyAudioSkills } from './audio-skills.mjs'
import { verifyVoiceProviders } from './voice-providers.mjs'
import { verifyImageQualityPrices } from './image-quality-prices.mjs'
import { verifyMediaProviderChannels } from './media-provider-channels.mjs'
import { verifyBilling, verifyEnterpriseVideoQuote } from './billing.mjs'
import { verifyProductionUpload, verifyStaffAndProviderManagement } from './hotfix.mjs'

// This program uses only Node built-ins and the application's own Java dependencies.
const here = dirname(fileURLToPath(import.meta.url))
const root = resolve(here, '../..')
const startedAt = new Date().toISOString()
const checkpoints = []
const billingOnly = process.argv.includes('--billing-only')
const emailOnly = process.argv.includes('--email-only')
const referenceOnly = process.argv.includes('--reference-only')
assert.ok([billingOnly, emailOnly, referenceOnly].filter(Boolean).length <= 1, 'Choose one focused regression')
const focused = billingOnly || emailOnly || referenceOnly
const reportFile = join(root, process.argv.includes('--live-token-plan')
  ? 'artifacts/test-results/integration-token-plan-live.json'
  : billingOnly ? 'artifacts/test-results/integration-billing.json'
  : emailOnly ? 'artifacts/test-results/integration-email.json'
  : referenceOnly ? 'artifacts/test-results/integration-reference-video.json' : 'artifacts/test-results/integration.json')
let liveTokenPlanKey = ''
let liveReport
let liveReportFile
function redact(value) {
  let safe = String(value)
  if (liveTokenPlanKey) safe = safe.replaceAll(liveTokenPlanKey, '[redacted]')
  return safe.replace(/sk-[A-Za-z0-9_-]{8,}/g, '[redacted]')
    .replace(/(https?:\/\/[^\s"'<>?]+)\?[^\s"'<>]*/g, '$1?[redacted]')
}
function writeLiveReport() {
  if (!liveReport || !liveReportFile) return
  mkdirSync(dirname(liveReportFile), { recursive: true })
  writeFileSync(liveReportFile, JSON.stringify(liveReport, null, 2) + '\n')
}
function writeReport(status, error, logsPath) {
  mkdirSync(dirname(reportFile), { recursive: true })
  writeFileSync(reportFile, JSON.stringify({ status, startedAt, endedAt: new Date().toISOString(), checkpoints,
    // Do not put exception messages, connection information or fixture credentials in reports.
    ...(error ? { failure: { name: error.name || 'Error', lastCompletedCheckpoint: checkpoints.at(-1)?.label || null } } : {}),
    ...(logsPath ? { logsPath } : {}),
    ...(liveReport ? { liveTokenPlan: liveReport } : {}),
  }, null, 2) + '\n')
}
process.once('uncaughtException', error => {
  try { writeReport('failed', error) } catch { /* Preserve the initial diagnostic if report writing fails. */ }
  console.error(redact(error.stack || error))
  process.exitCode = 1
})
if (process.argv.includes('--help')) {
  console.log('See tests/integration/README.md. Required: Node 24+, JDK 21+, standalone release JAR, loopback PostgreSQL admin credentials, STUDIO_TEST_ALLOW_DATABASE_CREATE=true. Java dependencies come from the JAR itself. Optional real generation: --live-token-plan requires STUDIO_LIVE_PROVIDER_TEST=true, STUDIO_LIVE_TOKEN_PLAN_KEY and an explicit STUDIO_TOKEN_PLAN_DOWNLOAD_HOSTS list.')
  process.exit(0)
}
assert.ok(process.argv.slice(2).every(argument => ['--live-token-plan', '--billing-only', '--email-only', '--reference-only'].includes(argument)), 'Unknown integration argument')
const liveTokenPlan = process.argv.includes('--live-token-plan')
assert.ok([billingOnly, emailOnly, referenceOnly, liveTokenPlan].filter(Boolean).length <= 1, 'Select at most one integration mode')
const approvedLiveDownloadHosts = new Set([
  'dashscope-result-sz.oss-cn-shenzhen.aliyuncs.com',
  'dashscope-result-sh.oss-cn-shanghai.aliyuncs.com',
  'dashscope-result-bj.oss-cn-beijing.aliyuncs.com',
  'dashscope-result-wlcb.oss-cn-wulanchabu.aliyuncs.com',
  'dashscope-a717.oss-accelerate.aliyuncs.com',
])
let liveDownloadHosts = []
if (liveTokenPlan) {
  assert.equal(process.env.STUDIO_LIVE_PROVIDER_TEST, 'true', 'Live provider testing requires STUDIO_LIVE_PROVIDER_TEST=true')
  liveTokenPlanKey = process.env.STUDIO_LIVE_TOKEN_PLAN_KEY || ''
  delete process.env.STUDIO_LIVE_TOKEN_PLAN_KEY
  assert.ok(/^[!-~]{8,8191}$/.test(liveTokenPlanKey), 'Live provider testing requires a valid STUDIO_LIVE_TOKEN_PLAN_KEY in the parent environment')
  liveDownloadHosts = (process.env.STUDIO_TOKEN_PLAN_DOWNLOAD_HOSTS || '').split(',').map(host => host.trim()).filter(Boolean)
  assert.ok(liveDownloadHosts.length > 0 && liveDownloadHosts.every(host => approvedLiveDownloadHosts.has(host)),
    'Live downloads require an explicit list of approved exact Token Plan result hosts (sz/sh/bj/wlcb/a717)')
} else {
  // Even an accidentally inherited test secret cannot reach the ordinary regression children.
  delete process.env.STUDIO_LIVE_TOKEN_PLAN_KEY
}
assert.ok(Number(process.versions.node.split('.')[0]) >= 24, 'Node.js 24 or newer is required')
assert.equal(process.env.STUDIO_TEST_ALLOW_DATABASE_CREATE, 'true', 'Set STUDIO_TEST_ALLOW_DATABASE_CREATE=true only for a disposable test PostgreSQL environment')
const required = name => {
  const value = process.env[name]
  assert.ok(value, `Missing ${name}; see tests/integration/README.md`)
  return value
}
const adminUser = required('STUDIO_TEST_DB_USER')
const adminPassword = required('STUDIO_TEST_DB_PASSWORD')
const adminJdbc = process.env.STUDIO_TEST_JDBC_URL || `jdbc:postgresql://${process.env.STUDIO_TEST_DB_HOST || '127.0.0.1'}:${process.env.STUDIO_TEST_DB_PORT || '5432'}/${process.env.STUDIO_TEST_ADMIN_DATABASE || 'postgres'}`
assert.ok(adminJdbc.startsWith('jdbc:postgresql://'), 'Use a PostgreSQL JDBC URL with an explicit loopback host')
const databaseUrl = new URL(adminJdbc.slice('jdbc:'.length))
assert.ok(['127.0.0.1', 'localhost', '[::1]'].includes(databaseUrl.hostname), 'Integration PostgreSQL must be on loopback')
assert.ok(!databaseUrl.username && !databaseUrl.password && databaseUrl.pathname.length > 1 && !databaseUrl.hash, 'Place credentials in STUDIO_TEST_DB_USER/PASSWORD and specify an administrative database')
for (const key of databaseUrl.searchParams.keys()) {
  assert.ok(['sslmode', 'connectTimeout', 'socketTimeout', 'ApplicationName'].includes(key), `Unsupported JDBC option ${key}; fixture must not redirect connections`)
}
const jarSource = resolve(process.env.STUDIO_TEST_BACKEND_JAR || (existsSync(join(root, 'artifacts/backend/studio-backend.jar'))
  ? join(root, 'artifacts/backend/studio-backend.jar') : join(root, 'backend/target/studio-backend-0.1.0-SNAPSHOT.jar')))
assert.ok(existsSync(jarSource) && statSync(jarSource).size > 5_000_000, 'Build the executable backend JAR first: ./scripts/build.ps1')
const javaTool = name => process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', name + (process.platform === 'win32' ? '.exe' : '')) : name
const java = javaTool('java')
const javac = javaTool('javac')
const jarTool = javaTool('jar')
const work = mkdtempSync(join(tmpdir(), 'guangxu-integration-'))
const suffix = randomBytes(6).toString('hex')
if (liveTokenPlan) {
  liveReportFile = join(root, 'artifacts/test-results/token-plan-live', suffix, 'report.json')
  liveReport = { status: 'pending', stage: 'ordinary-regression', startedAt, completedStages: [], results: [],
    downloadHosts: [...new Set(liveDownloadHosts)].sort(), report: 'artifacts/test-results/token-plan-live/' + suffix + '/report.json' }
  writeLiveReport()
}
const database = 'guangxu_test_' + suffix
databaseUrl.pathname = '/' + database
const testJdbc = 'jdbc:' + databaseUrl.href
const password = randomBytes(24).toString('base64url') + '!aA7'
const rolePassword = randomBytes(32).toString('hex')
const children = new Set()
const emptySecrets = join(work, 'empty-provider-secrets')
const media = join(work, 'media')
const classes = join(work, 'fixtures')
for (const path of [emptySecrets, media, classes]) mkdirSync(path)
const jar = join(work, 'studio-backend.jar')
copyFileSync(jarSource, jar)
let classpath
// Do not inherit production STUDIO_* configuration or vendor credentials into test processes.
const cleanEnvironment = Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith('STUDIO_') && !key.startsWith('DEEPSEEK_')))
const fixtureEnv = {
  ...cleanEnvironment,
  STUDIO_TEST_ALLOW_DATABASE_CREATE: 'true', STUDIO_TEST_JDBC_URL: adminJdbc,
  STUDIO_TEST_DB_USER: adminUser, STUDIO_TEST_DB_PASSWORD: adminPassword,
  STUDIO_TEST_DATABASE: database, STUDIO_TEST_DATABASE_JDBC_URL: testJdbc,
  STUDIO_TEST_RUN_SUFFIX: suffix, STUDIO_TEST_ROLE_PASSWORD: rolePassword,
  STUDIO_TEST_GRANTS_FILE: join(root, 'deploy/release/database-grants.sql'),
}
const roleNames = { 'user-api': 'studio_user_api', 'admin-api': 'studio_admin_api', worker: 'studio_worker',
  'provision-user': 'studio_provision_user', 'provision-admin': 'studio_provision_admin' }
const scope = profile => roleNames[profile] ? { STUDIO_DB_USER: `${roleNames[profile]}_${suffix}`, STUDIO_DB_PASSWORD: rolePassword } : {}
let environment
let fixtureCompiled = false
let databaseAttempted = false
let passed = false
let failure

function command(executable, args, { input, env = fixtureEnv, timeout = 90_000 } = {}) {
  const result = spawnSync(executable, args, { cwd: work, env, input, encoding: 'utf8', windowsHide: true, timeout, maxBuffer: 8 * 1024 * 1024 })
  if (result.status !== 0) throw new Error(`${executable.split(/[\\/]/).at(-1)} failed: ${result.error?.message || ''}\n${result.stderr || ''}${result.stdout || ''}`)
  return result.stdout.trim()
}
const javaDnsOptions = process.env.STUDIO_TEST_JAVA_HOSTS_FILE
  ? ['-Djdk.net.hosts.file=' + resolve(process.env.STUDIO_TEST_JAVA_HOSTS_FILE)] : []
const javaCommand = (args, options) => command(java, [...javaDnsOptions, ...args], options)
const fixture = (action, ...args) => javaCommand(['-cp', classpath, 'FixtureDatabase', action, ...args])
const cli = (profile, extra = {}) => javaCommand(['-jar', jar, '--spring.profiles.active=release,' + profile], { env: { ...environment, ...scope(profile), ...extra } })

async function freePorts(count) {
  const servers = []
  try {
    for (let index = 0; index < count; index++) {
      const server = createServer()
      await new Promise((accept, reject) => { server.once('error', reject); server.listen(0, '127.0.0.1', accept) })
      servers.push(server)
    }
    return servers.map(server => server.address().port)
  } finally {
    await Promise.all(servers.map(server => new Promise(resolve => server.close(resolve))))
  }
}

function start(profile, port, extra = {}, local = false) {
  const profiles = local ? `release,local,${profile}` : `release,${profile}`
  const child = spawn(java, [...javaDnsOptions, '-jar', jar, '--spring.profiles.active=' + profiles], {
    cwd: work, env: { ...environment, ...scope(profile), ...extra, STUDIO_BACKEND_PORT: String(port) },
    windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'],
  })
  child.launchError = null
  child.on('error', error => { child.launchError = error })
  children.add(child)
  const log = join(work, `${local ? 'local-' : ''}${profile}.log`)
  for (const stream of [child.stdout, child.stderr]) stream.on('data', data => appendFileSync(log, data))
  return child
}
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms))
async function stop(child) {
  if (!child || !children.has(child)) return
  if (child.exitCode === null && child.signalCode === null) {
    const closed = new Promise(resolve => child.once('close', resolve))
    child.kill('SIGTERM')
    let timeout
    await Promise.race([closed, new Promise(resolve => { timeout = setTimeout(resolve, 10_000) })])
    clearTimeout(timeout)
    if (child.exitCode === null && child.signalCode === null) {
      child.kill('SIGKILL')
      let killTimeout
      await Promise.race([closed, new Promise((_, reject) => { killTimeout = setTimeout(() => reject(new Error('Unable to stop test child')), 5_000) })])
      clearTimeout(killTimeout)
    }
  }
  children.delete(child)
}
async function wait(predicate, description, timeout = 45_000) {
  const end = Date.now() + timeout
  let lastError
  while (Date.now() < end) {
    for (const child of children) {
      if (child.launchError) throw child.launchError
      if (child.exitCode !== null || child.signalCode !== null) throw new Error(`Test Java process exited early (${child.exitCode ?? child.signalCode}); see logs in ${work}`)
    }
    try { const value = await predicate(); if (value) return value } catch (error) { lastError = error }
    await sleep(250)
  }
  throw new Error(`Timed out: ${description}${lastError ? ': ' + lastError.message : ''}`)
}

function client(base, prefix, gatewayToken, email) {
  let cookie
  const call = async (path, options = {}) => {
    // Synchronous Java fixtures can block Node past the server's connection idle timeout.
    const headers = { Origin: base, Connection: 'close', ...options.headers }
    if (email) headers['X-Studio-Gateway-Assertion'] = gatewayToken(email)
    if (options.body !== undefined) headers['Content-Type'] = 'application/json'
    if (options.binaryBody !== undefined && !headers['Content-Type']) headers['Content-Type'] = 'application/octet-stream'
    if (cookie) headers.Cookie = cookie
    const method = options.method || 'GET'
    let response
    try {
      response = await fetch(base + prefix + path, { method, headers,
        body: options.binaryBody ?? (options.body === undefined ? undefined : JSON.stringify(options.body)),
        signal: AbortSignal.timeout(12_000), redirect: 'error' })
    } catch (error) {
      const cause = error.cause
      const detail = [error.message, cause?.code, cause?.message].filter(Boolean).join(' / ')
      throw new Error(`${method} ${prefix}${path.split('?')[0]} failed: ${detail}`, { cause: error })
    }
    const setCookie = response.headers.get('set-cookie')
    if (setCookie) { cookie = setCookie.split(';', 1)[0]; call.lastSetCookie = setCookie }
    let bytes
    if (options.maxBytes !== undefined) {
      let length = 0
      const chunks = []
      for await (const chunk of response.body) {
        length += chunk.length
        assert.ok(length <= options.maxBytes, 'Live media response exceeds its byte limit')
        chunks.push(chunk)
      }
      bytes = Buffer.concat(chunks, length)
    } else bytes = Buffer.from(await response.arrayBuffer())
    // Avoid allocating a second, large UTF-8 copy of a video returned by the media endpoint.
    let value = null
    if (!options.raw || /(?:application\/json|\+json)/i.test(response.headers.get('content-type') || '')) {
      value = bytes.toString('utf8')
      try { value = JSON.parse(value) } catch { /* Empty/non-JSON error responses stay text. */ }
    }
    if (options.status !== undefined) assert.equal(response.status, options.status, `${path}: ${typeof value === 'string' ? value : JSON.stringify(value)}`)
    else if (!options.raw) assert.ok(response.ok, `${path}: ${JSON.stringify(value)}`)
    return options.raw ? { status: response.status, value, headers: response.headers, bytes } : value
  }
  call.cookie = () => cookie
  return call
}
const post = (body, status, key) => ({ method: 'POST', body, status, headers: key ? { 'Idempotency-Key': key } : undefined })
const checkpoint = message => {
  checkpoints.push({ label: message, completedAt: new Date().toISOString() })
  console.log('PASS ' + message)
}

function liveStage(stage, completed = false) {
  liveReport.stage = stage
  if (completed) liveReport.completedStages.push({ stage, completedAt: new Date().toISOString() })
  writeLiveReport()
  console.log((completed ? 'PASS ' : 'LIVE ') + 'Token Plan: ' + stage)
}
function liveError(code, message) {
  return Object.assign(new Error(message), { code })
}
function ledgerSnapshot() {
  return Object.fromEntries(fixture('ledger').split(/\r?\n/).filter(Boolean).map(line => {
    const [operation, count, amount] = line.split(' ')
    assert.ok(/^(GRANT|HOLD|CAPTURE|RELEASE)$/.test(operation), 'Unexpected ledger operation')
    return [operation, { count: Number(count), amount: Number(amount) }]
  }))
}
function ledgerDelta(before, after) {
  return Object.fromEntries(['GRANT', 'HOLD', 'CAPTURE', 'RELEASE'].map(operation => [operation, {
    count: (after[operation]?.count || 0) - (before[operation]?.count || 0),
    amount: (after[operation]?.amount || 0) - (before[operation]?.amount || 0),
  }]))
}
function mediaExtension(type, bytes) {
  if (type === 'IMAGE') {
    if (bytes.length >= 8 && bytes.subarray(0, 8).equals(Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]))) return 'png'
    if (bytes.length >= 3 && bytes[0] === 255 && bytes[1] === 216 && bytes[2] === 255) return 'jpg'
    if (bytes.length >= 12 && bytes.toString('ascii', 0, 4) === 'RIFF' && bytes.toString('ascii', 8, 12) === 'WEBP') return 'webp'
  } else if (bytes.length >= 12 && bytes.toString('ascii', 4, 8) === 'ftyp') {
    return bytes.toString('ascii', 8, 12) === 'qt  ' ? 'mov' : 'mp4'
  }
  throw liveError('LIVE_MEDIA_FORMAT_INVALID', 'Generated media failed its signature check')
}
async function awaitLiveTask(user, id, type, result) {
  const started = Date.now()
  const deadline = started + 7 * 60_000
  let lastProgress = 0
  let lastStatus = null
  while (Date.now() < deadline) {
    let task
    try { task = await user('/generation/tasks/' + id) }
    catch (error) {
      // GET status polling may recover from a transport timeout; billable POSTs are never retried.
      if (!['TimeoutError', 'AbortError', 'TypeError'].includes(error.name)) throw error
      result.statusReadFailures = (result.statusReadFailures || 0) + 1
      await sleep(Math.min(2000, Math.max(0, deadline - Date.now())))
      continue
    }
    assert.equal(task.id, id, 'Live task ID changed')
    result.status = task.status
    if (task.errorCode) result.errorCode = /^[A-Z][A-Z0-9_]{0,63}$/.test(task.errorCode) ? task.errorCode : 'UNRECOGNIZED_TASK_ERROR'
    writeLiveReport()
    if (task.status === 'SUCCEEDED') return task
    if (['FAILED', 'CANCELED'].includes(task.status)) {
      throw liveError(result.errorCode || 'LIVE_TASK_' + task.status, 'Real ' + type.toLowerCase() + ' generation did not succeed')
    }
    assert.ok(['QUEUED', 'RUNNING'].includes(task.status), 'Unexpected live task state')
    if (lastStatus !== task.status || Date.now() - lastProgress >= 30_000) {
      console.log('LIVE Token Plan ' + type + ': ' + task.status + ' (' + Math.floor((Date.now() - started) / 1000) + 's)')
      lastStatus = task.status
      lastProgress = Date.now()
    }
    await sleep(Math.min(2000, Math.max(0, deadline - Date.now())))
  }
  throw liveError('LIVE_TASK_POLL_TIMEOUT', 'Real generation exceeded the seven-minute status polling limit')
}
async function runLiveTokenPlan({ admin, publisher, user, other, providerId, providerAlias, imageRevision, videoRevision, workerPort, email }) {
  let baseline
  liveReport.startedGenerationAt = new Date().toISOString()
  liveReport.status = 'running'
  try {
    liveStage('provider.enable')
    let provider = (await admin('/ai/providers')).find(item => item.alias === providerAlias)
    assert.ok(provider, 'Live provider fixture is missing')
    provider = await admin('/ai/providers/' + providerId + '/update', post({
      name: 'Live Token Plan Integration', apiMode: 'TOKEN_PLAN', baseUrl: 'https://token-plan.maas.qianwenaiapi.com',
      enabled: true, version: provider.version, reason: 'Explicitly authorized one-image one-video integration run',
    }))
    liveStage('provider.credential')
    provider = await admin('/ai/providers/' + providerId + '/credential', post({
      apiKey: liveTokenPlanKey, version: provider.version, reason: 'Explicitly authorized temporary live integration credential',
    }))
    assert.equal(provider.keyConfigured, true, 'Live provider credential was not stored')
    assert.ok(!JSON.stringify(provider).includes(liveTokenPlanKey), 'Credential unexpectedly appeared in provider response')
    assert.ok(!JSON.stringify(await admin('/ai/providers')).includes(liveTokenPlanKey), 'Credential unexpectedly appeared in provider list')
    liveStage('models.independent-publication')
    for (const revision of [imageRevision, videoRevision]) {
      await publisher('/model-revisions/' + revision.id + '/publish', post({ reason: 'Independent review for authorized live integration' }))
    }
    const image = (await user('/generation/models?type=IMAGE')).find(item => item.name === '测试生成图片ai')
    const video = (await user('/generation/models?type=VIDEO')).find(item => item.name === '测试生成视频ai')
    assert.ok(image && video, 'Live models were not published to the user catalogue')
    assert.equal((await user('/me')).credits, 0, 'Unexpected wallet balance before the isolated live grant')
    baseline = ledgerSnapshot()
    await admin('/wallet-adjustments', post({ email, credits: 2, reason: 'Two one-point live integration tasks only' }, 200, randomUUID()))
    assert.equal((await user('/me')).credits, 2, 'Live test credits were not granted')
    liveStage('provider-and-models-ready', true)
    // No real API Key is passed to this process. The worker reads the encrypted credential from the isolated DB.
    const worker = start('worker', workerPort, { STUDIO_TOKEN_PLAN_DOWNLOAD_HOSTS: liveDownloadHosts.join(','),
      SPRING_MAIN_WEB_APPLICATION_TYPE: 'servlet' })
    await wait(async () => {
      const health = await fetch(`http://127.0.0.1:${workerPort}/actuator/health`, { signal: AbortSignal.timeout(12_000) })
      return health.ok
    }, 'live worker startup')
    liveStage('worker.ready', true)
    for (const specification of [
      { type: 'IMAGE', model: image, name: '测试生成图片ai', params: { ratio: '1:1', quality: '1K', quantity: 1 },
        prompt: 'A simple white ceramic cup on a plain pale blue studio background, soft daylight, product photography, no text.' },
      { type: 'VIDEO', model: video, name: '测试生成视频ai', params: { ratio: '16:9', quality: '480P', duration: 4, quantity: 1 },
        prompt: 'A white ceramic cup on a plain pale blue studio table, gentle slow camera movement, soft daylight, product film, no text.' },
    ]) {
      const result = { type: specification.type, name: specification.name, status: 'NOT_SUBMITTED', params: specification.params }
      liveReport.results.push(result)
      liveStage(specification.type.toLowerCase() + '.quote')
      const quote = await user('/generation/quotes', post({ type: specification.type, mode: specification.model.mode, modelId: specification.model.id,
        prompt: specification.prompt, params: specification.params }))
      assert.equal(quote.points, 1, 'Live model must cost exactly one test point')
      liveStage(specification.type.toLowerCase() + '.submit')
      const submitted = await user('/generation/tasks', post({ quoteId: quote.quoteId }, 202, randomUUID()))
      assert.match(submitted.id, /^[0-9a-f-]{36}$/i, 'Live submission did not return a task ID')
      result.taskId = submitted.id
      result.status = submitted.status
      result.submittedAt = new Date().toISOString()
      liveStage(specification.type.toLowerCase() + '.poll')
      await awaitLiveTask(user, submitted.id, specification.type, result)
      result.completedAt = new Date().toISOString()
      liveStage(specification.type.toLowerCase() + '.owner-and-media')
      await other('/generation/tasks/' + submitted.id, { status: 404 })
      await other('/generation/tasks/' + submitted.id + '/media/0', { status: 404 })
      const delivered = await user('/generation/tasks/' + submitted.id + '/media/0', {
        raw: true, status: 200, maxBytes: (specification.type === 'IMAGE' ? 32 : 128) * 1024 * 1024,
      })
      assert.ok(delivered.bytes.length > 12, 'Generated media is empty or truncated')
      const extension = mediaExtension(specification.type, delivered.bytes)
      const filename = specification.type.toLowerCase() + '.' + extension
      const artifact = join(dirname(liveReportFile), filename)
      writeFileSync(artifact, delivered.bytes)
      result.bytes = delivered.bytes.length
      result.contentType = delivered.headers.get('content-type')?.split(';', 1)[0] || null
      result.artifact = 'artifacts/test-results/token-plan-live/' + suffix + '/' + filename
      result.ownerOnly = true
      result.status = 'VERIFIED'
      assert.equal((await user('/me')).credits, specification.type === 'IMAGE' ? 1 : 0, 'Unexpected live task charge')
      liveStage(specification.type.toLowerCase() + '.verified', true)
    }
    liveStage('billing.verify')
    liveReport.ledgerDelta = ledgerDelta(baseline, ledgerSnapshot())
    assert.deepEqual(liveReport.ledgerDelta, { GRANT: { count: 1, amount: 2 }, HOLD: { count: 2, amount: 2 },
      CAPTURE: { count: 2, amount: 2 }, RELEASE: { count: 0, amount: 0 } }, 'Live tasks did not settle exactly once')
    liveReport.finalAvailableCredits = (await user('/me')).credits
    await stop(worker)
    liveReport.status = 'passed'
    liveReport.completedAt = new Date().toISOString()
    liveStage('complete', true)
    checkpoint('explicit opt-in live Token Plan image/video, owned media downloads and exact two-point settlement')
  } catch (error) {
    liveReport.status = 'failed'
    liveReport.failedAt = new Date().toISOString()
    liveReport.failure = { stage: liveReport.stage, name: error.name || 'Error',
      code: typeof error.code === 'string' && /^[A-Z][A-Z0-9_]{0,63}$/.test(error.code) ? error.code : 'LIVE_STAGE_FAILED' }
    try {
      liveReport.finalAvailableCredits = (await user('/me')).credits
      if (baseline) liveReport.ledgerDelta = ledgerDelta(baseline, ledgerSnapshot())
    } catch { /* Keep the original failure and any already exported media. */ }
    writeLiveReport()
    throw error
  }
}

try {
  verification: {
  command(jarTool, ['xf', jar, 'BOOT-INF/classes', 'BOOT-INF/lib'])
  const libraries = readdirSync(join(work, 'BOOT-INF/lib')).filter(name => name.endsWith('.jar')).sort()
  assert.ok(libraries.some(name => name.startsWith('postgresql-')), 'Standalone backend JAR must contain its PostgreSQL JDBC driver')
  classpath = [classes, join(work, 'BOOT-INF/classes'), ...libraries.map(name => join(work, 'BOOT-INF/lib', name))].join(delimiter)
  command(javac, ['-encoding', 'UTF-8', '-cp', classpath, '-d', classes,
    join(here, 'FixtureDatabase.java'), join(here, 'FixturePassword.java'), join(here, 'com/guangxu/studio/release/core/JobFinishFixture.java'),
    join(here, 'com/guangxu/studio/release/text/PromptOptimizationFixture.java'),
    join(here, 'com/guangxu/studio/release/core/ManagedProviderFixture.java'),
    join(here, 'com/guangxu/studio/release/core/QuoteLimitsFixture.java'),
    join(here, 'com/guangxu/studio/release/core/VideoReferenceFixture.java'),
    join(here, 'com/guangxu/studio/release/core/HighSpeedDispatchFixture.java'),
    join(here, 'com/guangxu/studio/release/text/ManagedPromptFixture.java'),
    join(here, 'com/guangxu/studio/release/text/PromptIdempotencyFixture.java'),
    join(here, 'com/guangxu/studio/release/provider/TokenPlanFixture.java'),
    join(here, 'com/guangxu/studio/release/provider/ExternalMediaFixture.java'),
    join(here, 'com/guangxu/studio/release/provider/VideoSegmentFixture.java'),
    join(here, 'com/guangxu/studio/release/provider/CommerceVideoFixture.java'),
    join(here, 'com/guangxu/studio/release/provider/AudioAssetFixture.java'),
    join(here, 'com/guangxu/studio/release/provider/CommerceImageFixture.java'),
    join(here, 'com/guangxu/studio/release/provider/RegionImageFixture.java'),
    join(here, 'com/guangxu/studio/release/RequestBodyLimitFixture.java'),
    join(here, 'com/guangxu/studio/release/auth/LocalAdminLoginFixture.java'),
    join(root, 'backend/src/test/java/com/guangxu/studio/release/LocalAccessChecks.java')])
  fixtureCompiled = true
  const segmentFfmpeg = focused ? null : videoSegmentFfmpeg()
  if (!focused) {
  javaCommand(['-cp', classpath, 'com.guangxu.studio.release.RequestBodyLimitFixture'])
  javaCommand(['-cp', classpath, 'com.guangxu.studio.release.core.ManagedProviderFixture'])
  javaCommand(['-cp', classpath, 'com.guangxu.studio.release.provider.TokenPlanFixture'])
  javaCommand(['-cp', classpath, 'com.guangxu.studio.release.core.VideoReferenceFixture'])
  javaCommand(['-cp', classpath, 'com.guangxu.studio.release.provider.ExternalMediaFixture'])
  if (segmentFfmpeg) {
    javaCommand(['-cp', classpath, 'com.guangxu.studio.release.provider.VideoSegmentFixture', segmentFfmpeg, work])
    checkpoint('FFmpeg segment boundaries, original audio and native Token Plan reference_video payload')
    javaCommand(['-cp', classpath, 'com.guangxu.studio.release.provider.CommerceVideoFixture', segmentFfmpeg, work])
    javaCommand(['-cp', classpath, 'com.guangxu.studio.release.provider.AudioAssetFixture', segmentFfmpeg])
    checkpoint('FFmpeg commerce composition, timed captions, logo transparency and soundtrack mixing in landscape and portrait')
  } else console.log('SKIP video segment media fixture (full FFmpeg is unavailable)')
  javaCommand(['-cp', classpath, 'com.guangxu.studio.release.provider.CommerceImageFixture', work])
  checkpoint('image brand rendering, transparent logo and output dimensions')
  javaCommand(['-cp', classpath, 'com.guangxu.studio.release.provider.RegionImageFixture'])
  checkpoint('chunked/reader body limits, pinned-IP media transport, cipher and native Token Plan protocol fixtures')
  javaCommand(['-cp', classpath, 'com.guangxu.studio.release.LocalAccessChecks'])
  checkpoint('local admin allowlist and access boundary checks; production gateway remains required')
  }
  const hash = javaCommand(['-cp', classpath, 'FixturePassword'], { input: password })
  assert.match(hash, /^\$2[aby]\$12\$/)
  const { privateKey, publicKey } = generateKeyPairSync('rsa', { modulusLength: 2048 })
  const publicKeyPath = join(work, 'gateway-public.pem')
  writeFileSync(publicKeyPath, publicKey.export({ type: 'spki', format: 'pem' }))
  const issuer = 'https://fixture-access.example.test'
  const audience = 'guangxu-integration-' + suffix
  const gatewayToken = (email, overrides = {}) => {
    const now = Math.floor(Date.now() / 1000)
    const encode = value => Buffer.from(JSON.stringify(value)).toString('base64url')
    const content = encode({ alg: 'RS256', typ: 'JWT' }) + '.' + encode({ iss: issuer, aud: audience, sub: email,
      email, email_verified: true, amr: ['pwd', 'mfa'], iat: now - 1, exp: now + 120, ...overrides })
    return content + '.' + sign('RSA-SHA256', Buffer.from(content), privateKey).toString('base64url')
  }
  const [userPort, adminPort, workerPort, localUserPort] = await freePorts(4)
  const userBase = `http://127.0.0.1:${userPort}`
  const adminBase = `http://127.0.0.1:${adminPort}`
  environment = { ...fixtureEnv, STUDIO_JDBC_URL: testJdbc, STUDIO_DB_USER: adminUser, STUDIO_DB_PASSWORD: adminPassword,
    STUDIO_DB_POOL_SIZE: '4',
    STUDIO_BIND_ADDRESS: '127.0.0.1', STUDIO_USER_ORIGIN: userBase, STUDIO_ADMIN_ORIGIN: adminBase,
    STUDIO_GATEWAY_ISSUER: issuer, STUDIO_GATEWAY_AUDIENCE: audience, STUDIO_GATEWAY_PUBLIC_KEY_FILE: publicKeyPath,
    STUDIO_ADMIN_REF_KEY: randomBytes(32).toString('base64'), STUDIO_PROVIDER_ALIASES: 'ark-fixture', STUDIO_ARK_ALIASES: 'ark-fixture',
    STUDIO_PROVIDER_MASTER_KEY: randomBytes(32).toString('base64'),
    STUDIO_ARK_DOWNLOAD_HOSTS: 'example.test', STUDIO_PROVIDER_SECRET_DIR: emptySecrets, STUDIO_MEDIA_DIR: media,
    STUDIO_PROMPT_OPTIMIZATION_ENABLED: 'true', STUDIO_VOICE_DRAFT_MODEL: 'no-live-voice-draft-in-regression',
    STUDIO_RELEASE_QUOTE_CLEANUP_DELAY_MS: '3600000' }
  databaseAttempted = true
  fixture('prepare')
  cli('migrate')
  fixture('grants')
  fixture('permissions')
  fixture('quote-reference-integrity')
  checkpoint('quote reference constraint accepts direct first frames and rejects incomplete optimizer or mixed reference inputs')
  if (!focused) {
  javaCommand(['-cp', classpath, 'com.guangxu.studio.release.core.HighSpeedDispatchFixture'], { env: { ...environment, ...scope('worker') } })
  checkpoint('cross-worker high-speed image and video capacity, deferred-video slots and stage timing')
  javaCommand(['-cp', classpath, 'com.guangxu.studio.release.auth.LocalAdminLoginFixture'], { env: { ...environment, ...scope('admin-api') } })
  checkpoint('local primary/publisher authentication, independent sessions and administrator allowlist')
  javaCommand(['-cp', classpath, 'com.guangxu.studio.release.text.PromptOptimizationFixture', 'database'], { env: { ...environment, ...scope('user-api') } })
  javaCommand(['-cp', classpath, 'com.guangxu.studio.release.core.ManagedProviderFixture', 'database'], { env: { ...environment, ...scope('admin-api') } })
  javaCommand(['-cp', classpath, 'com.guangxu.studio.release.core.QuoteLimitsFixture'], { env: { ...environment, ...scope('user-api') } })
  javaCommand(['-cp', classpath, 'com.guangxu.studio.release.text.ManagedPromptFixture', 'database'], { env: { ...environment, ...scope('user-api') } })
  javaCommand(['-cp', classpath, 'com.guangxu.studio.release.text.PromptIdempotencyFixture', 'database'], { env: { ...environment, ...scope('user-api') } })
  checkpoint('prompt input/response bounds, sanitized errors and cross-instance transactional limits')
  checkpoint('provider/key snapshot race, bounded quote creation/cleanup and encrypted prompt request idempotency')
  checkpoint('Flyway migrations and five isolated database roles')
  }
  const adminEmail = 'admin@example.test'
  const publisherEmail = 'publisher@example.test'
  const supportEmail = 'support@example.test'
  const email = 'core@example.test'
  const otherEmail = 'core-other@example.test'
  const settingsEmail = 'settings@example.test'
  const buyerEmail = 'billing@example.test'
  for (const [account, role] of [[adminEmail, 'ADMIN'], [publisherEmail, 'PUBLISHER'], [supportEmail, 'SUPPORT']]) cli('provision-admin', {
    STUDIO_BOOTSTRAP_ADMIN_EMAIL: account, STUDIO_BOOTSTRAP_ADMIN_NAME: account.split('@')[0],
    STUDIO_BOOTSTRAP_ADMIN_PASSWORD_HASH: hash, STUDIO_BOOTSTRAP_ADMIN_ROLE: role })
  for (const [account, name] of [[email, 'Core Test'], [otherEmail, 'Another Account'], [settingsEmail, 'Settings Account'],
      [buyerEmail, 'Billing Buyer']]) cli('provision-user', {
    STUDIO_BOOTSTRAP_USER_EMAIL: account, STUDIO_BOOTSTRAP_USER_NAME: name, STUDIO_BOOTSTRAP_USER_PASSWORD_HASH: hash })
  const billingSecret = randomBytes(32)
  start('user-api', userPort, { STUDIO_BILLING_SANDBOX_ENABLED: 'true',
    STUDIO_BILLING_SANDBOX_SECRET: billingSecret.toString('base64'), STUDIO_BILLING_GIFTS: 'FREE:100:200' })
  start('admin-api', adminPort)
  const user = client(userBase, '/api/v1', gatewayToken)
  const other = client(userBase, '/api/v1', gatewayToken)
  const admin = client(adminBase, '/api/admin/v1', gatewayToken, adminEmail)
  const publisher = client(adminBase, '/api/admin/v1', gatewayToken, publisherEmail)
  const support = client(adminBase, '/api/admin/v1', gatewayToken, supportEmail)
  await wait(async () => (await user('/generation/models', { raw: true })).status === 200, 'user API startup')
  await wait(async () => (await admin('/provider-aliases', { raw: true })).status === 401, 'admin API startup')
  const localBase = `http://127.0.0.1:${localUserPort}`
  const checkEmail = async () => {
    await verifyEmailAuth({
      launch: options => start('user-api', localUserPort, {
        STUDIO_USER_ORIGIN: localBase, STUDIO_LOCAL_ADMIN_EMAIL: adminEmail, ...options,
      }, true),
      wait, stop, newClient: () => client(localBase, '/api/v1'), admin,
      expire: (address, purpose) => fixture('expire-email-code', address, purpose),
      internalEmail: otherEmail, internalPassword: password,
    })
    checkpoint('public email registration, SMTP verification, one-point award, recovery, expiry and session revocation')
  }
  if (emailOnly) {
    await admin('/auth/login', post({ email: adminEmail, password }))
    await checkEmail()
    passed = true
    break verification
  }
  const buyer = client(userBase, '/api/v1')
  const billingOther = client(userBase, '/api/v1')
  await buyer('/auth/login', post({ email: buyerEmail, password }))
  await billingOther('/auth/login', post({ email: otherEmail, password }))
  if (!referenceOnly) {
    await verifyBilling({ buyer, other: billingOther, anonymous: client(userBase, '/api/v1'), secret: billingSecret })
    checkpoint('sandbox checkout, signatures, payment replays, enterprise, old balance refund and refill')
  }
  if (billingOnly) {
    await admin('/auth/login', post({ email: adminEmail, password }))
    await publisher('/auth/login', post({ email: publisherEmail, password }))
    await verifyEnterpriseVideoQuote({ buyer, other: billingOther, admin, publisher })
    checkpoint('paid and free video quotes, configured combinations, scoped access, credit reservation, admin reconciliation')
    await verifyProductionUpload({
      newClient: () => client(localBase, '/api/v1'),
      launch: () => start('user-api', localUserPort, { STUDIO_USER_ORIGIN: localBase, STUDIO_REFERENCE_IMAGE_UPLOAD: 'true' }),
      wait, stop, email, otherEmail, password,
    })
    checkpoint('release reference upload, Secure cookies, typed image bytes, and 2 MiB round trip')
    await verifyStaffAndProviderManagement({ admin, publisher, adminEmail, publisherEmail, password })
    checkpoint('staff role transitions, revoked old sessions, and referenced provider deletion guard')
    passed = true
    break verification
  }
  assert.notEqual((await user('/generation/capabilities')).referenceImageUpload, true)
  await user('/assets/reference-images', { status: 404 })
  if (!referenceOnly) {
  await verifyLocalReferenceImages({
    newClient: () => client(localBase, '/api/v1'),
    launch: () => start('user-api', localUserPort, { STUDIO_USER_ORIGIN: localBase, STUDIO_LOCAL_ADMIN_EMAIL: adminEmail }, true),
    wait, stop, email, otherEmail, password,
  })
  checkpoint('local reference upload, owner-only access, private persistence, size and retention limits; production route absent')
  }
  const anonymousAdmin = client(adminBase, '/api/admin/v1', gatewayToken)
  assert.equal((await anonymousAdmin('/me', { raw: true, status: 401 })).value.code, 'GATEWAY_REQUIRED')
  const noMfa = client(adminBase, '/api/admin/v1', address => gatewayToken(address, { amr: ['pwd'] }), adminEmail)
  assert.equal((await noMfa('/me', { raw: true, status: 401 })).value.code, 'GATEWAY_REQUIRED')
  const wrongAudience = client(adminBase, '/api/admin/v1', address => gatewayToken(address, { aud: 'wrong' }), adminEmail)
  await wrongAudience('/me', { status: 401 })
  await user('/wallet', { status: 401 })
  await user('/auth/register', post({ email: 'closed@example.test', name: 'Closed', password }, 403))
  await user('/auth/login', { ...post({ email, password }, 403), headers: { Origin: 'https://untrusted.example.test' } })
  await user('/auth/login', post({ email, password }))
  assert.match(user.lastSetCookie, /^__Host-guangxu-user=/)
  assert.match(user.lastSetCookie, /;\s*Secure/i)
  assert.match(user.lastSetCookie, /;\s*HttpOnly/i)
  assert.match(user.lastSetCookie, /;\s*SameSite=Lax/i)
  await other('/auth/login', post({ email: otherEmail, password }))
  const adminIdentity = await admin('/auth/login', post({ email: adminEmail, password }))
  const publisherIdentity = await publisher('/auth/login', post({ email: publisherEmail, password }))
  const supportIdentity = await support('/auth/login', post({ email: supportEmail, password }))
  const allowBasicModels = (address) => admin('/model-access-policies', post({
    name: 'Explicit fixture model access', subjectType: 'USER', subject: address, tier: 'BASIC',
    effect: 'ALLOW', reason: 'Exercise authorized basic model flows',
  }))
  await allowBasicModels(email)
  const otherAccess = await allowBasicModels(otherEmail)
  await allowBasicModels(settingsEmail)
  const verifyReferenceWorkflow = (mediaName, syntheticCredential) => verifyProductQuote({
    admin, publisher, newClient: () => client(localBase, '/api/v1'),
    launch: () => start('user-api', localUserPort, { STUDIO_USER_ORIGIN: localBase, STUDIO_LOCAL_ADMIN_EMAIL: adminEmail }, true),
    wait, stop, email, otherEmail, password, mediaName, syntheticCredential,
    verifyClaim: (id, sha256) => javaCommand(['-cp', classpath, 'com.guangxu.studio.release.core.JobFinishFixture', id, sha256],
      { env: { ...environment, ...scope('worker') } }),
    verifyVideoClaim: (id, sha256) => javaCommand(['-cp', classpath, 'com.guangxu.studio.release.core.JobFinishFixture', id, sha256],
      { env: { ...environment, ...scope('worker'), STUDIO_TEST_VIDEO_FIRST_FRAME: 'true' } }),
    verifyOptimizedClaim: (id, optimizerModel) => javaCommand(['-cp', classpath, 'com.guangxu.studio.release.core.JobFinishFixture', id],
      { env: { ...environment, ...scope('worker'), STUDIO_TEST_EXPECTED_IMAGE_OPTIMIZER: optimizerModel } }),
    launchOptimizerFailureWorker: () => start('worker', workerPort, { STUDIO_PROVIDER_ALLOWED_HOSTS: 'example.test' }),
  })
  if (referenceOnly) {
    await admin('/model-access-policies', post({ name: 'Explicit reference optimizer access', subjectType: 'USER', subject: email,
      tier: 'PRO', effect: 'ALLOW', reason: 'Exercise pinned professional vision and text optimizers' }))
    await admin('/wallet-adjustments', post({ email, plan: 'PRO', credits: 100, reason: 'Isolated first-frame regression' },
      200, randomUUID()))
    let referenceProvider = await admin('/ai/providers', post({ name: 'Synthetic first-frame Token Plan', apiMode: 'TOKEN_PLAN',
      baseUrl: 'https://token-plan.maas.qianwenaiapi.com', enabled: true, reason: 'No live generation in regression' }))
    const syntheticCredential = 'sk-sp-fixture-not-a-real-provider-key'
    referenceProvider = await admin('/ai/providers/' + referenceProvider.id + '/credential', post({ apiKey: syntheticCredential,
      version: referenceProvider.version, reason: 'Synthetic credential for isolated first-frame regression' }))
    const referenceImageName = '测试生成图片ai'
    for (const [name, type, providerModel, ratio, quality, duration] of [
      [referenceImageName, 'IMAGE', 'qwen-image-3.0-pro', '1:1', '1K', undefined],
      ['测试生成视频ai', 'VIDEO', 'wan3.0-video', '16:9', '480P', 4],
    ]) {
      const model = await admin('/model-revisions', post({ name, type, providerModel, ratio, quality, duration,
        providerConnectionId: referenceProvider.id, tier: 'BASIC', mode: 'ECONOMY', cost: 1, reason: 'Isolated reference regression' }))
      await publisher('/model-revisions/' + model.id + '/publish', post({ reason: 'Independent reference fixture review' }))
    }
    await verifyReferenceWorkflow(referenceImageName, syntheticCredential)
    checkpoint('first-frame pricing, quotes without vision models, optional analysis, pinned versions, ownership, submission and refunds')
    passed = true
    break verification
  }
  assert.equal(adminIdentity.role, 'ADMIN')
  assert.equal(publisherIdentity.role, 'PUBLISHER')
  assert.equal(supportIdentity.role, 'SUPPORT')
  assert.equal((await admin('/me')).role, 'ADMIN')
  assert.equal((await publisher('/me')).role, 'PUBLISHER')
  assert.match(admin.lastSetCookie, /^__Secure-guangxu-admin=/)
  const switchedGateway = client(adminBase, '/api/admin/v1', gatewayToken, publisherEmail)
  await switchedGateway('/me', { status: 401, headers: { Cookie: admin.cookie() } })
  await user('/../admin/v1/me', { status: 404 })
  const adminAtUser = await fetch(userBase + '/api/admin/v1/me', { headers: { Origin: userBase }, signal: AbortSignal.timeout(12_000) })
  assert.equal(adminAtUser.status, 404)
  assert.equal((await user('/me')).credits, 0)
  const emptyWallet = { available: '0', held: '0', entries: [], nextCursor: null }
  assert.deepEqual(await user('/wallet'), emptyWallet)
  for (const query of ['limit=0', 'limit=31', 'limit=1.5', 'before=%2Anot-opaque%2A']) {
    await user('/wallet?' + query, { status: 400 })
  }
  checkpoint('closed registration, internal login, secure cookies, MFA gateway and API boundary isolation')
  const settingsUser = await verifySettingsAndDevices({
    newClient: () => client(userBase, '/api/v1', gatewayToken), email: settingsEmail, password, other,
  })
  checkpoint('settings validation and persistence, owner-only device management, password rotation and session revocation')
  assert.deepEqual(await admin('/provider-aliases'), ['ark-fixture'])
  await admin('/provider-connections', post({ name: 'Rejected', provider: 'https://example.test', channel: 'OFFICIAL', reason: 'Fixture' }, 400))
  const provider = await admin('/provider-connections', post({ name: 'Ark Fixture', provider: 'ark-fixture', channel: 'OFFICIAL', reason: 'Synthetic integration fixture' }))
  const draft = await admin('/model-revisions', post({ name: 'Integration Image', providerConnectionId: provider.id, providerModel: 'ep-fixture',
    mode: 'ECONOMY', type: 'IMAGE', tier: 'BASIC', cost: 100, ratio: '1:1', quality: '2K', reason: 'Synthetic integration fixture' }))
  const publish = '/model-revisions/' + draft.id + '/publish'
  assert.equal((await admin(publish, post({ reason: 'Publication from operations role' }, 403))).code, 'PUBLISHER_ROLE_REQUIRED')
  const reviewableDrafts = await publisher('/model-catalog')
  assert.equal(reviewableDrafts.length, 1)
  assert.equal(reviewableDrafts[0].name, draft.name)
  assert.equal(reviewableDrafts[0].status, 'DRAFT')
  assert.ok(!('createdBy' in reviewableDrafts[0]) && !('providerConnectionId' in reviewableDrafts[0]))
  for (const endpoint of ['/scheduler/queue', '/audit-logs', '/provider-aliases', '/provider-connections',
    '/ai/providers', '/ai/providers/options', '/model-access-policies']) {
    assert.equal((await publisher(endpoint, { status: 403 })).code, 'ADMIN_ROLE_REQUIRED')
  }
  const deniedPublisherWrites = [
    ['/model-revisions'], ['/model-revisions/' + draft.id + '/suspend'],
    ['/provider-connections'], ['/ai/providers'], ['/ai/providers/' + provider.id + '/update'],
    ['/ai/providers/' + provider.id + '/credential'], ['/ai/providers/' + provider.id + '/test'],
    ['/model-access-policies'], ['/model-access-policies/' + draft.id + '/suspend'],
    ['/tasks/' + draft.id + '/actions'], ['/wallet-adjustments', randomUUID()],
  ]
  for (const [endpoint, requestKey] of deniedPublisherWrites) {
    assert.equal((await publisher(endpoint, post({}, 403, requestKey))).code, 'ADMIN_ROLE_REQUIRED')
  }
  // Migrated publishers can have pre-existing drafts from when they had the operations role.
  fixture('admin-role', adminIdentity.id, 'PUBLISHER')
  try {
    assert.equal((await admin('/me')).role, 'PUBLISHER')
    assert.equal((await admin(publish, post({ reason: 'Legacy self publication' }, 409))).code, 'SECOND_ADMIN_REQUIRED')
  } finally {
    fixture('admin-role', adminIdentity.id, 'ADMIN')
  }
  checkpoint('publisher role boundaries, limited model catalog and current role enforcement on existing sessions')
  await publisher('/model-revisions/' + reviewableDrafts[0].id + '/publish',
    post({ reason: 'Independent review of synthetic fixture' }))
  assert.deepEqual(await publisher('/model-catalog'), [])
  const [model] = await user('/generation/models?type=IMAGE')
  assert.equal(model.name, draft.name)
  const standardImageRatios = ['1:1', '3:2', '2:3', '4:3', '3:4', '5:4', '4:5', '16:9', '9:16', '21:9', '9:21']
  assert.deepEqual(model.specs, { ratios: standardImageRatios, nativeRatios: standardImageRatios, qualities: ['2K'],
    quantities: [1], durations: [] })
  const grant = { email, credits: 100, plan: 'PRO', reason: 'Integration fixture' }
  const grantKey = randomUUID()
  const grants = await Promise.all([admin('/wallet-adjustments', post(grant, 200, grantKey)), admin('/wallet-adjustments', post(grant, 200, grantKey))])
  assert.deepEqual(grants[0], grants[1])
  assert.equal((await user('/me')).credits, 100)
  const walletGrant = await user('/wallet', { raw: true, status: 200 })
  assert.match(walletGrant.headers.get('cache-control') || '', /no-store/i)
  assert.equal(walletGrant.value.entries.length, 1)
  const [creditEntry] = walletGrant.value.entries
  assert.deepEqual(Object.keys(creditEntry).sort(), ['createdAt', 'generationType', 'id', 'kind', 'points'])
  assert.equal(creditEntry.kind, 'CREDIT')
  assert.equal(creditEntry.points, '100')
  assert.equal(creditEntry.generationType, null)
  assert.ok(typeof creditEntry.id === 'string' && creditEntry.id.length > 0)
  assert.ok(Number.isFinite(Date.parse(creditEntry.createdAt)))
  const fundedWallet = { available: '100', held: '0', entries: [creditEntry], nextCursor: null }
  assert.deepEqual(walletGrant.value, fundedWallet)
  assert.deepEqual(await other('/wallet'), emptyWallet)
  assert.equal((await admin('/wallet-adjustments', post({ ...grant, credits: 101 }, 409, grantKey))).code, 'IDEMPOTENCY_CONFLICT')
  checkpoint('independent publisher review and concurrent idempotent wallet adjustment')
  const quote = (account = user, params = {}) => account('/generation/quotes', post({ type: 'IMAGE', mode: 'ECONOMY', modelId: model.id,
    prompt: 'Synthetic test: a small stone lighthouse', params: { ratio: '1:1', quality: '2K', quantity: 1, ...params } }))
  const submit = (quoted, key = randomUUID(), account = user) => account('/generation/tasks', { ...post({ quoteId: quoted.quoteId }, undefined, key), raw: true })
  const quoted = await quote()
  const key = randomUUID()
  const submissions = await Promise.all([submit(quoted, key), submit(quoted, key)])
  assert.deepEqual(submissions.map(result => result.status), [202, 202])
  assert.equal(submissions[0].value.id, submissions[1].value.id)
  assert.equal((await user('/me')).credits, 0)
  assert.deepEqual(await user('/wallet'), { ...fundedWallet, available: '0', held: '100' })
  const firstId = submissions[0].value.id
  assert.equal((await submit(quoted)).value.code, 'QUOTE_ALREADY_USED')
  assert.equal((await submit(await quote(), key)).value.code, 'IDEMPOTENCY_CONFLICT')
  assert.equal((await submit(await quote())).value.code, 'INSUFFICIENT_POINTS')
  await other('/generation/tasks/' + firstId, { status: 404 })
  await other('/generation/tasks/' + firstId + '/cancel', post({}, 404))
  await user('/generation/tasks/' + firstId + '/cancel', post({}, 200))
  await user('/generation/tasks/' + firstId + '/cancel', post({}, 200))
  assert.equal((await user('/me')).credits, 100)
  assert.deepEqual(await user('/wallet'), fundedWallet)
  const overspendQuotes = await Promise.all([quote(), quote()])
  const overspend = await Promise.all(overspendQuotes.map(quoted => submit(quoted)))
  assert.deepEqual(overspend.map(result => result.status).sort((a, b) => a - b), [202, 409])
  assert.equal(overspend.find(result => result.status === 409).value.code, 'INSUFFICIENT_POINTS')
  const active = overspend.find(result => result.status === 202).value.id
  const [queue] = await admin('/scheduler/queue')
  assert.notEqual(queue.id, active)
  await admin('/tasks/' + active + '/actions', post({ action: 'CANCEL', reason: 'Plain UUID rejection' }, 404))
  await admin('/tasks/' + queue.id + '/actions', post({ action: 'CANCEL', reason: 'Release synthetic queue item' }, 200))
  assert.equal((await user('/me')).credits, 100)
  assert.equal((await submit(await quote(other))).status, 404)
  await user('/generation/quotes', post({ type: 'IMAGE', mode: 'ECONOMY', modelId: model.id, prompt: 'fixture',
    params: { ratio: '1:1', quality: '2K', quantity: 2 } }, 400))
  const expired = await quote()
  fixture('expire', expired.quoteId)
  assert.equal((await submit(expired)).value.code, 'QUOTE_EXPIRED')
  const suspendedQuote = await quote()
  await admin('/model-revisions/' + draft.id + '/suspend', post({ reason: 'Test model revocation' }))
  assert.equal((await submit(suspendedQuote)).value.code, 'MODEL_UNAVAILABLE')
  assert.deepEqual(await user('/generation/models?type=IMAGE'), [])
  await publisher(publish, post({ reason: 'Resume synthetic fixture' }))
  const revokedQuote = await quote()
  const policy = await admin('/model-access-policies', post({ name: 'Integration Deny', subjectType: 'TASK', subject: 'IMAGE',
    tier: 'BASIC', effect: 'DENY', reason: 'Verify policy revocation' }))
  assert.equal((await submit(revokedQuote)).value.code, 'MODEL_UNAVAILABLE')
  await admin('/model-access-policies/' + policy.id + '/suspend', post({ reason: 'Restore fixture access' }))
  checkpoint('quote ownership/expiry, concurrent overspend protection, cancellation and policy revocation')
  const missingKeyTask = (await submit(await quote())).value
  let worker = start('worker', workerPort)
  const failed = await wait(async () => {
    const task = await user('/generation/tasks/' + missingKeyTask.id)
    return task.status === 'FAILED' ? task : null
  }, 'worker missing-key settlement')
  assert.equal(failed.errorCode, 'PROVIDER_UNCONFIGURED')
  assert.equal((await user('/me')).credits, 100)
  await user('/generation/tasks/' + failed.id + '/media/0', { status: 404 })
  await stop(worker)
  const uncertain = (await submit(await quote())).value
  fixture('uncertain', uncertain.id)
  worker = start('worker', workerPort)
  const recovered = await wait(async () => {
    const task = await user('/generation/tasks/' + uncertain.id)
    return task.status === 'FAILED' ? task : null
  }, 'stale lease recovery')
  assert.equal(recovered.errorCode, 'PROVIDER_SUBMISSION_UNCONFIRMED')
  assert.equal((await user('/me')).credits, 100)
  assert.deepEqual(await user('/wallet'), fundedWallet)
  assert.match(fixture('ledger'), /^GRANT 1 100\r?\nHOLD 4 400\r?\nRELEASE 4 400$/)
  await stop(worker)
  checkpoint('real worker missing-key release, restart lease recovery, exact ledger and immutable audit')
  const finished = (await submit(await quote())).value
  const mediaDir = join(media, finished.id)
  mkdirSync(mediaDir)
  const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII=', 'base64')
  writeFileSync(join(mediaDir, '0'), png)
  javaCommand(['-cp', classpath, 'com.guangxu.studio.release.core.JobFinishFixture', finished.id], { env: { ...environment, ...scope('worker') } })
  assert.equal((await user('/generation/tasks/' + finished.id)).status, 'SUCCEEDED')
  assert.equal((await user('/me')).credits, 0)
  const capturedWallet = await user('/wallet?limit=3')
  assert.equal(capturedWallet.entries.length, 2)
  const [consumptionEntry] = capturedWallet.entries
  assert.equal(consumptionEntry.kind, 'CONSUMPTION')
  assert.equal(consumptionEntry.points, '100')
  assert.equal(consumptionEntry.generationType, 'IMAGE')
  assert.ok(typeof consumptionEntry.id === 'string' && consumptionEntry.id !== creditEntry.id)
  assert.ok(Date.parse(consumptionEntry.createdAt) >= Date.parse(creditEntry.createdAt))
  assert.deepEqual(capturedWallet, { ...emptyWallet, entries: [consumptionEntry, creditEntry] })
  const firstPage = await user('/wallet?limit=1')
  assert.ok(typeof firstPage.nextCursor === 'string' && firstPage.nextCursor.length > 0)
  assert.deepEqual(firstPage, { ...emptyWallet, entries: [consumptionEntry], nextCursor: firstPage.nextCursor })
  const nextPageUrl = '/wallet?limit=1&before=' + encodeURIComponent(firstPage.nextCursor)
  assert.deepEqual(await user(nextPageUrl), { ...emptyWallet, entries: [creditEntry] })
  const foreignPage = await other(nextPageUrl, { raw: true })
  assert.ok([200, 400].includes(foreignPage.status))
  if (foreignPage.status === 200) assert.deepEqual(foreignPage.value, emptyWallet)
  checkpoint('wallet balances, settled activity, pagination and account isolation')
  await other('/generation/tasks/' + finished.id + '/media/0', { status: 404 })
  await user('/generation/tasks/' + finished.id + '/media/1', { status: 404 })
  const delivered = await user('/generation/tasks/' + finished.id + '/media/0', { raw: true, status: 200 })
  assert.deepEqual(delivered.bytes, png)
  assert.match(delivered.headers.get('content-type'), /^image\/png/)
  const partial = await user('/generation/tasks/' + finished.id + '/media/0', { raw: true, status: 206, headers: { Range: 'bytes=0-7' } })
  assert.deepEqual(partial.bytes, png.subarray(0, 8))
  assert.match(fixture('ledger'), /^CAPTURE 1 100\r?\nGRANT 1 100\r?\nHOLD 5 500\r?\nRELEASE 4 400$/)
  const audit = await admin('/audit-logs')
  assert.equal(audit.filter(entry => entry.action === 'WALLET_ADJUST').length, 1)
  assert.ok(audit.some(entry => entry.action === 'MODEL_PUBLISHED' && entry.actor === publisherEmail))
  assert.ok(audit.some(entry => entry.action === 'TASK_CANCEL' && entry.actor === adminEmail))
  checkpoint('synthetic successful media, owner-only reads, byte ranges and exactly-once capture')
  await verifyCanvasProjects({ owner: user, other, guest: client(userBase, '/api/v1'), taskId: finished.id })
  checkpoint('canvas private project persistence, source eligibility and concurrent version conflict')
  await verifyProjectAssets({ owner: user, other, guest: client(userBase, '/api/v1'), png: largePng(), jpeg })
  checkpoint('production canvas asset upload, media validation, scoped preview and deletion, no point consumption')
  if (segmentFfmpeg) {
    const videoEditEmail = 'canvas-video@example.test'
    cli('provision-user', { STUDIO_BOOTSTRAP_USER_EMAIL: videoEditEmail, STUDIO_BOOTSTRAP_USER_NAME: 'Canvas Video Edits',
      STUDIO_BOOTSTRAP_USER_PASSWORD_HASH: hash })
    const videoEditUser = client(userBase, '/api/v1', gatewayToken)
    await videoEditUser('/auth/login', post({ email: videoEditEmail, password }))
    await admin('/wallet-adjustments', post({ email: videoEditEmail, plan: 'PRO', credits: 80,
      reason: 'Synthetic video editing fixture' }, 200, randomUUID()))
    const videoEditMedia = join(work, 'video-edit-source.mp4')
    syntheticVideo(videoEditMedia, 8, segmentFfmpeg)
    await verifyCanvasVideoEdits({
      owner: videoEditUser, other, admin, publisher,
      complete: (id, sourceId) => {
        mkdirSync(join(media, id))
        copyFileSync(videoEditMedia, join(media, id, '0'))
        javaCommand(['-cp', classpath, 'com.guangxu.studio.release.core.JobFinishFixture', id],
          { env: { ...environment, ...scope('worker'), ...(sourceId ? { STUDIO_TEST_VIDEO_EDIT_SOURCE: sourceId } : {}) } })
      },
    })
    checkpoint('project video creation, scoped segment quote, candidate preview, apply and undo')
  }
  const canvasEmail = 'canvas-generation@example.test'
  cli('provision-user', { STUDIO_BOOTSTRAP_USER_EMAIL: canvasEmail, STUDIO_BOOTSTRAP_USER_NAME: 'Canvas Generation',
    STUDIO_BOOTSTRAP_USER_PASSWORD_HASH: hash })
  const canvasUser = client(userBase, '/api/v1', gatewayToken)
  await canvasUser('/auth/login', post({ email: canvasEmail, password }))
  await allowBasicModels(canvasEmail)
  await admin('/wallet-adjustments', post({ email: canvasEmail, credits: 450, reason: 'Synthetic canvas tasks' }, 200, randomUUID()))
  await verifyCanvasGeneration({
    owner: canvasUser, other, quote: () => quote(canvasUser),
    complete: id => {
      mkdirSync(join(media, id))
      writeFileSync(join(media, id, '0'), png)
      javaCommand(['-cp', classpath, 'com.guangxu.studio.release.core.JobFinishFixture', id],
        { env: { ...environment, ...scope('worker') } })
    },
  })
  checkpoint('generated images create one owned canvas, append without overwriting, reserve capacity and scope project history')
  const editEmail = 'canvas-images@example.test'
  cli('provision-user', { STUDIO_BOOTSTRAP_USER_EMAIL: editEmail, STUDIO_BOOTSTRAP_USER_NAME: 'Canvas Image Edits',
    STUDIO_BOOTSTRAP_USER_PASSWORD_HASH: hash })
  const editUser = client(userBase, '/api/v1', gatewayToken)
  await editUser('/auth/login', post({ email: editEmail, password }))
  const setEditPlan = (plan, credits) => admin('/wallet-adjustments',
    post({ email: editEmail, plan, credits, reason: 'Isolated canvas image edits' }, 200, randomUUID()))
  await setEditPlan('PRO', 125)
  const completeEditFixture = (id, bytes, asset) => {
    if (bytes) {
      mkdirSync(join(media, id))
      writeFileSync(join(media, id, '0'), bytes)
    }
    javaCommand(['-cp', classpath, 'com.guangxu.studio.release.core.JobFinishFixture', id],
      { env: { ...environment, ...scope('worker'), STUDIO_TEST_FAIL_CANVAS_EDIT: String(bytes === null),
        ...(asset ? { STUDIO_TEST_CANVAS_ASSET_SHA256: createHash('sha256').update(asset).digest('hex') } : {}) } })
  }
  await verifyCanvasImageEdits({ owner: editUser, other, admin, publisher, png,
    createOriginal: async (sourceModel) => {
      const quoted = await editUser('/generation/quotes', post({ type: 'IMAGE', mode: sourceModel.mode,
        modelId: sourceModel.id, prompt: 'Synthetic source image',
        params: { ratio: sourceModel.specs.ratios[0], quality: sourceModel.specs.qualities[0], quantity: 1 } }))
      const original = await submit(quoted, randomUUID(), editUser)
      assert.equal(original.status, 202)
      completeEditFixture(original.value.id, png)
      return original.value.id
    },
    complete: completeEditFixture,
    setPlan: setEditPlan,
    withLocalOwner: async verify => {
      const referenceOrigin = `http://127.0.0.1:${localUserPort}`
      const localOwner = client(referenceOrigin, '/api/v1')
      const api = start('user-api', localUserPort, { STUDIO_USER_ORIGIN: referenceOrigin, STUDIO_LOCAL_ADMIN_EMAIL: adminEmail }, true)
      try {
        await wait(async () => (await localOwner('/generation/capabilities', { raw: true })).status === 200, 'local edit reference API startup')
        await localOwner('/auth/login', post({ email: editEmail, password }))
        await verify(localOwner)
      } finally {
        await stop(api)
      }
    },
  })
  checkpoint('ordinary and uploaded image editing, project-bound generation references, replacement and version chain')
  await verifyWorkStorage({
    user: settingsUser, other, quote, submit,
    setPlan: (plan, credits) => admin('/wallet-adjustments',
      post({ email: settingsEmail, plan, credits, reason: 'Synthetic account storage limits' }, 200, randomUUID())),
    complete: async id => {
      mkdirSync(join(media, id))
      writeFileSync(join(media, id, '0'), png)
      javaCommand(['-cp', classpath, 'com.guangxu.studio.release.core.JobFinishFixture', id],
        { env: { ...environment, ...scope('worker') } })
    },
    expire: id => fixture('expire-media', id),
    clean: async (retired, activeMedia) => {
      const cleanupWorker = start('worker', workerPort, { STUDIO_RELEASE_MEDIA_CLEANUP_DELAY_MS: '500' })
      try {
        await wait(() => retired.every(id => !existsSync(join(media, id, '0'))), 'background deletion of retired media')
        assert.ok(activeMedia.every(id => existsSync(join(media, id, '0'))), 'Cleanup removed unexpired temporary media')
      } finally {
        await stop(cleanupWorker)
      }
    },
  })
  checkpoint('storage tier limits, submitted preferences, overflow and expiry, manual removal and physical cleanup')
  // Metadata and routing tests never submit a request to a model vendor.
  const providerSettings = { name: 'Synthetic Token Plan', apiMode: 'TOKEN_PLAN',
    baseUrl: 'https://token-plan.maas.qianwenaiapi.com', enabled: true, reason: 'Isolated protocol fixture' }
  await admin('/ai/providers', post({ ...providerSettings, baseUrl: providerSettings.baseUrl + '/compatible-mode/v1' }, 400))
  let managedProvider = await admin('/ai/providers', post(providerSettings))
  await admin('/ai/providers/' + managedProvider.id + '/test', post({ version: managedProvider.version }, 503))
  const syntheticCredential = 'sk-sp-fixture-not-a-real-provider-key'
  managedProvider = await admin('/ai/providers/' + managedProvider.id + '/credential', post({
    apiKey: syntheticCredential, version: managedProvider.version, reason: 'Isolated write-only credential fixture' }))
  assert.equal(managedProvider.keyConfigured, true)
  assert.ok(!JSON.stringify(managedProvider).includes(syntheticCredential))
  assert.ok(!JSON.stringify(await admin('/ai/providers')).includes(syntheticCredential))
  const mediaRevision = { name: '测试生成图片ai', tier: 'BASIC', type: 'IMAGE', mode: 'ECONOMY', cost: 1,
    providerConnectionId: managedProvider.id, providerModel: 'qwen-image-3.0-pro', ratio: '1:1', quality: '1K',
    reason: 'Synthetic native image model' }
  const managedImage = await admin('/model-revisions', post(mediaRevision))
  const managedVideo = await admin('/model-revisions', post({ ...mediaRevision, name: '测试生成视频ai', type: 'VIDEO',
    providerModel: 'wan3.0-video', ratio: '16:9', quality: '480P', duration: 4 }))
  await admin('/model-revisions', post({ ...mediaRevision, type: 'PROMPT', quality: 'TEXT', cost: 0 }, 400))
  await admin('/model-revisions/' + managedImage.id + '/publish', post({ reason: 'Publication from operations role' }, 403))
  let legacyDraft
  fixture('admin-role', publisherIdentity.id, 'ADMIN')
  try {
    legacyDraft = await publisher('/model-revisions', post({ ...mediaRevision, name: 'Legacy connection review fixture' }))
  } finally {
    fixture('admin-role', publisherIdentity.id, 'PUBLISHER')
  }
  fixture('admin-role', adminIdentity.id, 'PUBLISHER')
  try {
    // This draft was made by a different account, but the route still belongs to the acting publisher.
    assert.equal((await admin('/model-revisions/' + legacyDraft.id + '/publish',
      post({ reason: 'Review own legacy connection' }, 409))).code, 'SECOND_ADMIN_REQUIRED')
  } finally {
    fixture('admin-role', adminIdentity.id, 'ADMIN')
  }
  await publisher('/model-revisions/' + managedImage.id + '/publish', post({ reason: 'Independent protocol review' }))
  await publisher('/model-revisions/' + managedVideo.id + '/publish', post({ reason: 'Independent protocol review' }))
  assert.ok((await user('/generation/models?type=IMAGE')).some(item => item.name === mediaRevision.name))
  assert.ok((await user('/generation/models?type=VIDEO')).some(item => item.name === '测试生成视频ai'))
  await user('/generation/models?type=PROMPT', { status: 400 })
  const rotatedProvider = await admin('/ai/providers/' + managedProvider.id + '/credential', post({
    apiKey: syntheticCredential + '-rotated', version: managedProvider.version, reason: 'Safe credential rotation' }))
  assert.ok((await user('/generation/models?type=IMAGE')).some(item => item.name === mediaRevision.name))
  await verifyReferenceWorkflow(mediaRevision.name, syntheticCredential)
  checkpoint('local product quote and tier/priority, immutable private task image, stage, exact hold/release and ownership')
  checkpoint('text-to-image optimization price, pinned model, worker stage, and failure before media generation')
  await admin('/ai/providers/' + managedProvider.id + '/update', post({ ...providerSettings,
    enabled: false, version: rotatedProvider.version, reason: 'Verify route invalidation' }))
  assert.ok(!(await user('/generation/models?type=IMAGE')).some(item => item.name === mediaRevision.name))
  checkpoint('write-only credentials, native media configuration, independent publish and route/credential version behavior')
  const guest = client(userBase, '/api/v1')
  const mode = (account, choice, status) => account('/generation/mode', { method: 'PUT', body: { mode: choice }, status })
  const models = (account, choice, type = 'IMAGE') => account('/generation/models?type=' + type + (choice ? '&mode=' + choice : ''))
  const changePlan = (plan, credits) => admin('/wallet-adjustments',
    post({ email: otherEmail, plan, credits, reason: 'Generation mode entitlement fixture' }, 200, randomUUID()))
  const pricedModel = { type: 'IMAGE', providerConnectionId: provider.id, providerModel: 'ep-modes-fixture',
    ratio: '1:1', quality: '2K', reason: 'Generation mode pricing fixture' }
  await admin('/model-revisions', post({ ...pricedModel, name: 'Invalid high-speed basic', mode: 'HIGH_SPEED', tier: 'BASIC', cost: 1 }, 400))
  await admin('/model-revisions', post({ ...pricedModel, name: 'Invalid economy flagship', mode: 'ECONOMY', tier: 'FLAGSHIP', cost: 1 }, 400))
  for (const [name, choice, tier, cost] of [
    ['Economy Pro Fixture', 'ECONOMY', 'PRO', 7],
    ['High Speed Pro Fixture', 'HIGH_SPEED', 'PRO', 13],
    ['High Speed Flagship Fixture', 'HIGH_SPEED', 'FLAGSHIP', 17],
  ]) {
    const revision = await admin('/model-revisions', post({ ...pricedModel, name, mode: choice, tier, cost }))
    await publisher('/model-revisions/' + revision.id + '/publish', post({ reason: 'Independent review of mode pricing fixture' }))
  }
  const economyVideo = await admin('/model-revisions', post({ ...pricedModel,
    name: 'Economy Pro Video Fixture', type: 'VIDEO', mode: 'ECONOMY', tier: 'PRO', cost: 7,
    ratio: '16:9', quality: '480P', duration: 4 }))
  await publisher('/model-revisions/' + economyVideo.id + '/publish', post({ reason: 'Independent review of economy video fixture' }))
  const pricedQuote = (selected, choice, status) => other('/generation/quotes', post({ type: selected.type, mode: choice,
    modelId: selected.id, prompt: 'Synthetic mode quote', params: {
      ratio: selected.specs.ratios[0], quality: selected.specs.qualities[0], quantity: 1,
      ...(selected.type === 'VIDEO' ? { duration: selected.specs.durations[0] } : {}),
    } }, status))
  assert.deepEqual((await guest('/generation/access')).allowedModes, ['ECONOMY'])
  await mode(guest, 'ECONOMY', 401)
  assert.deepEqual(await models(guest), [])
  assert.deepEqual(await models(guest, 'ECONOMY', 'VIDEO'), [])
  assert.equal((await other('/generation/access')).tier, 'FREE')
  const economyProfessional = [
    (await models(user, 'ECONOMY')).find(entry => entry.name === 'Economy Pro Fixture'),
    (await models(user, 'ECONOMY', 'VIDEO')).find(entry => entry.name === 'Economy Pro Video Fixture'),
  ]
  assert.ok(economyProfessional.every(entry => entry?.tier === 'PRO'))
  await admin('/model-access-policies/' + otherAccess.id + '/suspend', post({ reason: 'Verify default deny without fixture grants' }))
  assert.deepEqual(await models(other, 'ECONOMY'), [])
  assert.deepEqual(await models(other, 'ECONOMY', 'VIDEO'), [])
  await changePlan('FREE', 7)
  assert.equal((await other('/wallet')).available, '7')
  for (const selected of economyProfessional) {
    assert.equal((await pricedQuote(selected, 'ECONOMY', 403)).code, 'MODEL_UNAVAILABLE')
  }
  await mode(other, 'HIGH_SPEED', 403)
  assert.deepEqual(await models(other, 'HIGH_SPEED'), [])
  const allow = await allowBasicModels(otherEmail)
  assert.deepEqual((await models(other, 'ECONOMY')).map(item => item.name), [model.name])
  const authorizedQuote = await pricedQuote(model, 'ECONOMY')
  const denyFree = await admin('/model-access-policies', post({ name: 'Reject basic models for free accounts',
    subjectType: 'GROUP', subject: 'FREE', tier: 'BASIC', effect: 'DENY', reason: 'Verify plan-scoped denial priority' }))
  assert.deepEqual(await models(other, 'ECONOMY'), [])
  assert.deepEqual((await models(user, 'ECONOMY')).map(item => item.name), ['Economy Pro Fixture', model.name])
  assert.equal((await submit(authorizedQuote, randomUUID(), other)).value.code, 'MODEL_UNAVAILABLE')
  await admin('/model-access-policies/' + denyFree.id + '/suspend', post({ reason: 'Restore fixture access for the free account' }))
  assert.deepEqual((await models(other, 'ECONOMY')).map(item => item.name), [model.name])
  await admin('/model-access-policies/' + allow.id + '/suspend', post({ reason: 'Verify basic accounts also require an explicit grant' }))
  checkpoint('default-deny model visibility and quotes, explicit allow, and plan-scoped deny precedence')
  await changePlan('BASIC')
  assert.equal((await other('/generation/access')).tier, 'BASIC')
  assert.deepEqual(await models(other), [])
  assert.deepEqual(await models(other, 'HIGH_SPEED'), [])
  await changePlan('PRO', 13)
  assert.equal((await other('/generation/access')).defaultMode, 'ECONOMY')
  assert.deepEqual((await models(other)).map(item => item.name), ['Economy Pro Fixture', model.name])
  assert.equal((await mode(other, 'HIGH_SPEED')).preferredMode, 'HIGH_SPEED')
  await other('/auth/logout', post({}))
  await other('/auth/login', post({ email: otherEmail, password }))
  assert.equal((await other('/generation/access')).preferredMode, 'HIGH_SPEED')
  const [highModel] = await models(other)
  assert.equal(highModel.name, 'High Speed Pro Fixture')
  assert.equal((await models(other)).length, 1)
  const [economyPro] = await models(other, 'ECONOMY')
  assert.equal((await pricedQuote(highModel, 'ECONOMY', 403)).code, 'MODEL_UNAVAILABLE')
  assert.equal((await pricedQuote(economyPro, 'ECONOMY')).points, 7)
  const highQuote = await pricedQuote(highModel)
  assert.equal(highQuote.mode, 'HIGH_SPEED')
  assert.equal(highQuote.points, 13)
  const pending = await pricedQuote(highModel, 'HIGH_SPEED')
  const modeTaskKey = randomUUID()
  const accepted = await submit(highQuote, modeTaskKey, other)
  assert.equal(accepted.status, 202)
  assert.equal(accepted.value.mode, 'HIGH_SPEED')
  await changePlan('FLAGSHIP')
  assert.deepEqual((await models(other)).map(item => item.name), ['High Speed Pro Fixture', 'High Speed Flagship Fixture'])
  await changePlan('FREE')
  const downgraded = await other('/generation/access')
  assert.equal(downgraded.preferredMode, null)
  assert.deepEqual(downgraded.allowedModes, ['ECONOMY'])
  assert.deepEqual(await models(other), [])
  assert.equal((await submit(pending, randomUUID(), other)).value.code, 'MODE_NOT_ALLOWED')
  assert.equal((await submit(highQuote, modeTaskKey, other)).value.id, accepted.value.id)
  await other('/generation/tasks/' + accepted.value.id + '/cancel', post({}, 200))
  assert.equal((await other('/me')).credits, 20)
  await allowBasicModels(otherEmail)
  checkpoint('generation mode eligibility, configured prices, preference across login and plan downgrade')

  const secondUserBase = `http://127.0.0.1:${localUserPort}`
  const secondUserService = start('user-api', localUserPort, { STUDIO_USER_ORIGIN: secondUserBase })
  try {
    const secondSession = client(secondUserBase, '/api/v1')
    await wait(async () => (await secondSession('/generation/access', { raw: true })).status === 200, 'second user API')
    await secondSession('/auth/login', post({ email: otherEmail, password }))
    await verifyAccountTaskLimit({
      user: other, secondSession, submit, setPlan: changePlan,
      makeQuote: async mode => {
        const [selected] = await models(other, mode)
        return pricedQuote(selected, mode)
      },
      startRunning: id => fixture('uncertain', id),
      failRunning: async id => {
        const capacityWorker = start('worker', workerPort)
        try {
          await wait(async () => (await other('/generation/tasks/' + id)).status === 'FAILED', 'running task releases its account slot')
        } finally {
          await stop(capacityWorker)
        }
      },
    })
  } finally {
    await stop(secondUserService)
  }
  checkpoint('all account task limits, cross-mode two-instance admission, in-progress tasks, cancellation, failure and downgrade')

  if (posterFixtureAvailable()) {
    const posterModel = await admin('/model-revisions', post({ name: 'Synthetic poster video', providerConnectionId: provider.id,
      providerModel: 'ep-poster-fixture', type: 'VIDEO', mode: 'ECONOMY', tier: 'BASIC', cost: 1,
      ratio: '16:9', quality: '480P', duration: 4, reason: 'Synthetic video poster fixture' }))
    await publisher('/model-revisions/' + posterModel.id + '/publish', post({ reason: 'Review fixture video metadata' }))
    const publicPosterModel = (await settingsUser('/generation/models?type=VIDEO&mode=ECONOMY'))
      .find(model => model.name === 'Synthetic poster video')
    assert.ok(publicPosterModel, 'The published fixture video model must be visible in the user catalog')
    const originalVideo = join(work, 'black-intro.mp4')
    syntheticVideo(originalVideo)
    await verifyVideoPosters({
      user: settingsUser, other, guest, wait, stop,
      completed: async () => {
        const quoted = await settingsUser('/generation/quotes', post({ type: 'VIDEO', mode: 'ECONOMY', modelId: publicPosterModel.id,
          prompt: 'Synthetic video frame selection', params: { ratio: '16:9', quality: '480P', quantity: 1, duration: 4 } }))
        const result = await submit(quoted, randomUUID(), settingsUser)
        assert.equal(result.status, 202)
        const id = result.value.id
        mkdirSync(join(media, id))
        copyFileSync(originalVideo, join(media, id, '0'))
        javaCommand(['-cp', classpath, 'com.guangxu.studio.release.core.JobFinishFixture', id],
          { env: { ...environment, ...scope('worker') } })
        return id
      },
      markLegacy: id => fixture('legacy-video', id),
      startWorker: ffmpeg => start('worker', workerPort, {
        STUDIO_FFMPEG_BIN: ffmpeg, STUDIO_RELEASE_VIDEO_POSTER_DELAY_MS: '500', STUDIO_RELEASE_MEDIA_CLEANUP_DELAY_MS: '500',
      }),
      expire: id => fixture('expire-media', id),
      evicted: id => !existsSync(join(media, id, '0')) && !existsSync(join(media, id, 'poster.jpg')),
    })
    checkpoint('new and legacy video posters skip black frames, enforce access, and expire with original media')
  } else {
    console.log('SKIP video poster fixture (FFmpeg is unavailable)')
  }

  const modelRevision = '/model-revisions/' + draft.id
  const removal = (reason, status = 200) => ({ method: 'DELETE', body: { reason }, status })
  const removalReason = 'Remove the stopped synthetic model'
  assert.equal((await publisher(modelRevision, removal(removalReason, 403))).code, 'ADMIN_ROLE_REQUIRED')
  assert.equal((await admin(modelRevision, removal(removalReason, 409))).code, 'MODEL_MUST_BE_SUSPENDED')
  await admin(modelRevision + '/suspend', post({ reason: 'Stop the synthetic model before removal' }))
  await admin(modelRevision, removal('', 400))
  assert.deepEqual(await admin(modelRevision, removal(removalReason)), { ok: true })
  assert.deepEqual(await admin(modelRevision, removal(removalReason)), { ok: true })
  for (const account of [admin, publisher]) {
    assert.ok(!(await account('/model-catalog')).some(entry => entry.name === draft.name))
  }
  assert.ok(!(await models(user, 'ECONOMY')).some(entry => entry.id === model.id))
  await publisher(publish, post({ reason: 'Try to republish the removed revision' }, 404))
  await admin(modelRevision + '/suspend', post({ reason: 'Try to stop the removed revision' }, 404))
  const removals = (await admin('/audit-logs')).filter(entry => entry.action === 'MODEL_DELETED')
  assert.deepEqual(removals.map(({ actor, reason }) => ({ actor, reason })), [{ actor: adminEmail, reason: removalReason }])
  assert.equal((await user('/generation/tasks/' + finished.id)).status, 'SUCCEEDED')
  assert.deepEqual((await user('/generation/tasks/' + finished.id + '/media/0', { raw: true, status: 200 })).bytes, png)
  checkpoint('admin-only model deletion, repeat safety, audit and historical media preservation')

  await verifyNotifications({
    user, other, guest, admin, publisher, queued: firstId, succeeded: finished.id, failed: missingKeyTask.id,
    highSpeed: accepted.value.id, moveWindow: (title, window) => fixture('announcement-window', title, window),
  })
  checkpoint('persistent notification events, read receipts, idempotent announcement publication, schedule and withdrawal')

  await verifyMembershipNotifications({ user, other, admin, otherEmail })
  checkpoint('membership change notifications, idempotency, account isolation and independent points credit events')

  await verifyUserAccounts({ admin, publisher, newClient: () => client(userBase, '/api/v1'),
    expire: id => fixture('expire-temporary-password', id) })
  checkpoint('admin account management, temporary password confinement, expiry, session revocation and audit')
  await verifySupportTickets({ user, other, guest, admin, publisher, support, failed: missingKeyTask.id, png: largePng() })
  checkpoint('support role scoping, private tickets and screenshots, duplicate failure feedback, and reply notifications')
  const [localSupportAdminPort] = await freePorts(1)
  const localSupportAdminBase = `http://127.0.0.1:${localSupportAdminPort}`
  const localSupportAdmin = start('admin-api', localSupportAdminPort, {
    STUDIO_ADMIN_ORIGIN: localSupportAdminBase, STUDIO_LOCAL_ADMIN_EMAILS: adminEmail,
  }, true)
  const newLocalSupportClient = () => client(localSupportAdminBase, '/api/admin/v1')
  await wait(async () => (await newLocalSupportClient()('/auth/me', { raw: true })).status === 401, 'local support admin API startup')
  await newLocalSupportClient()('/auth/login', post({ email: supportEmail, password }, 401))
  await verifySupportAccounts({ admin, publisher, support, guest: client(adminBase, '/api/admin/v1', gatewayToken),
    newClient: email => client(adminBase, '/api/admin/v1', gatewayToken, email),
    newLocalClient: newLocalSupportClient,
    expire: email => fixture('expire-support-password', email) })
  await stop(localSupportAdmin)
  checkpoint('admin opens support accounts, one-time credentials, restricted first login, expiry and session revocation')

  const videoPriceEmail = 'video-duration-price@example.test'
  cli('provision-user', { STUDIO_BOOTSTRAP_USER_EMAIL: videoPriceEmail, STUDIO_BOOTSTRAP_USER_NAME: 'Video price fixture',
    STUDIO_BOOTSTRAP_USER_PASSWORD_HASH: hash })
  await admin('/wallet-adjustments', post({ email: videoPriceEmail, credits: 120, plan: 'PRO', reason: 'Video pricing fixture' },
    200, randomUUID()))
  const videoPriceUser = client(userBase, '/api/v1', gatewayToken)
  await videoPriceUser('/auth/login', post({ email: videoPriceEmail, password }))
  const videoPriceProvider = await admin('/ai/providers', post({ ...providerSettings, name: 'Video duration pricing fixture' }))
  await admin('/ai/providers/' + videoPriceProvider.id + '/credential', post({
    apiKey: syntheticCredential, version: videoPriceProvider.version, reason: 'Isolated video duration pricing credential',
  }))
  await verifyVideoDurationPrices({ admin, publisher, customer: videoPriceUser, providerId: videoPriceProvider.id })
  checkpoint('video duration options, independent mode and resolution pricing, and server-side quote validation')
  const decimalWalletEmail = 'decimal-video-wallet@example.test'
  cli('provision-user', { STUDIO_BOOTSTRAP_USER_EMAIL: decimalWalletEmail, STUDIO_BOOTSTRAP_USER_NAME: 'Decimal balance fixture',
    STUDIO_BOOTSTRAP_USER_PASSWORD_HASH: hash })
  await allowBasicModels(decimalWalletEmail)
  const grantDecimal = (credits, status = 200, key = randomUUID()) => admin('/wallet-adjustments',
    post({ email: decimalWalletEmail, credits, plan: 'PRO', reason: 'Decimal settlement fixture' }, status, key))
  await grantDecimal(JSON.rawJSON('3.500'), 400)
  await grantDecimal(3.501, 400)
  await grantDecimal(10)
  const decimalWalletUser = client(userBase, '/api/v1')
  await decimalWalletUser('/auth/login', post({ email: decimalWalletEmail, password }))
  await verifyDecimalVideoSettlement({ customer: decimalWalletUser, finish: (id, fail) =>
    javaCommand(['-cp', classpath, 'com.guangxu.studio.release.core.JobFinishFixture', id],
      { env: { ...environment, ...scope('worker'), STUDIO_TEST_FAIL_TASK: String(fail) } }),
  })
  const decimalGrantKey = randomUUID()
  assert.deepEqual(await grantDecimal(JSON.rawJSON('0.10'), 200, decimalGrantKey), await grantDecimal(0.1, 200, decimalGrantKey))
  await grantDecimal(0.2)
  assert.equal((await decimalWalletUser('/wallet')).available, '6.8')
  const largeDecimal = await grantDecimal(JSON.rawJSON('9223372036854775800.19'))
  assert.equal(largeDecimal.availableBalance, '9223372036854775806.99')
  await grantDecimal(0.02, 400)
  assert.equal((await decimalWalletUser('/me')).availableBalance, largeDecimal.availableBalance)
  assert.equal((await decimalWalletUser('/wallet')).available, largeDecimal.availableBalance)
  checkpoint('fractional API quote, hold, cancellation, failure release, capture, and idempotent settlement')
  await verifyImageQualityPrices({ admin, publisher, customer: videoPriceUser, providerId: videoPriceProvider.id })
  checkpoint('image quality options, independent mode pricing, and point reservation at selected quality')
  const commerceEmail = 'video-commerce@example.test'
  cli('provision-user', { STUDIO_BOOTSTRAP_USER_EMAIL: commerceEmail, STUDIO_BOOTSTRAP_USER_NAME: 'Video commerce fixture',
    STUDIO_BOOTSTRAP_USER_PASSWORD_HASH: hash })
  await admin('/wallet-adjustments', post({ email: commerceEmail, credits: 30, plan: 'PRO', reason: 'Video commerce fixture' },
    200, randomUUID()))
  const commerceUser = client(userBase, '/api/v1')
  await commerceUser('/auth/login', post({ email: commerceEmail, password }))
  const priorOtherPlan = (await other('/me')).plan
  await admin('/wallet-adjustments', post({ email: otherEmail, plan: 'PRO', reason: 'Reach commerce ownership checks' }, 200, randomUUID()))
  await verifyVideoCommerce({ owner: commerceUser, other, guest })
  checkpoint('commerce music previews, private logo uploads, additive video prices, and exactly-once point reservation and refund')
  await verifyImageBrandCommerce({ owner: commerceUser, other, recoverImage: async (id, original) => {
    const folder = join(media, id)
    mkdirSync(folder)
    writeFileSync(join(folder, '.commerce-original'), original)
    fixture('uncertain', id)
    const resumed = start('worker', workerPort)
    try {
      return await wait(async () => {
        const task = await commerceUser('/generation/tasks/' + id)
        return ['SUCCEEDED', 'FAILED'].includes(task.status) ? task : null
      }, 'recovering cached image and rendering logo')
    } finally { await stop(resumed) }
  } })
  await admin('/wallet-adjustments', post({ email: otherEmail, plan: priorOtherPlan, reason: 'Restore fixture plan' }, 200, randomUUID()))
  checkpoint('image brand style, logo scope, separate surcharge, refunds and recovery from a saved image without another vendor call')
  const canvasRenderFixture = { owner: commerceUser, other, ffmpeg: segmentFfmpeg,
    complete: async (id, type, image, durationSeconds = 5) => {
      const folder = join(media, id)
      mkdirSync(folder)
      if (type === 'IMAGE') writeFileSync(join(folder, '0'), image)
      else {
        const video = join(work, id + '.mp4')
        syntheticVideo(video, durationSeconds, segmentFfmpeg)
        writeFileSync(join(folder, '0'), readFileSync(video))
      }
      javaCommand(['-cp', classpath, 'com.guangxu.studio.release.core.JobFinishFixture', id],
        { env: { ...environment, ...scope('worker') } })
    },
    runWorker: async (account, id) => {
      const jobWorker = start('worker', workerPort, { STUDIO_PROVIDER_ALLOWED_HOSTS: 'example.test',
        ...(segmentFfmpeg ? { STUDIO_VIDEO_EDIT_FFMPEG_BIN: segmentFfmpeg } : {}) })
      try {
        return await wait(async () => {
          const task = await account('/generation/tasks/' + id)
          return ['SUCCEEDED', 'FAILED'].includes(task.status) ? task : null
        }, 'project commerce source rendering')
      } finally { await stop(jobWorker) }
    },
  }
  await verifyCommerceSkill(canvasRenderFixture)
  checkpoint('project commerce recomposition, media scope, additive fees and retained versions')
  await verifyCommercePrices({ owner: commerceUser, admin, publisher, guest: anonymousAdmin })
  checkpoint('commerce pricing drafts, admin publish, latest quotes and original task reservations')
  await admin('/wallet-adjustments', post({ email: commerceEmail, credits: 30, reason: 'Audio workflow fixture' },
    200, randomUUID()))
  const voiceQuoteFixture = await verifyAudioSkills({ ...canvasRenderFixture, admin, seedVoice: ({ ownerId, projectId, bytes, durationMs, cues, modelId }) => {
    const file = join(work, randomUUID() + '.wav')
    writeFileSync(file, bytes)
    return fixture('seed-voice-audio', ownerId, projectId, file, String(durationMs), JSON.stringify(cues), ...(modelId ? [modelId] : [])).trim()
  } })
  checkpoint('project music uploads, voice preview assets, separate skill prices, retained audio and saved versions')
  const channelTestEmail = 'media-channels@example.test'
  cli('provision-user', { STUDIO_BOOTSTRAP_USER_EMAIL: channelTestEmail, STUDIO_BOOTSTRAP_USER_NAME: 'Media channels fixture',
    STUDIO_BOOTSTRAP_USER_PASSWORD_HASH: hash })
  await allowBasicModels(channelTestEmail)
  const channelCustomer = client(userBase, '/api/v1', gatewayToken)
  await channelCustomer('/auth/login', post({ email: channelTestEmail, password }))
  await verifyMediaProviderChannels({ admin, publisher, customer: channelCustomer })
  await verifyVoiceProviders({ owner: channelCustomer, admin, publisher,
    guest: client(adminBase, '/api/admin/v1', gatewayToken), audio: voiceQuoteFixture })
  checkpoint('speech model selection and admin permissions, independent published prices, billing and quote retention')
  checkpoint('isolated media providers, Qwen credentials and routes, and allowed MiniMax duration and resolution pairs')

  if (liveTokenPlan) await runLiveTokenPlan({ admin, publisher, user, other, providerId: managedProvider.id, providerAlias: managedProvider.alias,
    imageRevision: managedImage, videoRevision: managedVideo, workerPort, email })
  await checkEmail()
  await user('/auth/logout', post({}))
  await user('/me', { status: 401 })
  passed = true
  }
} catch (error) {
  failure = error
} finally {
  const shutdown = await Promise.allSettled([...children].map(stop))
  for (const result of shutdown) if (result.status === 'rejected') failure ||= result.reason
  if (fixtureCompiled && databaseAttempted) {
    try { fixture('cleanup') } catch (error) { failure = new AggregateError([...(failure ? [failure] : []), error], 'Integration cleanup failed; inspect generated database ' + database) }
  }
  if (failure) {
    // Retain application logs for diagnosis; discard keys, media, copied binaries and fixture classes.
    for (const name of readdirSync(work)) if (!name.endsWith('.log')) rmSync(join(work, name), { force: true, recursive: true })
    console.error(redact(failure.stack || failure))
    if (failure instanceof AggregateError) for (const error of failure.errors) console.error(redact(error.stack || error))
    if (liveReport && liveReport.status !== 'failed') {
      liveReport.status = 'failed'
      liveReport.failure = { stage: liveReport.stage, name: failure.name || 'Error', code: 'REGRESSION_OR_CLEANUP_FAILED' }
    }
    writeLiveReport()
    console.error('Test logs: ' + work)
    writeReport('failed', failure, work)
    process.exitCode = 1
  } else {
    rmSync(work, { force: true, recursive: true })
    assert.ok(passed, 'Integration checks did not finish')
    checkpoint('integration complete; test children stopped and disposable database/roles removed')
    writeReport('passed')
  }
}
