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
| `autoclaw` | AutoClaw（智谱桌面端 2.6） | 国内版短信登录或桌面端 Bearer access token | `autoglm-acceleration-api.zhipuai.cn` | ✅ `CredAccountStore.autoClaw` | ✖ |
| `autoclaw_intl` | AutoClaw 国际版 | 同上，另一套账号体系 | `autoglm-api.autoglm.ai` | ✅ `CredAccountStore.autoClawIntl` | ✖ |
| `loomy` | Loomy（讯飞 2.0） | 上游短信登录返回的工作区 session | `loomy.xunfei.cn` | ✅ `CredAccountStore.loomy` | ✖ |
| `kuku` | 库库 AI（百度文库 GenFlowPro） | 整站 Cookie（`BDUSS` + `PTOKEN`） | `kuku.baidu.com` + `passport.baidu.com` | ✅ `CredAccountStore.kuku` | ✖ |
| `raccoon` | 小浣熊 Raccoon Work | Bearer token | 小浣熊主站（`RaccoonCheckin.HOST`） | ✅ `CredAccountStore.raccoon` | ✅ 余额（`available_points`） |
| `monkeycode` | MonkeyCode 国内版 | 会话 Cookie（`monkeycode_ai_session`） | `monkeycode-ai.com` | ✅ `CredAccountStore.monkeyCode` | ✅ 余额（`balance`/1000） |
| `monkeycode_intl` | MonkeyCode 国际版 | 同上，另一套账号 | `monkeycode-ai.net` | ✅ `CredAccountStore.monkeyCodeIntl` | ✅ 同上 |
| `trustoken` | Trustoken 灵石（New API） | 站内签发的 API 令牌 `sk-…`（可再附 `用户ID` 作 `New-Api-User`） | `www.trustoken.cn` | ✅ `CredAccountStore.trustoken` | ✅ 余额（`quota`/5000 = 灵石） |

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

**AutoClaw 中/国际**（`AutoClawCheckin`）
- 凭据获取：国内版 App 走与 `autoclaw_login.py` 相同的短信登录
  `POST {HOST_CN}/userapi/v1/agent-send-code`（body 带随机 `device_id`）→
  `POST {HOST_CN}/userapi/v1/agent-login`（body 含 phone/code/platform=win/source_id/device_id）→
  `data.access_token`；请求头 `X-Auth-Sign = md5(appid&ts&appkey)` 等桌面端指纹；
  登录拿到的 token 仍强制 `hasSession + probe` 才落库。国际版仍从桌面客户端复制
- `GET {userapi}/asset-operation/api/v1/checkin/card`（读今日卡）→
  `POST .../checkin/claim`（body `{"client_request_id": sha256(token|biz_date) 派生的 UUID`）→ 回读卡
- 头：`X-Version: 2.6.0`、`X-Product: autoclaw`、`X-Tm: win`、`X-Lang: zh-CN`、
  `X-Channel: official`、`X-Auth-Appid: 100003`、`X-Auth-TimeStamp`、`X-Auth-Sign = md5(appid&ts&appkey)`
- 业务码：`650304` 已领 / `650302` 发放中 / `650301` 不满足条件 / `650303` 身份不可用 /
  `410000`+`400000`+401 = 登录态过期（`authFailed`）
- 2026-12-18 起旧任务路由 `autoclaw-task-list` / `task-complete` 已下线（404 = 已下线，不是失败）

**Loomy**（`LoomyCheckin`）
- 凭据获取：网页端 `/api/auth/login` 只下发站点 Cookie（HttpOnly），不给签到要的工作区 session；
  App 内走与 `loomy_login.py` 相同的短信登录接口 `https://account.xfinfr.com`
  （`POST /login/phone/sendMsgCode` → `msgid`；`POST /login/phone/checkCode` → `data.session`），
  请求头 HMAC-SHA1 签名（`account <keyid>:<sig>`，签名串含 Content-MD5/Date/Nonce），
  拿到 session 后仍强制 `hasSession + probe` 才落库；网页 Cookie 不能当 session 用
