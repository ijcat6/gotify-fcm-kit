- # gotify-fcm-kit

  轻量级 **Gotify + FCM** 静默唤醒推送套件，包含零 SDK 依赖的 Go 服务端桥接器与极简原生 Android 客户端。

  通过将长连接托管给系统级 Google Play Services（GMS），彻底告别传统 Gotify 客户端的常驻前台服务、后台保活与夜间耗电问题。

  > **免责声明**：本项目为非官方第三方开源配套工具，与 [Gotify](https://gotify.net/) 官方无隶属关系。

  ---

  ## 工作原理（静默唤醒 + 回源拉取）

  Gotify Server ──(WebSocket /stream)──▶ gotify-fcm-bridge ──(仅发 message_id 信号)──▶ Google FCM
  Gotify Server ◀──(HTTPS 回源拉取正文)── Gotify FCM Android ◀──────(系统 GMS 唤醒)──────────┘

- **消息正文不经过 Google**：FCM 负载仅包含纯 `data` 唤醒信号（`message_id`、`appid`、`priority`），绝不携带标题和正文。

- **零常驻保活**：Android 客户端无需前台常驻通知、无需关闭电池优化、无需 Android 14+ 精确闹钟权限。

- **极致低资源**：

  - **服务端 `gotify-fcm-bridge`**：不引入庞大的 Firebase Admin SDK，仅依赖 `gorilla/websocket`，纯 Go 标准库实现 RS256 JWT 签发与 FCM HTTP v1 调用；静态二进制约 `7 MB`，常驻内存约 `6~10 MB`。

  - **客户端 Android App**：纯原生视图 + R8 压缩，无后台常驻线程，支持 OLED 纯黑深色主题与彩色应用来源筛选。

## 核心特性

### 服务端（`bridge/`）

- 零侵入接入现有 Gotify Server，无需修改官方服务端代码。

- **突发消息合并（Wake Coalescing）** + FCM `collapse_key` 离线折叠，防唤醒风暴。

- 优先级自动映射：Gotify `priority >= 4` 走 FCM `HIGH`（穿透 Doze 即时唤醒），低于 `4` 走 `NORMAL`。

- 自动清理 `UNREGISTERED` 失效设备 Token；内置 OAuth2 令牌缓存与 `401` 自动刷新重试。

- `/health` 暴露设备数与 WebSocket 连接状态。

### Android 客户端（`android/`）

- 已读游标同步落盘（`commit`），收到重复唤醒零联网拦截；深睡初醒弱网自动重试一次。

- 应用名称本地持久化缓存，冷启动唤醒常规仅需 **1 次** HTTPS 请求。

- 支持 **跟随系统 / 浅色 / OLED 纯黑深色** 三档主题切换。

- 顶部紧凑横向彩色应用筛选栏（按最近活跃排序，点击即过滤），左侧优先级色条，本地时区智能精简时间。

- 支持点击附带链接、长按复制/删除单条消息、多条通知分组折叠。

## 目录结构

Plaintext

```
gotify-fcm-kit/
├── .github/workflows/build.yml   # GitHub Actions 云端自动编译（服务端 + APK）
├── bridge/
│   ├── go.mod                    # 仅 1 个外部依赖（gorilla/websocket）
│   ├── main.go                   # 服务端单文件源码
│   └── bridge.env.example        # 环境变量模板
└── android/
    ├── build.gradle.kts
    └── app/                      # 极简原生 Android 客户端源码
```

## 快速开始

> **重要说明**：由于每个人的 Firebase 项目互相独立，**Android APK 必须使用你自己的 `google-services.json` 编译**，无法直接复用他人构建的 APK。按照下面步骤 Fork 本仓库，通过 GitHub Actions 约 2 分钟即可免费云端打包。

### 第一步：准备 Firebase 凭证

1. 前往 [Firebase 控制台](https://console.firebase.google.com/) 创建新项目（可关闭 Google Analytics）。

2. **添加 Android 应用**：

   - 软件包名称填写 自定义包名如 com.github.gotify.fcm，并同步修改 `android/app/build.gradle.kts` 中的 `applicationId`。

   - 下载 **`google-services.json`**。

3. **生成服务端私钥**：

   - 进入 **项目设置 -> 服务账号 -> 生成新的私钥**，下载 JSON 文件并重命名为 `firebase-adminsdk.json`。

   - *安全建议*：可在 Google Cloud IAM 中新建仅授予 `Firebase Cloud Messaging API Admin` 权限的最小权限服务账号替代默认高权限账号。

### 第二步：使用 GitHub Actions 编译（零本地环境）

1. Fork 本仓库（建议在自己账号下新建私有仓库或直接 Fork，**切勿将任何 `.json` 私钥或 `.jks` 证书提交到代码库**）。

2. 生成固定 Android 签名证书（便于后续覆盖升级）：

   Bash

   ```
   keytool -genkey -v -keystore release.jks \
     -keyalg RSA -keysize 2048 -validity 10000 \
     -alias gotify
   ```

3. 将 `google-services.json` 和 `release.jks` 转为无换行 Base64：

   - **Linux / macOS**：

     Bash

     ```
     base64 -w 0 google-services.json
     base64 -w 0 release.jks
     ```

   - **Windows PowerShell**：

     PowerShell

     ```
     [Convert]::ToBase64String([IO.File]::ReadAllBytes("google-services.json")) | Set-Clipboard
     [Convert]::ToBase64String([IO.File]::ReadAllBytes("release.jks")) | Set-Clipboard
     ```

4. 打开仓库 **Settings -> Secrets and variables -> Actions**，添加以下 5 个 Secret：

   | **Secret 名称**            | **说明**                                |
   | -------------------------- | --------------------------------------- |
   | `GOOGLE_SERVICES_JSON_B64` | `google-services.json` 的 Base64 字符串 |
   | `KEYSTORE_B64`             | `release.jks` 的 Base64 字符串          |
   | `KEYSTORE_PASSWORD`        | Keystore 密码                           |
   | `KEY_ALIAS`                | 密钥别名（如 `gotify`）                 |
   | `KEY_PASSWORD`             | Key 密码                                |

5. 进入 **Actions -> Build Bridge and Android APK -> Run workflow**，等待编译完成，在 Artifacts 中下载 `gotify-fcm-bridge-linux-amd64` 和 `app-release.apk`。

### 第三步：Linux 服务端部署（`systemd` + Caddy 反代）

假设 Gotify 运行在本机 `127.0.0.1:8833`，Bridge 监听 `127.0.0.1:8834`。

#### 1. 放置文件与配置环境

Bash

```
sudo useradd -r -s /usr/sbin/nologin gotify-bridge
sudo mkdir -p /opt/gotify-fcm-bridge
sudo cp gotify-fcm-bridge-linux-amd64 /opt/gotify-fcm-bridge/
sudo cp firebase-adminsdk.json /opt/gotify-fcm-bridge/
sudo cp bridge/bridge.env.example /opt/gotify-fcm-bridge/bridge.env
```

编辑 `/opt/gotify-fcm-bridge/bridge.env`，填入你的 Gotify 地址和以 **`C` 开头** 的 Client Token（在 Gotify 网页端 **Clients** 页面创建，**不要填 `A` 开头的 App Token**）：

代码段

```
GOTIFY_URL=http://127.0.0.1:8833
GOTIFY_CLIENT_TOKEN=Cxxxxxxxxxxxxxx
FIREBASE_CREDENTIALS=/opt/gotify-fcm-bridge/firebase-adminsdk.json
LISTEN_ADDR=127.0.0.1:1234
TOKENS_FILE=/opt/gotify-fcm-bridge/fcm_tokens.json
```

设置最小权限（Fedora / RHEL 等开启 SELinux 的发行版需同步设置文件标签）：

Bash

```
sudo chown -R gotify-bridge:gotify-bridge /opt/gotify-fcm-bridge
sudo chmod 755 /opt/gotify-fcm-bridge/gotify-fcm-bridge-linux-amd64
sudo chmod 600 /opt/gotify-fcm-bridge/firebase-adminsdk.json /opt/gotify-fcm-bridge/bridge.env

# 仅 SELinux 系统（如 Fedora / RHEL）需要执行：
sudo semanage fcontext -a -t bin_t "/opt/gotify-fcm-bridge/gotify-fcm-bridge-linux-amd64"
sudo restorecon -Rv /opt/gotify-fcm-bridge
sudo setsebool -P httpd_can_network_connect 1
```

#### 2. 配置 `systemd` 服务

示例创建 `/etc/systemd/system/gotify-fcm-bridge.service`：

Ini, TOML

```
[Unit]
Description=Gotify FCM Silent Wake Bridge
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=gotify-bridge
Group=gotify-bridge
WorkingDirectory=/opt/gotify-fcm-bridge
Environment=GOMEMLIMIT=16MiB
Environment=GOGC=50
EnvironmentFile=/opt/gotify-fcm-bridge/bridge.env
ExecStart=/opt/gotify-fcm-bridge/gotify-fcm-bridge-linux-amd64
Restart=always
RestartSec=5

MemoryMax=32M
TasksMax=16
NoNewPrivileges=true
PrivateTmp=true
ProtectSystem=strict
ProtectHome=true
ReadWritePaths=/opt/gotify-fcm-bridge

[Install]
WantedBy=multi-user.target
```

启动并验证：

Bash

```
sudo systemctl daemon-reload
sudo systemctl enable --now gotify-fcm-bridge
curl -s [http://127.0.0.1:1234/health](http://127.0.0.1:1234/health)
# 正常返回：{"devices":0,"status":"ok","ws_connected":true}
```

#### 3. 整合到现有 Caddy 反向代理（无需新开防火墙端口）

在你的 Gotify 域名配置块中使用 `handle_path` 剥离 `/fcm-bridge` 前缀：

代码段

```
gotify.example.com {
    handle_path /fcm-bridge/* {
        reverse_proxy 127.0.0.1:1234
    }

    handle {
        reverse_proxy 127.0.0.1:1233
    }
}
```

执行 `sudo systemctl reload caddy`，访问 `https://gotify.example.com/fcm-bridge/health` 返回 `{"status":"ok",...}` 即配置完成。

### 第四步：Android 客户端配置

1. 安装编译产出的 `app-release.apk`

2. 打开 App，在配置弹窗中填写三项（末尾均**不要加 `/`**）：

   - **Gotify 地址**：`https://gotify.example.com`

   - **Gotify Client Token**：与 `bridge.env` 中完全一致的 Token

   - **Bridge 地址**：`https://gotify.example.com/fcm-bridge`

3. 点击 **保存并注册 FCM**，提示 **FCM 注册成功** 即完成绑定。

## 常见问题（FAQ）

**Q1：手机端首次注册需要代理，日常使用需要一直开代理吗？**

不需要。首次向 Firebase 申请 Token 访问的是 `firebaseinstallations.googleapis.com`（HTTPS 443），部分网络环境需要临时开启一次代理完成注册；注册完成后日常推送走的是 GMS 的 `mtalk.google.com:5228` 长连接，关闭代理照常秒推，重启手机后依然有效。

**Q2：客户端需要后台保活或关闭电池优化吗？**

不需要。电池用量保持系统默认 **优化** 即可，多任务卡片可随意划掉。但请**不要**对应用执行 **强行停止**、**冻结**、**设为电池受限** 或 **禁用后台数据**，否则系统会拦截 FCM 唤醒或阻止回源拉取消息。

**Q3：为什么低优先级消息在锁屏很久后没有立刻弹出？**

为了避免耗尽 Android Doze 的高优先级配额，服务端仅将 Gotify `priority >= 4` 的消息设为 FCM `HIGH` 优先级；`0~3` 的消息走 `NORMAL` 优先级，系统会在 Doze 维护窗口或亮屏时投递。需要即时提醒的消息请将发送优先级设为 `4` 及以上。

**Q4：服务端访问 Google FCM 超时怎么办？**

在 `bridge.env` 中添加 `HTTPS_PROXY=http://127.0.0.1:端口`（支持 `http://` 和 `socks5://`），重启 `gotify-fcm-bridge` 即可。

## 开源协议

本项目基于 [MIT License](https://www.google.com/search?q=LICENSE) 开源。




