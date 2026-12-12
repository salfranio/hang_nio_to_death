# 换电本地后端（Android Standalone Local Backend）

基于 **Kotlin + Jetpack Compose + Ktor CIO** 打造的手机端本地回环 API 网关（包名 `com.shuto.happyvalley.niolocalbackend`，`minSdk 26` / Android 8.0+，`targetSdk 36`，当前版本 `1.0.2`）。  
定位是为不想租用云服务器、不想在电脑常开 Docker + PostgreSQL 的用户，提供一个在手机本地即可直接驱动「换电助手」Android 客户端的轻量服务端。

---

## 核心架构与安全特性

1. **纯本机回环监听，零局域网/公网暴露**
   - 前台服务 `LocalBackendService` 启动后，Ktor CIO（`3.1.2`）仅监听 `http://127.0.0.1:<port>`（默认 `8080`，支持 `1024–65535`）。
2. **Android Keystore + DataStore 加密存储**
   - 全部敏感凭据（`API Key`、独立 `车控 Key`、`Bearer Token`、`Signing Salt`、车控 `PIN` 以及 mTLS 客户端证书/私钥/服务端 CA PEM）均经过 Android Keystore 加密后持久化在设备本地，并支持在设置页一键清空。
3. **双品牌支持（默认 `onvo` 乐道，兼容 `nio` 蔚来）**
   - 内置与 `backend/src/brand.rs` 一致的双品牌协议配置（SHA-256 / MD5 签名、Poseidon `switch/cars`、`app-alps` 响应 AES 解密以及 `icar.onvo.cn:4430` 固定叶证书指纹 + mTLS 车控通道）。
   - 为保证仓库零凭据安全，`onvo` 模式下使用车辆或登录接口时需由用户在 App 内自行填入对应的 `App ID` 与 `Signing Salt`。
4. **一站式三页交互**
   - **控制台（Dashboard）**：服务启停、一键复制后端地址 / API Key / 车控 Key、状态概览与本地回环自检；
   - **配置（Config）**：品牌切换、一键导入配置 JSON（导入后弹窗提醒删除手机中的中转文件）、文件选择器导入 PEM 证书链/私钥/CA、手动填参与一键生成随机 64 位密钥；
   - **日志（Logs）**：实时查看本地回环请求方法、路径、HTTP 状态码、耗时与错误摘要，方便无电脑排障。

---

## 能力支持清单与云端版边界对比

### 已实连上游并完整提供的接口

- **基础健康与事件流**：`GET /healthz`、`GET /api/v1/status`、`POST /api/v1/poll`（手动轮询当前车况与周边/最近换电站）、`GET /api/v1/events`（SSE 增量实时推送，支持 `Last-Event-ID` 断点续传）。
- **短信登录与重启**　「换电助手」通过 `POST /api/v1/auth/sms` 和 `POST /api/v1/auth/login` 登录。本地网关先加密保存 Bearer Token，再让运行中的服务使用它。重启后端后可复用仍有效的凭据。当前没有自动续期，凭据过期、被撤销或已清除时需要重新登录。
- **登录保存失败**　遇到 `HTTP 500 token_persistence_failed` 时，服务保留原内存凭据。请检查本机配置是否仍在、存储空间是否充足，再重新登录。若启动提示无法读取原配置，先重启应用重试，直接保存或重新导入会覆盖原配置。
- **车辆信息、行程与 11 项远程车控**：
  - `GET /api/v1/vehicle/profile` & `/image`（含 `ETag` / `304` 与本地图片缓存）
  - `GET /api/v1/vehicle/status`、`/widget-info`、`/history`
  - `GET /api/v1/vehicle/trips` & `/trips/{journeyId}/track`
  - `POST /api/v1/vehicle/action`（要求独立 `X-Vehicle-Control-Key`，不能与 `API Key` 相同；覆盖 `unlock-doors`、`unlock-start`、`lock`、`guard-on`、`guard-off`、`mirror-expand`、`find`、`find-stop`、`ac-on`、`ac-off`、`seat-heat-off` 全部 11 项操作）
- **换电站监控与到站粗估**：
  - `GET /api/v1/stations`、`GET /api/v1/stations/nearest`、`POST /api/v1/stations/nearby`、`GET /api/v1/stations/search`、`GET /api/v1/stations/{id}`、`GET /api/v1/stations/{id}/live`、`POST /api/v1/stations/{id}/straight-line-energy`。

### 轻量兜底与明确暂不支持的能力