- `GET {ws}/api/workspace/auth/points-summary` → `data.dailyCheckIn.status`
- `POST {ws}/api/workspace/points/daily-check-in`（body `{"businessDate":"YYYY-MM-DD"}`，北京日）→
  回读 `status == "claimed"` 且 `businessDate` 一致才算成功
- 头：`Authorization: Bearer`、`token`、`x-loomy-client: loomy-desktop/2.0.2`；GET **不带** `Content-Type`
- 要人机验证时回 `FREE_REWARD_VERIFICATION_REQUIRED`/`verificationId` → 报「需人工验证」，不重试
- 旧 `loomyad /api/v1/points/first-login` 已失效（照样回成功但不到账）

**库库 AI**（`KukuCheckin`）
- Cookie(`BDUSS`+`PTOKEN`) → `POST passport.baidu.com/v3/login/api/auth`（表单，`sig=md5(...sign_key)`）
  换发 `stoken_list.genflowpro`；Cookie 里已有 `STOKEN` 则直接用
- `GET {base}/api/genflowpro/common/userreport?...` 取 `data.uk`
- `POST {base}/act/v2/<act>/homepage?uid=&tid=291651792210&...` 读 `data.signed_today`
- `POST .../signin` → 900ms 后回读 homepage，`signed_today === true` 才算成功
- `errno=8001/8002` 是风控；`errno=-6` 是会话令牌作用域不对（要 genflowpro 的 STOKEN）

**小浣熊**（`RaccoonCheckin`）
- 凭据获取：普通网页登录**不会**把 `access_token` 写进 localStorage；登录页走
  `/code/authorize?login_source=desktop&appname=办公小浣熊客户端&state=<hex>` →
  `office-raccoon://auth/callback?code=...&state=...`（校验 state）→
  `POST /api/web/auth/v1/login_with_authorization_code`（`{"authorization_code": code}`）
  取 `data.access_token`。`LoginWebActivity.shouldOverrideUrlLoading` 接管回调，
  换取后仍强制 `hasSession + probe` 才落库；另留页面存储扫描与手动粘贴兜底
- `GET /api/web/office/v3/setting_info`（触发当日发放，头带 `X-Raccoon-Language: zh`）
- `GET /api/web/auth/v1/user_info`（延期当日积分，best-effort）
- `GET /api/web/points/v1/balance` → `data.available_points`
- `GET /api/web/points/v2/bills?paging.limit=60&type=income` → 找 `biz_type == "daily_grant"` 且北京日期为今天
- 头：`Authorization: Bearer`、`X-Client-Name: raccoon-work`、`X-Client-Platform: desktop-windows`、
  `X-Client-Version: v1.1.5`；`code == 200003` 也是登录态失效

**MonkeyCode 中/国际**（`MonkeyCodeCheckin`）
- `GET /api/v1/users/wallet/checkin` → `data.checked_in`
- `POST /api/v1/public/captcha/challenge` → `{challenge:{c,s,d}, token, expires}`，本地解 Cap PoW
  （FNV-1a + xorshift 生成器 + sha256 前 d 个 nibble）
- `POST /api/v1/public/captcha/redeem`（`{token, solutions}`）→ `data.token`
- `POST /api/v1/users/wallet/checkin`（`{captcha_token}`）→ 回读 `checked_in == true`
- 信封 `{code, message, data}`，`code != 0` 即失败；钱包 `balance` 是千分之一积分

**Trustoken 灵石**（`TrustokenCheckin`，New API 那套）
- 头：`Authorization: Bearer <sk-令牌>`、`Accept: application/json`、`User-Agent: AiPy/2.1.1`，
  有 uid 时再带 `New-Api-User: <id>`
- `GET /api/user/self` → `data.id`（补 `New-Api-User`）、`data.quota`（5000 quota = 1 灵石）
- `GET /api/user/checkin/status` → 必须有布尔 `data.checked_in_today`（缺字段直接判协议错）；
  `data.window_open` 是窗口权威值，缺失时按北京 08:00–22:00
