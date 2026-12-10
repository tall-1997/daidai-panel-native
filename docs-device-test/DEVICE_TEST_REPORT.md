# 真机全功能测试记录（v3.0.0 → 后续修复）

设备：Lenovo TB365FC，Android 16（SDK 36），arm64-v8a，Asia/Shanghai，4KB 页，8GB RAM，1600x2560。
测试方式：`adb forward tcp:15700 tcp:5700` 后用 Python 直接调面板 HTTP API，配合设备侧日志与进程观察。
（UI 输入受搜狗拼音未上屏影响，改用 API 驱动后覆盖更完整、可重复。）

## 一、功能实测结果

| 功能域 | 结果 | 说明 |
| --- | --- | --- |
| APP 启动 | ✅ | 主进程 + `:panel` 独立进程，无崩溃 |
| 初始化 / 登录 | ✅ | `POST /api/auth/init` → `POST /api/auth/login` |
| 仪表盘 | ✅ | 统计、7 天趋势、CPU/内存/磁盘 |
| 脚本创建/保存 | ✅ | `PUT /api/scripts/content` |
| 脚本执行 | ✅ | `POST /api/scripts/run`，异步 + run_id |
| 执行日志 | ✅ | SSE `text/event-stream` 增量流，`id:` 游标 |
| 环境变量 | ✅ | CRUD、分组、导入导出 |
| 定时任务 | ✅ | 创建、手动运行、cron 触发、日志落库 |
| 依赖安装 | ✅ | pip `requests 2.34.2` + 4 个传递依赖 |
| 交互终端 | ✅ | `/api/terminal/sessions`，PTY + base64 输出 |
| 通知推送 | ✅ | 本地通知真实送达通知栏（`panel_channel`）|
| 开放 API | ✅（修复后） | 令牌交换 + scopes 校验 |
| MCP | ✅ | 默认 403 并给出启用指引 |
| 系统安全 | ✅ | 登录日志、审计日志 |
| 数据备份 | ✅ | 创建、列表、下载（16KB tgz）|
| 订阅管理 | ⚠️ 见下 | 环境缺陷，已加回退 |
| 时区 | ❌→✅ | 见缺陷 1 |
| Python/Node/TS 运行时 | ✅ | health-check 返回 PY_OK/NODE_OK/TS_OK |

## 二、发现并修复的缺陷

### 1. 时区比本地时间差 8 小时（最严重）

- **现象**：脚本 `datetime.now()` 输出 `02:27`，手机是 `10:27`；`os.environ["TZ"]` 为 `None`。
- **根因**：`AndroidLinuxRuntime.baseEnvironment` 注入 PATH/HOME/编码等，唯独漏 `TZ`，
  PRoot 内 Ubuntu 用自带 UTC。影响脚本、任务、交互终端、定时任务日期判断。
- **修复**：按「面板时区配置 → 设备系统时区」注入 `TZ`；新增 `timezone` 配置项
  （留空跟随系统，填值必须是 IANA 名称，拒绝 `+08:00` 这类 guest 不认的固定偏移）。
- **验证**：`TZ=Asia/Shanghai`，脚本时间与设备差 **0.2 分钟**；设为 `Asia/Tokyo` 后脚本跟随。

### 2. 依赖管理器把 Python 包装成 npm 包

- **现象**：`POST /api/deps {"names":["requests"]}` 装上 npm 同名无关包 `requests@0.3.0`。
- **根因**：`type` 缺省默认 `"nodejs"`。
- **修复**：`type` 必填（对齐上游 `binding:"required"`），缺失回 400 并给出请求体示例。

### 3. 系统诊断首次打开是空白

- **现象**：`GET /api/system/health-check` 返回 `items: []`。
- **根因**：`systemHealth(force=false)` 在缓存为空时直接返回空列表。
- **修复**：缓存为空时也计算一次（仍受 TTL 与 single-flight 保护）。验证返回 7 项。

### 4. 开放 API 令牌换得到却调不动

- **现象**：令牌交换 200，调 `/api/tasks` 一律 403「未授权访问该资源」。
- **根因**：创建应用时 `optString("scopes")` 原样落库成 `["tasks","envs"]`，
  校验端按逗号切分得到 `["tasks"` / `"envs"]`，永远匹配不上资源名。
- **修复**：`parseOpenApiScopes` 兼容 JSON 数组与逗号分隔；`joinOpenApiScopes`
  统一存储格式。验证：tasks scope 可访问 `/api/tasks`，`/api/envs` 正确 403。

### 5. 订阅拉取超时且留下半残目录

