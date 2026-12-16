# MerchVibe v1.7

## GitHub 源码版本

本仓库提供源码、资源、测试、部署脚本和配置模板。测试包内的便携运行环境 `runtime/`、构建产物 `artifacts/`、本机数据 `.private/` 及真实凭据（`.env.local`、`test-config/providers.json`）不进入 Git。

从 GitHub 克隆后，请按下文「构建」和「运行」说明准备依赖，并参考 `.env.example` 配置自己的环境和供应商凭据。`Start.bat` 及「测试员必读」中的免安装启动说明适用于包含运行环境和构建产物的完整测试包。

Linux 服务端部署见 [部署手册](deploy/linux/README.md)。积分与会员沙箱、视频规格配置及授权迁移见 [发布说明](docs/发布说明-v1.7.md)。

面向品牌宣传片、广告和电商商品内容的生成平台，包含独立的 Vue 3 用户站、Vue 3 管理站和 Java Spring Boot 服务端。数据使用 PostgreSQL。用户可使用内部账号登录。配置发信服务后可开启公开邮箱注册和密码找回。邮箱注册用户初次开户获赠 1 积分。

用户工作台保留深蓝黑背景、青紫渐变光边和玻璃卡片布局，采用提供的 MerchVibe 购物车与增长箭头标识；桌面显示图标和名称，收起侧栏及小尺寸位置显示购物车标记。模板和示例聚焦商品展示、广告营销、品牌宣传及产品摄影。

## 本机一键启动

在当前文件夹双击 `Start.bat`，自动启动持久化 PostgreSQL、用户 API、管理 API、生成 Worker 和两个网页，并打开浏览器。`Client.bat`、`Admin.bat` 分别打开对应网页，`Stop.bat` 停止本项目服务并保留数据库。

测试用户为 `test@guangxu.local`。本机后台使用管理员 `admin@guangxu.local` 和发布员 `publisher@guangxu.local`，测试包将账号信息写入 `.private/local/管理员账号.txt`。两人分别验证密码与会话。管理员配置供应商与模型草稿，发布员只能查看待复核模型和执行发布。

供应商地址、Key 和模型档位现在从管理端「AI 配置」维护；凭据为只写输入，数据库加密保存，用户端不获得 Key。`ConfigureDeepSeek.bat` 保留给首次初始化导入，已有提示词模型时应在管理端轮换 Key。详细步骤见[本机启动说明](docs/本机启动说明.md)。

用户端顶部可切换生成模式，登录后会保存选择。特价模式面向所有账号，沿用一期创作流程和已配置的模型积分价格。高速模式面向专业和旗舰账号，使用管理端单独发布的高速模型，按可用并发派发。管理端可在「账户额度」中调整用户等级。积分旁的「升级」入口展示三档会员方案，参考价格和积分仅用于界面展示。

高速模式建议先审核发布一款图片模型和一款视频模型。默认每条供应商连接最多同时执行 2 个高速图片任务和 1 个高速视频任务，等待轮询的异步视频计入额度。多个 Worker 共用数据库计数，同一环境应统一限额配置。可通过 `STUDIO_RELEASE_HIGH_SPEED_IMAGE_LIMIT`、`STUDIO_RELEASE_HIGH_SPEED_VIDEO_LIMIT` 及 `STUDIO_RELEASE_HIGH_SPEED_PROVIDER_LIMITS` 按连接调整。平台限额应按厂商账号实测容量设置，共用厂商账号时，上游额度仍会共享。

管理端的任务队列显示平台排队、商品素材理解、厂商生成及作品取回的耗时。验收高速与特价时使用相同模型和规格，分别比较中位数和高峰分位数。视频生成耗时含平台确认结果的轮询间隔，内联图片的响应传输计入厂商生成阶段。

当前已实现账号和会话隔离、模型分档授权与双人发布、报价、持久化任务、积分冻结和结算、管理审计与私有作品下载。充值、企业开通和升级退款提供沙箱。媒体支持及配置见[接口协议与模型兼容性](docs/接口协议与模型兼容性.md)。正式支付和多分镜导出属于后续功能。

本机模式下，登录用户端后可在「创作」上传、预览、移除 JPEG 或 PNG。每张上限 5 MiB，每账号最多保存 10 张，原图保存在本机私有媒体目录的 `reference-images` 子目录。选中一张用于本次生成后，提交商品描述、图片或视频规格并确认总积分。后台先用支持图片输入的提示词优化模型理解商品，再把内部提示词和商品图交给生成模型。图片使用千问图生图，视频使用万相首帧模式。用户端展示阶段和作品，保留用户提交的原始描述。

