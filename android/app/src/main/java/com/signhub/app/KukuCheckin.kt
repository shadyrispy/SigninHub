package com.signhub.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 库库 AI（百度文库 · 库库 / GenFlowPro）每日签到 —— 纯 OkHttp，凭据是整串网页 Cookie。
 *
 * ## 协议
 *
 * 来源：L0NE-6 `kuku_daily.py` v1.4.1（MIT）。现行签到是 `act/v2/<活动号>` 那条：
 *
 * ```
 * 1. Cookie 里取 BDUSS（必需）+ PTOKEN（换发用）
 * 2. POST https://passport.baidu.com/v3/login/api/auth   ← 换发 genflowpro 作用域的 STOKEN
 *    body: appid=1 & bduss=<BDUSS> & ptoken=<PTOKEN> & return_type=1 & tpl=genflowpro
 *          & tpl_list=genflowpro|netdisk & sig=<md5(signed)>
 *    md5 的原文里要带 sign_key（复刻官方 genflowengine.dll 的算法，不需要 DLL）
 * 3. GET  {base}/api/genflowpro/common/userreport?...       ← 取 uk（活动要求的数字用户 ID）
 * 4. POST {base}/act/v2/<act>/homepage?uid=&tid=&...  body{} ← 读 data.signed_today
 * 5. POST {base}/act/v2/<act>/signin?uid=&tid=&...    body{} ← 签到
 * 6. 隔 900ms 再 POST homepage，data.signed_today 为布尔 true 才算成功（10152 不作数）
 * ```
 *
 * 为什么必须换发：网页登录拿到的 STOKEN 是「通行证级」，业务接口会判未登录（`errno=-6`）；
 * 活动接口要求按产品（`genflowpro`）签发的会话令牌。Cookie 里已有 `STOKEN` 时直接用它，
 * 省掉一次换发。
 *
 * ## 判据
 *
 * 只认签到后 homepage 的 `signed_today === true`。`errno` 非 0 一律是失败；
 * `8001` / `8002` 是风控（请求太密或环境异常），文案直接提示「稍后再试」。
 */
object KukuCheckin {
    private const val KEY = "kuku"

    private const val BASE = "https://kuku.baidu.com"
    private const val PASSPORT = "https://passport.baidu.com/v3/login/api/auth"

    private const val WEB_QUERY = "clienttype=400&app_id=123971023&web=1&channel=chunlei&version=1.4.4"
    private const val CLIENT_QUERY = "app_id=123971023&clienttype=401&version=1.7.3.107&channel=chunlei"

    private const val ACT_ID = "kukuai30"
    private const val SIGNIN_TID = "291651792210"

