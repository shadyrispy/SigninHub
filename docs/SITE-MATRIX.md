# 站点对照表：SigninHub 基线 vs L0NE-6 脚本

> 基线：`shadyrispy/SigninHub` @ `b816cfe7eb1ed4c9d2c0d8f724b8d20bc75fce79`（`main` 与 `dev` 同点）。
> L0NE-6 一侧的站点清单与版本取自 `checkin-app` 的 `l0ne6/UPSTREAM.json`（40 个脚本，全部 MIT）。
> 本文件是**决策文档**，结论在第 1、5、6 节；协议细节在第 4 节。

---

## 1. 结论（先看这个）

1. **基线不用重写，缺口是"站点数"而不是"框架"。** SigninHub 已经有 12 家平台、多账号、定时、记录、统计、积分资产，其中 **11 个与 L0NE-6 重合**（见 §3）。这部分直接复用，不搬 L0NE-6 的实现。
2. **要补的是 L0NE-6 独有站点，第一批只补 owner 点名的 3 个**：`wps_comate`、`wps_lingxi`、`mobook`。每个的协议、凭据、失败码在 §4，代码草稿见同分支的 `backend/signbot/wpscomate.py` 与 `android/.../WpsComateCheckin.kt`。
3. **豆包只保留"回读状态"**：写路径在基线里本来就关着（`DoubaoWebCheckin.ENABLED = false`，V2.75 起搁置），后端在 V2.25 已整个删除。本次只改文案与判定，不恢复任何提交路径（§4.1）。
4. **双端结构不要双写**：SigninHub 的 Android 侧是端上真跑的那一端（APK 内不跑 Python），后端 `signbot` 只是 PC/服务端模式。所以**新 provider 以 Kotlin 为准，Python 只做等价镜像**，两边共用同一份协议说明（本文件 §4）。
5. **许可**：上游 CC BY-NC-SA 4.0（非商业 + 相同方式共享 + 署名）。fork 与 APK 只能按同一许可分发、不得删原声明；商用或闭源分发必须另谈授权，不能靠"自研"绕开（§5）。

---

## 2. 基线快照（读代码得到，非推断）

| 项 | 值 | 备注 |
|---|---|---|
| 仓库 | `shadyrispy/SigninHub`（父 `Ayanguser/SigninHub`） | public，匿名可 clone |
| 提交 | `b816cfe` | `main` / `dev` 同点 |
| 版本 | `versionName 2.63` / `versionCode 295` | **与 README 的 `V3.2.3 (406)` 不一致**，待上游对齐，不影响本 fork |
| 构建 | AGP 8.5.2 / Kotlin 1.9.24 / Gradle 8.9 / JDK 17 / compileSdk 34 / minSdk 26 | CI 按这套钉版本 |
| 结构 | `android/`（Kotlin，端上真跑）、`backend/signbot/*.py`（PC/服务端模式）、`backend/web`（Web UI，构建时同步进 assets） | `android/app/build.gradle.kts` 的 `syncWebAssets` |
| 凭据存储 | `Settings.kt` + DataStore，`SecretBox`（Keystore AES）加密 | 新增 provider 必须走 `putCred()` |
| 权限 | `CC BY-NC-SA 4.0` | 见 `LICENSE` / `NOTICE.txt` |

**一个必须先修的点**：`android/gradlew` 在 git 里是 `100644`（无执行位），任何干净 clone 直接 `./gradlew` 会 `Permission denied`。CI 里用 `bash gradlew` 或先 `chmod +x`（workflow 已处理），本地同理。

---

## 3. 站点 × 现状 × 要不要补

图例：**复用** = SigninHub 已有实现且够用，不搬 L0NE-6；**补** = 要新增 provider；**不补** = 平台侧不可用或纯占位。

### 3.1 owner 点名 + 平台已死

| 站点 | L0NE-6 脚本 | SigninHub 现状 | 结论 |
|---|---|---|---|
| `wps_comate` | `wpscomate_daily.py` 1.0.0 | 无 | **补**（§4.2，已有草稿） |
| `wps_lingxi` | `wpslingxi_daily.py` 1.2.0 | 无 | **补**（§4.3）；顺带接 v1.2.0 的每月 800 智点查询/领取 |
| `mobook` | `mobook_daily.py` 1.1.0 | 无 | **补**（§4.4） |
| `doubao` | `doubaowork_daily.py` 1.4.1 | Android：`DoubaoWebCheckin`（`ENABLED=false`）；后端：V2.25 已删 | **只回读**（§4.1） |
| `phanthy` | 本机脚本（非上游） | 无 | 暂不补（owner 未点名，且只在本机验过） |

### 3.2 已被 SigninHub 覆盖（复用，禁止重写）