- `POST /api/user/checkin`（soft：业务拒绝也返 200）→ **回读** `checked_in_today == true` 才算成功
- `GET /api/user/daily_tasks/status` → `data.tasks[]`；`POST /api/user/daily_tasks/claim`
  （`{task_type}`）只领 `status == "claimable"` 或 `progress >= target` 的
- 「每日 AI 任务」(`daily_ai_*`) 要在 AiPy 客户端实跑一次 `/chat/completions`（带特定
  system prompt + stream）才计入 progress，**app 里不做**（见 §5）

## 2. 新增 provider 的接入清单（身份闭环 + 强制 probe）

按顺序改，漏一处就会出现「配了但不签 / 签了不显示 / 凭据存进别家」。
**2026-12-31 事故复盘**：登录小浣熊时凭据被写进 WorkBuddy 主账号 —— 根因是
`LoginWebActivity` 为老 provider 留了 `else -> wbDumpJs()` / `else -> saveWb()` / `?: P_WB`
三条静默回落，新 provider 没被排除就全部落进 WB；同时盲扫页面第一个 JWT，没有任何服务端探测。
下面 §2-0 是**最高优先级铁律**，违反即视为接入未完成。

**0. provider 身份闭环（`LoginWebActivity.kt`，最高优先级）**
- [ ] `KNOWN_PROVIDERS` 登记新 provider；`onCreate` 校验 `EXTRA_PROVIDER ∈ KNOWN_PROVIDERS`，
      缺失或未知一律提示并 `finish()`，**禁止 `?: P_WB`**
- [ ] `startFlow()` 末尾只能命中 `P_WB / P_WB_AI`，禁止 `else -> wbOauthFlow()`
- [ ] `injectExtract()` 只允许 `P_TRAE / P_MM / P_WB / P_WB_AI`，其余一律 `return`；
      **禁止 `else -> wbDumpJs()`**；`handleDump()` / `saveWb()` / `saveWbBlocking()`
      入口断言 `provider ∈ {P_WB, P_WB_AI}`
- [ ] `handleToken()` 断言 `P_TRAE`、`handleMmToken()` 断言 `P_MM`；JS 桥除
      `isTrustedOrigin()` 域白名单外，回调归属也必须匹配当前 provider
- [ ] `pasteFallback()`：新 provider 登记 `CRED_PASTE_UI` 并走 `commitVerifiedCred`，
      按当前 provider 落库；**禁止 `else -> saveWb(...)`**，未知服务一律不保存
- [ ] `LocalApi.saveConfig()`：配置卡新填/改填的凭据同样过 `credHasSession` + `credProbe`
      才落库（只校验本次变更字段，避免旧凭据过期挡住改定时/通知）；失败返回 `ok:false + error`，
      前端 `app.js` 必须检查 `saveRes.ok === false` 再提示「已保存」
- [ ] 自动采集、手动粘贴两处落库回执（Toast / 状态栏）必须带 provider 名；
      `EXTRA_TO_LIST` 决定落主账号还是账号库，两条通道绝不串
- [ ] 静态自检：`grep -nE 'else -> wbDumpJs|else -> saveWb|\?: P_WB|else -> wbOauthFlow' LoginWebActivity.kt`
      只允许在注释里出现，代码行必须零命中

**A. provider 实现（新文件 `XxxCheckin.kt`）**
- [ ] `object XxxCheckin`，三个入口：`hasSession(cred)`（**严格**结构判断，不联网）、
      `run(cred)`（suspend，签到 + 回读）、`probe(cred)`（只读探测，供采集落库前验身份）
- [ ] `hasSession` 不得是「长度 ≥ N 且无空格」这种泛化判据：必须排除 JSON、空白、
      UUID、其他站点长串；不能只靠猜形状，最终由 `probe` 服务端确认