    private const val ACT_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) KuKuGenFlow/1.6.32 Chrome/146.0.7680.216 Electron/41.10.1 Safari/537.36"
    private const val ENGINE_UA = "genflow;1.6.5;PC;PC-Windows;10.0.26200;GenFlowPro"
    private const val SIGN_KEY = "34868b316de55815273b2616954b0286"

    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val FORM = "application/x-www-form-urlencoded;charset=UTF-8".toMediaType()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }

    /** 登录态判据：Cookie 里必须有 BDUSS（结构判断，不联网）。 */
    fun hasSession(cookie: String): Boolean = cookieParts(cookie).first.isNotBlank()

    /** 拆 Cookie：返回 (bduss, ptoken, 其余键值对)；`gfprotpl` 是签到头自己拼的，剔掉。 */
    private fun cookieParts(raw: String): Triple<String, String, List<Pair<String, String>>> {
        var bduss = ""
        var ptoken = ""
        var stoken = ""
        val extras = mutableListOf<Pair<String, String>>()
        raw.split(';').forEach { piece ->
            val kv = piece.trim()
            if (kv.isEmpty() || !kv.contains('=')) return@forEach
            val name = kv.substringBefore('=').trim()
            val value = kv.substringAfter('=').trim().trim('"')
            when (name.lowercase()) {
                "bduss" -> bduss = value
                "ptoken" -> ptoken = value
                "stoken" -> stoken = value
                "gfprotpl" -> Unit
                else -> extras.add(name to value)
            }
        }
        if (stoken.isNotBlank()) extras.add("STOKEN" to stoken)
        return Triple(bduss, ptoken, extras)
    }

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun exchangeStoken(bduss: String, ptoken: String): String {
        val signed = "appid=1&bduss=$bduss&ptoken=$ptoken&return_type=1&tpl=genflowpro" +
            "&tpl_list=genflowpro|netdisk&sign_key=$SIGN_KEY"
        val body = "appid=1&bduss=$bduss&ptoken=$ptoken&return_type=1&tpl=genflowpro" +
            "&tpl_list=genflowpro|netdisk&sig=" + md5(signed)
        val req = Request.Builder().url(PASSPORT).post(body.toRequestBody(FORM))
            .addHeader("User-Agent", ENGINE_UA)
            .addHeader("Referer", "$BASE/genflowpro")
            .addHeader("Origin", BASE)
            .addHeader("Accept-Language", "zh-CN,zh;q=0.9")
            .build()
        client.newCall(req).execute().use { r ->
            val text = r.body?.string() ?: ""
            if (r.code != 200) throw IllegalStateException("换发会话令牌失败：HTTP ${r.code} ${text.take(120)}")
            val doc = try { JSONObject(text.trim()) } catch (e: Exception) {
                throw IllegalStateException("换发会话令牌失败：响应不是 JSON ${text.take(120)}")
            }
            val st = doc.optJSONObject("stoken_list")?.optString("genflowpro").orEmpty().trim()
            if (st.isBlank()) {
                val errno = doc.opt("errno") ?: doc.opt("error_code") ?: ""
                throw IllegalStateException("换发会话令牌失败：errno=$errno ${doc.optString("errmsg").take(80)}")
            }
            return st
        }
    }

    private fun cookieHeader(bduss: String, stoken: String, extras: List<Pair<String, String>>, ptoken: String): String {
        val sb = StringBuilder("BDUSS=").append(bduss)
        if (stoken.isNotBlank()) sb.append("; STOKEN=").append(stoken)
        if (ptoken.isNotBlank()) sb.append("; PTOKEN=").append(ptoken)
        extras.forEach { (k, v) ->
            val low = k.lowercase()
            if (low != "stoken" && low != "bduss" && low != "ptoken") sb.append("; ").append(k).append('=').append(v)
        }
        sb.append("; gfprotpl=genflowpro")
        return sb.toString()
    }

    private fun actHeaders(cookie: String): Map<String, String> = mapOf(
        "Cookie" to cookie,
        "User-Agent" to ACT_USER_AGENT,
        "Referer" to "$BASE/genflowpro",
        "Origin" to BASE,
        "Accept-Language" to "zh-CN,zh;q=0.9",
        "Accept" to "application/json",
        "Content-Type" to "application/json",
    )

    private fun call(method: String, url: String, h: Map<String, String>, body: String? = null): Pair<Int, JSONObject?> {
        val b = Request.Builder().url(url)
        if (method == "POST") b.post((body ?: "{}").toRequestBody(JSON)) else b.get()
        h.forEach { (k, v) -> b.addHeader(k, v) }
        client.newCall(b.build()).execute().use { r ->
            val t = r.body?.string() ?: ""
            val doc = try { JSONObject(t.trim()) } catch (e: Exception) { null }
            return Pair(r.code, doc)
        }
    }

    private fun panel(doc: JSONObject?): Pair<JSONObject?, String> {
        if (doc == null) return Pair(null, "签到面板返回非 JSON")
        val errno = doc.optInt("errno", 0)
        if (errno != 0) {
            val msg = doc.optString("show_msg").ifBlank { doc.optString("errmsg") }
            return Pair(null, "签到面板不可读：errno=$errno" + if (msg.isNotBlank()) " $msg" else "")
        }
        return Pair(doc.optJSONObject("data"), "")
    }

    private fun summary(data: JSONObject?): String {
        if (data == null) return ""
        val days = data.optInt("continuous_days", 0)
        val nextDays = data.optInt("next_reward_days", 0)
        val nextAward = data.optString("next_reward_award").trim()
        return buildString {
            if (days > 0) append("连续 $days 天")
            if (nextDays > 0 && nextAward.isNotBlank()) {
                if (isNotEmpty()) append("，")
                append("再签 $nextDays 天可得 $nextAward")
            }
        }
    }

    suspend fun run(cookie: String): CheckinResult = withContext(Dispatchers.IO) {
        val (bduss, ptoken, extras) = cookieParts(cookie)
        if (bduss.isBlank()) {
            return@withContext CheckinResult(
                KEY, "fail", "缺少凭据：请点「登录库库 AI」，在站内登录一次即可自动采集 Cookie（要有 BDUSS）",
            )
        }
        try {
            // Cookie 自带 STOKEN 时直接复用（避免每轮都打 passport）
            val cached = extras.firstOrNull { it.first.equals("STOKEN", true) }?.second.orEmpty()
            val stoken = when {
                cached.isNotBlank() -> cached
                ptoken.isNotBlank() -> exchangeStoken(bduss, ptoken)
                else -> return@withContext CheckinResult(
                    KEY, "fail", "Cookie 里既没有 STOKEN 也没有 PTOKEN：请重新粘贴完整 Cookie",
                )
            }
            val h = actHeaders(cookieHeader(bduss, stoken, extras, ptoken))

            val (c0, d0) = call("GET", "$BASE/api/genflowpro/common/userreport?$WEB_QUERY", h)
            if (c0 == 401 || c0 == 403) {
                return@withContext CheckinResult(KEY, "fail", "登录态已失效：请重新登录库库 AI", authFailed = true)
            }
            val id = panel(d0)
            val idData = id.first
                ?: return@withContext CheckinResult(KEY, "fail", "会话身份读取失败：${id.second}")
            val uk = idData.optString("uk").trim()
            if (uk.isBlank()) {
                return@withContext CheckinResult(KEY, "fail", "会话身份响应缺少 uk：Cookie 可能不完整")
            }

            val q = "uid=$uk&tid=$SIGNIN_TID&$CLIENT_QUERY"
            val (c1, d1) = call("POST", "$BASE/act/v2/$ACT_ID/homepage?$q", h)
            if (c1 != 200) return@withContext CheckinResult(KEY, "fail", "签到面板读取失败：HTTP $c1")
            val panel1 = panel(d1)
            val before = panel1.first
                ?: return@withContext CheckinResult(KEY, "fail", panel1.second)
            if (before.optBoolean("signed_today", false)) {
                val s = summary(before)
                return@withContext CheckinResult(
                    KEY, "already", "今日已签到" + if (s.isNotBlank()) "（$s）" else "",
                    streakDays = before.optInt("continuous_days", -1),
                )
            }

            val (c2, d2) = call("POST", "$BASE/act/v2/$ACT_ID/signin?$q", h)
            val actErrno = d2?.optInt("errno", 0) ?: -1
            val actMsg = d2?.optString("show_msg").orEmpty()
                .ifBlank { d2?.optString("errmsg").orEmpty() }
            Thread.sleep(900)

            val (c3, d3) = call("POST", "$BASE/act/v2/$ACT_ID/homepage?$q", h)
            if (c3 != 200) return@withContext CheckinResult(KEY, "fail", "签到后状态回读失败：HTTP $c3")
            val after = panel(d3).first
                ?: return@withContext CheckinResult(KEY, "fail", "签到后状态回读失败：面板不可读")
            if (!after.optBoolean("signed_today", false)) {
                val reason = when {
                    actErrno == -1 -> "签到动作无响应（HTTP $c2）"
                    actErrno in listOf(8001, 8002) ->
                        "上游风控（errno=$actErrno）：请求太密或环境异常，稍后再试"
                    else -> "errno=$actErrno" + if (actMsg.isNotBlank()) "：${actMsg.take(80)}" else ""
                }
                return@withContext CheckinResult(KEY, "fail", reason)
            }
            val s = summary(after)
            CheckinResult(
                KEY, "success",
                "签到成功" + if (s.isNotBlank()) "（$s）" else "",
                streakDays = after.optInt("continuous_days", -1),
            )
        } catch (e: Exception) {
            CheckinResult(KEY, "fail", "网络错误：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 只读探测：换发能否成功 + 今日是否已签 + 连续天数。 */
    suspend fun probe(cookie: String): JSONObject = withContext(Dispatchers.IO) {
        val out = JSONObject().put("key", KEY)
        val (bduss, ptoken, extras) = cookieParts(cookie)
        if (bduss.isBlank()) return@withContext out.put("ok", false).put("message", "Cookie 里没有 BDUSS")
        try {
            val cached = extras.firstOrNull { it.first.equals("STOKEN", true) }?.second.orEmpty()
            val stoken = when {
                cached.isNotBlank() -> cached
                ptoken.isNotBlank() -> exchangeStoken(bduss, ptoken)
                else -> return@withContext out.put("ok", false).put("message", "缺少 PTOKEN / STOKEN")
            }
            val h = actHeaders(cookieHeader(bduss, stoken, extras, ptoken))
            val (c0, d0) = call("GET", "$BASE/api/genflowpro/common/userreport?$WEB_QUERY", h)
            val uk = panel(d0).first?.optString("uk").orEmpty().trim()
            if (uk.isBlank()) {
                return@withContext out.put("ok", false).put("message", "读不到 uk（HTTP $c0）：Cookie 可能不完整")
            }
            val (_, d1) = call("POST", "$BASE/act/v2/$ACT_ID/homepage?uid=$uk&tid=$SIGNIN_TID&$CLIENT_QUERY", h)
            val data = panel(d1).first
            val signed = data?.optBoolean("signed_today", false) ?: false
            out.put("ok", true)
            out.put("checked_in", signed)
            out.put("claimable", !signed)
            out.put("message", buildString {
                append(if (signed) "今日已签" else "今日未签")
                val s = summary(data)
                if (s.isNotBlank()) append(" · ").append(s)
            })
        } catch (e: Exception) {
            out.put("ok", false).put("message", e.message ?: "网络错误")
        }
        out
    }
}
