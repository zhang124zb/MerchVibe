# 本机真实服务验证

`browser.cjs` 使用真实 Chrome、真实页面、Java API 和持久化 PostgreSQL，不使用模拟服务或测试替身。

先在项目根目录实际运行 `Start.bat`，等待用户站和管理站就绪。本脚本不启动或停止服务；从 `.private/local/runtime.json` 的 `app` 配置读取实际端口，校验为 1024 至 65535 的互异整数，所有请求地址固定使用 127.0.0.1。

运行时读取本机 `.private/local/accounts.json`，完成用户和主管理员登录。如 `.private/local/管理员账号.txt` 中已有发布员记录，再用独立浏览器会话验证发布员登录、刷新、待发布模型目录和退出，并核对队列、审计、供应商和访问规则接口返回 403。测试还核对 MerchVibe 品牌、4 个商业模板及移除的娱乐题材入口。不要将私有文件提交到 Git。需要 Windows、Node.js 24+、已安装的 Chrome 和 Playwright 模块。

```powershell
node .\tests\desktop\browser.cjs
```

默认验证真实登录、注册关闭、独立 HttpOnly 会话、用户 API 与管理 API 隔离，以及页面没有 JavaScript 错误。默认不会点击「优化提示词」或调用真实厂商。登录会创建数据库会话，注册验证发送一次预期被拒绝的请求。

Playwright 按以下顺序查找：`STUDIO_PLAYWRIGHT_MODULE` 指定的模块目录、项目内安装的 `playwright`（包含两个前端目录）、当前 Windows 用户的 Codex 运行包。Chrome 优先使用 `STUDIO_CHROME_PATH`，其次查找 Program Files 中的 Google Chrome。显式配置的路径无效时会报错，便于排查。

```powershell
$env:STUDIO_PLAYWRIGHT_MODULE = 'C:\tools\node_modules\playwright'
$env:STUDIO_CHROME_PATH = 'C:\Program Files\Google\Chrome\Application\chrome.exe'
node .\tests\desktop\browser.cjs
```

如需验证保留的文本优化 API，先在管理端配置并审核对应文本模型。明确加上 `--live` 才会通过测试账号读取报价并发起一次实际厂商请求。此调用可能产生费用或受到厂商限流。脚本校验响应并检查首页无优化按钮。商品图生成链路由隔离集成测试覆盖。

```powershell
node .\tests\desktop\browser.cjs --live
```

报告保存到 `artifacts/test-results/desktop-browser.json`，真实厂商模式使用 `desktop-browser-live.json`。成功时的两个页面截图保存到 `.work/desktop/user-browser.png` 与 `admin-browser.png`，真实厂商模式文件名增加 `-live`。项目根目录根据脚本所在目录定位，因此也可从其他工作目录通过绝对路径运行。

## 启停与持久化验证

`lifecycle.ps1` 调用项目已有的真实启动和停止脚本，使用它们各自的进程互斥锁，不模拟服务、不自行终止进程，也不调用厂商。

**此测试会停止本项目当前运行的六个服务（包含 PostgreSQL），保留数据库、账号和作品数据，然后重新启动并保持运行。** 请在允许本项目服务短暂中断时执行。

```powershell
pwsh -NoProfile -File .\tests\desktop\lifecycle.ps1
```

测试先启动服务但不打开浏览器，核对六份进程清单与实际进程身份，再次启动并确认六个 PID 和启动时间均未变化；随后停止服务并确认清单全部清除，重新启动并验证健康状态。测试只比较 `.private/local/accounts.json` 的 SHA256，以确认启停没有改变账号文件。报告不会包含私有配置、账号内容或哈希。

结果保存到 `artifacts/test-results/desktop-lifecycle.json`。默认等待健康状态最多 120 秒，可通过 `-ReadinessTimeoutSeconds 180` 调整。失败时保留启动脚本已有的清理行为和日志，不会额外强制结束进程。

## 解压目录与路径可移植验证

`portable-paths.ps1` 不读取当前实例的 `.private`，也不启动或停止服务。它在 `.work` 下建立临时目录，检查路径以相对形式保存、解压目录包含空格和中文、目录移动后重新定位、历史绝对路径重定位、旧 JDK 路径优先改用内置 Java，以及拒绝目录外的绝对路径或 `../` 路径。

```powershell
& .\runtime\pwsh\pwsh.exe -NoProfile -File .\tests\desktop\portable-paths.ps1
```

首次启动默认使用原端口。若需在同一台机器旁路验证另一份解压包，可在**尚未生成 `.private/local/runtime.json` 的新目录**中指定偏移；它同时作用于数据库和五个应用端口，初始化后写入该目录的配置，后续启动沿用已保存的端口。

```powershell
$env:STUDIO_DESKTOP_PORT_OFFSET = '10000'
try {
  & .\runtime\pwsh\pwsh.exe -NoProfile -File .\scripts\desktop-launch.ps1 -Open None
} finally {
  Remove-Item Env:STUDIO_DESKTOP_PORT_OFFSET -ErrorAction SilentlyContinue
}
```

该示例用户站为 `http://127.0.0.1:15173`，管理站为 `http://127.0.0.1:15174`。偏移范围为 0～45000；若端口已被其他进程占用，首次初始化在启动数据库前明确报错，不会连接到另一份实例。交付包不附带旧 `.private`，因此不会复制原机器的数据库密码、进程清单或 DPAPI 凭据；首次启动自动生成本机状态。
