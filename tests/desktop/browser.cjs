const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const root = path.resolve(__dirname, '../..');
const live = process.argv.includes('--live');
const report = { status: 'running', startedAt: new Date().toISOString(), liveProviderCall: live, checks: [] };
function checked(name, evidence = {}) { report.checks.push({ name, ...evidence }); console.log(JSON.stringify({ name, ...evidence })); }

function localAddresses() {
  const runtime = JSON.parse(fs.readFileSync(path.join(root, '.private/local/runtime.json'), 'utf8').replace(/^\uFEFF/, ''));
  const addresses = {};
  const ports = [];
  for (const key of ['userPort', 'adminPort', 'workerPort', 'webPort', 'adminWebPort']) {
    const port = runtime.app?.[key];
    assert.ok(Number.isInteger(port) && port >= 1024 && port <= 65535, `Invalid local app port: ${key}`);
    ports.push(port);
    addresses[key] = `http://127.0.0.1:${port}`;
  }
  assert.equal(new Set(ports).size, ports.length, 'Local app ports must be distinct');
  return { user: addresses.webPort, admin: addresses.adminWebPort, userApi: addresses.userPort };
}

function loadPlaywright() {
  if (process.env.STUDIO_PLAYWRIGHT_MODULE) {
    return require(path.resolve(process.env.STUDIO_PLAYWRIGHT_MODULE));
  }
  try {
    return require(require.resolve('playwright', {
      paths: [root, path.join(root, 'frontend/web'), path.join(root, 'frontend/admin')],
    }));
  } catch (error) {
    if (error.code !== 'MODULE_NOT_FOUND') throw error;
  }
  if (process.env.USERPROFILE) {
    const bundled = path.join(process.env.USERPROFILE,
      '.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright');
    if (fs.existsSync(bundled)) return require(bundled);
  }
  throw new Error('Playwright was not found. Set STUDIO_PLAYWRIGHT_MODULE to its installed module directory.');
}

function chromeExecutable() {
  if (process.env.STUDIO_CHROME_PATH) {
    const configured = path.resolve(process.env.STUDIO_CHROME_PATH);
    assert.ok(fs.existsSync(configured), 'STUDIO_CHROME_PATH does not point to an existing executable');
    return configured;
  }
  const directories = [process.env.ProgramFiles, process.env['ProgramFiles(x86)'], 'C:/Program Files'];
  for (const directory of directories.filter(Boolean)) {
    const executable = path.join(directory, 'Google/Chrome/Application/chrome.exe');
    if (fs.existsSync(executable)) return executable;
  }
  throw new Error('Chrome was not found. Set STUDIO_CHROME_PATH to chrome.exe.');
}

