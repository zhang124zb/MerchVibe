# 正式运行集成测试

这里的测试启动正式后端 JAR 的 `release,user-api`、`release,admin-api` 和 `release,worker` 独立进程。使用真实 PostgreSQL、正式 Flyway 迁移和 `deploy/release/database-grants.sql` 中的权限划分。测试不需要额外 npm 包，也不安装或启动数据库。

先在仓库根目录构建：

```powershell
./scripts/build.ps1 -JavaHome 'C:/Program Files/Java/jdk-21'
```

需要 Node.js 24+、JDK 21+（含 `java`、`javac`、`jar`），以及 PostgreSQL 15+。`JAVA_HOME` 未设置时从 `PATH` 查找 JDK 工具。测试从独立可运行 JAR 的 `BOOT-INF/classes` 和 `BOOT-INF/lib` 提取正式类与依赖，在本次临时目录中编译和运行辅助程序，无需 Maven、依赖清单或外部 Maven 缓存。

## 推荐：由测试脚本创建临时 PostgreSQL 集群

```powershell
./scripts/test.ps1 -JavaHome 'C:/Program Files/Java/jdk-21' -PostgresBin 'C:/PostgreSQL/17/bin'
```

`-PostgresBin` 指向已有 PostgreSQL 安装的 `bin` 目录；外层脚本创建新的数据目录、随机密码和端口，并在测试后停止和删除该集群。也可以显式选择 `./scripts/test.ps1 -DownloadPostgres` 下载测试数据库运行文件。测试不会连接或修改已有 PostgreSQL 服务。

只验证参考图／首帧视频的估价、报价、可选视觉分析、固定模型、提交和退款时，加 `-ReferenceOnly`（直接调用 Node 时为 `--reference-only`）。它仍创建隔离数据库和角色、执行正式迁移并启动真实 API／worker，使用合成凭据及禁止外部生成的供应商配置。结果写入 `artifacts/test-results/integration-reference-video.json`；此专项不代表全套回归通过。`-JavaHome` 请使用绝对路径。

## 使用调用者提供的临时数据库服务

只能连接 loopback。管理员账户须能创建/删除数据库和角色；独立临时集群的超级用户最直接。不得传入生产连接或共享业务数据库。允许创建资源的标记必须显式设置：

```powershell
$env:JAVA_HOME = 'C:/Program Files/Java/jdk-21'
$env:STUDIO_TEST_ALLOW_DATABASE_CREATE = 'true'
$env:STUDIO_TEST_JDBC_URL = 'jdbc:postgresql://127.0.0.1:55432/postgres'
$env:STUDIO_TEST_DB_USER = 'studio_test_admin'
# 从交互输入、密码管理器或 CI secret 注入；不要将密码提交到仓库。
$env:STUDIO_TEST_DB_PASSWORD = [System.Net.NetworkCredential]::new('', (Read-Host '临时数据库密码' -AsSecureString)).Password
node ./tests/integration/run.mjs
if ($LASTEXITCODE -ne 0) { throw 'Integration test failed' }
```

也可以省略 `STUDIO_TEST_JDBC_URL`，改用 `STUDIO_TEST_DB_HOST`（默认 `127.0.0.1`）、`STUDIO_TEST_DB_PORT`（默认 `5432`）和 `STUDIO_TEST_ADMIN_DATABASE`（默认 `postgres`）。JDBC URL 不接受内嵌账户密码、故障转移主机或自定义 socket factory。允许的连接参数为 `sslmode`、`connectTimeout`、`socketTimeout`、`ApplicationName`。

默认测试 `artifacts/backend/studio-backend.jar`；不存在时回退到 `backend/target/studio-backend-0.1.0-SNAPSHOT.jar`。可使用 `STUDIO_TEST_BACKEND_JAR` 显式指定其他独立可运行构建产物。所有默认路径均相对于脚本所在仓库，不依赖当前工作目录或本机历史缓存路径。

## 验证范围

