# AGENTS.md — 安卓端 provider 接入规范（SigninHub fork）

> 这份文件是**约束**，不是介绍：新增或修改任何签到站点，都按这里的规矩来。
> 事实依据一律以仓库代码为准；与 README 冲突时以本文件 + 代码为准（见 §6）。

## 0. 硬约束（改任何 provider 之前先读）

1. **端上是纯 Kotlin + OkHttp**。APK 里不跑 Python、不引 Chaquopy。`backend/signbot/*.py`
   只是协议参考镜像（PC 模式），同一份协议两端各写一份，**不许**为了复用把 Python 塞进 APK。
2. **构建只走 GitHub Actions**（`.github/workflows/android.yml`，push `dev` 触发）。
   本地可以跑 `assembleDebug` 自检，但入 NAS 的产物一律来自 CI run，报 run 号 + head sha + APK sha256。
3. **凭据只经加密存储**：`Settings.kt` 的 `putCred()`（DataStore）或 `*AccountStore`
   （SharedPreferences + `SecretBox`）。禁止明文落盘、禁止写进日志、禁止回显原值给前端
   （`/api/config` 一律 `mask()`）。
4. **成功判据 = 回读确认**。HTTP 200 不算成功；写操作之后必须再读一次状态，
   看到「已领/已签」才记 `success`。
5. **`authFailed` 按结构判**，不许用 `message.contains("登录")` 这类中文散文匹配
   （上游换文案就失效）。
6. **一个 provider 的「应签账号数」只有一处口径**：`isReady()` / `allDoneToday()` 的
   expect / `checkinAll()` 实际派发的 job 数，三者必须相等。不一致就会出现
   「永远全签不完」或「漏签」。
7. **不要改能跑的协议只为「看起来对齐」**。改协议必须写清依据（L0NE-6 哪一行实测结论），
   并在 PR/commit message 里标注「未联网验证」的部分。

## 1. 现有 provider 一览

`key` 是 provider 的唯一标识（`/api/status`、历史库 `provider` 列、前端 `data-p` 全用它）。

| key | 名称 | 凭据 | 上游入口 | 多账号 | 积分卡 |
|---|---|---|---|---|---|
| `workbuddy` | WorkBuddy（含国际版 `workbuddy_intl`） | accessToken + uid（`/auth/token/refresh` 续期） | `www.codebuddy.cn` / `www.workbuddy.ai` / `copilot.tencent.com` | ✅ `WbMulti` | ✅ 余额 + 将过期 |
| `traesolo` | Trae Solo（含国际版） | `Cloud-IDE-JWT`/session + 稳定 x-device-id | `api.trae.cn` / `api.trae.ai` | ✅ `TraeAccountStore` | ✅ 持有/已用 |
| `qoder` | Qoder CN / 国际版 | dt- accessToken、drt-/jrt- refreshToken、网页 Cookie | `openapi.qoder.com.cn` / `openapi.qoder.sh` | ✅ `QoderAccountStore` | ✅ 持有/已用 |
| `minimax` | MiniMax Code | `mmoat_` accessToken 或网页 `_token` | `agent.minimax.cn` | ✅ `MmAccountStore` | ✅ 持有/已用 |
| `huawei` | 华为码道 CodeArts | 整串会话 Cookie（`JSESSIONID` 等） | `devcloud.cn-north-4.huaweicloud.com/chat/PromptCenterService` | ✅ `HwAccountStore` | ✅ 剩余/已用/7 天到期 |
| `zhipu` | 智谱清言 | 整串 Cookie（JWT）+ 本地 `X-Sign` | `chatglm.cn` | ✖ 单账号 | 部分（member_info） |
| `qianfan` | 百度千帆 / 搭子 DuMate | 整串 Cookie（`BDUSS` + `bce-user-info` 作 csrftoken） | `console.bce.baidu.com` | ✖ 单账号 | 部分（loginBonusInfo） |
| `doubao` | 豆包 | 整站 Cookie | `doubao.com/alice/ug/campaign/*` | ✖（`ENABLED=false`） | — |
| `wpscomate` | WPS Comate | 整站 Cookie（判据 `wps_sid`） | `comate.wps.cn` + ops 网关 `plus.wps.cn` | ✅ `CredAccountStore.wpsComate` | ✖ |
| `wpslingxi` | WPS 灵犀 | 整站 Cookie（判据 `wps_sid`） | `lingxi.wps.cn`（兜底 `lingxi.kdocs.cn`） | ✅ `CredAccountStore.wpsLingxi` | ✖ |
| `mobook` | 墨宝 MoBook | 一条 JWT（同时当 `authorization` 与 `session_id`） | `api-gateway.shuwenda.com` | ✅ `CredAccountStore.moBook` | ✖ |

