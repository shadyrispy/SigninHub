package com.signhub.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Loomy（讯飞 Loomy 2.0）每日签到 —— 纯 OkHttp，凭据是一个工作区 session token。
 *
 * ## 协议
 *
 * 来源：L0NE-6 `loomy_daily.py`（MIT）。旧的 `loomyad /api/v1/points/first-login`
 * 已失效（照样回成功但积分不到账），现在只走工作区接口：
 *
 * ```
 * GET  https://loomy.xunfei.cn/api/workspace/auth/points-summary
 *      -> data.dailyCheckIn {status: "false"|"claimed", amount, businessDate}
 * POST https://loomy.xunfei.cn/api/workspace/points/daily-check-in
 *      body {"businessDate": "YYYY-MM-DD"}
 *      -> data.dailyCheckIn {status: "claimed", amount, businessDate}
 * ```
 *
 * 头：`Authorization: Bearer <t>`、`token: <t>`、`x-loomy-client: loomy-desktop/2.0.2`。
 * 三个都带才认成桌面端；`Content-Type` 只在 POST 时加（GET 带上上游会 400）。
 *
 * ## 判据
 *
 * 签完**必须回读** `status == "claimed"` 且 `businessDate` 与提交的一致；只回 200 不算成功。
 * 上游要人机验证时回业务码 `FREE_REWARD_VERIFICATION_REQUIRED`（或带 `verificationId`），
 * 这种只能去客户端手动签，这里如实报「需人工验证」而不是失败重试。
 *
 * 新手任务（`/api/v1/onboarding/tasks*`）**不做自动上报**：那是把「已完成」自报给上游换
 * 积分，等于伪造任务进度，本 app 不参与（见 AGENTS.md §5）。
 */
object LoomyCheckin {
    private const val KEY = "loomy"
    private val JSON = "application/json; charset=utf-8".toMediaType()

    private const val HOST = "https://loomy.xunfei.cn"
    private const val SUMMARY_PATH = "/api/workspace/auth/points-summary"
    private const val CHECKIN_PATH = "/api/workspace/points/daily-check-in"
    private const val CLIENT_VERSION = "2.0.2"

    private const val STALE = "登录态已失效：请重新登录 Loomy 后再采集一次 token"

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /** 登录态判据：结构判断，token 是 `eyJ...` 形态的 JWT（也兼容别的长串）。 */
    fun hasSession(token: String): Boolean {
        val t = token.trim().removePrefix("Bearer ").trim()
        if (t.length < 20 || t.length > 4096) return false
        // 排除 JSON、空白与普通 UUID —— 页面上很容易扫到这些非凭据长串
        if (t.any { it.isWhitespace() || it == '"' || it == '{' || it == '}' || it == ',' }) return false
        return !UUID_RE.matches(t)
    }

    private val UUID_RE = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    private fun beijingToday(): String {
        val f = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        f.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
        return f.format(Date())
    }

    private fun headers(token: String, withBody: Boolean): Map<String, String> = buildMap {
        put("Accept", "application/json")
        put("Authorization", "Bearer " + token.trim().removePrefix("Bearer ").trim())
        put("token", token.trim().removePrefix("Bearer ").trim())
        put("x-loomy-client", "loomy-desktop/$CLIENT_VERSION")
        if (withBody) put("Content-Type", "application/json")
    }

    private fun call(method: String, path: String, token: String, body: String?): Pair<Int, JSONObject?> {
        val b = Request.Builder().url(HOST + path)
        if (body == null) b.get() else b.post(body.toRequestBody(JSON))
        headers(token, body != null).forEach { (k, v) -> b.addHeader(k, v) }
        client.newCall(b.build()).execute().use { r ->
            val t = r.body?.string() ?: ""
            val doc = try { JSONObject(t.trim()) } catch (e: Exception) { null }
            return Pair(r.code, doc)
        }
    }

    private fun dailyOf(doc: JSONObject?): JSONObject? =
        doc?.optJSONObject("data")?.optJSONObject("dailyCheckIn")

