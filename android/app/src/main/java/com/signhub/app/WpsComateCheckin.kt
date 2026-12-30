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
 * WPS Comate 每日签到 —— 纯 OkHttp + 整串登录 Cookie（不需要 WebView 点击）。
 *
 * ## 协议
 *
 * 来源：L0NE-6 `wpscomate_daily.py` v1.0.0（MIT），与 `backend/signbot/wpscomate.py`
 * 是同一份协议的两个实现，改一处必须同步另一处；站点对照见 `docs/SITE-MATRIX.md` §4.2。
 *
 * ```
 * activity 606 / mission 1009（Comate 每日签到领 100 智点）
 * GET  .../activities/606/missions/1009          查任务
 * POST .../activities/606/missions/1009/awards   领奖，body {}
 * GET  /api/coserve/v1/billing/v3/compose/credits/entity/quota   回读智点
 * ```
 *
 * `X-Proxy-Domain: http://plus.wps.cn` 与 `source/x-app-id: comate` 是 ops 网关的
 * 来源判据，缺了会被当成非 Comate 请求，**不要删**。
 *
 * ## 判据
 *
 * 任务状态 `finished` = 可领，`received` = 今日已领。领奖接口返回 200 只代表
 * 请求被接受，**必须回读一次仍然 `received`** 才算签上；否则按失败上报。
 *
 * 未登录时上游回 302/401 或登录页 HTML，一律翻译成「登录态已失效」并置
 * `authFailed = true`（按结构判，不靠中文匹配）。
 */
object WpsComateCheckin {
    private const val KEY = "wpscomate"
    private val JSON = "application/json; charset=utf-8".toMediaType()

    private const val HOST = "https://comate.wps.cn"
    private const val ACTIVITY_ID = 606
    private const val MISSION_ID = 1009

    private const val MISSION_PATH =
        "/api/coserve/v1/proxy/ops/activity/api/v1/activities/$ACTIVITY_ID/missions/$MISSION_ID"
    private const val QUOTA_PATH = "/api/coserve/v1/billing/v3/compose/credits/entity/quota"

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/150.0.0.0 Safari/537.36"

    private const val STALE = "登录态已失效：请重新登录 comate.wps.cn"

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /** 登录态判据：只认 `wps_sid`（Comate 的会话票据），游客态没有它。 */
    fun hasSession(cookie: String): Boolean =
        cookie.contains("wps_sid=") && cookie.substringAfter("wps_sid=").substringBefore(";").isNotBlank()

    private fun headers(cookie: String, api: Boolean): Map<String, String> = buildMap {
        put("Cookie", cookie)
        put("Accept", "*/*")
        put("User-Agent", UA)
        put("Origin", HOST)
        put("Referer", "$HOST/web")
        if (api) {
            put("Content-Type", "application/json")
            put("X-Proxy-Domain", "http://plus.wps.cn")
            put("source", "comate")
            put("x-app-id", "comate")
        }
    }

    private fun get(path: String, cookie: String, api: Boolean = true): Pair<Int, String> {
        val b = Request.Builder().url(HOST + path).get()
        headers(cookie, api).forEach { (k, v) -> b.addHeader(k, v) }
        client.newCall(b.build()).execute().use { r -> return Pair(r.code, r.body?.string() ?: "") }
    }

    private fun post(path: String, cookie: String, body: String): Pair<Int, String> {
        val b = Request.Builder().url(HOST + path).post(body.toRequestBody(JSON))
        headers(cookie, true).forEach { (k, v) -> b.addHeader(k, v) }
        client.newCall(b.build()).execute().use { r -> return Pair(r.code, r.body?.string() ?: "") }
    }

    /** 网关卡 / 登录页 HTML 都当登录态问题；非 JSON 的 200 也按失效处理。 */
    private fun parse(code: Int, text: String): Triple<JSONObject?, String, Boolean> {
        val t = text.trim()
        if (code == 301 || code == 302 || code == 401 || code == 403 || t.startsWith("<")) {
            return Triple(null, STALE, true)
        }
        val doc = try {
            JSONObject(t)
        } catch (e: Exception) {
            return Triple(null, "HTTP $code：响应非 JSON（${t.take(120)}）", code == 200)
        }
        val c = doc.opt("code")
        if (c != null && c !is JSONObject && c.toString() != "0" && c.toString() != "null") {
            val msg = doc.optString("msg", doc.optString("message", ""))
            return Triple(null, "签到接口报错：code=$c ${msg.take(80)}".trim(), false)
        }
        return Triple(doc, "", false)
    }

