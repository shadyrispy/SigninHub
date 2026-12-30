package com.signhub.app

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 墨宝 MoBook 每日签到 —— 纯 OkHttp，凭据是一个 JWT（同时当 `authorization` 与 `session_id`）。
 *
 * ## 协议
 *
 * 来源：L0NE-6 `mobook_daily.py` v1.1.0（MIT），与 `backend/signbot/mobook.py` 同源；
 * 站点对照见 `docs/SITE-MATRIX.md` §4.4。
 *
 * ```
 * 网关 https://api-gateway.shuwenda.com，全部 POST，身份走查询串
 *   ?_orgId=&_domainId=&_appId=&_userId=
 *   /activity/getUserCheckinActivity   {userId, appId, _appId}
 *   /activity/dailyCheckin             {userId, activityId}
 *   /point/getUserPointAccount         {accountType:"10", userId}
 * ```
 *
 * 头：`authorization` 与 `session_id` 都填 JWT，另需 `platform: web`、
 * `source_system: dcg-agent-web`、`referer: https://mobook.me/`。
 *
 * ## 判据
 *
 * `data.checkinStat.checkinStatus == 1` 表示今天已签；领取接口的返回值只当回执，
 * **必须重新查一次 `getUserCheckinActivity` 仍为 1** 才算成功。
 * `data.activity.activityId` 是领取时要带的 activityId，缺了就说明本期没有活动。
 */
object MoBookCheckin {
    private const val KEY = "mobook"
    private val JSON = "application/json; charset=utf-8".toMediaType()

    private const val BASE = "https://api-gateway.shuwenda.com"
    private const val P_ACTIVITY = "/activity/getUserCheckinActivity"
    private const val P_CHECKIN = "/activity/dailyCheckin"
    private const val P_POINT = "/point/getUserPointAccount"

    private const val DEFAULT_DOMAIN_ID = "1000"
    private const val DEFAULT_ORG_ID = "1000"

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val STALE = "登录态已失效：请重新登录 mobook.me 后再采集一次"

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /** JWT payload，解不开返回空 JSONObject（不校验签名，只取身份字段）。 */
    fun jwtPayload(token: String): JSONObject {
        val parts = token.trim().split(".")
        if (parts.size < 2) return JSONObject()
        val seg = parts[1] + "=".repeat((4 - parts[1].length % 4) % 4)
        return try {
            val raw = Base64.decode(seg, Base64.URL_SAFE or Base64.NO_WRAP)
            JSONObject(String(raw, Charsets.UTF_8))
        } catch (e: Exception) {
            JSONObject()
        }
    }

    private fun identity(token: String): Map<String, String> {
        val p = jwtPayload(token)
        fun pick(vararg keys: String): String {
            for (k in keys) {
                val v = p.optString(k, "")
                if (v.isNotBlank() && v != "null") return v
            }
            return ""
        }
        return mapOf(
            "userId" to pick("userId", "uid"),
            "appId" to pick("appId"),
            "domainId" to pick("domainId").ifBlank { DEFAULT_DOMAIN_ID },
            "orgId" to pick("orgId").ifBlank { DEFAULT_ORG_ID },
        )
    }

    /** 登录态判据：JWT 里能解出 userId 与 appId，才算真的登录了。 */
    fun hasSession(token: String): Boolean {
        val id = identity(token)
        return id["userId"].orEmpty().isNotBlank() && id["appId"].orEmpty().isNotBlank()
    }

    private fun query(id: Map<String, String>): String = buildString {
        append("_orgId=").append(id["orgId"]).append("&")
        append("_domainId=").append(id["domainId"]).append("&")
        append("_appId=").append(id["appId"]).append("&")
        append("_userId=").append(id["userId"])
    }

    private fun post(path: String, token: String, body: JSONObject): Pair<Int, String> {
        val id = identity(token)
        val req = Request.Builder()
            .url(BASE + path + "?" + query(id))
            .post(body.toString().toRequestBody(JSON))
            .addHeader("authorization", token)
            .addHeader("session_id", token)
            .addHeader("accept", "application/json, text/plain, */*")
            .addHeader("platform", "web")
            .addHeader("source_system", "dcg-agent-web")
            .addHeader("locale", "zh-CN")
            .addHeader("user-agent", UA)
            .addHeader("referer", "https://mobook.me/")
            .build()
        client.newCall(req).execute().use { r -> return Pair(r.code, r.body?.string() ?: "") }
    }

    /**
     * 解一层网关信封：`{code, message, data}`。返回 (data, 错误, authFailed)。
     * 401/403 或非 JSON 一律当登录态问题，别当成网络错误去重试。
     */
    private fun envelope(code: Int, text: String): Triple<JSONObject?, String, Boolean> {
        if (code == 401 || code == 403) return Triple(null, STALE, true)
        if (code >= 400) return Triple(null, "接口返回 HTTP $code", false)
        val doc = try {
            JSONObject(text.trim())
        } catch (e: Exception) {
            return Triple(null, "接口响应不是合法 JSON（HTTP $code）", true)
        }
        val c = doc.opt("code")
        if (c != null && c.toString() != "0" && c.toString() != "null" && c !is JSONObject) {
            val msg = doc.optString("message", doc.optString("msg", ""))
            return Triple(null, "接口返回 code=$c" + if (msg.isNotBlank()) "：$msg" else "", false)
        }
        return Triple(doc.optJSONObject("data") ?: JSONObject(), "", false)
    }

