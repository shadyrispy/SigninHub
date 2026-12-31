package com.signhub.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 小浣熊（商汤 Raccoon Work）每日积分 —— 纯 OkHttp，凭据是 Bearer 访问令牌。
 *
 * ## 协议
 *
 * 来源：L0NE-6 `raccoon_daily.py`（MIT）。它把一个「签到」拆成四步，**成功判据是全链路的**：
 *
 * ```
 * 1. GET /api/web/office/v3/setting_info   服务端按天发放每日积分（带 X-Raccoon-Language: zh）
 *    -> data.daily_point_claim {enabled, status: claimed|claimable, points}
 * 2. GET /api/web/auth/v1/user_info        页面访问，延期当日积分（best-effort）
 * 3. GET /api/web/points/v1/balance        余额硬依赖，读 data.available_points
 * 4. GET /api/web/points/v2/bills?paging.limit=60&type=income
 *    只认 biz_type == "daily_grant" 且日期（北京）是今天的流水
 * ```
 *
 * 头：`Authorization: Bearer`、`X-Client-Name: raccoon-work`、
 * `X-Client-Platform: desktop-windows`、`X-Client-Version: v1.1.5`。
 *
 * ## 判据
 *
 * 上游对「某一步 200」根本不敏感，**只有账单里出现今天的 `daily_grant` 才算到账**。
 * 所以先取一次账单做基线，再触发发放，1 秒后复读账单：基线没有、复读有了 = 本次领到；
 * 基线就有 = 今日已签。
 *
 * `daily_point_claim.status == "claimable"` 是 2026-12 新增的「需要过阿里云滑块」的
 * 额外每日积分：官方脚本靠 Playwright 打网页过验证码，**APK 里做不到**（见 AGENTS.md §5），
 * 这里如实报「待领取，请去网页工作台手动过验证码」，不当成失败反复重试。
 *
 * 业务码 `200003` 与 HTTP 401/403 = 登录态失效（`authFailed = true`）。
 */
object RaccoonCheckin {
    private const val KEY = "raccoon"

    private const val HOST = "https://xiaohuanxiong.com"
    private const val AUTH_BASE = "/api/web/auth/v1"
    private const val AUTHORIZE_PATH = "/code/authorize"
    private const val EXCHANGE_PATH = "/login_with_authorization_code"
    private const val OAUTH_APP_NAME = "办公小浣熊客户端"
    private const val CALLBACK_SCHEME = "office-raccoon"
    private const val CALLBACK_HOST = "auth"
    private const val CALLBACK_PATH = "/callback"

    private const val SETTINGS_PATH = "/api/web/office/v3/setting_info"
    private const val USER_INFO_PATH = "/api/web/auth/v1/user_info"
    private const val BALANCE_PATH = "/api/web/points/v1/balance"
    private const val BILLS_PATH = "/api/web/points/v2/bills?paging.limit=60&type=income"

    private const val CLIENT_NAME = "raccoon-work"
    private const val CLIENT_PLATFORM = "desktop-windows"
    private const val CLIENT_VERSION = "v1.1.5"
    private const val DAILY_GRANT = "daily_grant"

    private const val STALE = "登录态已失效：请重新登录小浣熊后再采集一次 token"

    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val BJ = ZoneId.of("Asia/Shanghai")

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /** 站点域名（不带协议）：登录页白名单与文案都用它，避免在别处再抄一遍。 */
    fun hostSuffix(): String = HOST.removePrefix("https://").removePrefix("http://")
        .removePrefix("www.").trimEnd('/')

    /** 登录页首页（站内登录入口 / 页面存储兜底采集）。 */
    fun homeUrl(): String = HOST + "/"