(async () => {
  let browser;
  try {
    const { chromium } = loadPlaywright();
    const address = localAddresses();
    const accounts = JSON.parse(fs.readFileSync(path.join(root, '.private/local/accounts.json'), 'utf8').replace(/^\uFEFF/, ''));
    browser = await chromium.launch({ executablePath: chromeExecutable(), headless: true, args: ['--no-sandbox', '--disable-gpu'] });
    const context = await browser.newContext({ viewport: { width: 1920, height: 1080 } });
    const errors = [];
    const page = await context.newPage();
    page.on('pageerror', error => errors.push(error.message));
    await page.goto(address.user);
    assert.match(await page.title(), /MerchVibe/);
    assert.equal(await page.locator('.tool-card').count(), 0);
    await page.getByRole('heading', { name: '商业创作示例' }).waitFor();
    const homeCopy = await page.locator('body').innerText();
    for (const removed of ['短剧开场', '概念场景', '场景概念', '短剧漫剧', '影视作品', '动画动漫']) {
      assert.ok(!homeCopy.includes(removed), 'Removed noncommercial entry remains: ' + removed);
    }
    const entertainmentImages = selector => page.locator(selector).evaluateAll(images =>
      images.filter(image => /gallery-0[1234578]\.webp/.test(image.getAttribute('src') || '')).length);
    assert.equal(await entertainmentImages('.media-card img'), 0, 'Removed story/anime gallery imagery remains');
    await page.getByRole('button', { name: '更多灵感' }).click();
    await page.getByRole('heading', { name: '提示词模板' }).waitFor();
    assert.equal(await page.locator('.tool-card').count(), 4);
    assert.equal(await entertainmentImages('.tool-card img'), 0, 'Removed story/anime template imagery remains');
    await page.goto(address.user);
    checked('MerchVibe home gallery, dedicated template page and removed entertainment content');
    await page.locator('.login-btn').click();
    const dialog = page.getByRole('dialog');
    assert.equal(await dialog.getByRole('button', { name: '注册账户 · 暂未开放' }).isDisabled(), true);
    await dialog.getByLabel('邮箱').fill(accounts.user.email);
    await dialog.getByLabel('密码').fill(accounts.user.password);
    const userResponse = page.waitForResponse(r => r.url().endsWith('/api/v1/auth/login') && r.request().method() === 'POST');
    await dialog.getByRole('button', { name: '登录', exact: true }).click();
    const login = await userResponse;
    assert.equal(login.status(), 200, 'User login failed');
    const user = await login.json();
    await page.locator('#user-label').filter({ hasText: '测试用户' }).waitFor();
    checked('user browser login and disabled registration', { userId: user.id });
    const registration = await context.request.post(address.user + '/api/v1/auth/register', { headers: { Origin: address.user }, data: {} });
    assert.equal(registration.status(), 403);
    assert.equal((await registration.json()).code, 'REGISTRATION_CLOSED');
    checked('registration blocked by backend');
    const admin = await context.newPage();
    admin.on('pageerror', error => errors.push(error.message));
    await admin.goto(address.admin);
    await admin.getByLabel('邮箱').fill(accounts.admin.email);
    await admin.getByLabel('密码').fill(accounts.admin.password);
    const adminResponse = admin.waitForResponse(r => r.url().endsWith('/api/admin/v1/auth/login') && r.request().method() === 'POST');
    await admin.getByRole('button', { name: '登录', exact: true }).click();
    const adminLogin = await adminResponse;
    assert.equal(adminLogin.status(), 200, 'Admin login failed');
    const administrator = await adminLogin.json();
    assert.equal(administrator.email, accounts.admin.email);
    assert.equal(administrator.role, 'ADMIN');
    await admin.getByRole('button', { name: '退出管理端' }).waitFor();
    checked('admin browser login', { adminId: administrator.id });
    const cookies = await context.cookies();
    assert.ok(cookies.some(c => c.name === 'guangxu-local-user' && c.httpOnly));
    assert.ok(cookies.some(c => c.name === 'guangxu-local-admin' && c.httpOnly));
    checked('separate HttpOnly local sessions');
    const cross = await context.request.get(address.user + '/api/admin/v1/me');
    assert.ok(cross.status() !== 200 || !(cross.headers()['content-type'] || '').includes('application/json'), 'User site must not expose admin data');
    const directCross = await context.request.get(address.userApi + '/api/admin/v1/me');
    assert.equal(directCross.status(), 404);
    checked('user backend rejects admin API');
    const administratorFile = path.join(root, '.private/local/管理员账号.txt');
    if (fs.existsSync(administratorFile)) {
      const records = [...fs.readFileSync(administratorFile, 'utf8').matchAll(/账号：([^\r\n]+)\r?\n密码：([^\r\n]+)/g)];
      const publisher = records.find(record => record[1] === 'publisher@guangxu.local');
      if (publisher && !publisher[2].startsWith('未找到')) {
        const publisherContext = await browser.newContext({ viewport: { width: 1550, height: 1060 } });
        const publisherPage = await publisherContext.newPage();
        publisherPage.on('pageerror', error => errors.push(error.message));
        await publisherPage.goto(address.admin);
        await publisherPage.getByLabel('邮箱').fill(publisher[1]);
        await publisherPage.getByLabel('密码').fill(publisher[2]);
        const loginResponse = publisherPage.waitForResponse(r => r.url().endsWith('/api/admin/v1/auth/login') && r.request().method() === 'POST');
        await publisherPage.getByRole('button', { name: '登录', exact: true }).click();
        const response = await loginResponse;
        assert.equal(response.status(), 200, 'Publisher login failed');
        const publishingAccount = await response.json();
        assert.equal(publishingAccount.email, publisher[1]);
        assert.equal(publishingAccount.role, 'PUBLISHER');
        await publisherPage.getByRole('button', { name: '退出管理端' }).waitFor();
        await publisherPage.reload();
        await publisherPage.getByRole('heading', { name: '模型发布', exact: true }).waitFor();
        const navigation = publisherPage.getByRole('navigation', { name: '管理导航' });
        assert.deepEqual(await navigation.getByRole('button').allTextContents(), ['模型发布']);
        await publisherPage.goto(address.admin + '/#providers');
        await publisherPage.waitForURL('**/#models');
        await publisherPage.getByRole('heading', { name: '待发布模型', exact: true }).waitFor();
        for (const endpoint of ['/me', '/model-catalog']) {
          const result = await publisherContext.request.get(address.admin + '/api/admin/v1' + endpoint);
          assert.equal(result.status(), 200, 'Publisher access failed: ' + endpoint);
          if (endpoint === '/me') {
            const current = await result.json();
            assert.equal(current.email, publisher[1]);
            assert.equal(current.role, 'PUBLISHER');
          }
        }
        for (const endpoint of ['/scheduler/queue', '/audit-logs', '/ai/providers', '/model-access-policies']) {
          const result = await publisherContext.request.get(address.admin + '/api/admin/v1' + endpoint);
          assert.equal(result.status(), 403, 'Publisher unexpectedly allowed: ' + endpoint);
          assert.equal((await result.json()).code, 'ADMIN_ROLE_REQUIRED');
        }
        assert.equal((await (await context.request.get(address.admin + '/api/admin/v1/me')).json()).email, accounts.admin.email);
        const logout = publisherPage.waitForResponse(r => r.url().endsWith('/api/admin/v1/auth/logout') && r.request().method() === 'POST');
        await publisherPage.getByRole('button', { name: '退出管理端' }).click();
        assert.ok((await logout).ok(), 'Publisher logout failed');
        assert.equal((await publisherContext.request.get(address.admin + '/api/admin/v1/me')).status(), 401);
        await publisherContext.close();
        checked('publisher browser login, session reload, scoped model reads, admin operation denial and independent logout');
      }
    }
    if (live) {
      const capability = await context.request.get(address.user + '/api/v1/generation/capabilities');
      assert.equal((await capability.json()).promptOptimization.enabled, true);
      const pricingResponse = await context.request.get(address.user + '/api/v1/generation/prompt-pricing');
      assert.equal(pricingResponse.status(), 200);
      const pricing = await pricingResponse.json();
      const optimized = await context.request.post(address.user + '/api/v1/generation/prompt-optimize', {
        headers: { Origin: address.user, 'Idempotency-Key': require('node:crypto').randomUUID() },
        data: {
          prompt: '设计一条6秒香水产品短片：冰雪中的透明香水瓶，晶莹冰块近景，镜头沉稳推进，停在正面产品定帧。',
          type: 'VIDEO',
          expectedPoints: pricing.points,
        },
        timeout: 40000,
      });
      const data = await optimized.json();
      checked('live prompt optimization', { httpStatus: optimized.status(), outputCharacters: data.prompt?.length || 0, errorCode: data.code });
      assert.equal(optimized.status(), 200, 'Prompt optimization live call failed');
      assert.deepEqual(Object.keys(data), ['prompt']);
      assert.ok(data.prompt.length > 30);
      assert.equal(await page.getByRole('button', { name: '优化提示词', exact: true }).count(), 0);
      assert.ok(!(await page.locator('body').innerText()).includes(data.prompt));
      checked('legacy optimization integration kept out of the creation interface');
    }
    fs.mkdirSync(path.join(root, '.work/desktop'), { recursive: true });
    await page.screenshot({ path: path.join(root, `.work/desktop/user-browser${live ? '-live' : ''}.png`), fullPage: true });
    await admin.screenshot({ path: path.join(root, `.work/desktop/admin-browser${live ? '-live' : ''}.png`), fullPage: true });
    assert.deepEqual(errors, [], 'Frontend JavaScript error');
    checked('both frontends without JavaScript errors');
    report.status = 'passed';
  } catch (error) {
    report.status = 'failed';
    report.error = error.message;
    throw error;
  } finally {
    report.endedAt = new Date().toISOString();
    fs.mkdirSync(path.join(root, 'artifacts/test-results'), { recursive: true });
    fs.writeFileSync(path.join(root, `artifacts/test-results/desktop-browser${live ? '-live' : ''}.json`), JSON.stringify(report, null, 2));
    if (browser) await browser.close();
  }
})().catch(error => { console.error(error.message); process.exitCode = 1; });