### 1.1 各家调用的接口（改协议时先看这里）

**WorkBuddy**（`WbMulti` / `WbAssets` / `WbGrowth`）
- 签到：`POST {billing}/v2/billing/meter/checkin-activity-status`（读状态）→
  `POST {billing}/v2/billing/meter/daily-checkin`（写）→ 回读状态确认
- 积分：`POST {billing}/v2/billing/meter/get-user-resource`、`/get-user-resource-summary`、
  `/get-user-resource-free-packages`
- 续期：`POST {billing}/auth/token/refresh`
- 插件位：`POST {billing}/v2/plugin`
- 成长任务：`GET/POST {chat}/v2/activity/growth/{tasks,tasks/accept,streak,heatmap,energy,profile,...}`、
  `{chat}/v2/activity/growth/{redeem,makeup-cards/use,lottery/draw,buddy/open}`、
  `{chat}/v2/user-asset/appearance/set`、`{chat}/v2/chat/completions`（stream）
- 行为上报：`POST {chat}/v2/report`（桌面指纹）/ `POST {web}/v2/report`（web 指纹）

**Trae Solo**（`LocalCheckin.trae`）
- `POST {api}/trae/api/v2/ug/checkin_credits/status`（body `{"req_source":1}` 或 Solo 版 `req_source:2`）
- `POST {api}/trae/api/v2/ug/checkin_credits/claim`
- `POST {api}/trae/api/v2/pay/ide_user_ent_usage`（持有积分）
- 业务码：9004/9095 = 已签；1001/20405/20101/10101/20403 = 凭据失效；9074 = 设备号未注册（**永不自动换号**）

**Qoder**（`LocalCheckin.qoder` / `qoderHeldAndUsed`）
- `GET {base}/sash/api/v1/me/campaigns?clientType=10`（活动列表，取 CLAIM_BENEFIT）
- `POST {base}/sash/api/v1/me/campaigns/{id}/claim`（中国版：最小四头 + 空 body；国际版：完整设备头 + `{}`）
- 续期：`POST {base}/api/v1/deviceToken/refresh`（drt-）/ `POST {base}/api/v1/jobToken/refresh`（jrt-）
- 持有积分：`GET {base}/api/v1/collaboration/users/me`

**MiniMax**（`LocalCheckin.minimax`）
- `GET /minimax-cloud/api/v1/signin/status`、`POST /minimax-cloud/api/v1/signin/claim`（body `{}`）
- `GET /minimax-cloud/api/v1/credit/details`（持有/已用）
- 必须带 `x-timestamp` / `x-signature`（md5(秒 + salt + body)）/ `yy`

**华为码道**（`LocalCheckin.huawei` + `HwRenew` / `HwTodayMark`）
- `GET  {chat}/PromptCenterService/v1/ops/delivery?channel=WEB` → campaignId
- `POST .../v1/ops/claim`（`idempotentKey=claim_<cid>_<ts>`）→ `POST .../v1/ops/confirm`
- 积分：`GET {chat}/snap-manager/v1/statistics/plugin`（metrics[`usageTotalPackageCredit`]）+
  `GET .../snap-manager/v1/package/overview`