    /**
     * 网页授权登录入口（对齐 L0NE-6 `raccoon_login.py` 的 `build_authorize_url`）。
     *
     * 小浣熊的 `access_token` 不给普通网页 localStorage：官方网页登录后走
     * `/code/authorize` → `office-raccoon://auth/callback?code=...&state=...`，
     * 再由客户端用 code 换 token。WebView 接管这个自定义 scheme 回调即可拿到真令牌。
     */
    fun newState(): String = UUID.randomUUID().toString().replace("-", "")

    fun authorizeUrl(state: String): String =
        HOST + AUTHORIZE_PATH + "?login_source=desktop&appname=" +
            URLEncoder.encode(OAUTH_APP_NAME, "UTF-8") + "&state=" + state

    fun isCallbackUrl(url: String): Boolean = try {
        val u = URI(url)
        CALLBACK_SCHEME.equals(u.scheme, true) &&
            CALLBACK_HOST.equals(u.host, true) &&
            CALLBACK_PATH == u.path
    } catch (e: Exception) {
        false
    }

    /** 校验 state 后返回授权码；state 不匹配或缺 code 返回 null（防 CSRF）。 */
    fun callbackCode(url: String, expectedState: String): String? {
        return try {
            val rawQuery = URI(url).rawQuery ?: return null
            val params = HashMap<String, String>()
            for (part in rawQuery.split('&')) {
                val idx = part.indexOf('=')
                if (idx <= 0) continue
                params[URLDecoder.decode(part.substring(0, idx), "UTF-8")] =
                    URLDecoder.decode(part.substring(idx + 1), "UTF-8")
            }
            val code = params["code"].orEmpty()
            val state = params["state"].orEmpty()
            if (code.isBlank() || expectedState.isBlank() || state != expectedState) null else code
        } catch (e: Exception) {
            null
        }
    }

