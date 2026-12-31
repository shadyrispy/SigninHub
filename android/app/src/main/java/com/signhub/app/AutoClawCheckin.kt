package com.signhub.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * AutoClaw（自动爪，智谱 GLM 桌面端）每日签到 —— 纯 OkHttp，凭据是一条 Bearer access token。
 *
 * ## 协议
 *
 * 来源：L0NE-6 `autoclaw_cn_daily.py` / `autoclaw_intl_daily.py` v2.6.0（MIT）。
 * 2026-12-18 起上游撤掉 `autoclaw-task-list` / `task-complete` 两条旧任务路由，
 * **签到只剩桌面端 2.6 的「连续签到卡片」**，所以这里只走卡片：
 *
 * ```
 * GET  {userapi}/asset-operation/api/v1/checkin/card    读今日签到卡
 * POST {userapi}/asset-operation/api/v1/checkin/claim   未领则领取（幂等键 client_request_id）
 * ```
 *
 * `userapi`：国内版 `https://autoglm-acceleration-api.zhipuai.cn`，
 * 国际版 `https://autoglm-api.autoglm.ai`。两条路径与请求头完全一致，只有域名不同。
 *
 * 请求头里的 `X-Auth-Appid` / `X-Auth-TimeStamp` / `X-Auth-Sign` 是网关签名：
 * `md5("<appid>&<秒级时间戳>&<appkey>")`，与 `X-Product: autoclaw`、`X-Tm: win`、
 * `X-Channel: official` 一起构成桌面端指纹，**少一个都会被判成非桌面端**。
 *
 * ## 判据
 *
 * `data.claim_status`：`claimed` = 今日已领，`unclaimed` = 可领，`processing` = 发放中。
 * 领取后**必须回读卡片**确认变成 `claimed` 且 `claimed_amount > 0` 才算签上；
 * 回读仍是 `unclaimed` 时隔 800ms 再读一次（上游结算有延迟，脚本 `CARD_SETTLE_SECONDS`）。
 *
 * 业务码：`650304` 今日已领、`650302` 发放中、`650301` 不满足条件、`650303` 身份不可用、
 * `410000` / `400000` / HTTP 401 = 登录态过期（`authFailed = true`）。
 */
object AutoClawCheckin {
    private const val KEY_CN = "autoclaw"
    private const val KEY_INTL = "autoclaw_intl"

    private val JSON = "application/json; charset=utf-8".toMediaType()

    private const val HOST_CN = "https://autoglm-acceleration-api.zhipuai.cn"
    private const val HOST_INTL = "https://autoglm-api.autoglm.ai"

    private const val CARD_PATH = "/asset-operation/api/v1/checkin/card"
    private const val CLAIM_PATH = "/asset-operation/api/v1/checkin/claim"

    // 上游国内版短信登录（autoclaw_login.py）：直接拿 access_token，不依赖桌面客户端。
    private const val SEND_CODE_PATH = "/userapi/v1/agent-send-code"
    private const val LOGIN_PATH = "/userapi/v1/agent-login"
    private const val LOGIN_CLIENT_VERSION = "1.18.5"
    private const val PHONE_RE = "^1[3-9]\\d{9}$"