- **空列表洁净兜底**（保证客户端各页面切换稳定不崩溃）：`/api/v1/orders/active`、`/api/v1/swaps`、`/api/v1/energy/stats`、`/api/v1/coupons/available`、`/api/v1/vehicle/charging/current`、`/api/v1/vehicle/charging/sessions` 返回空列表或空统计；`/swaps/{id}` 与 `/vehicle/charging/sessions/{id}` 返回 `404`；`/vehicle/route/switch` 返回 `enabled: false`。
- **明确返回 `HTTP 501 not_supported_in_local_backend`**：路线规划/一键发车机（`POST /api/v1/vehicle/route/plan`、`/send`、`/send/confirm`）、一键换电下单（`POST /api/v1/swap-orders`）、每日签到（`POST /api/v1/check-in`）。
- **与云端 Rust 后端的结构差异**：本地网关仅在内存中与私有应用目录轻量缓存站点目录、车辆画像与最近快照，**不含** PostgreSQL 24 小时后台历史记录入库、多租户隔离、定时自动签到、充电功率长期曲线累积以及 MCP Server；如有这些需求请改用 [云端 Rust 后端](../backend/README.md)。
- **充电曲线**　当前手机本地后端不会随车辆充电自动采集。接口返回空结果不代表车辆没有充电。[第二批第 13 项](../docs/android-audit-progress.md#13-手机本地后端自动充电采集) 记录了触发条件、采样建议和验收步骤，尚未实现。

---

## 配置参数分层与 JSON 脱敏模板

### 1. 参数分层（按需填写）

- **最小只读必填（看车 + 查换电站 + 查行程）**：
  - `brand`（默认 `onvo`，可选 `nio`）与 `listenPort`（默认 `8080`，范围 `1024–65535`）
  - `apiKey`（32–512 字符；使用 JSON 导入时若留空或省略会自动随机生成）
  - `deviceId`（32 位十六进制）、`vehicleId`、`bearerToken`
  - `onvo` 模式另须显式填写 `appId`、`signingSalt`（`nio` 模式已内置默认值）
- **开启 11 项远程车控附加必填**：
  - `controlApiKey`（32–512 字符且不能与 `apiKey` 相同；JSON 导入留空时自动生成）
  - `clientCertPem`、`clientKeyPem`、`serverCaPem`（服务端 CA 须包含签发 CA，建议两级链）
  - 其中解锁动作（`unlock-doors`、`unlock-start`）另需填写 `controlPin`

### 2. 一键导入 JSON 脱敏模板（乐道 ONVO 示例）

```json
{
  "brand": "onvo",
  "listenPort": 8080,
  "apiKey": "",
  "controlApiKey": "",
  "appId": "<your-onvo-app-id>",
  "appVersion": "2.10.0",
  "modelType": "L90",
  "deviceId": "<your-32-hex-device-id>",
  "vehicleId": "<your-vehicle-id>",
  "bearerToken": "<your-bearer-token>",
  "signingSalt": "<your-onvo-signing-salt>",
  "controlPin": "<optional-6-digit-pin>",
  "clientCertPem": "-----BEGIN CERTIFICATE-----\n...\n-----END CERTIFICATE-----",
  "clientKeyPem": "-----BEGIN PRIVATE KEY-----\n...\n-----END PRIVATE KEY-----",
  "serverCaPem": "-----BEGIN CERTIFICATE-----\n...\n-----END CERTIFICATE-----"
}
```

- **仅看车查站**：可直接删掉或留空 `controlPin` 与三个 `*Pem` 字段。
- **字段兼容**：JSON 导入器同时兼容 `.env` 风格大写键名（如 `NIO_BRAND`、`NIO_BEARER_TOKEN`、`NIO_SIGNING_SALT`、`NIO_CONTROL_TLS_CERT_PEM` 等）以及 `\n` 转义的单行 PEM 字符串。
- **文件清理**：通过系统文件选择器导入完成后，请按弹窗提示**立即删除手机中的中转 JSON 文件**，避免明文凭据留在下载目录。

---

## 配合「换电助手」安卓端使用步骤

1. 在手机上安装 **换电本地后端** 与 **[换电助手](../android/README.md)**。
2. 打开「换电本地后端 → 配置」：
   - 保持品牌 `onvo`（或切换为 `nio`），通过「一键导入配置 JSON」直接导入，或手动填写 `Device ID`（32 位十六进制）、`Vehicle ID`、`App ID`、`Signing Salt` 与 `Bearer Token`（也可先启动服务后通过「换电助手」调本地短信登录接口刷新 Token）；
   - 点击生成随机 `API Key`；如需使用 11 项远程车控，再生成一个**不同的** `车控 Key`，并导入 mTLS 客户端证书 PEM、客户端私钥 PEM、服务端 CA PEM 及车控 `PIN`；
   - 点击保存后，切回「控制台」启动本地服务并运行一次「本地回环自检」确认配置就绪。
3. 打开「换电助手 → 设置」：
   - **后端地址**：`http://127.0.0.1:8080`（若修改过端口，替换为对应端口）
   - **API Key** / **车控 Key**：填入「换电本地后端」控制台复制出来的密钥；
   - 保存后即可在无电脑、无云服务器的情况下实时看车、查站与远控（若系统弹出省电策略提示，建议为「换电本地后端」关闭电池优化以防后台服务被系统杀掉）。

---

## 构建与 CI APK 获取

- GitHub Actions 工作流（`.github/workflows/android-local-backend.yml`）会在推送至 `onvo-android`、`feat/android-local-backend`（涉及 `android-local-backend/**` 变更）或对应 PR 时自动执行单元测试、Android Lint，并产包上传 **`android-local-backend-debug-apk`** 与 **`android-local-backend-release-apk`**。

### 本地命令行构建（需 JDK 17 与 Gradle 8.11.1+）

```bash
cd android-local-backend
gradle :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease
```