    /** 用授权码换取 Bearer 访问令牌（只读换取，不触发签到）。 */
    suspend fun exchangeCode(code: String): String = withContext(Dispatchers.IO) {
        val body = JSONObject().put("authorization_code", code).toString().toRequestBody(JSON)
        val req = Request.Builder().url(HOST + AUTH_BASE + EXCHANGE_PATH).post(body)
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "application/json")
            .addHeader("X-Client-Name", CLIENT_NAME)
            .addHeader("X-Client-Platform", CLIENT_PLATFORM)
            .addHeader("X-Client-Version", CLIENT_VERSION)
            .addHeader("X-Raccoon-Language", "zh")
            .build()
        client.newCall(req).execute().use { r ->
            val text = r.body?.string() ?: ""
            val doc = try { JSONObject(text.trim()) } catch (e: Exception) {
                throw ApiError("换取访问令牌失败：接口返回非 JSON（HTTP ${r.code}）", false)
            }
            val c = doc.optInt("code", 0)
            if (c == 200035) throw ApiError("授权码已失效：请重新登录", false)
            if ((doc.has("code") && c != 0) || r.code !in 200..299) {
                val msg = doc.optString("message").ifBlank { doc.optString("msg") }
                throw ApiError("换取访问令牌失败：${msg.ifBlank { "HTTP ${r.code}" }}", false)
            }
            val d = data(doc)
            val tok = d.optString("access_token").ifBlank { d.optString("accessToken") }.trim()
            if (tok.isBlank()) throw ApiError("换取成功但响应缺少 access_token", false)
            tok
        }
    }

    /** 登录态判据：结构判断，token 是长串（JWT 或 opaque），空白即未配置。 */
    fun hasSession(token: String): Boolean {
        val t = token.trim().removePrefix("Bearer ").trim()
        if (t.length < 20 || t.length > 4096) return false
        // 排除 JSON、空白与普通 UUID —— 页面上很容易扫到这些非凭据长串
        if (t.any { it.isWhitespace() || it == '"' || it == '{' || it == '}' || it == ',' }) return false
        return !UUID_RE.matches(t)
    }

    private val UUID_RE = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    private fun headers(token: String, lang: Boolean = false): Map<String, String> = buildMap {
        put("Authorization", "Bearer " + token.trim().removePrefix("Bearer ").trim())
        put("X-Client-Name", CLIENT_NAME)
        put("X-Client-Platform", CLIENT_PLATFORM)
        put("X-Client-Version", CLIENT_VERSION)
        put("Accept", "application/json")
        if (lang) put("X-Raccoon-Language", "zh")
    }

    private class ApiError(val message2: String, val auth: Boolean) : Exception(message2)

    private fun getJson(path: String, token: String, lang: Boolean = false): JSONObject {
        val b = Request.Builder().url(HOST + path).get()
        headers(token, lang).forEach { (k, v) -> b.addHeader(k, v) }
        client.newCall(b.build()).execute().use { r ->
            val text = r.body?.string() ?: ""
            if (r.code == 401 || r.code == 403) throw ApiError(STALE, true)
            val doc = try { JSONObject(text.trim()) } catch (e: Exception) {
                throw ApiError("接口返回非 JSON（HTTP ${r.code}）", false)
            }
            val code = doc.optInt("code", 0)
            if (doc.has("code") && code == 200003) throw ApiError(STALE, true)
            if (doc.has("code") && code != 0) {
                val msg = doc.optString("message").ifBlank { doc.optString("msg") }
                throw ApiError(msg.ifBlank { "返回异常 code=$code" }, false)
            }
            if (r.code !in 200..299) throw ApiError("接口返回 HTTP ${r.code}", false)
            return doc
        }
    }

    /** 统一包 `{code, data}`：有 data 取 data，否则原样返回。 */
    private fun data(doc: JSONObject): JSONObject = doc.optJSONObject("data") ?: doc

    private fun fmt(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else "%.1f".format(v)

    private fun beijingDate(raw: String): String = try {
        OffsetDateTime.parse(raw.trim().replace("Z", "+00:00"))
            .atZoneSameInstant(BJ).toLocalDate().toString()
    } catch (e: Exception) {
        // 无时区的裸时间按北京时间解释
        try {
            java.time.LocalDateTime.parse(raw.trim()).format(DateTimeFormatter.ISO_DATE)
        } catch (e2: Exception) {
            ""
        }
    }

    private fun todayBeijing(): String = java.time.LocalDate.now(BJ).toString()

    /** 今日 `daily_grant` 的点数；没有则 0。同日多条取最大。 */
    private fun todayGrant(token: String): Double {
        val doc = getJson(BILLS_PATH, token)
        val items = data(doc).optJSONArray("items") ?: return 0.0
        val today = todayBeijing()
        var best = 0.0
        for (i in 0 until items.length()) {
            val it = items.optJSONObject(i) ?: continue
            if (it.optString("biz_type") != DAILY_GRANT) continue
            val pts = it.optDouble("points", 0.0)
            if (pts <= 0) continue
            val at = it.optString("grant_at").ifBlank { it.optString("created_at") }
            if (beijingDate(at) != today) continue
            if (pts > best) best = pts
        }
        return best
    }

    private class Claim(val enabled: Boolean, val status: String, val points: Double)

    private fun readClaim(token: String): Claim {
        val doc = getJson(SETTINGS_PATH, token, lang = true)
        val dc = data(doc).optJSONObject("daily_point_claim") ?: return Claim(false, "", 0.0)
        return Claim(
            enabled = dc.optBoolean("enabled", false),
            status = dc.optString("status").trim().lowercase(),
            points = dc.optDouble("points", 0.0),
        )
    }

    suspend fun run(token: String): CheckinResult = withContext(Dispatchers.IO) {
        val tok = token.trim().removePrefix("Bearer ").trim()
        if (tok.isBlank()) {
            return@withContext CheckinResult(
                KEY, "fail", "缺少凭据：请点「登录小浣熊」，在站内登录一次即可自动采集 token",
            )
        }
        if (!hasSession(tok)) {
            return@withContext CheckinResult(KEY, "fail", "token 形态不对（太短或含空格），请重新登录一次", authFailed = true)
        }
        try {
            // 基线：先看账单里是不是已经有今天的发放（有 = 今天早就签过了）
            val before = runCatching { todayGrant(tok) }.getOrElse { e ->
                if (e is ApiError && e.auth) {
                    return@withContext CheckinResult(KEY, "fail", STALE, authFailed = true)
                }
                throw e
            }
            val claim = readClaim(tok)          // 这一步同时触发服务端按天发放
            runCatching { getJson(USER_INFO_PATH, tok) }  // best-effort，延期当日积分
            val balance = runCatching {
                data(getJson(BALANCE_PATH, tok)).optDouble("available_points", -1.0)
            }.getOrDefault(-1.0)
            val total = if (balance >= 0) balance.toInt() else -1

            if (before > 0) {
                return@withContext CheckinResult(
                    KEY, "already",
                    "今日已签到（+${fmt(before)} 积分）" +
                        if (balance >= 0) " · 余额 ${fmt(balance)}" else "",
                    totalPoints = total,
                )
            }
            // 发放有延迟，隔 1 秒复读账单
            Thread.sleep(1000)
            val after = runCatching { todayGrant(tok) }.getOrDefault(0.0)
            if (after > 0) {
                return@withContext CheckinResult(
                    KEY, "success",
                    "已签到 +${fmt(after)} 积分" + if (balance >= 0) " · 余额 ${fmt(balance)}" else "",
                    points = fmt(after),
                    totalPoints = total,
                )
            }
            if (claim.enabled && claim.status == "claimable") {
                return@withContext CheckinResult(
                    KEY, "fail",
                    "每日积分待领取" + if (claim.points > 0) "（${fmt(claim.points)} 积分）" else "" +
                        "：这一步要过阿里云滑块，请在网页工作台手动领一次" +
                        if (balance >= 0) " · 余额 ${fmt(balance)}" else "",
                    totalPoints = total,
                )
            }
            if (claim.enabled && claim.status == "claimed") {
                return@withContext CheckinResult(
                    KEY, "already",
                    "今日每日积分已领" + if (claim.points > 0) "（${fmt(claim.points)}）" else "",
                    totalPoints = total,
                )
            }
            CheckinResult(
                KEY, "fail",
                "账单里没查到今天的每日积分发放（账单有延迟时可稍后再查）" +
                    if (balance >= 0) " · 余额 ${fmt(balance)}" else "",
                totalPoints = total,
            )
        } catch (e: ApiError) {
            CheckinResult(KEY, "fail", e.message2, authFailed = e.auth)
        } catch (e: Exception) {
            CheckinResult(KEY, "fail", "网络错误：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 只读探测：登录态 + 今日发放 + 余额（不发领取动作，只读账单与余额）。 */
    suspend fun probe(token: String): JSONObject = withContext(Dispatchers.IO) {
        val out = JSONObject().put("key", KEY)
        val tok = token.trim().removePrefix("Bearer ").trim()
        if (tok.isBlank()) return@withContext out.put("ok", false).put("message", "未填写 token")
        if (!hasSession(tok)) return@withContext out.put("ok", false).put("message", "token 形态不对，请重新登录")
        try {
            val grant = todayGrant(tok)
            val balance = runCatching {
                data(getJson(BALANCE_PATH, tok)).optDouble("available_points", -1.0)
            }.getOrDefault(-1.0)
            out.put("ok", true)
            out.put("checked_in", grant > 0)
            out.put("claimable", grant <= 0)
            out.put("message", buildString {
                append(if (grant > 0) "今日已签 +${fmt(grant)}" else "今日未签")
                if (balance >= 0) append(" · 余额 ").append(fmt(balance))
            })
        } catch (e: ApiError) {
            out.put("ok", false).put("message", e.message2)
        } catch (e: Exception) {
            out.put("ok", false).put("message", "网络错误：${e.message}")
        }
        out
    }
}