    private fun fmt(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else "%.1f".format(v)

    suspend fun run(token: String): CheckinResult = withContext(Dispatchers.IO) {
        val tok = token.trim().removePrefix("Bearer ").trim()
        if (tok.isBlank()) {
            return@withContext CheckinResult(
                KEY, "fail", "缺少凭据：请点「登录 Loomy」，在站内登录一次即可自动采集 token",
            )
        }
        if (!hasSession(tok)) {
            return@withContext CheckinResult(KEY, "fail", "token 形态不对（太短或含空格），请重新登录一次", authFailed = true)
        }
        val today = beijingToday()
        try {
            val (c1, d1) = call("GET", SUMMARY_PATH, tok, null)
            if (c1 == 401 || c1 == 403) return@withContext CheckinResult(KEY, "fail", STALE, authFailed = true)
            if (d1 == null) return@withContext CheckinResult(KEY, "fail", "读取签到状态失败：HTTP $c1 响应不是 JSON")
            val code1 = d1.optString("code").trim()
            if (code1 == "100002" || code1 == "020002" || code1 == "UNAUTHENTICATED") {
                return@withContext CheckinResult(KEY, "fail", STALE, authFailed = true)
            }
            if (d1.optBoolean("success", false).not() && code1.isNotBlank()) {
                return@withContext CheckinResult(
                    KEY, "fail", "读取签到状态失败：$code1 " + d1.optString("message").take(80),
                )
            }
            val info = dailyOf(d1)
            val status = info?.optString("status").orEmpty().trim()
            val remain = d1.optJSONObject("data")?.opt("daily")
            if (status == "claimed") {
                val amount = info?.optDouble("amount", 0.0) ?: 0.0
                return@withContext CheckinResult(
                    KEY, "already",
                    "今日已签到" + if (amount > 0) "（每日 ${fmt(amount)} 积分）" else "" +
                        if (remain != null) " · 当前剩余 $remain" else "",
                )
            }
            if (status != "false") {
                return@withContext CheckinResult(KEY, "fail", "签到状态不可用（${status.ifBlank { "未知" }}）")
            }

            val bizDate = info?.optString("businessDate").orEmpty().ifBlank { today }
            val (c2, d2) = call(
                "POST", CHECKIN_PATH, tok,
                JSONObject().put("businessDate", bizDate).toString(),
            )
            if (c2 == 401 || c2 == 403) return@withContext CheckinResult(KEY, "fail", STALE, authFailed = true)
            if (d2 == null) return@withContext CheckinResult(KEY, "fail", "签到接口返回非 JSON（HTTP $c2）")
            val code2 = d2.optString("code").trim()
            if (code2 == "FREE_REWARD_VERIFICATION_REQUIRED" ||
                d2.optString("verificationId").isNotBlank() || d2.optString("captchaId").isNotBlank()
            ) {
                return@withContext CheckinResult(
                    KEY, "fail",
                    "上游要求人机验证：请在 Loomy 客户端或官网手动签到一次（每日 ${info?.opt("amount") ?: "?"} 积分）",
                )
            }
            if (!d2.optBoolean("success", false)) {
                val msg = d2.optString("error").ifBlank { d2.optString("message") }.ifBlank { "HTTP $c2" }
                return@withContext CheckinResult(KEY, "fail", "签到失败：${msg.take(100)}")
            }
            val after = dailyOf(d2)
            val aStatus = after?.optString("status").orEmpty().trim()
            val aDate = after?.optString("businessDate").orEmpty().trim()
            if (aStatus != "claimed" || (aDate.isNotBlank() && aDate != bizDate)) {
                // 提交成功但状态没变 → 回读一次再判，仍不对就按未确认上报
                val (c3, d3) = call("GET", SUMMARY_PATH, tok, null)
                if (c3 == 200) {
                    val re = dailyOf(d3)
                    if (re?.optString("status").orEmpty().trim() == "claimed") {
                        val amount = re?.optDouble("amount", 0.0) ?: 0.0
                        return@withContext CheckinResult(
                            KEY, "success",
                            "已签到" + if (amount > 0) " +${fmt(amount)} 积分" else "",
                            points = if (amount > 0) fmt(amount) else "",
                        )
                    }
                }
                return@withContext CheckinResult(
                    KEY, "fail",
                    "签到未确认（状态 ${aStatus.ifBlank { "未知" }}，业务日 ${aDate.ifBlank { "未知" }}）",
                )
            }
            val amount = after?.optDouble("amount", 0.0) ?: 0.0
            CheckinResult(
                KEY, "success",
                "已签到 +${fmt(amount)} 积分（$aDate）",
                points = if (amount > 0) fmt(amount) else "",
            )
        } catch (e: Exception) {
            CheckinResult(KEY, "fail", "网络错误：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 只读探测：登录态是否可用 + 今日是否已签 + 每日赠送额度。 */
    suspend fun probe(token: String): JSONObject = withContext(Dispatchers.IO) {
        val out = JSONObject().put("key", KEY)
        val tok = token.trim().removePrefix("Bearer ").trim()
        if (tok.isBlank()) return@withContext out.put("ok", false).put("message", "未填写 token")
        if (!hasSession(tok)) return@withContext out.put("ok", false).put("message", "token 形态不对，请重新登录")
        try {
            val (code, doc) = call("GET", SUMMARY_PATH, tok, null)
            if (code == 401 || code == 403 || doc == null) {
                return@withContext out.put("ok", false).put("message", "读取失败（HTTP $code）：token 可能已失效")
            }
            val info = dailyOf(doc)
            val st = info?.optString("status").orEmpty().trim()
            out.put("ok", true)
            out.put("checked_in", st == "claimed")
            out.put("claimable", st == "false")
            out.put("message", buildString {
                append(if (st == "claimed") "今日已签" else "今日未签")
                val amount = info?.optDouble("amount", 0.0) ?: 0.0
                if (amount > 0) append(" · 每日 ").append(fmt(amount)).append(" 积分")
            })
        } catch (e: Exception) {
            out.put("ok", false).put("message", "网络错误：${e.message}")
        }
        out
    }
}
