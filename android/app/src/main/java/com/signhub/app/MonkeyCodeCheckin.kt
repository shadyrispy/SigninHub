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
 * MonkeyCode 每日签到 —— 纯 OkHttp + 网页会话 Cookie（`monkeycode_ai_session`）。
 *
 * ## 协议
 *
 * 来源：L0NE-6 `monkeycode_daily.py` v1.2.0（MIT）。签到前必须过一道 Cap 人机挑战，
 * 这是**纯计算**的（不用点验证码），所以 APK 里能算：
 *
 * ```
 * 1. GET  /api/v1/users/wallet/checkin            读 data.checked_in（布尔）
 * 2. POST /api/v1/public/captcha/challenge  {}    取 {challenge:{c,s,d}, token, expires}
 * 3. 本地解 PoW：对 index=1..c 各求一个 nonce，使得
 *      sha256(prng(token+index, s) + str(nonce)) 的十六进制前 d 个 nibble
 *      等于 prng(token+index+"d", d) 的前 d 个 nibble
 * 4. POST /api/v1/public/captcha/redeem  {token, solutions:[...]}  -> data.token
 * 5. POST /api/v1/users/wallet/checkin   {captcha_token}           -> data
 * 6. 回读 GET /api/v1/users/wallet/checkin，checked_in 变 true 才算成功
 * ```
 *
 * `prng` 是 Cap 宿主的 32 位 FNV-1a + xorshift 生成器（与官方 JS 实现逐位一致），
 * 这里按原样复刻；`sha256` 用循环复用同一个 `MessageDigest`（一次挑战可能要算上百万次）。
 *
 * 国内版 `https://monkeycode-ai.com`，国际版 `https://monkeycode-ai.net`，路径与头一致。
 * 业务错误按信封 `{code, message, data}` 判：`code != 0` 即失败，401/403 视为登录态。
 */
object MonkeyCodeCheckin {
    private const val KEY_CN = "monkeycode"
    private const val KEY_INTL = "monkeycode_intl"

    private const val HOST_CN = "https://monkeycode-ai.com"
    private const val HOST_INTL = "https://monkeycode-ai.net"

    private const val CHECKIN_PATH = "/api/v1/users/wallet/checkin"
    private const val CHALLENGE_PATH = "/api/v1/public/captcha/challenge"
    private const val REDEEM_PATH = "/api/v1/public/captcha/redeem"
    private const val WALLET_PATH = "/api/v1/users/wallet"

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"

    private const val MAX_HASHES = 8_000_000
    private const val MAX_MS = 90_000L
    private const val SESSION_COOKIE = "monkeycode_ai_session"

    private val JSON = "application/json; charset=utf-8".toMediaType()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    private fun keyOf(intl: Boolean) = if (intl) KEY_INTL else KEY_CN
    private fun hostOf(intl: Boolean) = if (intl) HOST_INTL else HOST_CN

    /** 登录态判据：整串 Cookie 或裸 session 值都收，只要不是空的。 */
    fun hasSession(cred: String): Boolean = normalizeCookie(cred).isNotBlank()

    /** 允许用户只粘 session 值；补齐成 `monkeycode_ai_session=<v>`。 */
    private fun normalizeCookie(raw: String): String {
        var v = raw.trim()
        if (v.lowercase().startsWith("cookie:")) v = v.substring(7).trim()
        if (v.isEmpty()) return ""
        if (!v.contains("$SESSION_COOKIE=")) v = "$SESSION_COOKIE=$v"
        return v
    }