    private const val CARD_VERSION = "2.6.0"
    private const val CARD_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) zwork/2.6.0 Chrome/152.0.7977.130 Electron/44.7.0 Safari/537.36"

    private const val APP_ID = "100003"
    private const val APP_KEY = "38d2391985e2369a5fb8227d8e6cd5e5"

    private const val CODE_ALREADY = 650304
    private const val CODE_PROCESSING = 650302
    private const val CODE_NOT_ELIGIBLE = 650301
    private const val CODE_IDENTITY = 650303
    private const val CODE_AUTH_1 = 410000
    private const val CODE_AUTH_2 = 400000

    private const val STALE = "登录态已过期：请重新登录 AutoClaw 后再采集一次 token"

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private fun keyOf(intl: Boolean) = if (intl) KEY_INTL else KEY_CN
    private fun hostOf(intl: Boolean) = if (intl) HOST_INTL else HOST_CN

    /** 登录态判据：只做结构判断（不联网）。access token 是 JWT 或长串，空白即未配置。 */
    fun hasSession(token: String): Boolean {
        val t = token.trim().removePrefix("Bearer ").trim()
        return t.length >= 20 && !t.contains(' ')
    }

    // ── 国内版短信登录（与上游 autoclaw_login.py 同协议） ──────────────

    fun normalizePhone(raw: String): String? {
        var t = raw.trim().replace(Regex("[\\s-]"), "")
        if (t.startsWith("+86")) t = t.substring(3)
        else if (t.length == 13 && t.startsWith("86")) t = t.substring(2)
        return if (Regex(PHONE_RE).matches(t)) t else null
    }

    fun normalizeCode(raw: String): String? {
        val t = raw.trim()
        return if (Regex("^\\d{6}$").matches(t)) t else null
    }

    /** 登录接口的签名头（不带 token；签名 = md5(appid&秒级时间戳&appkey)）。 */
    private fun loginHeaders(): Map<String, String> {
        val ts = (System.currentTimeMillis() / 1000).toString()
        return buildMap {
            put("Content-Type", "application/json")
            put("Accept", "*/*")
            put("X-Version", LOGIN_CLIENT_VERSION)
            put("X-Product", "autoclaw")
            put("X-Client-Type", "pc")
            put("X-Harness-Type", "zcode")
            put("X-Tm", "win")
            put("X-Lang", "zh-CN")
            put("X-Channel", "official")
            put("X-Auth-Appid", APP_ID)
            put("X-Auth-TimeStamp", ts)
            put("X-Auth-Sign", md5("$APP_ID&$ts&$APP_KEY"))
            put("X-Trace-Id", UUID.randomUUID().toString().replace("-", ""))
        }
    }

    /** 发送国内版短信验证码，返回本次登录要原样带回的 device_id。 */
    suspend fun sendSmsCode(phoneRaw: String): String = withContext(Dispatchers.IO) {
        val phone = normalizePhone(phoneRaw)
            ?: throw IllegalArgumentException("手机号格式不对，需要 11 位中国大陆号码")
        val deviceId = UUID.randomUUID().toString().replace("-", "") +
            UUID.randomUUID().toString().replace("-", "")
        val body = JSONObject()
            .put("phone", phone).put("source_id", "autoclaw").put("device_id", deviceId)
            .toString()
        val (http, text) = post(HOST_CN + SEND_CODE_PATH, loginHeaders(), body)
        val doc = try { JSONObject(text.trim()) } catch (e: Exception) {
            throw IllegalStateException("发码失败：接口返回非 JSON（HTTP $http）")
        }
        if (http !in 200..299 || doc.optInt("code", -1) != 0) {
            val msg = doc.optString("msg").ifBlank { doc.optString("message") }
            throw IllegalStateException("发码失败：" +
                msg.ifBlank { "HTTP $http / code=${doc.opt("code")}" })
        }
        val ok = doc.optJSONObject("data")?.optBoolean("result", false) ?: false
        if (!ok) throw IllegalStateException("发码失败：上游返回 result=false")
        deviceId
    }

    /** 提交国内版短信验证码登录，返回 access_token（仍由 commitVerifiedCred 强制 probe）。 */
    suspend fun loginWithCode(phoneRaw: String, codeRaw: String, deviceId: String): String =
        withContext(Dispatchers.IO) {
            val phone = normalizePhone(phoneRaw)
                ?: throw IllegalArgumentException("手机号格式不对，需要 11 位中国大陆号码")
            val code = normalizeCode(codeRaw)
                ?: throw IllegalArgumentException("验证码格式不对，需要 6 位数字")
            val body = JSONObject()
                .put("phone", phone).put("code", code.toInt())
                .put("platform", "win").put("source_id", "autoclaw")
                .put("device_id", deviceId).toString()
            val (http, text) = post(HOST_CN + LOGIN_PATH, loginHeaders(), body)
            val doc = try { JSONObject(text.trim()) } catch (e: Exception) {
                throw IllegalStateException("登录失败：接口返回非 JSON（HTTP $http）")
            }
            if (http !in 200..299 || doc.optInt("code", -1) != 0) {
                val msg = doc.optString("msg").ifBlank { doc.optString("message") }
                throw IllegalStateException("登录失败：" +
                    msg.ifBlank { "HTTP $http / code=${doc.opt("code")}" })
            }
            val d = doc.optJSONObject("data") ?: JSONObject()
            val tok = d.optString("access_token").ifBlank { d.optString("accessToken") }
                .trim().removePrefix("Bearer ").trim()
            if (tok.isBlank()) throw IllegalStateException("登录成功但响应缺少 access_token")
            tok
        }

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    /** 北京日期 `yyyy-MM-dd`：上游的业务日就是北京时区，用手机本地时区会差一天。 */
    private fun beijingToday(): String {
        val f = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        f.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
        return f.format(Date())
    }

    private fun headers(token: String, requestId: String = UUID.randomUUID().toString()): Map<String, String> {
        val ts = (System.currentTimeMillis() / 1000).toString()
        val sign = md5("$APP_ID&$ts&$APP_KEY")
        return buildMap {
            put("Content-Type", "application/json")
            put("Accept", "application/json")
            put("User-Agent", CARD_UA)
            put("X-Version", CARD_VERSION)
            put("X-Product", "autoclaw")
            put("X-Tm", "win")
            put("X-Lang", "zh-CN")
            put("X-Channel", "official")
            put("X-Auth-Appid", APP_ID)
            put("X-Auth-TimeStamp", ts)
            put("X-Auth-Sign", sign)
            put("X-Request-ID", requestId)
            put("x-trace-id", UUID.randomUUID().toString())
            put("authorization", "Bearer " + token.trim().removePrefix("Bearer ").trim())
        }
    }

    private fun get(url: String, h: Map<String, String>): Pair<Int, String> {
        val b = Request.Builder().url(url).get()
        h.forEach { (k, v) -> b.addHeader(k, v) }
        client.newCall(b.build()).execute().use { r -> return Pair(r.code, r.body?.string() ?: "") }
    }

    private fun post(url: String, h: Map<String, String>, body: String): Pair<Int, String> {
        val b = Request.Builder().url(url).post(body.toRequestBody(JSON))
        h.forEach { (k, v) -> b.addHeader(k, v) }
        client.newCall(b.build()).execute().use { r -> return Pair(r.code, r.body?.string() ?: "") }
    }

    /** 卡片快照：只保留签到要用的字段。 */
    private data class Card(
        val bizDate: String,
        val status: String,       // claimed | unclaimed | processing | ""（不可读）
        val visible: Boolean,
        val claimable: Double,
        val claimed: Double,
        val daily: Double,
        val streak: Int,
    )

    private fun readCard(token: String, intl: Boolean): Card? {
        val (code, text) = try {
            get(hostOf(intl) + CARD_PATH, headers(token))
        } catch (e: Exception) {
            return null
        }
        if (code != 200) return null
        val doc = try { JSONObject(text.trim()) } catch (e: Exception) { return null }
        if (doc.opt("code") != null && doc.opt("code").toString() != "0") return null
        val data = doc.optJSONObject("data") ?: return null
        val bizDate = data.optString("biz_date").trim()
        if (!Regex("""\d{4}-\d{2}-\d{2}""").matches(bizDate)) return null
        val daily = data.optJSONObject("daily") ?: JSONObject()
        val streak = daily.optJSONObject("streak") ?: JSONObject()
        val days = listOf("current_streak_days", "projected_current_streak_days", "days", "count", "streak_days")
            .map { streak.optInt(it, 0) }
            .firstOrNull { it > 0 } ?: 0
        return Card(
            bizDate = bizDate,
            status = data.optString("claim_status").trim().lowercase(),
            visible = data.optBoolean("card_visible", false),
            claimable = data.optDouble("total_claimable_amount", 0.0),
            claimed = data.optDouble("claimed_amount", 0.0),
            daily = daily.optDouble("amount", 0.0),
            streak = days,
        )
    }

    /** 上游部分卡片正文没有 `card_visible`，已领状态不能因此读成「无活动」。 */
    private fun readableStatus(card: Card?, today: String): String {
        if (card == null || card.bizDate < today) return ""
        if (card.status == "claimed") return "claimed"
        if (!card.visible) return ""
        return card.status
    }

    /** 幂等键：同账号同一北京日恒定，重试不会在服务端留下两条领取记录。 */
    private fun requestIdFor(token: String, bizDate: String): String {
        val d = sha256Hex(token.trim().removePrefix("Bearer ").trim() + "|" + bizDate)
        val variant = ((d.substring(16, 18).toInt(16) and 0x3F) or 0x80).toString(16).padStart(2, '0')
        return d.substring(0, 8) + "-" + d.substring(8, 12) + "-4" + d.substring(13, 16) +
            "-" + variant + d.substring(18, 20) + "-" + d.substring(20, 32)
    }

    private fun fmt(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else "%.1f".format(v)

    suspend fun run(cred: String, intl: Boolean): CheckinResult = withContext(Dispatchers.IO) {
        val key = keyOf(intl)
        val token = cred.trim().removePrefix("Bearer ").trim()
        if (token.isBlank()) {
            return@withContext CheckinResult(
                key, "fail",
                "缺少凭据：请点「登录 " + (if (intl) "AutoClaw 国际版" else "AutoClaw") + "」，在站内登录一次即可自动采集 token",
            )
        }
        if (!hasSession(token)) {
            return@withContext CheckinResult(key, "fail", "token 形态不对（太短或含空格），请重新登录一次", authFailed = true)
        }
        val today = beijingToday()
        try {
            val card = readCard(token, intl)
            when (readableStatus(card, today)) {
                "claimed" -> return@withContext CheckinResult(
                    key, "already",
                    "今日已签到" + if (card!!.claimed > 0) "（+${fmt(card.claimed)}）" else "",
                    streakDays = card!!.streak,
                )
                "processing" -> return@withContext CheckinResult(
                    key, "already", "连续签到奖励发放中，稍后再查看",
                )
                "" -> {
                    // 卡片读不到 / 当日卡未滚动 / 卡片不可见：都还没签，继续尝试领取
                }
            }
            if (card != null && card.bizDate < today) {
                return@withContext CheckinResult(key, "fail", "今日签到卡还没滚动（业务日 ${card.bizDate}），稍后再试")
            }

            val bizDate = card?.bizDate ?: today
            val rid = requestIdFor(token, bizDate)
            val (cc, ct) = post(
                hostOf(intl) + CLAIM_PATH,
                headers(token, rid),
                JSONObject().put("client_request_id", rid).toString(),
            )
            if (cc == 401) return@withContext CheckinResult(key, "fail", STALE, authFailed = true)
            val doc = try { JSONObject(ct.trim()) } catch (e: Exception) { null }
            val biz = doc?.optInt("code", 0) ?: 0
            val msg = doc?.optString("msg").orEmpty().ifBlank { doc?.optString("message").orEmpty() }
            when (biz) {
                CODE_AUTH_1, CODE_AUTH_2 -> return@withContext CheckinResult(key, "fail", STALE, authFailed = true)
                CODE_ALREADY -> return@withContext CheckinResult(key, "already", "今日已签到（上游回 650304 已领取）")
                CODE_PROCESSING -> return@withContext CheckinResult(key, "already", "连续签到奖励发放中，稍后再查看")
                CODE_NOT_ELIGIBLE -> return@withContext CheckinResult(
                    key, "fail", "该账号不满足签到条件（650301）" + if (msg.isNotBlank()) "：$msg" else "",
                )
                CODE_IDENTITY -> return@withContext CheckinResult(
                    key, "fail", "上游判身份不可用（650303）" + if (msg.isNotBlank()) "：$msg" else "",
                )
            }
            if (cc !in 200..299 || doc == null || biz != 0) {
                val why = msg.ifBlank { "HTTP $cc" }
                // 非 2xx / 非 0 也可能是「其实已经领到了」，按回读口径再判一次
                val again = readCard(token, intl)
                if (readableStatus(again, today) == "claimed") {
                    return@withContext CheckinResult(key, "already", "今日已签到（上游回：$why）", streakDays = again!!.streak)
                }
                return@withContext CheckinResult(key, "fail", "领取失败：$why")
            }

            val data = doc.optJSONObject("data")
            val result = data?.optString("result").orEmpty()
            var amount = data?.optDouble("claimed_amount", 0.0) ?: 0.0
            if (amount <= 0) {
                val items = data?.optJSONArray("items")
                if (items != null) {
                    for (i in 0 until items.length()) {
                        val it = items.optJSONObject(i) ?: continue
                        if (!it.optBoolean("replayed", false)) amount += it.optDouble("amount", 0.0)
                    }
                }
            }
            if (result == "partial_success") {
                return@withContext CheckinResult(
                    key, "fail",
                    "只到账部分奖励" + if (amount > 0) "（+${fmt(amount)}）" else "" + "，其余稍后重试",
                )
            }
            if (result.isNotBlank() && result != "success") {
                return@withContext CheckinResult(key, "fail", "领取结果异常（$result）")
            }

            // 回读确认：卡片必须变成 claimed 才算签上（结算有延迟，隔 800ms 再读一次）
            var after = readCard(token, intl)
            if (readableStatus(after, today) == "unclaimed") {
                Thread.sleep(800)
                after = readCard(token, intl)
            }
            when (readableStatus(after, today)) {
                "claimed" -> {
                    val gained = if ((after!!.claimed) > 0) after.claimed else amount
                    return@withContext CheckinResult(
                        key, if (gained > 0) "success" else "already",
                        if (gained > 0) "已领取连续签到奖励 +${fmt(gained)}" else "今日已签到（奖励此前已发放）",
                        points = if (gained > 0) fmt(gained) else "",
                        streakDays = after.streak,
                    )
                }
                "processing" -> return@withContext CheckinResult(key, "already", "连续签到奖励发放中，稍后再查看")
                "unclaimed" -> return@withContext CheckinResult(
                    key, "fail", "提交后复核卡片仍是未领取，请稍后重试",
                )
            }
            CheckinResult(key, if (amount > 0) "success" else "already", "签到已提交" + if (amount > 0) "（+${fmt(amount)}）" else "")
        } catch (e: Exception) {
            CheckinResult(key, "fail", "网络错误：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 只读探测：登录态是否可用 + 今日是否已签 + 连续天数。 */
    suspend fun probe(cred: String, intl: Boolean): JSONObject = withContext(Dispatchers.IO) {
        val out = JSONObject().put("key", keyOf(intl))
        val token = cred.trim().removePrefix("Bearer ").trim()
        if (token.isBlank()) return@withContext out.put("ok", false).put("message", "未填写 token")
        if (!hasSession(token)) {
            return@withContext out.put("ok", false).put("message", "token 形态不对，请重新登录")
        }
        try {
            val card = readCard(token, intl)
                ?: return@withContext out.put("ok", false).put("message", "读不到签到卡：token 可能已过期")
            val today = beijingToday()
            val st = readableStatus(card, today)
            out.put("ok", true)
            out.put("checked_in", st == "claimed")
            out.put("claimable", st == "unclaimed" || st == "processing")
            out.put("message", buildString {
                append(if (st == "claimed") "今日已签" else "今日未签")
                if (card.streak > 0) append(" · 连续 ${card.streak} 天")
                if (card.daily > 0) append(" · 每日 ${fmt(card.daily)}")
            })
        } catch (e: Exception) {
            out.put("ok", false).put("message", "网络错误：${e.message}")
        }
        out
    }
}
