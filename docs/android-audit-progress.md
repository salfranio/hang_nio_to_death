# ONVO Android 审计与修复进度

更新于 2026-12-12。审查基线为 `onvo-android` 的 `b79dfcc`。本文件用于维护者和后续 agent 交接，不含私有配置。编号稳定，后续更新时保留已验证的结论与未验证边界。

## 接手说明

1. 先用 `git status --short --branch`、`git diff` 和 `git log -1 --oneline` 核对当前状态。新文件另看未跟踪列表。保留本地未跟踪的 `pics_demo/`，不要纳入提交。
2. 用户已批准第一批 01、02、03 和本进度文档。其余是建议。未经明确指示不提交、不推送、不创建分支。变更架构、迁移数据、调整安全策略和正式发布前另行确认。
3. 缺陷先用测试复现，再修复并执行相同测试。使用模拟数据和本地 HTTP 测试服务，不连接真实车辆。更新本页记录命令、结果、受影响范围及未验证项。不可用静态分析代替实机验收。
4. 第一批只动 Android 客户端，不改后端协议、车控业务、签名、Apple 工程、数据库结构和主题。保留收藏 POI 与个性化设置。

## 批次总表

| 批次 | 编号 | 优先级 | 范围 | 进度 |
| --- | --- | --- | --- | --- |
| 一 | 01 | P1 | 切换数据来源与车辆时的缓存隔离 | 已实现，单测和模拟器换车通过 |
| 一 | 02 | P1 | 车况与站点时间分离 | 已实现，单测和离线重启通过 |
| 一 | 03 | P1 | 行程轨迹归属和请求竞态 | 已实现，单测通过，待设备地图验收 |
| 二 | 04、08 | P1、P2 | 前台刷新与 SSE 去重 | 待确认策略 |
| 二 | 05、06 | P2 | 功能支持提示、行程详情复用 | 待审核 |
| 三 | 07、09、10 | P2 | 持久化、正式签名、跨端测试 | 待审核 |
| 四 | 11、12 | P3 | 拆分大文件、性能测量 | 暂缓 |

## 第一批复现路径与验收条件

源码位置均相对 `android/app/src/main/java/com/shuto/happyvalley/niopowerswapassist/`。行号可能随修复变化，以函数名为准。

### 01 数据归属

- 基线中 `data/AppRepository.kt` 的 `loadCachedState` 直接按固定键读 Room，`refreshVehicleAndOrders` 在画像请求失败时回退旧缓存。`core/security/BackendConfigStore.kt` 保存配置时未同步区分业务缓存。A 切换 B，B 部分失败时可能混用画像、历史和订单。即使 URL 不变，本地后端也能切换车辆。
- 后端地址（含租户路径）或 API Key 改变、清除配置、有效车辆 ID 改变时失效旧业务数据。仅更换车控 Key、重复保存相同配置或改变主题不应清空数据。复用现有缓存表，不能把凭据写入缓存键和日志。
- 验收覆盖旧请求晚到、冷启动、失败回退、相同地址换车、车辆图片、历史和站点、SSE 游标、选中站点、微件与通知。分别检查旧缓存不能再显示和收藏 POI 仍保留。没有可靠车辆身份时，不应擅自把其他车辆的信息补入当前车况。

### 02 最近获取时间

- `refreshCurrentStation` 和 `refreshVehicleAndOrders` 共同写入 `lastSyncAtMs`，导致车况失败后刷新站点也会推进车辆时间。车辆页与 `VehicleStatusWidget` 共用此值。
- 车辆和站点分别记录获取时间。车况无效、失败、SSE 心跳、仅刷新站点、读缓存均不能把车辆时间推进到当前时间。恢复缓存应显示原获取时间或未知。获取时间不代表上游采样时间。过期提醒阈值留待下一批。

### 03 行程轨迹

- `feature/insights/TripsScreen.kt` 中的 `journeyId == tripId || points.isNotEmpty()` 会接受其他行程的非空轨迹。`InsightsViewModel.loadTripTrack` 使用共享状态，旧请求返回后可能覆盖当前页面。
- 严格校验返回 ID，取消被替代的任务，并防止取消后的成功或失败覆盖新状态。模拟先开 A 后开 B、A 晚成功、A 晚失败、错误 ID、同 ID 重试和无轨迹。无轨迹保留起终点，取消不显示错误。

## 后续批次的审计依据和验收方向

### 第二批

- **04 前台刷新**。本地 `LocalHttpServer` 的 `pollIntervalSeconds` 为 0，`SseEventHub` 的心跳只维持连接。已有 `WidgetRefreshWorker` 15 分钟周期任务。建议只在前台按需刷新，60 秒是讨论起点。用模拟时钟确认前后台切换、失败退避、认证失效暂停和云端不重复采样。不引入车辆唤醒行为。
- **08 SSE**。`startRealtimeCoordinator` 首次预热与 `ready` 可能连续刷新两轮。保留 `resync`，对相同进行中读取合并。站点 GET 当前无条件发布 `station_changed`，先改事件含义再消费，防止读取触发下一次读取。用 MockWebServer 检查长连接取消、重连游标和请求次数。
- **05 能力提示**。本地能源统计、充电、优惠券和换电历史等接口部分返回兼容空结构，界面容易显示为真实零值。建议在 `/api/v1/status` 增加可选能力信息，缺失仍兼容旧后端。区分未支持、真实零值与请求失败。保留现有 HTTP 200 测试，覆盖两套主题。
- **06 行程请求**。`UpstreamClients.fetchTrips` 按条请求详情，单页 20 条最多 21 次上游调用，`Semaphore(4)` 只限并发。详情还提供精确里程和能耗，影响 `computeTripEnergyCache`。先按车辆与行程复用完整详情，保留在途更新和单条失败回退。全命中时目标只请求列表。保留 `LocalHttpServerTest` 的 2.4 kWh 断言。