    /** 任务对象可能在顶层，也可能在 `data` 里；两边都认。 */
    private fun missionOf(doc: JSONObject): JSONObject? {
        if (doc.has("status")) return doc
        return doc.optJSONObject("data")?.takeIf { it.has("status") }
    }

    /** 智点余额：`data.list[0].precision.remain`，读不到返回空串。 */
    private fun quotaText(doc: JSONObject?): String {
        val q = doc?.optJSONObject("data")?.optJSONArray("list")?.optJSONObject(0) ?: return ""
        val prec = q.optJSONObject("precision") ?: return ""
        val remain = prec.opt("remain") ?: return ""
        return "智点余额 $remain"
    }

    suspend fun run(cookie: String): CheckinResult = withContext(Dispatchers.IO) {
        if (cookie.isBlank()) {
            return@withContext CheckinResult(
                KEY, "fail",
                "缺少凭据：请点「登录 Comate」，在站内登录一次即可自动采集 Cookie",
            )
        }
        if (!hasSession(cookie)) {
            return@withContext CheckinResult(
                KEY, "fail",
                "Cookie 里没有 wps_sid：这是游客态，请重新登录一次",
                authFailed = true,
            )
        }
        try {
            val (c1, t1) = get(MISSION_PATH, cookie)
            val (d1, e1, a1) = parse(c1, t1)
            if (d1 == null) return@withContext CheckinResult(KEY, "fail", e1, authFailed = a1)
            val mission = missionOf(d1)
                ?: return@withContext CheckinResult(KEY, "fail", "查询任务失败：响应缺少 status")

            val status = mission.optString("status").lowercase()
            if (status == "received") {
                val (cq, tq) = get(QUOTA_PATH, cookie, api = false)
                val q = quotaText(parse(cq, tq).first)
                return@withContext CheckinResult(
                    KEY, "already",
                    "今日已领取 Comate 签到智点" + if (q.isNotBlank()) "（$q）" else "",
                )
            }
            if (status != "finished") {
                return@withContext CheckinResult(
                    KEY, "fail", "签到未完成：任务状态 ${status.ifBlank { "未知" }}",
                )
            }

            val (c2, t2) = post("$MISSION_PATH/awards", cookie, "{}")
            val (d2, e2, a2) = parse(c2, t2)
            if (d2 == null) return@withContext CheckinResult(KEY, "fail", e2, authFailed = a2)

            // 领奖 200 不算数：回读确认已经变成 received
            val (c3, t3) = get(MISSION_PATH, cookie)
            val (d3, e3, a3) = parse(c3, t3)
            if (d3 == null) {
                return@withContext CheckinResult(KEY, "fail", "领取后回读失败：$e3", authFailed = a3)
            }
            val after = missionOf(d3)?.optString("status").orEmpty().lowercase()
            val (cq, tq) = get(QUOTA_PATH, cookie, api = false)
            val q = quotaText(parse(cq, tq).first)
            if (after == "received") {
                return@withContext CheckinResult(
                    KEY, "success",
                    "已领取 Comate 每日签到智点" + if (q.isNotBlank()) "（$q）" else "",
                )
            }
            CheckinResult(
                KEY, "fail",
                "领取后状态未变成 received（${after.ifBlank { "未知" }}）",
            )
        } catch (e: Exception) {
            CheckinResult(KEY, "fail", "网络错误：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 只读探测：登录态是否可用 + 今日是否已领 + 智点余额。 */
    suspend fun probe(cookie: String): JSONObject = withContext(Dispatchers.IO) {
        val out = JSONObject().put("key", KEY)
        if (cookie.isBlank()) return@withContext out.put("ok", false).put("message", "未填写 Cookie")
        if (!hasSession(cookie)) {
            return@withContext out.put("ok", false).put("message", "游客态 Cookie（缺 wps_sid），请重新登录")
        }
        try {
            val (code, text) = get(MISSION_PATH, cookie)
            val (doc, err, _) = parse(code, text)
            if (doc == null) return@withContext out.put("ok", false).put("message", err)
            val status = missionOf(doc)?.optString("status").orEmpty().lowercase()
            val (cq, tq) = get(QUOTA_PATH, cookie, api = false)
            val q = quotaText(parse(cq, tq).first)
            out.put("ok", true)
            out.put("checked_in", status == "received")
            out.put("claimable", status == "finished")
            out.put("message", buildString {
                append(if (status == "received") "今日已领" else "今日未领")
                if (q.isNotBlank()) append(" · ").append(q)
            })
        } catch (e: Exception) {
            out.put("ok", false).put("message", "网络错误：${e.message}")
        }
        out
    }
}