    private fun headers(cookie: String, intl: Boolean): Map<String, String> {
        val origin = hostOf(intl)
        return mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "application/json",
            "Content-Type" to "application/json",
            "Origin" to origin,
            "Referer" to "$origin/console/",
            "Cookie" to cookie,
        )
    }

    private class ApiError(val msg: String, val auth: Boolean) : Exception(msg)

    private fun call(method: String, url: String, h: Map<String, String>, body: String?): JSONObject {
        val b = Request.Builder().url(url)
        if (method == "POST") b.post((body ?: "{}").toRequestBody(JSON)) else b.get()
        h.forEach { (k, v) -> b.addHeader(k, v) }
        client.newCall(b.build()).execute().use { r ->
            val text = r.body?.string() ?: ""
            if (r.code == 401 || r.code == 403) throw ApiError("登录态已失效：请重新登录 MonkeyCode", true)
            val doc = try { JSONObject(text.trim()) } catch (e: Exception) {
                throw ApiError("服务端返回非 JSON（HTTP ${r.code}）", false)
            }
            if (r.code !in 200..299) throw ApiError("接口返回 HTTP ${r.code}", false)
            return doc
        }
    }

    /** 解信封：`code == 0` 取 data，否则抛错（401/403 类语义按 auth 处理）。 */
    private fun envelope(doc: JSONObject, authCodes: Boolean = true): JSONObject {
        val code = doc.optInt("code", 0)
        if (code != 0) {
            val msg = doc.optString("message").ifBlank { doc.optString("msg") }
            val auth = authCodes && (code == 401 || code == 403 || msg.contains("unauthorized", true))
            throw ApiError(msg.ifBlank { "返回异常 code=$code" }, auth)
        }
        return doc.optJSONObject("data") ?: JSONObject()
    }

    // ── Cap PoW ────────────────────────────────────────────────────────────

    /** FNV-1a + xorshift 生成器，逐位对齐 Cap 宿主的官方实现。 */
    private fun prng(seed: String, size: Int): String {
        var state = 2_166_136_261L
        seed.toByteArray(Charsets.UTF_8).forEach { byte ->
            state = ((state xor (byte.toLong() and 0xFF)) * 16_777_619L) and 0xFFFFFFFFL
        }
        val sb = StringBuilder()
        while (sb.length < size) {
            state = (state xor (state shl 13)) and 0xFFFFFFFFL
            state = state xor (state ushr 17)
            state = (state xor (state shl 5)) and 0xFFFFFFFFL
            sb.append(state.toString(16).padStart(8, '0'))
        }
        return sb.toString().substring(0, size)
    }

    private fun solveCaptcha(challenge: JSONObject): Pair<String, List<Int>> {
        val inner = challenge.optJSONObject("challenge")
            ?: throw ApiError("Cap challenge 缺少 challenge 字段", false)
        val count = inner.optInt("c", 0)
        val size = inner.optInt("s", 0)
        val difficulty = inner.optInt("d", 0)
        if (count !in 1..100 || size !in 1..128 || difficulty !in 1..5) {
            throw ApiError("Cap 参数异常（c=$count s=$size d=$difficulty）", false)
        }
        val token = challenge.optString("token").trim()
        if (token.isEmpty() || token.length > 512 || !token.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
            throw ApiError("Cap token 无效", false)
        }
        val expires = challenge.optLong("expires", 0L)
        val expiresMs = if (expires in 1 until 100_000_000_000L) expires * 1000 else expires
        val now = System.currentTimeMillis()
        if (expiresMs > 0 && expiresMs - now <= 0) {
            throw ApiError("Cap challenge 已过期，请重试", false)
        }
        // 预算与上游有效期取小者：算到一半过期就白算了
        val deadline = if (expiresMs > 0) minOf(now + MAX_MS, expiresMs) else now + MAX_MS
        if (deadline - now < 3_000) {
            throw ApiError("Cap challenge 剩余有效期太短，请重试", false)
        }

        val md = MessageDigest.getInstance("SHA-256")
        var hashes = 0
        val solutions = ArrayList<Int>(count)
        for (index in 1..count) {
            val seed = token + index
            val salt = prng(seed, size)
            val target = prng(seed + "d", difficulty).map { it.digitToInt(16) }
            var nonce = -1
            for (n in 0 until 4_000_000) {
                if (++hashes > MAX_HASHES) throw ApiError("Cap 计算超出预算，稍后再试", false)
                if (hashes % 4096 == 1 && System.currentTimeMillis() >= deadline) {
                    throw ApiError("Cap 计算超时，稍后再试", false)
                }
                md.reset()
                val digest = md.digest((salt + n).toByteArray(Charsets.UTF_8))
                var ok = true
                for ((pos, expected) in target.withIndex()) {
                    val byte = digest[pos / 2].toInt() and 0xFF
                    val nibble = if (pos % 2 == 0) (byte shr 4) and 0x0F else byte and 0x0F
                    if (nibble != expected) { ok = false; break }
                }
                if (ok) { nonce = n; break }
            }
            if (nonce < 0) throw ApiError("Cap 未找到有效解，稍后再试", false)
            solutions.add(nonce)
        }
        return Pair(token, solutions)
    }

    // ── 主流程 ─────────────────────────────────────────────────────────────

    private fun status(h: Map<String, String>, intl: Boolean): JSONObject {
        val doc = call("GET", hostOf(intl) + CHECKIN_PATH, h, null)
        return envelope(doc)
    }

    private fun walletBalance(h: Map<String, String>, intl: Boolean): Double {
        val data = envelope(call("GET", hostOf(intl) + WALLET_PATH, h, null))
        val raw = data.optDouble("balance", Double.NaN)
        // 钱包 balance 是千分之一积分，控制台按 /1000 显示
        if (!raw.isNaN()) return Math.round(raw).toDouble() / 1000.0
        listOf("points", "total_points", "available").forEach { k ->
            if (data.has(k)) return data.optDouble(k, -1.0)
        }
        return -1.0
    }

    private fun fmt(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else "%.3f".format(v).trimEnd('0').trimEnd('.')

    suspend fun run(cred: String, intl: Boolean): CheckinResult = withContext(Dispatchers.IO) {
        val key = keyOf(intl)
        val cookie = normalizeCookie(cred)
        val label = if (intl) "MonkeyCode 国际版" else "MonkeyCode"
        if (cookie.isBlank()) {
            return@withContext CheckinResult(
                key, "fail", "缺少凭据：请点「登录 $label」，在站内登录一次即可自动采集 Cookie",
            )
        }
        val h = headers(cookie, intl)
        try {
            val st = status(h, intl)
            if (st.optBoolean("checked_in", false)) {
                val bal = runCatching { walletBalance(h, intl) }.getOrDefault(-1.0)
                return@withContext CheckinResult(
                    key, "already",
                    "今日已签到" + if (bal >= 0) " · 余额 ${fmt(bal)}" else "",
                    totalPoints = if (bal >= 0) bal.toInt() else -1,
                )
            }

            val challenge = call("POST", hostOf(intl) + CHALLENGE_PATH, h, "{}")
            val (capToken, solutions) = solveCaptcha(challenge)
            val redeem = call(
                "POST", hostOf(intl) + REDEEM_PATH, h,
                JSONObject().put("token", capToken).put("solutions", org.json.JSONArray(solutions)).toString(),
            )
            if (!redeem.optBoolean("success", false)) {
                val why = redeem.optString("message").ifBlank { "未返回 success=true" }
                return@withContext CheckinResult(key, "fail", "人机校验未通过：${why.take(80)}")
            }
            val redeemed = redeem.optString("token").ifBlank { redeem.optJSONObject("data")?.optString("token").orEmpty() }
            if (redeemed.isBlank()) return@withContext CheckinResult(key, "fail", "人机校验响应缺少 token")

            val checkin = envelope(
                call("POST", hostOf(intl) + CHECKIN_PATH, h, JSONObject().put("captcha_token", redeemed).toString()),
            )
            val gained = checkin.optDouble("points", 0.0)

            val after = status(h, intl)
            if (!after.optBoolean("checked_in", false)) {
                return@withContext CheckinResult(key, "fail", "提交后回读 checked_in 仍为 false，请稍后重试")
            }
            val bal = runCatching { walletBalance(h, intl) }.getOrDefault(-1.0)
            CheckinResult(
                key, "success",
                "签到成功" + (if (gained > 0) " +${fmt(gained)}" else "") +
                    if (bal >= 0) " · 余额 ${fmt(bal)}" else "",
                points = if (gained > 0) fmt(gained) else "",
                totalPoints = if (bal >= 0) bal.toInt() else -1,
            )
        } catch (e: ApiError) {
            CheckinResult(key, "fail", e.msg, authFailed = e.auth)
        } catch (e: Exception) {
            CheckinResult(key, "fail", "网络错误：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 只读探测：登录态 + 今日是否已签 + 余额。 */
    suspend fun probe(cred: String, intl: Boolean): JSONObject = withContext(Dispatchers.IO) {
        val out = JSONObject().put("key", keyOf(intl))
        val cookie = normalizeCookie(cred)
        if (cookie.isBlank()) return@withContext out.put("ok", false).put("message", "未填写 Cookie")
        try {
            val st = status(headers(cookie, intl), intl)
            val bal = runCatching { walletBalance(headers(cookie, intl), intl) }.getOrDefault(-1.0)
            val signed = st.optBoolean("checked_in", false)
            out.put("ok", true)
            out.put("checked_in", signed)
            out.put("claimable", !signed)
            out.put("message", buildString {
                append(if (signed) "今日已签" else "今日未签")
                if (bal >= 0) append(" · 余额 ").append(fmt(bal))
            })
        } catch (e: ApiError) {
            out.put("ok", false).put("message", e.msg)
        } catch (e: Exception) {
            out.put("ok", false).put("message", "网络错误：${e.message}")
        }
        out
    }
}