- 头组缺一个就回 SPA 的 HTML（表现是「解析失败」而不是 401）

**智谱清言**（`ZhipuCheckin`）
- `GET  /chatglm/user-api/user/member_info`
- `POST /chatglm/user-api/user/daily_login_score`（body `{"need_detail":true}`）
- `POST /chatglm/user-api/user/refresh`（refresh_token 换 access）
- 签名：`X-Sign = md5("<改写过的ts>-<nonce>-<APP_SECRET>")`；时间戳倒数第二位要换成校验位

**百度千帆 / DuMate**（`DumateCheckin`）
- `GET  {HOST}/api/dumate/points/loginBonusInfo`
- `POST {HOST}/api/dumate/points/loginBonus`（body `{}`）→ 回读 Info 确认
- 头：`Cookie` + `csrftoken`(=bce-user-info) + `X-Requested-With` + `Origin/Referer` +
  **`dumate-version: 1.0.103`** + **`X-Dumate-Client-Type: desktop`**（2026-12-22 起的版本门禁）

**豆包**（`DoubaoWebCheckin`，`ENABLED=false` + `READ_ONLY=true`）
- `POST {doubao}/alice/ug/campaign/landing/get` / `/checkin`
- 平台封禁（710010702）：只回读状态，不再提交；代码保留但整卡不露出

**WPS Comate**（`WpsComateCheckin`）
- `{comate}/...` 查任务 → `{ops(plus.wps.cn)}/v1/...` 领奖 → 回读 `received` 才算成功
- 头：`X-Proxy-Domain: http://plus.wps.cn`、`source: comate`、`x-app-id: comate`

**WPS 灵犀**（`WpsLingxiCheckin`）
- 任务中心 `daily_check_in` 查询/领取 + 余额 + 每月体验版权益（`auto_claim` 自动领，
  `manual_claim` 记「需手动领（极验滑块）」，**永不影响签到结论**）

**墨宝**（`MoBookCheckin`）
- `{api}/.../getUserCheckinActivity` → `dailyCheckin` → 回读 `checkinStatus`
- 头：`authorization` 与 `session_id` 同填 JWT、`platform: web`、`source_system: dcg-agent-web`

## 2. 新增 provider 的接入清单

按顺序改，漏一处就会出现「配了但不签 / 签了不显示 / 显示了但不能点」。

**A. provider 实现（新文件 `XxxCheckin.kt`）**
- [ ] `object XxxCheckin`，四个入口：`hasSession(cred)`（纯结构判断，不联网）、
      `run(cred)`（suspend，签到 + 回读）、`quick(cred)`（不联网预检）、`probe(cred)`（只读探测）
- [ ] 返回统一 `CheckinResult(provider, status, message, points, totalPoints, streakDays, usedPoints, authFailed)`
- [ ] `status` 只能是 `success` / `already` / `fail`；「今天没有活动」记 `already`，不记 `fail`
- [ ] 类头注释写清：上游协议、凭据形态、判据、业务码字典、**实测日期**

**B. 凭据存储**
- [ ] `Settings.kt`：字段 + `KEY_*` + 读侧 `d(p[KEY])` + 写侧 `putCred(...)`
- [ ] 需要多账号：`MultiAccounts.kt` 加 `*Account` + `*AccountStore`（`SecretBox.encryptKeep`
      + `AccountIds.stable` + `upsert` 按凭据去重并保留历史字段）。凭据是单字段的优先复用
      `CredAccountStore`（一家一个 pref）

**C. LocalApi.kt（最容易漏，逐项核对）**
- [ ] `configFallback` 的 fams、`/api/config` 的 `providers.put(...)`、`saveConfig` 保存分支、
      `resetCreds` 清理分支（`<key>.<field>` 命名）
