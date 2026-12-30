package com.signhub.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * WPS 灵犀每日签到 —— 纯 OkHttp + 整串登录 Cookie。
 *
 * ## 协议
 *
 * 来源：L0NE-6 `wpslingxi_daily.py` v1.2.0（MIT），与 `backend/signbot/wpslingxi.py`
 * 同源；站点对照见 `docs/SITE-MATRIX.md` §4.3。
 *
 * ```
 * 主 https://lingxi.wps.cn，备 https://lingxi.kdocs.cn（主站网络失败时换备用）
 *   GET  /api/public/v1/tasks                      data.tasks[]，签到项 task_key=daily_check_in
 *   POST /api/public/v1/tasks/daily_check_in/claim body {}，result=ok 才算受理
 *   GET  /api/public/v1/credits/balance            data.total_balance / balance
 *   POST /api/public/v1/privileges/monthly/status  体验版每月 800 智点（只查、不阻断签到）
 *   POST /api/public/v1/privileges/monthly/auto_claim   仅 status=auto_claim 时自动领
 * ```
 *
 * 请求头按网页端口径：`Accept/Content-Type: application/json` + 桌面 Chrome UA；
 * 鉴权只靠 Cookie，没有签名。
 *
 * ## 判据
 *
 * 任务状态 `claimed/completed/complete/done` = 今天已签；`result != "ok"` 或
 * `result == "UserUnauthorized"` 分别按失败 / 登录态失效处理。
 * 每月权益是**附加信息**：查不到、没资格（非体验版 403 PermissionDenied）、
 * 需要手动过极验滑块，都只写进备注，不影响签到结论。
 */
object WpsLingxiCheckin {
    private const val KEY = "wpslingxi"
    private val JSON = "application/json; charset=utf-8".toMediaType()

    private const val PRIMARY = "https://lingxi.wps.cn"
    private const val FALLBACK = "https://lingxi.kdocs.cn"

    private const val P_TASKS = "/api/public/v1/tasks"
    private const val P_BALANCE = "/api/public/v1/credits/balance"
    private const val P_MONTHLY_STATUS = "/api/public/v1/privileges/monthly/status"
    private const val P_MONTHLY_AUTO = "/api/public/v1/privileges/monthly/auto_claim"
    private const val CHECKIN_KEY = "daily_check_in"

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val STALE = "登录态已失效：请重新登录 lingxi.wps.cn"
    private val CLAIMED = setOf("claimed", "completed", "complete", "done")

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    /** 登录态判据：Cookie 里有 `wps_sid`（灵犀与 WPS 共用会话票据）。 */
    fun hasSession(cookie: String): Boolean =
        cookie.contains("wps_sid=") &&
            cookie.substringAfter("wps_sid=").substringBefore(";").isNotBlank()

    private data class Resp(val code: Int, val doc: JSONObject?)

    private fun call(base: String, method: String, path: String, cookie: String, body: String?): Resp {
        val b = Request.Builder().url(base + path)
            .addHeader("Cookie", cookie)
            .addHeader("Accept", "application/json")
            .addHeader("User-Agent", UA)
            .addHeader("Referer", "$base/")
        if (body == null) {
            b.get()
        } else {
            b.addHeader("Content-Type", "application/json")
            b.method(method, body.toRequestBody(JSON))
        }
        client.newCall(b.build()).execute().use { r ->
            val text = r.body?.string() ?: ""
            val doc = try {
                JSONObject(text)
            } catch (e: Exception) {
                null
            }
            return Resp(r.code, doc)
        }
    }

    private fun data(doc: JSONObject?): JSONObject? =
        doc?.optJSONObject("data") ?: doc

    private fun isAuthError(r: Resp): Boolean =
        r.code == 401 || r.code == 403 || r.doc?.optString("result") == "UserUnauthorized"

    private fun msg(r: Resp): String =
        r.doc?.optString("hint", "").orEmpty().ifBlank {
            r.doc?.optString("message", "").orEmpty().ifBlank {
                r.doc?.optString("msg", "").orEmpty().ifBlank { "HTTP ${r.code}" }
            }
        }

    private fun dailyTask(doc: JSONObject?): JSONObject? {
        val tasks = data(doc)?.optJSONArray("tasks") ?: return null
        for (i in 0 until tasks.length()) {
            val t = tasks.optJSONObject(i) ?: continue
            if (t.optString("task_key") == CHECKIN_KEY) return t
        }
        return null
    }

    private fun claimed(task: JSONObject?): Boolean =
        CLAIMED.contains(task?.optString("status").orEmpty().lowercase())

    private fun balanceText(doc: JSONObject?): String {
        val d = data(doc) ?: return ""
        for (k in listOf("total_balance", "balance")) {
            val v = d.opt(k) ?: continue
            return "智点余额 $v"
        }
        return ""
    }