    private fun statusOf(data: JSONObject?): Int =
        data?.optJSONObject("checkinStat")?.optInt("checkinStatus", 0) ?: 0

    private fun pointsText(data: JSONObject?): String {
        val stat = data?.optJSONObject("checkinStat") ?: return ""
        val total = stat.opt("totalPoints") ?: return ""
        return "累计 ${total} 墨滴"
    }

    suspend fun run(token: String): CheckinResult = withContext(Dispatchers.IO) {
        val tk = token.trim()
        if (tk.isBlank()) {
            return@withContext CheckinResult(
                KEY, "fail",
                "缺少凭据：请点「登录墨宝」，站内登录一次即可自动采集 token",
            )
        }
        if (!hasSession(tk)) {
            return@withContext CheckinResult(
                KEY, "fail",
                "这份 token 解不出 userId/appId：要么不是墨宝的 JWT，要么已失效",
                authFailed = true,
            )
        }
        try {
            val id = identity(tk)
            val uid = id["userId"]?.toLongOrNull()
                ?: return@withContext CheckinResult(KEY, "fail", "token 里的 userId 不是数字，无法签到")
            val aid = id["appId"]?.toLongOrNull()
                ?: return@withContext CheckinResult(KEY, "fail", "token 里的 appId 不是数字，无法签到")

            val (c1, t1) = post(
                P_ACTIVITY, tk,
                JSONObject().put("userId", uid).put("appId", aid).put("_appId", aid),
            )
            val (d1, e1, a1) = envelope(c1, t1)
            if (d1 == null) return@withContext CheckinResult(KEY, "fail", e1, authFailed = a1)

            if (statusOf(d1) == 1) {
                val pt = pointsText(d1)
                return@withContext CheckinResult(
                    KEY, "already",
                    "今日已签到" + if (pt.isNotBlank()) "（$pt）" else "",
                )
            }

            val activity = d1.optJSONObject("activity")
            val activityId = activity?.optLong("activityId", -1L) ?: -1L
            if (activityId <= 0) {
                return@withContext CheckinResult(KEY, "fail", "本期没有可参与的签到活动")
            }

            val (c2, t2) = post(
                P_CHECKIN, tk,
                JSONObject().put("userId", uid).put("activityId", activityId),
            )
            val (d2, e2, a2) = envelope(c2, t2)
            if (d2 == null) return@withContext CheckinResult(KEY, "fail", e2, authFailed = a2)

            // 回读确认：领取回执不算，重新查 checkinStatus 仍是 1 才算签上
            val (c3, t3) = post(
                P_ACTIVITY, tk,
                JSONObject().put("userId", uid).put("appId", aid).put("_appId", aid),
            )
            val (d3, e3, a3) = envelope(c3, t3)
            if (d3 == null) {
                return@withContext CheckinResult(KEY, "fail", "领取后回读失败：$e3", authFailed = a3)
            }
            val pt = pointsText(d3)
            if (statusOf(d3) == 1) {
                val days = d3.optJSONObject("checkinStat")?.optInt("checkinDays", -1) ?: -1
                return@withContext CheckinResult(
                    KEY, "success",
                    "已领取今日墨滴" + if (pt.isNotBlank()) "（$pt）" else "",
                    streakDays = days,
                )
            }
            CheckinResult(KEY, "fail", "领取后签到状态没有变成已签，可能本期活动已结束")
        } catch (e: Exception) {
            CheckinResult(KEY, "fail", "网络错误：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 只读探测：token 是否可用、今天签没签、墨滴余额。 */
    suspend fun probe(token: String): JSONObject = withContext(Dispatchers.IO) {
        val out = JSONObject().put("key", KEY)
        val tk = token.trim()
        if (tk.isBlank()) return@withContext out.put("ok", false).put("message", "未填写 token")
        if (!hasSession(tk)) {
            return@withContext out.put("ok", false).put("message", "token 解不出 userId/appId，请重新登录")
        }
        try {
            val id = identity(tk)
            val uid = id["userId"]?.toLongOrNull() ?: 0L
            val aid = id["appId"]?.toLongOrNull() ?: 0L
            val (code, text) = post(
                P_ACTIVITY, tk,
                JSONObject().put("userId", uid).put("appId", aid).put("_appId", aid),
            )
            val (doc, err, _) = envelope(code, text)
            if (doc == null) return@withContext out.put("ok", false).put("message", err)

            var balance = ""
            val (pc, pt) = post(P_POINT, tk, JSONObject().put("accountType", "10").put("userId", uid))
            val (pd, perr, _) = envelope(pc, pt)
            if (pd != null) {
                val amount = pd.opt("pointAmount")
                if (amount != null) balance = "墨滴 $amount"
            } else if (perr.isNotBlank()) {
                balance = ""
            }

            val signed = statusOf(doc) == 1
            out.put("ok", true)
            out.put("checked_in", signed)
            out.put("claimable", !signed && doc.optJSONObject("activity") != null)
            out.put("message", buildString {
                append(if (signed) "今日已签" else "今日未签")
                if (balance.isNotBlank()) append(" · ").append(balance)
            })
        } catch (e: Exception) {
            out.put("ok", false).put("message", "网络错误：${e.message}")
        }
        out
    }
}