| L0NE-6 站点 | SigninHub provider | 覆盖度 |
|---|---|---|
| `workbuddy` / `workbuddy_intl` | `workbuddy`（含国际版，`WbApi`/`WbMulti`/`WbAssets`/`WbGrowth`） | 完整，含多账号、积分、成长任务 |
| `qoder` | `qoder`（`LocalCheckin` 内 `QoderApi`，token/refresh/Cookie 三种凭据） | 完整 |
| `minimax` | `minimax`（`x-signature` + `yy` 双签名，端上与后端都有） | 完整 |
| `chatglm` | `zhipu`（`ZhipuCheckin`，本地算 `X-Sign`，含 refresh 续期） | 完整，**比 L0NE-6 的 `chatglm_daily.py` 更全** |
| `dumate` | `qianfan`（`DumateCheckin`，Cookie + `csrftoken`） | 完整 |
| `doubao` | 见 §3.1 | — |
| `autoclaw_cn` / `autoclaw_intl` | `autoclaw` / `autoclaw_intl`（`AutoClawCheckin`，桌面端 2.6 签到卡） | 完整（多账号；无续期回写） |
| `loomy` | `loomy`（`LoomyCheckin`，工作区接口 + 签后回读） | 签到完整；新手任务不做（不自报） |
| `kuku` | `kuku`（`KukuCheckin`，passport 换发 genflowpro STOKEN） | 签到完整；旧 freepoint 不做 |
| `raccoon` | `raccoon`（`RaccoonCheckin`，判据是账单当日 `daily_grant`） | 签到完整；滑块每日额外积分需手动 |
| `monkeycode` / `monkeycode_intl` | `monkeycode` / `monkeycode_intl`（`MonkeyCodeCheckin`，本地解 Cap PoW） | 签到完整；兑换码不做 |
| `trustoken` | `trustoken`（`TrustokenCheckin`，New API 签到 + 达标任务） | 签到完整；每日 AI 任务不做（不自报进度） |

> SigninHub 独有、L0NE-6 没有的：`traesolo`、华为码道（`huawei`）。这两家不用回来对 L0NE-6。
>
> **更正（2026-12-31）**：上表原先还列了 `astudio` / `loomy` / `teleagent` / `raccoon` 四家「完整」，
> 实际本 fork 的 `android/app/src/main/java/com/signhub/app/` 下**没有任何对应实现**
> （34 个 `.kt` 里 grep `astudio|loomy|teleagent|raccoon|astron` 零命中），README 里的说法不成立。
> 这四家已挪到 §3.3 待补候选，详见 `AGENTS.md §6`。

### 3.3 还没人做（第二批以后，本批不做）

`agentrouter`、`astudio`、`atomcode`、`baipiao`、`bohrium`、`codar`、`codearts`、`croli`、`deepaicode`、`inkstone`、`kakou`、`meoo`、`mobileclaw`、`modelscope`、`newapi`、`officeace`、`quwork`、`sub2api`、`tabbit_cn`、`tabbit_intl`、`teleagent`、`xingchi`、`zcode_cn`、`zcode_intl`。

> 2026-12-31 第二批已把 `autoclaw_cn`/`autoclaw_intl`/`loomy`/`kuku`/`raccoon`/`monkeycode`/`monkeycode_intl`
> 七个脚本接成 provider（见 §3.2），从上面这份候选里划掉了。

补法统一：照 §4.2 的草稿范式（Kotlin 端 + Python 镜像），协议直接读 `l0ne6/<key>_daily.py` 的模块 docstring —— 那批脚本每个都在文件头写了接口、签名、判据。**不要**把 Python 打进 APK，也不要为了复用去引 Chaquopy：SigninHub 的端上路径是纯 Kotlin + OkHttp，这一条不要破。

---

## 4. 第一批 provider 的协议说明

统一约定（沿用 SigninHub 现有口径，`CheckinResult`）：

- `status`：`success`（本次真领到）/ `already`（今日已领）/ `fail`（其余）
- `authFailed = true` 只用于**登录态问题**，由解析层按结构判定，**不要**靠 `message.contains("登录")` 这类中文散文匹配
- 成功判据一律**回读确认**，接口返回 200 不算成功

### 4.1 豆包：只回读，不提交

- 写接口 `POST /alice/ug/campaign/landing/checkin` 从 2026-11-20 起固定返回 `710010702`，连官方客户端手动签到也失败 → 平台侧封禁，客户端无解。
- 基线里 `DoubaoWebCheckin.ENABLED = false`（V2.75 搁置），后端 `doubao.py` 已在 V2.25 删除。**保持现状，不恢复。**
- 本次改动：
  1. 文案统一为「平台已封禁签到，等官方恢复」；
  2. 有 pending 时只 `GET /alice/ug/campaign/landing/get` 读状态（`DoubaoWebCheckin` 已有读路径），**不发任何写请求**；
  3. `710010702` 映射为「平台已封禁」而不是「签到失败」，不触发重试。
- 失败码映射：`710010702` → 平台封禁（终态，不重试）；`710012001` → 会话/参数失效（提示重新登录，不重试）。

### 4.2 WPS Comate（`wps_comate`）

- **协议来源**：L0NE-6 `wpscomate_daily.py` v1.0.0（MIT），与 App 内已验证的版本一致。
- **接口**（host `https://comate.wps.cn`）：
  - `GET /api/coserve/v1/proxy/ops/activity/api/v1/activities/606/missions/1009` —— 查任务
  - `POST .../activities/606/missions/1009/awards` —— 领奖（body `{}`）
  - `GET /api/coserve/v1/billing/v3/compose/credits/entity/quota` —— 回读智点