- [ ] 返回统一 `CheckinResult(provider, status, message, points, totalPoints, streakDays, usedPoints, authFailed)`
- [ ] `status` 只能是 `success` / `already` / `fail`；「今天没有活动」记 `already`，不记 `fail`
- [ ] 类头注释写清：上游协议、凭据形态、判据、业务码字典、**实测日期**

**B. 凭据存储**
- [ ] `Settings.kt`：字段 + `KEY_*` + 读侧 `d(p[KEY])` + 写侧 `putCred(...)`
- [ ] 需要多账号：`MultiAccounts.kt` 的 `CredAccountStore` 加一份（一文件一 JSONArray）
      并登记 `of(provider)`；用了 `SecretBox.encryptKeep` + `AccountIds.stable` + 按凭据去重

**C. LocalApi.kt / CheckinRunner.kt（集中清单，别再散落枚举）**
- [ ] 新增凭据型一家只改：两份 `CRED_PROVIDERS`、`credMainOf`、`credHasSession`、
      `credRunOnce`（`credKind`/`credLabel`/`credShapeHint` 有差异才加），
      以及 `CheckinRunner.multiCred` / `label`；**禁止在 status / checkinAll / allDoneToday /
      probe / saveConfig / resetCreds / detail 里新写 provider 名**
- [ ] `configFallback` fams、`/api/config` providers 表、保存/重置分支随清单覆盖；`famKeys` 含新家
- [ ] `status()` 的 `providerRow(...)`：**以账号列表为准**（`acctCount` + `accounts[]`），
      不靠当天记录反推；没配置也要有 `issues` 提示
- [ ] 前端 `app.js` 的 `LABELS` / `EMOJI` / `LOGIN_PROVIDERS` / `PC_LOGIN_HINT` / `GUIDE`、
      `index.html` 记录页筛选 chip、`WebUiActivity.resetCreds()` 的域清单与
      `WebStorage.deleteAllData()` 名单都要覆盖新家（重置凭据要能真正退出该站网页登录态）

**D. 站内登录采集（`LoginWebActivity.kt`）**
- [ ] `P_XX` 常量 + `isTrustedUrl` 最小域白名单 + `startFlow` + `xxFlow` + `xxCapture`
- [ ] `xxCapture`：域白名单 → **精确 key / 域 Cookie 提取**（`storageTokenCandidates` 按键名
      过滤，禁止「盲取第一个 JWT」）→ `credHasSessionLocal` → **强制 `probeCred` 确认** →
      `persistSingleCred`（按 `toList` 落 `Settings` 或 `CredAccountStore.of`）
- [ ] `onPageFinished` 与 `extractNow` 两处都分派到该 provider 的 `xxCapture`
- [ ] 顶栏三态文案（未登录 / 校验中 / 校验失败）写具体缺什么；失败绝不落库

**E. 多账号管理页（`MultiAccountsActivity.kt`，仅多账号需要）**
- [ ] `CRED_KEYS` 登记（各 `when` 用 `in CRED_KEYS` 收口，禁止再写 `P_WC, P_LX, P_MB` 枚举）
- [ ] `kicker` / `subtitle` / `loginProvider` / `emptyHint` / `rows()` / `manualAdd()`
      / `checkOne` / `checkAll` / `rename` / `autoNameOf` / `confirmDelete` / `checkCredOne` 全覆盖
- [ ] `manualAdd()` 也走 `verifyCredForManual`：**hasSession + 只读 probe 强制校验**后才 upsert
- [ ] 四条凭据入口（站内采集 / 顶栏粘贴 / 多账号手动添加 / 配置卡保存）全部强制 probe，无一例外

**F. 前端（`backend/web/static/app.js` + `index.html`）**
- [ ] `LABELS` / `CRED_UI` / `EMOJI` / `LOGIN_PROVIDERS` / `PC_LOGIN_HINT` / `GUIDE` /
      `index.html` 记录页筛选 chip 全覆盖；`singleOnly` 只放真单账号
