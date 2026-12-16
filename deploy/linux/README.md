# MerchVibe v1.7.1 · Linux 原生测试部署

解压得到前端、后端 JAR、原生服务脚本和预配的 API 配置。首次启动会创建专用 PostgreSQL 实例、执行数据库迁移、生成本机测试账号，并自动导入模型、供应商、语音和邮件配置。运行时由目标 Linux 安装 Java、PostgreSQL 和 FFmpeg，无需 Docker 或 Node.js。

## 解压和安装

以下使用 Ubuntu 24.04 x86_64。软件源需能提供 Java 21 JDK、PostgreSQL 服务端工具、FFmpeg、Python 3 和 CA 证书。依赖已安装时可跳过安装脚本。以有权写入安装目录的普通 Linux 用户运行应用，安装系统依赖时使用管理员权限。

```bash
umask 077
unzip MerchVibe-v1.7.1-Tester-Linux-Native-x64-*.zip
cd MerchVibe-v1.7.1-Linux-x64
sha256sum -c SHA256SUMS
bash deploy/linux/bin/install-deps.sh
```

测试 ZIP 中的 `test-config/providers.json` 含已经配置好的明文 API Key 和邮件凭据。仅通过私下渠道交给获授权测试人员，并在他们可控的目录内解压。ZIP 无解锁密码。请避免把 ZIP、配置文件和 `state/` 放入公开下载目录。

## 通过服务器 IP 访问

将示例 IP 换成测试机器在浏览器能访问到的实际 IPv4 地址。内网测试时，在服务器防火墙或安全组为测试人员放行 TCP 5173。

```bash
MERCHVIBE_PUBLIC_URL=http://192.0.2.10:5173 bash deploy/linux/bin/start.sh
```

浏览器打开 `http://192.0.2.10:5173/`。此方式采用明文 HTTP，适用于受控测试网络。用户端和管理端 URL 分开，管理端默认只接受回环连接。远程管理可通过 SSH 转发 TCP 5174。

```bash
ssh -N -L 5174:127.0.0.1:5174 deployer@192.0.2.10
```

在执行 SSH 的电脑上打开 `http://127.0.0.1:5174/`。用户及管理账号由目标机生成，保存在服务器安装目录下的 `state/测试账号.md`。

## 通过域名访问

将域名的 DNS 记录指向服务器。对公网入口配置 HTTPS 反向代理，并保留请求中的域名。示例使用 Caddy，开放 TCP 80 和 443，MerchVibe 的用户页仍通过服务器回环端口与代理通信。 [Caddy 自动 HTTPS](https://caddyserver.com/docs/automatic-https) · [反向代理](https://caddyserver.com/docs/caddyfile/directives/reverse_proxy)

```bash
MERCHVIBE_PUBLIC_URL=https://studio.example.com bash deploy/linux/bin/start.sh
```

```caddyfile
studio.example.com {
    reverse_proxy 127.0.0.1:5173 {
        header_up X-Real-IP {remote_host}
    }
}
```

如果服务器使用原生 Nginx（非 Docker）反代域名或 80 端口 IP，请保持默认请求缓冲开启并透传 `Host` 与 `X-Real-IP`：

```nginx
server {
    listen 443 ssl;
    server_name studio.example.com;
    client_max_body_size 150m;

    ssl_certificate     /etc/ssl/certs/studio.crt;
    ssl_certificate_key /etc/ssl/private/studio.key;

    location / {
        proxy_pass http://127.0.0.1:5173;
        proxy_http_version 1.1;
        proxy_set_header Host $http_host;
        proxy_set_header X-Real-IP $remote_addr;
    }
}
```

（若内网测试暂未配置证书，也可直接通过 `MERCHVIBE_PUBLIC_URL=http://studio.example.com:5173` 免反代访问，或用 Nginx 监听 `80` 端口配合 `MERCHVIBE_PUBLIC_URL=http://studio.example.com` / `http://192.0.2.10` 访问。）

配置生效后打开 `https://studio.example.com/`。PostgreSQL、后端 API、工作器和管理端继续使用回环端口。

## 启停、迁移和验收

```bash
bash deploy/linux/bin/status.sh
bash deploy/linux/bin/stop.sh
```

要迁移安装目录，先停止当前实例，再移动整个解压目录（包括该实例生成的 `state/`），用原 Linux 运行账号从新位置启动。`state/runtime.json` 在本机生成，其中数据、媒体和供应商目录均相对安装根目录解析。Java 和 PostgreSQL 工具在启动时从 Linux 环境查找。可以用 `JAVA_HOME` 或 `MERCHVIBE_PG_BIN` 指向服务器上实际存在的安装。更换服务器地址时，先停止服务，再用新的 `MERCHVIBE_PUBLIC_URL` 启动。

包内没有 Windows `.private/`、旧 `runtime.json`、DPAPI 凭据、用户数据库或演示媒体。首次启动建立空业务库。新实例的配置导入进度在 `state/config-imported.json`，服务日志位于 `state/logs/`。反向代理能返回首页后，使用新建账号登录，确认模型目录、无限画布连线保存与重开。新实例没有原工作站视频，视频修改报价需要先有可编辑的视频素材。报价本身不提交生成任务。