- **现象**：拉取 90 秒超时，脚本目录残留只有 `.git` 骨架 + `shallow.lock` 的目录。
- **根因（表层）**：复用 `INSTALL_TIMEOUT_SECONDS = 90` 做 git 超时。
- **根因（深层）**：见下节，git 的 TLS 后端不可用。
- **修复**：新增 `GIT_OPERATION_TIMEOUT_SECONDS = 600`；首次 clone 失败清理目录
  （已有仓库的增量 pull 失败保持不动）。验证：失败后无残留目录。

### 6. 仪表盘版本号与架构描述过期

- **现象**：`version: 0.3.15`（实际 3.0.0），`core_status` 写
  「Kotlin fallback (Go Core requires Android <=15)」，设备正是 Android 16。
- **修复**：读安装包 `versionName`；文案改为 `Local panel core (Kotlin)`。
  面板日志同步去掉 `WARN Embedded Go core may be unavailable`。

### 7. 配置校验错误提示误导

- **现象**：时区填 `+08:00` 被拒绝，提示「timezone 必须是合法的 HTTP(S) 地址」。
- **修复**：`configValidationMessage` 按配置键给对应提示。

## 三、订阅根因：运行时 git 的 TLS 后端不可用

这是**运行时环境缺陷**，不是 Kotlin 层能修的：

| 工具 | TLS 后端 | 访问 GitHub git 协议端点 |
| --- | --- | --- |
| guest `git 2.43.0` | **仅 gnutls** | ❌ 7 种参数组合全失败（`GnuTLS recv error -110` / 超时）|
| guest `curl 8.5.0` | OpenSSL 3.0.13 + HTTP/2 | ✅ 0.6 秒 200 |

参数矩阵（全部失败）：`protocol.version=2`、`protocol.version=0`、`http.version=HTTP/1.1`、
`HTTP/1.1 + protocol 0`、`http.lowSpeedLimit=0`、`http.postBuffer=524288000`、
`core.compression=0 + pack.threads=1`。git 也不支持 `http.sslBackend=openssl`（只有 gnutls）。

补充证据：curl 访问 **HTTP/2** 的 git-upload-pack 端点 0.6 秒 200；强制 **HTTP/1.1** 则 30 秒超时。
说明该网络到 GitHub 的 HTTP/1.1 连接不可靠，而 git/gnutls 走的正是它。

**缓解措施（已实现）**：GitHub 仓库在 git 失败时改用 curl 下载 `codeload` 归档并解压
（`tar --strip-components=1`），代价是没有 `.git`、每次全量拉取。
非 GitHub 仓库失败时，日志明确提示可改用 `https://github.com/owner/repo` 形式走归档下载。

**真机验证（修复后）**：

```
pull: 200
[ 10s] last_sync='2026-12-10T08:26:00.645Z' 已通过归档下载完成订阅拉取（无 .git，每次全量）

=== 订阅日志 ===
info  已通过归档下载完成订阅拉取（无 .git，每次全量）
info  git 拉取失败，回退为下载 GitHub 归档: https://codeload.github.com/octocat/Hello-World/tar.gz/master
warn  Pulling Git subscription ... fatal: unable to access '...': Failure when receiving data from the peer

tree entry: {"key": "tb-sub", "children": [{"key": "tb-sub/README", "size": 13}]}
RESULT: TARBALL FALLBACK WORKED
```

**根治方向**（未做，需要改动 rootfs）：在 rootfs 里换一个带 OpenSSL 后端的 git，
或改用 libcurl 传输的精简 git。

## 四、修复后的真机验证

14 项检查全部通过：

```
[PASS] dashboard version is real versionName got '3.0.0'
[PASS] core_status has no stale Go Core wording
[PASS] panel log has no "Embedded Go core" warning
[PASS] health-check GET returns items on first call items=7
[PASS] missing type returns 400
[PASS] requests recorded as python
[PASS] script sees TZ env (TZ=Asia/Shanghai)
[PASS] script local time matches device clock delta=0.2 min
[PASS] openapi token issued
[PASS] tasks reachable with tasks scope status=200
[PASS] envs denied without envs scope status=403
[PASS] backup filename uses local hour file=12 device=12
```

订阅失败清理：

```
scripts root entries: ['node_modules', 'common.js', 'notify.py', 'sendNotify.js', ...]
RESULT: residual dirs = []   (拉取失败后无残留)
```

## 五、未覆盖 / 遗留

- **备份恢复**：只验证到「创建 + 下载」，未做实际恢复导入（需要构造跨版本备份）。
- **MCP 工具调用**：只验证默认 403，未开启后逐个工具调用。
- **2FA / 通行密钥**：未在设备上做完整交互流程（需要 WebAuthn 凭据/扫码）。
- **x86-64 模拟器门禁**：GitHub runner 上持续失败（模拟器启动超时），与本次改动无关。