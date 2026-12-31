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
 * Trustoken（灵石）每日签到 + 每日任务领奖 —— 纯 OkHttp。
 *
 * ## 协议
 *
 * 来源：L0NE-6 `trustoken_daily.py` v1.1.0（MIT）。站点是 New API 那套：
 * 凭据是 `Bearer <token>`，另可带 `New-Api-User: <uid>`（有些实例强制要求）。
 *
 * ```
 * GET  /api/user/self                 → data.quota（quota）/ data.id（uid）
 * GET  /api/user/checkin/status       → data.checked_in_today（布尔，权威）
 *                                       另有 window_open / task_gate / blacklist
 * POST /api/user/checkin              → data.total_reward | reward（quota，soft 判定）
 * GET  /api/user/daily_tasks/status   → data.tasks[]（task_type/status/progress/target）
 * POST /api/user/daily_tasks/claim    → body {"task_type": "..."}（soft 判定）
 * ```
 *
 * 换算：`5,000 quota = 1 灵石`（1 元 = 500,000 quota，100 灵石 = 1 元）。
 *
 * ## 判据
 *
 * 签到后**回读** `checked_in_today` 变 true 才算签上（`checkin` 是 soft 接口，
 * 光看 HTTP 200 会漏掉「窗口未开 / 已签 / 未绑手机号」这些业务拒绝）。
 * 签到窗口北京时间 08:00–22:00，`window_open` 字段优先，缺失时按本地时区判断。
 *
 * 每日任务：只领**已经达标**的（`claimable`，或 progress ≥ target 且状态未到 claimed）。
 * `daily_ai_1` / `daily_ai_5` 需要在 AiPy 客户端真跑一次任务才算完成 —— 本 app
 * **不代替用户跑 AI 任务**（等于伪造使用量），没达标就只显示进度、不领取。
 */
object TrustokenCheckin {
    private const val KEY = "trustoken"

    private const val BASE = "https://www.trustoken.cn"
    private const val SELF_PATH = "/api/user/self"
    private const val STATUS_PATH = "/api/user/checkin/status"
    private const val CHECKIN_PATH = "/api/user/checkin"
    private const val TASKS_PATH = "/api/user/daily_tasks/status"
    private const val CLAIM_PATH = "/api/user/daily_tasks/claim"

    private const val QUOTA_PER_STONE = 5000.0
    private const val WINDOW_START = 8
    private const val WINDOW_END = 22

    private const val UA = "AiPy/2.1.1"

    private val JSON = "application/json; charset=utf-8".toMediaType()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 凭据形态：`token` 或 `token|uid`。
     *
     * 之所以允许带 uid：New API 的部分实例要求 `New-Api-User` 头与 token 属主一致，
     * 否则回 401。uid 能从 `/api/user/self` 拿到，所以不带也能跑，带上只是省一次探测。
     */
    private fun split(cred: String): Pair<String, String> {
        val raw = cred.trim().removePrefix("Bearer ").trim()
        val idx = raw.indexOf('|')
        if (idx < 0) return raw to ""
        return raw.substring(0, idx).trim() to raw.substring(idx + 1).trim()
    }

    /** 登录态判据：只做结构判断。New API 的 token 是长串（`sk-…` 或 48 位十六进制）。 */
    fun hasSession(cred: String): Boolean {
        val (t, _) = split(cred)
        return t.length >= 8 && !t.contains(' ') && !t.contains('\n')
    }

    private fun headers(cred: String, uid: String): Map<String, String> = buildMap {
        val (tok, _) = split(cred)
        put("Authorization", "Bearer $tok")
        put("Accept", "application/json")
        put("Content-Type", "application/json")
        put("User-Agent", UA)
        if (uid.isNotBlank()) put("New-Api-User", uid)
    }

    private class ApiError(val msg: String, val auth: Boolean) : Exception(msg)