    /**
     * 每月体验版 800 智点。只做「查 + 能自动领就自动领」，需要滑块的记备注。
     * 返回一句备注（可为空），永不影响签到结论。
     */
    private fun monthlyNote(base: String, cookie: String): String {
        val st = call(base, "POST", P_MONTHLY_STATUS, cookie, "{}")
        if (isAuthError(st)) return ""
        val d = data(st.doc) ?: return ""
        val status = d.optString("status").orEmpty().lowercase()
        val reward = d.optDouble("reward_amount", 0.0)
        when (status) {
            "auto_claim" -> {
                val r = call(base, "POST", P_MONTHLY_AUTO, cookie, "{}")
                val granted = data(r.doc)?.optDouble("granted_amount", 0.0) ?: 0.0
                return if (granted > 0) {
                    "每月权益 +${trimNum(granted)}"
                } else {
                    "每月权益自动领取未到账（${msg(r)}）"
                }
            }
            "manual_claim" -> return "每月权益 ${trimNum(reward)} 智点需手动领（要过极验滑块）"
            else -> return ""
        }
    }

    private fun trimNum(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()

    suspend fun run(cookie: String): CheckinResult = withContext(Dispatchers.IO) {
        val ck = cookie.trim()
        if (ck.isBlank()) {
            return@withContext CheckinResult(
                KEY, "fail",
                "缺少凭据：请点「登录灵犀」，站内登录一次即可自动采集 Cookie",
            )
        }
        if (!hasSession(ck)) {
            return@withContext CheckinResult(
                KEY, "fail",
                "Cookie 里没有 wps_sid：这是游客态，请重新登录一次",
                authFailed = true,
            )
        }
        try {
            // 主站连不上才换备用域名，语义等价
            var base = PRIMARY
            var tasks = call(base, "GET", P_TASKS, ck, null)
            if (tasks.code >= 500 || tasks.doc == null) {
                base = FALLBACK
                tasks = call(base, "GET", P_TASKS, ck, null)
            }
            if (isAuthError(tasks)) {
                return@withContext CheckinResult(KEY, "fail", STALE, authFailed = true)
            }
            val task = dailyTask(tasks.doc)
                ?: return@withContext CheckinResult(KEY, "fail", "任务中心里没有 daily_check_in，可能活动已下线")

            if (claimed(task)) {
                val bal = balanceText(call(base, "GET", P_BALANCE, ck, null).doc)
                return@withContext CheckinResult(
                    KEY, "already",
                    "今日已签到" + if (bal.isNotBlank()) "（$bal）" else "",
                )
            }

            val claim = call(base, "POST", "$P_TASKS/$CHECKIN_KEY/claim", ck, "{}")
            if (isAuthError(claim)) {
                return@withContext CheckinResult(KEY, "fail", STALE, authFailed = true)
            }
            val result = claim.doc?.optString("result").orEmpty()
            if (claim.code !in 200..299 || (result.isNotBlank() && result != "ok")) {
                return@withContext CheckinResult(KEY, "fail", "领取失败：${msg(claim)}")
            }

            // 回读确认：任务状态变成 claimed 才算真签上
            val after = call(base, "GET", P_TASKS, ck, null)
            val afterTask = dailyTask(after.doc)
            if (!claimed(afterTask)) {
                return@withContext CheckinResult(
                    KEY, "fail",
                    "领取后任务状态仍是 ${afterTask?.optString("status").orEmpty().ifBlank { "未知" }}",
                )
            }
            val bal = balanceText(call(base, "GET", P_BALANCE, ck, null).doc)
            val note = runCatching { monthlyNote(base, ck) }.getOrDefault("")
            CheckinResult(
                KEY, "success",
                buildString {
                    append("已领取灵犀每日签到")
                    if (bal.isNotBlank()) append("（").append(bal).append("）")
                    if (note.isNotBlank()) append(" · ").append(note)
                },
            )
        } catch (e: Exception) {
            CheckinResult(KEY, "fail", "网络错误：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 只读探测：登录态、今日是否已签、智点余额。不发 claim。 */
    suspend fun probe(cookie: String): JSONObject = withContext(Dispatchers.IO) {
        val out = JSONObject().put("key", KEY)
        val ck = cookie.trim()
        if (ck.isBlank()) return@withContext out.put("ok", false).put("message", "未填写 Cookie")
        if (!hasSession(ck)) {
            return@withContext out.put("ok", false).put("message", "游客态 Cookie（缺 wps_sid），请重新登录")
        }
        try {
            val tasks = call(PRIMARY, "GET", P_TASKS, ck, null)
            if (isAuthError(tasks)) {
                return@withContext out.put("ok", false).put("message", STALE)
            }
            if (tasks.doc == null) {
                return@withContext out.put("ok", false).put("message", "接口返回非 JSON（HTTP ${tasks.code}）")
            }
            val task = dailyTask(tasks.doc)
            val signed = claimed(task)
            val bal = balanceText(call(PRIMARY, "GET", P_BALANCE, ck, null).doc)
            out.put("ok", true)
            out.put("checked_in", signed)
            out.put("claimable", task != null && !signed)
            out.put("message", buildString {
                append(if (signed) "今日已签" else "今日未签")
                if (bal.isNotBlank()) append(" · ").append(bal)
            })
        } catch (e: Exception) {
            out.put("ok", false).put("message", "网络错误：${e.message}")
        }
        out
    }
}