在管理端为经验证可接收图片的 OpenAI 兼容 Chat Completions 模型创建「提示词优化」草稿，勾选「支持图片输入」，交由独立发布员复核发布。系统按用户档位及模型优先级选择符合条件的模型。素材准备和生成由一次报价结算，任务失败释放冻结积分。已接收任务在 PostgreSQL 中临时保留一份私有输入，结算时清理。视频首帧的宽和高均须至少为 240 像素，长边不超过短边的 8 倍，使用 JPEG 或无透明通道的 PNG。 [万相视频接口](https://help.aliyun.com/zh/model-studio/wan3-video-generation-api-reference)

## 目录

```text
guangxu/
  backend/              Java 21 Maven 工程、Flyway 迁移
  frontend/
    web/                Vue 3 用户端
    admin/              Vue 3 独立管理端
  deploy/release/        数据库授权、Nginx 配置
  scripts/              构建、运行、测试脚本
  tests/integration/    可重复执行的正式服务集成测试
  docs/                 部署说明、设计和验证记录
  artifacts/            构建与测试生成的文件，Git 忽略
  .env.example          环境配置模板
```

## 构建

需要 PowerShell 7、Node.js 24 和 Java 21 或更新版本的 JDK。在仓库根目录运行。本机现有 JDK 路径如下，其他环境可以通过 `JAVA_HOME` 或 `-JavaHome` 指定。

```powershell
./scripts/build.ps1 -JavaHome 'C:\Program Files\Java\jdk-23'
```

构建结果在 `artifacts/backend/studio-backend.jar`、`artifacts/web/` 和 `artifacts/admin/`。源码、依赖锁文件、脚本和配置模板进入 Git，依赖缓存、真实配置和构建产物由 `.gitignore` 排除。

## 自动化测试

以下命令下载并校验固定版本的 PostgreSQL 测试工具，在独立的环回端口创建临时数据库，运行真实 Java 服务，执行集成测试并清理进程。测试不调用收费厂商。

```powershell
./scripts/test.ps1 -JavaHome 'C:\Program Files\Java\jdk-23' -DownloadPostgres
```

已有 PostgreSQL 程序目录时，可将 `-DownloadPostgres` 换为 `-PostgresBin 'C:\Program Files\PostgreSQL\17\bin'`。测试入口和配置说明见 [tests/integration/README.md](tests/integration/README.md)。结果保存到 `artifacts/test-results/`。

一键启动后的真实双端浏览器验证见 [tests/desktop/README.md](tests/desktop/README.md)。默认不调用模型，显式 `--live` 才验证一次真实 DeepSeek 请求。

已在本机加密保存 Token Plan 临时凭据后，可显式执行真实媒体联调（会消耗供应商额度）：

```powershell
./scripts/test-token-plan.ps1 -Live -JavaHome 'C:\Program Files\Java\jdk-23' -DownloadPostgres
```

此测试使用独立临时库和两名临时审核管理员，各提交一次 1K 图片和 480P、4 秒视频，不发布本机正式库中的草稿。结果与媒体保存在 `artifacts/test-results/token-plan-live/`。如本机代理将域名解析为 `198.18.*`，可运行 `scripts/update-local-provider-dns.ps1` 后重启项目，使用仅本项目 Java 进程的可信公网解析文件；域名白名单、公网 IP 和 TLS 校验保持启用。域名地址变化时应刷新该文件。

本轮安全修复和验证见[安全修复与验证](docs/安全修复与验证-2026-11-19.md)。

## 运行

先按[运行与部署](docs/运行与部署.md)准备数据库角色、环境配置、内部账号和管理网关，再分别启动进程。

```powershell
./scripts/start.ps1 -Role user-api -JavaHome 'C:\Program Files\Java\jdk-23'
./scripts/start.ps1 -Role admin-api -JavaHome 'C:\Program Files\Java\jdk-23'
./scripts/start.ps1 -Role worker -JavaHome 'C:\Program Files\Java\jdk-23'
./scripts/start-web.ps1 -App web
./scripts/start-web.ps1 -App admin
```

用户网页使用 5173，管理网页使用 5174。用户 API 使用 8080，管理 API 使用 8081。本机一键启动使用 `release,local`，仅允许环回地址访问，并校验管理员密码及独立会话。公网部署使用 `release` 角色，管理端需要网关签名断言与 MFA。

本次构建和测试环境见[验证记录](docs/验证记录.md)。