    /**
     * 用 WebView 登录 Cookie 读令牌列表（只读）。
     *
     * 令牌页正文把已有 key 打码显示，扫 body 拿不到完整 sk-；列表接口返回完整 key。
     * 接口路径/结构不认识时返回空 keys，由调用方回退到正文扫描 / 手动粘贴。
     * 产出仍然只交给 commitVerifiedCred 的 hasSession + probe 校验后才落库。
     */
    suspend fun fetchTokensByCookie(cookie: String, uidHint: String): JSONObject =
        withContext(Dispatchers.IO) {
            val out = JSONObject().put("uid", uidHint.trim()).put("keys", org.json.JSONArray())
            if (cookie.isBlank()) return@withContext out
            var uid = uidHint.trim()
            try {
                if (uid.isBlank()) {
                    val req = Request.Builder().url(BASE + SELF_PATH).get()
                        .addHeader("Cookie", cookie)
                        .addHeader("Accept", "application/json")
                        .addHeader("User-Agent", UA)
                        .build()
                    client.newCall(req).execute().use { r ->
                        val t = r.body?.string() ?: ""
                        if (r.code in 200..299) {
                            val d = data(JSONObject(t.trim()))
                            uid = d.opt("id")?.toString().orEmpty().trim()
                            if (uid.isBlank()) uid = d.opt("user_id")?.toString().orEmpty().trim()
                        }
                    }
                }
            } catch (_: Exception) {
            }
            out.put("uid", uid)
            try {
                val b = Request.Builder().url("$BASE/api/token/?p=0&size=100").get()
                    .addHeader("Cookie", cookie)
                    .addHeader("Accept", "application/json")
                    .addHeader("User-Agent", UA)
                if (uid.isNotBlank()) b.addHeader("New-Api-User", uid)
                client.newCall(b.build()).execute().use { r ->
                    val t = r.body?.string() ?: ""
                    if (r.code !in 200..299) return@withContext out
                    val doc = JSONObject(t.trim())
                    val arr = doc.optJSONArray("data")
                        ?: doc.optJSONObject("data")?.optJSONArray("items")
                        ?: org.json.JSONArray()
                    val keys = out.getJSONArray("keys")
                    for (i in 0 until arr.length()) {
                        val it = arr.optJSONObject(i) ?: continue
                        var k = it.optString("key").trim()
                        if (k.isBlank()) continue
                        if (!k.startsWith("sk-")) k = "sk-$k"
                        if (keys.length() < 20) keys.put(k)
                    }
                }
            } catch (_: Exception) {
            }
            out
        }

    /** New API 信封：`{success, message, data}`；soft=true 时 success:false 也当结果返回。 */
    private fun call(
        method: String,
        path: String,
        cred: String,
        uid: String,
        body: String? = null,
        soft: Boolean = false,
    ): JSONObject {
        val b = Request.Builder().url(BASE + path)
        if (method == "POST") b.post((body ?: "{}").toRequestBody(JSON)) else b.get()
        headers(cred, uid).forEach { (k, v) -> b.addHeader(k, v) }
        client.newCall(b.build()).execute().use { r ->
            val text = r.body?.string() ?: ""
            if (r.code == 401 || r.code == 403) {
                throw ApiError("登录态已失效：请重新登录 Trustoken 后再采集 token", true)
            }
            val doc = try { JSONObject(text.trim()) } catch (e: Exception) {
                throw ApiError("服务端返回非 JSON（HTTP ${r.code}）", false)
            }
            if (r.code !in 200..299) {
                val m = message(doc).ifBlank { "请求失败" }
                throw ApiError("HTTP ${r.code}：$m", false)
            }
            if (!soft && doc.has("success") && !doc.optBoolean("success", true)) {
                throw ApiError(message(doc).ifBlank { "接口返回 success:false" }, false)
            }
            return doc
        }
    }

    private fun message(doc: JSONObject): String {
        for (k in listOf("message", "msg", "error")) {
            val v = doc.optString(k)
            if (v.isNotBlank()) return v
        }
        return ""
    }

    private fun data(doc: JSONObject): JSONObject = doc.optJSONObject("data") ?: doc

    private fun stones(quota: Any?): Double {
        val v = when (quota) {
            is Number -> quota.toDouble()
            is String -> quota.toDoubleOrNull() ?: 0.0
            else -> 0.0
        }
        if (v <= 0) return 0.0
        return Math.round(v / QUOTA_PER_STONE * 100.0) / 100.0
    }