- [ ] `probe(key)` 分支
- [ ] `isReady(key)`：判据与 provider 的 `hasSession` 一致；多账号用「任一账号可用」
- [ ] `allDoneToday()`：新增 `xxxExpect`（多账号 = 账号列表长度）并 `allOkOf(key, expect)`
- [ ] `checkinAll()`：派发 job（每个账号一个）+ `idx++` 顺序取结果 + `store.upsert(day, r, acctKey(id))`
      + 非主账号回写 `*AccountStore.update`
- [ ] 单家签到分支（`key == "..."`），多账号要遍历
- [ ] `status()` 的 `providerRow(...)`：**以账号列表为准**（`acctCount` + `accounts[]`），
      不靠当天记录反推；没配置也要有 `issues` 提示
- [ ] `/api/config` 的 `provs` detail、`famKeys`

**D. 后台定时（`CheckinRunner.kt`）**
- [ ] 与 LocalApi 用**同一份账号集合**（`multiXxx(ctx, s)`），否则定时和手动签的不是同一批号
- [ ] 当天已有记录（`store.doneResult`）就跳过；异常必须自己 catch（裸线程抛异常会崩进程）

**E. 站内登录采集（`LoginWebActivity.kt`）**
- [ ] `P_XX` 常量 + `isTrustedUrl` 白名单（**只列必要域**）+ `startFlow` + `HOME_URL`
- [ ] `onPageFinished` 里 `if (provider == P_XX && !saved && url != null) xxCapture(false)`
- [ ] `xxCapture`：先判 `currentUrl` 在可信域 → 取 cookie/JS 值 → `hasSession` 结构校验 →
      落库（主账号 `saveBlocking`，多账号 `EXTRA_TO_LIST` 走账号库）
- [ ] 顶栏三态文案（未登录 / 已采集 / 采集失败）要写具体缺什么（如「Cookie 里没有 wps_sid」）

**F. 多账号管理页（`MultiAccountsActivity.kt`，仅多账号需要）**
- [ ] `P_XX` 常量 + `provider = when (rawProvider)` 白名单（**不加就会静默串到 Trae**）
- [ ] `kicker` / `subtitle` / `loginProvider` / `emptyHint` / `rows()` / `manualAdd()`（提示、字段、保存）
      / `checkOne` / `checkAll` / `rename` / `autoNameOf` / 删除 —— 每个 `when` 都要有分支

**G. 前端（`backend/web/static/app.js` + `index.html`）**
- [ ] `LABELS` / `EMOJI` / `LOGIN_PROVIDERS` / 模式文案（`直连` vs `接口`）
- [ ] 配置卡字段（`pv-xx .f-xx-cookie`）、显隐切换、保存映射、重置凭据字段、帮助文案
- [ ] 配置页「已配置 / 已失效」行与账号数
- [ ] 记录页筛选 chip（`data-p`）
- [ ] 单账号的加进 `singleOnly`，不要给「多账号管理」按钮

**H. 协议镜像与许可**
- [ ] 需要 PC 模式就同步 `backend/signbot/<key>.py`（单账号演示，标注「仅供协议参考」）
- [ ] 协议来自 L0NE-6：`NOTICE.txt` 写清脚本名 + 版本 + MIT 归属；`.py` 文件逐字节保持上游原文

## 3. 判定与文案规范

- **已签/已领**一律 `already`，message 里带「今天/本期已…」和金额；不要写成 `fail`（会让卡片每天亮红点）。
- **失败**要能区分三类：`authFailed=true`（登录态失效，提示重新登录）、
  业务码失败（贴码 + 人话解释）、网络/签名失败（提示重试）。
- **多账号汇总**走 `aggregate(key, list, emptyMsg)`：全成功 → `already` + 逐账号明细；
  有失败 → `fail` + 失败明细。
- **当天跳过**只认 `success` / `already` 的记录；`fail` 下次重试。
- **不要为了「重试」在单卡里连打上游**：`CheckinGate` 已做去重与窗口控制，重复/密集请求会被风控。

