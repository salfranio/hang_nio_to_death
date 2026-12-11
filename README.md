# NIOPowerSwapAssist · 乐道 ONVO & 安卓生态发行版

> 基于社区开源项目 [geek981108/hang_nio_to_death](https://github.com/geek981108/hang_nio_to_death) 二次适配与扩展维护。致谢原作者在多租户 Rust 后端、加解密协议研究及 Apple 全生态客户端上的开创性工作。

本分支（`onvo-android`）聚焦 **乐道 ONVO（兼顾蔚来 NIO）** 与 **原生 Android 生态**，提供同一套前端 App 配合「手机本地回环后端」或「云端 Rust 后端」使用的双形态架构：既能让轻度体验用户只装手机 APK 免电脑直接跑通日常车况、换电站与远控，也能让有服务器/NAS 条件的用户自托管 Rust + PostgreSQL 完成 24 小时数据持久化与自动化任务。

---

## 两种后端运行方式怎么选

| 维度 | 方案一：安卓本地后端（免电脑 / 零服务器） | 方案二：云端 Rust 后端（24h 常驻 / 完整数据） |
| :--- | :--- | :--- |
| **部署方式** | 手机安装「换电本地后端」APK，与「换电助手」同机直连 `http://127.0.0.1:8080` | 自备云服务器 / NAS / Docker，运行 Rust 后端 + PostgreSQL |
| **适用人群** | 想快速体验、不愿维护服务器与数据库的轻度用户 | 需要 24 小时后台采样、多车隔离或接入 AI Agent 的进阶用户 |
| **实时车况与 SSE 推送** | 支持（服务在前台运行期间直连上游） | 支持（24h 持续采样并持久化状态快照） |
| **11 项 mTLS 远程车控** | 支持（本机 Keystore 加密存储证书、私钥与 PIN） | 支持（容器/宿主机挂载 `0600` 证书、私钥与 PIN） |
| **换电站库存与到站粗估** | 支持周边站点、站名搜索、实时库存、分时电价与直线能耗粗估 | 完整站点目录持久化、启动补全坐标与前后差分 |
| **行程列表与 GPS 轨迹** | 支持透传查询并本地文件缓存 | 独立后台全量分页回填、批量补全官方轨迹与每日 100 km 能耗缓存 |
| **充电曲线 / 30 天统计 / 换电记录** | 轻量空结构兜底（不积累长期历史数据库） | 完整功率积分曲线、30 天换/充电费用统计与换电前后电池差分确认 |
| **自动化与扩展能力** | 内置短信登录、配置导入、连通性自检与实时请求日志 | 每日随机自动签到、多租户隔离（`/t/<slug>`）、MCP Server + OAuth、一键换电下单、路线发车机 |
| **详细文档** | [android-local-backend/README.md](android-local-backend/README.md) | [backend/README.md](backend/README.md) · [backend/docs/mcp.md](backend/docs/mcp.md) |

---

## 仓库模块概览

- **原生 Android 客户端**：[android/README.md](android/README.md)
  - 单个 APK 内支持一键无重启切换 **经典质感（Classic）** 与 **Material You** 双视觉风格；
  - `foss` 零 Key 构建默认内置 **MapLibre Android + 高德中文路网栅格瓦片（GCJ-02 对齐）**，同时保留商业高德 SDK 的 `amap` 变体；
  - 车辆实时遥测与 11 项防误触远程车控（锁车、解锁、解锁启动、守卫模式与后视镜联动、空调调温/内外循环、寻车等）；
  - 兼容蔚来 `70/75/100/102/150 kWh` 与乐道 `60/85 kWh` 电池包；
  - 原生系统扩展：**Glance 1×2 / 2×2 / 4×2 响应式桌面微件**、快捷设置磁贴（Quick Settings Tiles）与 Android 16（API 36）实时进度通知。
- **独立安卓本地后端**：[android-local-backend/README.md](android-local-backend/README.md)
  - 基于 Kotlin + Ktor CIO 打造的手机端本地回环网关（`LocalBackendService` 前台服务），仅监听 `127.0.0.1`，不对外网或局域网暴露；
  - Android Keystore 加密存放 API Key、车控 Key、Bearer Token、`Signing Salt`、PIN 及 mTLS PEM 证书，支持短信验证码登录自动刷新 Token、JSON/PEM 导入与实时日志排障。
- **云端多品牌 Rust 后端**：[backend/README.md](backend/README.md) · [backend/docs/mcp.md](backend/docs/mcp.md)
  - 基于 Actix Web + PostgreSQL + Diesel；
  - 支持 `NIO_BRAND=nio` 与 `NIO_BRAND=onvo`（乐道 / Alps），已适配乐道 SHA-256 全链路签名、Poseidon `switch/cars`、`app-alps` 响应 AES 解密、`60/85 kWh` 电池包识别以及 `icar.onvo.cn:4430` mTLS 远程车控与证书签发工具链。

---

## 快速开始

### 方式一：纯手机免电脑体验（推荐新人）

1. 从本分支的 **GitHub Releases** 或 **Actions Artifacts** 下载并安装两个 APK：
   - 客户端：**换电助手**（`android-foss-release-apk`）
   - 本地网关：**换电本地后端**（`android-local-backend-release-apk`）
2. 打开「换电本地后端」，选择品牌（默认 `onvo` 乐道），填入账号/设备/App 参数（或通过内建短信登录），生成并保存 API Key 后启动服务。
3. 打开「换电助手 → 设置」，填写后端地址 `http://127.0.0.1:8080` 及对应 API Key（如需车控再填独立车控 Key）即可开始使用。
4. 完整参数说明与接口支持清单见 [android-local-backend/README.md](android-local-backend/README.md)。

### 方式二：自建云服务器 / Docker 常驻

1. 准备运行环境：

```bash
cd backend
cp .env.example .env
# 在 .env 中填写 DATABASE_URL、API_KEY，以及 NIO_BRAND=onvo（或 nio）对应账号与站点配置
docker compose up -d --build
```

2. 若需对外暴露给手机公网访问，请在 Rust 后端前方部署 HTTPS 反向代理并保留 `API_KEY`（及独立的 `NIO_CONTROL_API_KEY`）；开启远程车控时按 [backend/README.md](backend/README.md) 挂载只读 mTLS 证书、私钥、服务端 CA 与 `0600` PIN 文件。
3. 在安卓客户端填入云端 HTTPS 地址与密钥即可共享全天候历史采集数据。

---

## 分支与上游关系说明

- **`onvo-android`（当前分支）**：本 Fork 针对 **乐道 ONVO 与 Android 双端** 的长期迭代与发版分支。
- **`main` 分支**：始终与上游 [geek981108/hang_nio_to_death](https://github.com/geek981108/hang_nio_to_death) 保持一致的干净镜像，用于同步上游 Rust 后端演进及整理独立上游 PR。
- **关于仓库内的 Apple 工程目录（`NIOPowerSwapAssist*`）**：为方便后续低冲突吸收上游作者的 `backend/` 更新，本分支保留原仓库的 iOS / watchOS / tvOS 目录原封不动，**不对其构建、修改或验收**。

---

## 隐私与安全约束

- 仓库源码与测试数据不包含任何个人手机号、Bearer Token、`NIO_SIGNING_SALT`、`API_KEY`、`NIO_CONTROL_API_KEY`、车控 PIN、真实 VIN、车牌或 mTLS 客户端证书私钥。
- 所有私有凭据仅由使用者在本地客户端 Keystore 或服务端私有环境（`.env` / 私有挂载卷 / 多租户加密库）中独立配置。