    private fun fmt(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else "%.2f".format(v).trimEnd('0').trimEnd('.')

    private fun beijingHour(): Int {
        val f = SimpleDateFormat("H", Locale.US)
        f.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
        return f.format(Date()).toIntOrNull() ?: 0
    }

    private fun windowOpen(status: JSONObject): Boolean {
        if (status.has("window_open") && status.opt("window_open") is Boolean) {
            return status.optBoolean("window_open", false)
        }
        val h = beijingHour()
        return h in WINDOW_START until WINDOW_END
    }

    /** 只读一次自身信息：拿 uid（供 New-Api-User）与余额。 */
    private fun self(cred: String, uid: String): JSONObject {
        val d = data(call("GET", SELF_PATH, cred, uid))
        return d
    }

    /** 任务是否「已达标可领」。 */
    private fun claimable(task: JSONObject): Boolean {
        val st = task.optString("status").trim().lowercase()
        if (st == "claimable") return true
        if (st in listOf("claimed", "completed", "complete", "done")) return false
        val target = task.optDouble("target", 0.0)
        val progress = task.optDouble("progress", 0.0)
        return target > 0 && progress >= target
    }

    /** 领今天已经达标的任务，返回 (领到灵石, 领了几个)。 */
    private fun claimTasks(cred: String, uid: String): Pair<Double, Int> {
        val tasks = try {
            data(call("GET", TASKS_PATH, cred, uid)).optJSONArray("tasks")
        } catch (e: ApiError) {
            return 0.0 to 0
        } ?: return 0.0 to 0
        var gained = 0.0
        var count = 0
        for (i in 0 until tasks.length()) {
            val task = tasks.optJSONObject(i) ?: continue
            if (!claimable(task)) continue
            val type = task.optString("task_type").trim()
            if (type.isBlank()) continue
            try {
                val res = call(
                    "POST", CLAIM_PATH, cred, uid,
                    JSONObject().put("task_type", type).toString(), soft = true,
                )
                if (res.has("success") && !res.optBoolean("success", true)) continue
                val d = data(res)
                val reward = listOf("total_reward", "reward", "reward_amount")
                    .firstOrNull { d.has(it) }
                    ?.let { stones(d.opt(it)) } ?: 0.0
                gained += reward
                count++
            } catch (e: Exception) {
                // 单个任务失败不影响其他任务与签到结论
            }
        }
        return gained to count
    }

    suspend fun run(cred: String): CheckinResult = withContext(Dispatchers.IO) {
        if (!hasSession(cred)) {
            return@withContext CheckinResult(
                KEY, "fail", "缺少凭据：请点「登录 Trustoken」，在站内登录一次即可自动采集 token",
                authFailed = cred.isNotBlank(),
            )
        }
        val (_, presetUid) = split(cred)
        try {
            // 先解析 uid：部分实例的 /api/user/checkin 也校验 New-Api-User
            var uid = presetUid
            val me = try {
                self(cred, uid)
            } catch (e: ApiError) {
                return@withContext CheckinResult(KEY, "fail", e.msg, authFailed = e.auth)
            }
            if (uid.isBlank()) uid = me.optString("id").ifBlank { me.optString("user_id") }
            val quota = me.opt("quota")
            val totalStones = stones(quota)
            val total = if (totalStones > 0) totalStones.toInt() else -1

            val st = try {
                data(call("GET", STATUS_PATH, cred, uid))
            } catch (e: ApiError) {
                return@withContext CheckinResult(KEY, "fail", e.msg, authFailed = e.auth, totalPoints = total)
            }
            if (!st.has("checked_in_today")) {
                return@withContext CheckinResult(KEY, "fail", "签到状态缺少 checked_in_today 字段", totalPoints = total)
            }
            val alreadyIn = st.optBoolean("checked_in_today", false)
            val taskGain = if (alreadyIn) claimTasks(cred, uid) else 0.0 to 0
            if (alreadyIn) {
                val note = statusNote(st)
                return@withContext CheckinResult(
                    KEY, "already",
                    "今日已签到" + (if (note.isNotBlank()) "（$note）" else "") +
                        if (totalStones > 0) " · 余额 ${fmt(totalStones)} 灵石" else "" +
                        if (taskGain.second > 0) " · 补领 ${taskGain.second} 个任务 +${fmt(taskGain.first)} 灵石" else "",
                    points = if (taskGain.first > 0) fmt(taskGain.first) else "",
                    totalPoints = total,
                )
            }
            if (!windowOpen(st)) {
                return@withContext CheckinResult(
                    KEY, "fail",
                    "不在签到窗口内（北京时间 08:00–22:00），稍后再签" +
                        if (totalStones > 0) " · 余额 ${fmt(totalStones)} 灵石" else "",
                    totalPoints = total,
                )
            }

            val res = call("POST", CHECKIN_PATH, cred, uid, null, soft = true)
            if (res.has("success") && !res.optBoolean("success", true)) {
                val m = message(res)
                if (m.contains("绑定手机号") || m.contains("实名认证")) {
                    return@withContext CheckinResult(
                        KEY, "fail", "站点要求先绑定手机号 / 实名认证才能签到：$m", authFailed = false,
                        totalPoints = total,
                    )
                }
                // 「今天已经签过」这类业务拒绝，按回读结果定论
                val re = runCatching { data(call("GET", STATUS_PATH, cred, uid)) }.getOrNull()
                if (re != null && re.optBoolean("checked_in_today", false)) {
                    return@withContext CheckinResult(
                        KEY, "already", "今日已签到（上游回：$m）", totalPoints = total,
                    )
                }
                return@withContext CheckinResult(KEY, "fail", "签到失败：$m", totalPoints = total)
            }

            // 回读确认：checkin 是 soft 接口，只有 checked_in_today 变 true 才算签上
            val after = try {
                data(call("GET", STATUS_PATH, cred, uid))
            } catch (e: ApiError) {
                return@withContext CheckinResult(KEY, "fail", "签到后回读失败：${e.msg}", totalPoints = total)
            }
            if (!after.optBoolean("checked_in_today", false)) {
                return@withContext CheckinResult(
                    KEY, "fail", "提交后回读 checked_in_today 仍为 false，请稍后再试", totalPoints = total,
                )
            }
            val d = data(res)
            val reward = listOf("total_reward", "reward", "reward_amount")
                .firstOrNull { d.has(it) }?.let { stones(d.opt(it)) } ?: 0.0
            val tasks = claimTasks(cred, uid)
            val extra = if (tasks.first > 0) " · 任务 +${fmt(tasks.first)} 灵石（${tasks.second} 个）" else ""
            CheckinResult(
                KEY, "success",
                "签到成功" + if (reward > 0) " +${fmt(reward)} 灵石" else "" + extra +
                    if (totalStones > 0) " · 余额 ${fmt(totalStones)} 灵石" else "",
                points = if (reward + tasks.first > 0) fmt(reward + tasks.first) else "",
                totalPoints = total,
            )
        } catch (e: ApiError) {
            CheckinResult(KEY, "fail", e.msg, authFailed = e.auth)
        } catch (e: Exception) {
            CheckinResult(KEY, "fail", "网络错误：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 状态里的门槛/冻结提示（只读，不影响结论）。 */
    private fun statusNote(st: JSONObject): String {
        val black = st.optJSONObject("blacklist")
        if (black != null && black.optBoolean("frozen", false)) {
            val until = black.optString("freeze_until")
            return "账号被冻结" + if (until.isNotBlank()) "（至 $until）" else ""
        }
        val gate = st.optJSONObject("task_gate")
        if (gate != null && gate.optBoolean("required", false) && gate.has("passed") &&
            !gate.optBoolean("passed", true)
        ) {
            return "任务门槛 ${gate.opt("done") ?: "?"}/${gate.opt("need") ?: "?"} 未达标"
        }
        val streak = listOf("consecutive_days", "streak_days", "continuous_days", "days")
            .map { st.optInt(it, 0) }.firstOrNull { it > 0 } ?: 0
        return if (streak > 0) "连续 $streak 天" else ""
    }

    /** 只读探测：登录态 + 今日是否已签 + 余额 + 任务达标数。 */
    suspend fun probe(cred: String): JSONObject = withContext(Dispatchers.IO) {
        val out = JSONObject().put("key", KEY)
        if (!hasSession(cred)) return@withContext out.put("ok", false).put("message", "未填写 token")
        val (_, presetUid) = split(cred)
        try {
            var uid = presetUid
            val me = self(cred, uid)
            if (uid.isBlank()) uid = me.optString("id").ifBlank { me.optString("user_id") }
            val st = data(call("GET", STATUS_PATH, cred, uid))
            if (!st.has("checked_in_today")) {
                return@withContext out.put("ok", false).put("message", "签到状态缺少 checked_in_today")
            }
            val signed = st.optBoolean("checked_in_today", false)
            val bal = stones(me.opt("quota"))
            val tasks = runCatching {
                data(call("GET", TASKS_PATH, cred, uid)).optJSONArray("tasks")
            }.getOrNull()
            var canClaim = 0
            if (tasks != null) for (i in 0 until tasks.length()) {
                val t = tasks.optJSONObject(i) ?: continue
                if (claimable(t)) canClaim++
            }
            out.put("ok", true)
            out.put("checked_in", signed)
            out.put("claimable", !signed)
            out.put("message", buildString {
                append(if (signed) "今日已签" else "今日未签")
                if (bal > 0) append(" · 余额 ").append(fmt(bal)).append(" 灵石")
                if (canClaim > 0) append(" · $canClaim 个任务可领")
                if (!signed && !windowOpen(st)) append(" · 不在签到窗口内")
            })
        } catch (e: ApiError) {
            out.put("ok", false).put("message", e.msg)
        } catch (e: Exception) {
            out.put("ok", false).put("message", "网络错误：${e.message}")
        }
        out
    }
}