## 4. 与 L0NE-6 脚本的对照结论（2026-12-31 审计）

L0NE-6 侧钉在 `UPSTREAM.json` 的 commit 已等于各仓库最新 commit（41 个脚本，全部 MIT），
即「脚本本身没有更新版本」；以下是**接口层**逐家核对结果。

| 站点 | 结论 | 本次动作 |
|---|---|---|
| 智谱清言 | 一致：`APP_SECRET`、`APP_VERSION 2.0.7`、`X-Sign` 算法、三条路径全对 | 无改动 |
| MiniMax | 路径/盐/`x-signature` 一致；`yy` 我们 GET 时按 `{}` 签名、上游按空串，但该端点**不严格校验 yy**（脚本实测结论） | 记录，不改 |
| WorkBuddy 签到 | 一致：两个 meter 接口 + 429 处理 | 无改动 |
| WorkBuddy 成长 | 2026-12 起「发现应用」类任务要求桌面端 ≥ 5.12.3，旧 5.5.6 指纹被判版本不够 | **已把指纹升到 5.12.3**（UA/ideVersion/commit/releaseDate/qimei36…） |
| Qoder | 中国版 claim 要「最小四头 + 空 body」（全套设备头会 503）；国际版要完整设备头 + JSON body；`jrt-` 走 `jobToken/refresh`；409 = 冲突不是失败 | **已改** |
| 百度千帆 | 2026-12-22 起写签到要 `dumate-version` + `X-Dumate-Client-Type: desktop`，否则 410105；2026-12-21 起积分拆 PC/网页两端 | **已加两个头 + 410105 文案**；网页端（`dumate.baidu.com`）**未接** |
| 豆包 | 平台封禁 710010702，脚本仍走 landing/get+checkin | 维持只回读 |
| WPS Comate / 灵犀 / 墨宝 | 三家按脚本最新版实现（v1.0.0 / v1.2.0 / v1.1.0） | 无改动 |

## 5. 已知缺口（别当成已支持）

- 百度千帆**网页端**每日奖励（`dumate.baidu.com`，与 PC 端分开记）未接。
- Qoder 国际版的风控身份（`Cosy-MachineToken/Code/Type`，脚本从官方客户端 UMID 组件提取）
  **手机端做不了**，只能用设备头近似；国际版 claim 可能被判风险。
- 智谱的任务中心 / 活动抽奖 / 夏日领取、DuMate 的成长计划、WorkBuddy 的部分互动玩法
  在 L0NE-6 脚本里有、我们没接（属于「多做的玩法」，不是接口变更）。
- WPS Comate / 灵犀 / 墨宝 没有积分资产卡（余额口径未验）。

## 6. README 与实际代码不一致（重要）

上游 README「支持平台」表里还列了 **AStudio / 讯飞 Loomy / TeleAgent / 小浣熊**，
但本 fork 的 Android 代码里**没有**这四家（`git ls-tree` 只有 34 个 `.kt`，无对应实现）。
这四家不是「已支持」，只能按 §2 从零接入。L0NE-6 里它们对应的脚本仍在可选清单中。

## 7. 通用工程约定（代码注释里的「AGENTS.md §7」指这里）

- **线程池里绝不碰 SQLite / SharedPreferences**。签到 job 只做网络 + 计算，结果先收在
  内存里，落库（`HistoryStore.upsert`、`*AccountStore.update`、`SettingsStore.save`）
  统一回到调用线程做。
- **refresh token 一律按「可能轮换」处理**：上游当前（2026-12）不轮换，`drt-` 可反复用，
  但任何续期路径都要把返回的新 refresh 值通过 `onRenewed` 回写；不回写的后果是
  「某天起天天提示续期失败」，且没有日志线索。
- 裸 `Thread` / 后台线程里的异常必须自己 catch（未捕获异常会直接杀掉进程）。