### 第三批

- **07 存储**。`LocalStateStore` 内存最多 100 条行程、50 条轨迹。`PersistedLocalState` 未包含两者，和 README 的文件缓存表述有差异。建议先评估摘要持久化，默认不新增 GPS 落盘。确认隐私与清除规则后验证重启、损坏恢复、容量和账号隔离。
- **09 签名**。两个 Gradle 工程及 Android 工作流均有 Debug 签名回退。是否已配置长期密钥未知。建议正式 Tag 缺失签名时停止发布，开发构建独立标识。验证覆盖安装、版本号、摘要和双 APK 兼容性，不在此记录密钥。
- **10 契约**。复用 `OpenApiDeserializationTest`、`ChargingAndTripsTest`、`LocalHttpServerTest`、`BatteryReadinessMapperTest`、`SseParserAndBackoffTest`。脱敏样例覆盖 Rust 与 Kotlin 的车况、站点、电价、行程、时间单位、空值、分页、SSE 和错误码。允许明确的功能差异。

### 第四批

- **11 可维护性**。先覆盖关键行为，再按业务逐步拆分 `UpstreamClients.kt`、`LocalHttpServer.kt` 和大型 Compose 页面。拆分与改逻辑分开审查。
- **12 性能**。先采集真实设备冷启动、滚动帧时间、地图生命周期、轨迹绘制、内存峰值和前后台请求次数。没有测量前不宣称 120 Hz 达标或确定瓶颈。

## 验证记录

### 2026-12-12 第一批实现与复测

1. `BackendConfigStore` 与配置一起保存随机来源编号。`AppRepository` 在恢复缓存和提交异步结果时检查来源与版本。切源或检测到换车后使旧业务数据失效，清理图片与游标，通知微件刷新。无归属标记的旧版业务缓存首次升级后需联网重建。仅修改车控 Key 不更换来源，收藏 POI 表不参与清理。`AppShell` 让车辆相关页面按版本重新创建，保留设置页。`BackendEventStream` 取消订阅时关闭阻塞读取，常规事件去重仍属第二批。
2. `lastSyncAtMs` 只用于有效车况，站点单独使用 `lastStationSyncAtMs`。缓存恢复沿用原记录时间。只有空对象或采样时间时不推进车况时间，零电量与离线状态仍属于有效读数。仅保留与当前车辆 ID 一致的历史快照。
3. `InsightsViewModel` 取消旧轨迹任务，写回前检查取消状态与 `journeyId`。`TripsScreen` 仅展示当前行程的轨迹。无轨迹时保留起终点回退。

复测用 Android 项目独立副本、JDK 21、Gradle 8.13、SDK 36 和本机离线依赖缓存。项目未添加构建脚本或依赖。CI 使用 JDK 17 和 Gradle 8.11.1。可在 `android/` 运行以下任务。

```powershell
gradle :app:testFossDebugUnitTest --tests '*.DataOwnershipTest'
gradle :app:testFossDebugUnitTest :app:lintFossDebug :app:compileAmapDebugKotlin :app:assembleFossDebug
```

- 续接时为 `DataOwnershipTest` 补 4 项用例，修复前 20 项中 2 项失败。空的车况子对象被记为有效，换车后历史包含缺少车辆 ID 的记录。修复后全量 57 项通过，含 20 项专项测试，0 失败、0 错误、0 跳过。测试使用 MockWebServer、临时 DataStore 与内存 DAO，含旧租户响应晚到、换车图片和历史、站点时间、轨迹晚成功与晚失败、同 ID 重试、错误 ID、无轨迹及 SSE 取消。
- FOSS Debug Lint 报告为 0 错误、18 条警告。Amap Debug Kotlin 编译与 FOSS Debug APK 构建通过。生成物为调试包。
- API 30 专用模拟器配合仅监听本机的模拟后端。A 车显示 23% 和 A 车名，同地址切换 B 车且画像返回 503，显示 68% 且不见 A 车名。模拟后端不可用并强制停止应用再冷启动，仍显示 B 的 68% 和原获取时间。未连接真实车辆或下发车辆指令。
- 待设备复核的内容包括桌面微件、实时通知、快速切换轨迹的地图绘制和真实设备后台恢复行为。后端同地址、同密钥换车需等客户端收到可识别的新车辆 ID 后才能发现。

### GitHub 同步与后续交接

第一批提交前已从 `b79dfcc` 快进到 `57213bb`，保留远端 `README.md` 更新。已核对 Android 工程的 83 个文件与测试副本哈希一致。第一批目标为 `salfranio/hang_nio_to_death` 的 `onvo-android`。核对云端结果时，请在 GitHub Actions 的 `Android` 工作流中按修复提交 SHA 查询，避免误用其他版本的构建结果。

后续修改本地后端时，在 `android-local-backend/` 单独跑 Debug 单测、Lint 和组装。修改 Rust 时执行格式、单测与 Clippy 并记录依赖条件。