- **凭据**：`wps_sid`（登录 Cookie，必需）+ 可选 `uid`。请求头必须带 `X-Proxy-Domain: http://plus.wps.cn`、`source: comate`、`x-app-id: comate`、`Origin/Referer: https://comate.wps.cn`。
- **状态机**：`status == "finished"` → 领奖 → 回读 `"received"` 才算 `success`；`status == "received"` → `already`；其它状态 → `fail`。
- **失败码映射**：HTTP 401 / 302 到登录页 → `authFailed`（提示重新登录 comate.wps.cn）；`code != 0` → 按上游 `msg` 原样上报；非 JSON（多半是登录页 HTML）→ `authFailed`，不要当网络错误重试。
- 草稿：`backend/signbot/wpscomate.py`（Python 镜像）、`android/.../WpsComateCheckin.kt`（端上主实现）。

### 4.3 WPS 灵犀（`wps_lingxi`）

- **协议来源**：L0NE-6 `wpslingxi_daily.py` v1.2.0（MIT，2026-12-30 更新）。
- **接口**（主 `https://lingxi.wps.cn`，备 `https://lingxi.kdocs.cn`）：
  - `GET /api/public/v1/tasks` —— 任务列表，签到项 key = `daily_check_in`
  - `POST /api/public/v1/tasks/{key}/claim` —— 领取
  - `GET /api/public/v1/credits/balance` —— 余额
  - v1.2.0 新增（体验版每月 800 智点）：`POST /api/public/v1/privileges/monthly/status`、`/auto_claim`、`/claim`（后者要极验滑块，端上无法自动过）
- **凭据**：整串登录 Cookie（`WPSLINGXI_COOKIE`）；脚本另支持 CookieCloud，端上不需要。
- **失败码映射**：401/403 → `authFailed`；`monthly/status` 非体验版返回 403 → 记「不适用」，**不影响签到结论**；`manual_claim`（需要滑块）→ 记 `already` 之外的提示「每月智点需手动领」，不计失败。
- 注意：这块要**先确认接口在手机 UA 下可用**，再决定是否上；v1.2.0 对端上是新东西，属于本轮唯一有未知风险的一项。

### 4.4 墨宝 MoBook（`mobook`）

- **协议来源**：L0NE-6 `mobook_daily.py` v1.1.0（MIT）。
- **接口**（`https://api-gateway.shuwenda.com`，POST + 查询串）：
  - `/activity/getUserCheckinActivity` —— 查签到活动
  - `/activity/dailyCheckin` —— 签到
  - `/point/getUserPointAccount` —— 墨滴余额
- **凭据**：`authorization` 与 `session_id` 同一个 JWT（同时要 `platform: web`、`source_system: dcg-agent-web`、`referer: https://mobook.me/`）；JWT 里带 `userId/appId/domainId/orgId`，查询串要 `_orgId/_domainId/_appId/_userId`。
- **成功判据**：领取后**重新查** `getUserCheckinActivity`，`checkinStatus == 1` 才算 `success`。
- **失败码映射**：`code != 0` → 按 `msg` 上报；401 / `code` 表示 token 过期 → `authFailed`。

---

## 5. 许可与合规（必须随 fork 一起做）

- 上游 `LICENSE` 是 CC BY-NC-SA 4.0：**署名 + 非商业 + 相同方式共享**。
- fork 必须保留 `LICENSE`、`NOTICE.txt` 原文，并在 README 顶部写明「本仓库是 `Ayanguser/SigninHub` 的 fork、做了哪些改动」，否则违反署名与"标明修改"。
- 由本 fork 编译出的 APK 属"改编作品"，**只能按同一许可、非商业分发**；公司内部使用可以，对外售卖/闭源发布不行，要另谈授权。
- L0NE-6 那批脚本是 MIT，可以并入，但要在 `NOTICE.txt` 里列出（保留版权与许可文本）。**这不会改变整个 fork 的许可**：CC BY-NC-SA 是传染性更强的那个，取交集。

---

## 6. 「继续自研 vs 借鉴 SigninHub」

- **借鉴实现**（本方案）：拿到 12 家已验证协议 + 多账号/定时/记录/统计/热力图这一整套端上骨架，省掉约 2 万行 Kotlin 的重写；代价是背上 CC BY-NC-SA 的非商业与相同方式共享义务、以及"跟着上游走"的维护关系。
- **继续自研**：许可干净（自己的代码想怎么发怎么发），但要重做多账号、定时精确闹钟、保活、统计、OTA 这些与签到协议无关的苦活，且只有 3 家站点是真正在跑。
- **不建议**：两边并行。同一批协议维护两份实现，失败码口径一定会漂。
- **建议**：以 fork 为基线，**只补站点、不改骨架**；协议说明集中在本文档，端上 Kotlin 为准、Python 镜像跟进。许可边界写进 README + NOTICE，交付物一律注明"非商业、CC BY-NC-SA 4.0 衍生"。