- [ ] 配置卡、保存映射、重置凭据字段表、配置页状态行全部读 `CRED_UI`，别另写一套

**G. 协议镜像与许可**
- [ ] 需要 PC 模式就同步 `backend/signbot/<key>.py`（单账号演示，标注「仅供协议参考」）
- [ ] 协议来自 L0NE-6：不要改 vendored 上游脚本；本 fork 只在本机 Kotlin 侧实现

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
- WPS Comate / 灵犀 / 墨宝 / AutoClaw / Loomy / 库库 没有积分资产卡（余额口径未验）；
  小浣熊与 MonkeyCode 两家有（读余额接口）。
- **Loomy 新手任务（8 项 / 10000 分）不自动上报**：脚本那一步是把「已完成」自报给上游换积分，
  等于伪造任务进度，本 app 不做。只做每日签到。
- **小浣熊 `daily_point_claim` 的每日额外积分要过阿里云滑块**（官方脚本用 Playwright 打网页），
  APK 里做不到：报告里如实写「待领取，请去网页工作台手动过验证码」，不当失败重试。
- **AutoClaw 没有网页端**：国内版在登录页用手机号 + 验证码（同上游短信登录接口）拿 token；
  国际版仍只能从桌面客户端复制后粘贴，站内采集按钮只给提示、不打开页面。
- 七家都**没有 token 续期回写**：过期后统一报 `authFailed`，提示重新登录（与 WPS 三家同口径）。
- **Trustoken 的「每日 AI 任务」不在 app 里代跑**：`daily_ai_1/5` 的 progress 只认真实
  AiPy 客户端的 `/chat/completions` 调用（含 3.5 万字 system prompt），本地伪造等于刷量，
  不做。签到 + 已达标任务领取照做；未达标任务在报告里按「需在客户端用一次」提示。
- Trustoken 未绑手机号 / 未实名时签到会被拒（上游原文含「绑定手机号 / 实名认证」），
  按业务拒绝报出原文，不重试、不算 `authFailed`。
- **2026-12-31 已修：登录页身份闭环 + 强制 probe**。原先 `injectExtract` /
  `pasteFallback` 的 `else` 都回落到 WorkBuddy，导致登小浣熊把凭据写进 WB 主账号；
  现在未知 provider 直接拒绝、WB 桥断言归属、采集与粘贴一律 `hasSession` + 只读
  `probe` 通过后才按 `toList` 落对应 provider，多账号手动添加同样强制 probe。

## 6. README 与实际代码不一致（重要）

上游 README「支持平台」表里还列了 **AStudio / 讯飞 Loomy / TeleAgent / 小浣熊**。
2026-12-31 之前这四家在代码里**一家都没有**（当时 34 个 `.kt` 全无命中）。

现在 **Loomy 与小浣熊已按 §2 从零接入**（`LoomyCheckin` / `RaccoonCheckin`）；
**AStudio 与 TeleAgent 仍未接入**，README 那句对它们依然不成立。

同批还接了 AutoClaw 中/国际、库库 AI、MonkeyCode 中/国际，共 7 个 provider；
随后补入 **Trustoken 灵石**（`TrustokenCheckin`），本批共 8 个。

## 7. 通用工程约定（代码注释里的「AGENTS.md §7」指这里）

- **线程池里绝不碰 SQLite / SharedPreferences**。签到 job 只做网络 + 计算，结果先收在
  内存里，落库（`HistoryStore.upsert`、`*AccountStore.update`、`SettingsStore.save`）
  统一回到调用线程做。
- **refresh token 一律按「可能轮换」处理**：上游当前（2026-12）不轮换，`drt-` 可反复用，
  但任何续期路径都要把返回的新 refresh 值通过 `onRenewed` 回写；不回写的后果是
  「某天起天天提示续期失败」，且没有日志线索。
- 裸 `Thread` / 后台线程里的异常必须自己 catch（未捕获异常会直接杀掉进程）。