- 56 项本机环回绑定、代理头伪造和管理员允许名单边界检查，确认正式部署仍要求签名网关。
- `LocalAdminLoginFixture` 在真实受限 admin-api 数据库角色下验证管理员与发布员的独立登录、会话、角色限制、退出、错误密码、停用、允许名单、同浏览器换号和生产身份绑定。测试使用一次性数据库中的随机账号。
- 提示词输入/返回上限、上游错误脱敏和跨实例数据库限频；不发起真实 DeepSeek 请求。
- 64KB 实际请求体限制，包括 chunked、字符读取及 JSON 尾随空白；拒绝多个顶层 JSON。
- 本机单图商品生成的报价、视觉模型档位和优先级、参考图权限与首帧规范；验证任务提交后快照和阶段、积分预留和失败释放。供应商协议用合成素材验证图像数据与内部提示词的字段。
- 本地参考图的 JPEG/PNG 上传与预览、图片独立大小上限、账号隔离、并发数量上限、重启后保留和删除。正式运行配置无上传入口。
- 连接地址/密钥快照并发一致性，媒体固定已验证 IP 下载、精确主机白名单和无凭据下载头。
- 报价每账号每分钟 30 次、20 个有效未用报价、每批最多清理 200 条无任务引用的过期报价。
- 收费优化的账号范围幂等、加密结果重放、并发防重复扣费、24 小时过期 tombstone、结算与缓存原子回滚；`PromptIdempotencyFixture database` 执行数据库检查。
- Token Plan 原生图片/异步视频协议、管理端只写 Key、修改连接暂停模型、轮换 Key 保留发布状态。
- 五种数据库角色的权限隔离；正式迁移、内部账户开通、关闭公开注册。
- 用户/管理员 API 端口和路由隔离、Origin 校验、安全 Cookie、管理员 RSA 签名网关断言与 MFA 校验、网关身份和管理员会话绑定。
- 管理员创建模型草稿，发布员复核发布。直接请求验证双方操作权限、既有创作者和路由配置人限制、发布员待发布目录及会话角色实时校验。
- 模型查询、有效报价、报价归属/过期/规格校验、模型停用和访问策略撤销。
- 并发钱包调整和任务幂等、余额竞争防超支、用户和管理端取消、重复取消只释放一次。
- 实际 worker 在缺少供应商密钥时释放积分、重启后处理过期租约、准确的钱包流水和只追加审计。
- 使用测试辅助程序调用正式事务服务，验证错误租约拒绝、成功结算、重复成功和迟到失败不重复扣费；成功媒体仅属主可读，支持 HTTP Range。

默认回归使用 `ark-fixture` 和合成 Token Plan 配置，密钥目录为空，不调用真实供应商。成功文件是测试生成的一像素 PNG，由 `JobFinishFixture` 调用正式 `ReleaseJobs` 服务完成结算；该步骤验证结算与媒体访问，不声称验证真实供应商端到端生成。辅助 Java 文件只在临时目录编译，不加入后端产物，不提供认证绕过接口。

## 显式真实媒体联调

`node tests/integration/run.mjs --live-token-plan` 仅在 `STUDIO_LIVE_PROVIDER_TEST=true`、父进程注入 `STUDIO_LIVE_TOKEN_PLAN_KEY`，并明确设置 `STUDIO_TOKEN_PLAN_DOWNLOAD_HOSTS` 时运行。下载域名限于已核对的深圳、上海、北京、乌兰察布结果桶和本轮实际核对的 `dashscope-a717.oss-accelerate.aliyuncs.com`；不接受通配符。Key 不传命令行或 Java 子进程，由正式管理接口写入一次性数据库中的加密凭据。

Windows 已有 DPAPI 凭据 `.private/token-plan.credential` 时，运行 `scripts/test-token-plan.ps1 -Live -DownloadPostgres`，可加 `-JavaHome`。本测试先执行完整默认回归，再用临时双管理员启用并审核模型，通过用户接口各提交一次 1K 图片、480P 四秒视频。每个任务最多轮询七分钟，不自动重发付费生成 POST；确认媒体签名、所有权、下载和恰好两次扣款。供应商异常时报告实际阶段和错误码，保留已完成媒体，不能将模型列表成功视为生成成功。

报告与真实产物按随机运行目录保存在 `artifacts/test-results/token-plan-live/<运行标识>/`，整套 live 结果另写 `integration-token-plan-live.json`，默认回归继续使用 `integration.json`。可通过 `STUDIO_TEST_JAVA_HOSTS_FILE` 显式指定本机联调的 Java hosts 文件；文件中的地址仍须通过正式传输层的公网 IP 与 TLS 主机名校验。

每次运行创建随机 `guangxu_test_<12位随机值>` 数据库以及五个同后缀角色。脚本不复用、重设密码或删除已有角色；删除前同时检查资源名和本次运行的所有权注释。在 `finally` 中停止子进程并删除本次数据库和角色。失败时保留临时目录中的 `.log` 文件并输出路径，删除公钥、媒体、复制的 JAR 和编译文件；清理失败同样返回非零。强制结束整个 Node 进程或断电无法执行 `finally`，应销毁调用者准备的整个临时 PostgreSQL 集群。

成功和失败均写入 `artifacts/test-results/integration.json`，包含状态、开始/结束时间和已完成检查点；失败时另含日志目录。报告不记录连接凭据、账户密码或签名私钥。命令返回 `0` 表示检查和清理全部通过；任何检查或清理失败均返回非零。

测试账户密码、BCrypt 12 哈希、数据库角色密码及 RSA 密钥均每次随机生成；密码不作为命令行参数。应用子进程不继承外部 `STUDIO_*`、`DEEPSEEK_*` 配置，以避免意外使用真实供应商配置。浏览器和前端构建验证由独立检查负责。
## 专项回归

正常回归继续运行 run.mjs。在同一测试环境下可用 --billing-only 验证沙箱支付、企业开通、套餐、退款、规格报价及按档位授权。可用 --email-only 单独复跑本机 SMTP 模拟、邮箱注册和找回密码。Windows 的 scripts/test.ps1 分别接受 -BillingOnly 和 -EmailOnly，报告仍写入 artifacts/test-results。这两组专项使用测试账户和隔离数据库。

