package io.modelbridge.providers.account

import io.modelbridge.core.Account
import io.modelbridge.spi.Credential
import io.modelbridge.spi.HttpClient
import io.modelbridge.spi.HttpRequest
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import java.util.UUID

/**
 * Trae 签到、签到状态和额度包。
 *
 * 静态契约来自 3.9.3 `p021x/y.java`、`p021x/J.java`、`C/P.java`。
 * 版本、设备品牌、系统版本、设备 ID 由 [TraeRequestMaterial] 注入；
 * 不从原 APK 复制客户端 ID 或固定指纹。
 *
 * 签到流程对齐 Agent2Providers Trae：status → claim → 同设备 status 回查；
 * 9074 明确设备指纹未通过时换新 16 位设备号小步重试（最多额外 2 次），
 * 回查未确认不记成功。
 */
class TraeAccountService(
    http: HttpClient,
    private val material: TraeRequestMaterial = TraeRequestMaterial(),
    clockMillis: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val nextDeviceId: () -> String = { randomDeviceId() },
) : HttpProviderAccountService(
    providerId = "trae",
    http = http,
    capabilities = setOf(
        AccountCapability.CreditRefresh,
        AccountCapability.CheckIn,
    ),
    clockMillis = clockMillis,
) {
    override suspend fun credit(account: Account): AccountQuota {
        val paths = if (normalizedRegion(account) == "global") {
            listOf(
                "/trae/api/v1/pay/user_current_entitlement_list" to """{"require_usage":true}""",
                "/trae/api/v1/pay/ide_user_ent_usage" to "{}",
            )
        } else {
            listOf(
                "/trae/api/v2/pay/web_user_ent_usage" to """{"require_usage":true}""",
                "/trae/api/v2/pay/ide_user_ent_usage" to "{}",
                "/trae/api/v2/pay/user_current_entitlement_list" to """{"require_usage":true}""",
            )
        }
        for ((path, body) in paths) {
            val response = requestOrNull(
                HttpRequest(
                    method = "POST",
                    url = baseUrl(account) + path,
                    headers = headers(account),
                    body = body.toByteArray(Charsets.UTF_8),
                    connectTimeoutMillis = 15_000,
                    readTimeoutMillis = 30_000,
                ),
            ) ?: continue
            if (response.status !in 200..299) continue
            val root = response.json ?: continue
            val packs = findPackArray(root) ?: continue
            val entries = mutableListOf<QuotaEntry>()
            for (item in packs) {
                val pack = item as? JsonObject ?: continue
                val quota = pack.obj("entitlement_base_info")?.obj("quota")
                val total = quota?.long("credits_limit") ?: continue
                if (total <= 0) continue
                val used = pack.obj("usage")?.double("credits_amount")?.toLong() ?: 0
                val baseInfo = pack.obj("entitlement_base_info")
                val label = pack.text("display_desc", "group_name").ifBlank {
                    baseInfo?.obj("product_extra")?.obj("package_extra")?.text("package_name").orEmpty()
                }.ifBlank { "额度包" }
                val expiry = pack.long("expire_time") ?: baseInfo?.long("end_time") ?: 0
                entries += QuotaEntry(
                    kind = QuotaKind.Plan,
                    label = label,
                    total = total,
                    used = used,
                    remaining = (total - used).coerceAtLeast(0),
                    detail = if (expiry > 0) "到期 $expiry" else "",
                )
            }
            if (entries.isEmpty()) continue
            return AccountQuota(
                entries = entries,
                detail = "权益包剩余 ${entries.sumOf { it.remaining }} / ${entries.sumOf { it.total }}",
                known = true,
                refreshedAtMillis = clockMillis(),
            )
        }
        return failedQuota("上游未返回可解析额度")
    }

    override suspend fun checkIn(account: Account): AccountActionResult {
        if (normalizedRegion(account) == "global") {
            return AccountActionResult(false, "该供应商不支持「签到」", unsupported = true)
        }
        val before = statusCall(account, material.deviceId)
            ?: return AccountActionResult(false, "签到状态查询失败")
        if (before.status !in 200..299) return AccountActionResult(false, httpError("签到状态查询失败", before))
        val beforeRoot = before.json
        businessCode(beforeRoot)?.takeIf { it != 0L && it != 200L }?.let { code ->
            return AccountActionResult(false, businessMessage(code, beforeRoot) ?: "签到状态查询失败（$code）")
        }
        val beforeNode = beforeRoot?.let { unwrap(it) }
            ?: return AccountActionResult(false, "签到状态响应无法解析")
        if (beforeNode.boolean("checked_in", "checkedIn", "did_checked_in") == true) {
            return AccountActionResult(true, "今日已签到")
        }
        if (beforeNode.boolean("enable", "enabled") == false) {
            return AccountActionResult(false, "当前未开放每日签到活动")
        }

        var device = material.deviceId
        var retried9074 = 0
        while (true) {
            val claim = requestOrNull(
                HttpRequest(
                    method = "POST",
                    url = baseUrl(account) + "/trae/api/v2/ug/checkin_credits/claim",
                    headers = headers(account, device),
                    body = "{}".toByteArray(Charsets.UTF_8),
                    connectTimeoutMillis = 15_000,
                    readTimeoutMillis = 30_000,
                ),
            ) ?: return AccountActionResult(false, "签到失败")
            if (claim.status !in 200..299) return AccountActionResult(false, httpError("签到失败", claim))
            val claimRoot = claim.json
            val code = businessCode(claimRoot)
            if (code == 9074L) {
                if (retried9074 < RETRY_9074_DELAYS_MS.size) {
                    val wait = RETRY_9074_DELAYS_MS[retried9074]
                    retried9074++
                    device = nextDeviceId()
                    sleep(wait)
                    continue
                }
                return AccountActionResult(false, "签到被拒：设备指纹未通过校验（9074）")
            }
            if (code == 1001L || code == 20101L || code == 401L) {
                return AccountActionResult(false, "凭证已失效，需要重新登录")
            }
            if (code == 4023L) {
                return AccountActionResult(false, businessMessage(code, claimRoot) ?: "当前签到通道不可用（4023）")
            }
            val success = code == 0L || code == 200L ||
                claimRoot?.boolean("success") == true ||
                claimRoot?.text("status").equals("success", ignoreCase = true)
            if (success) {
                // 领取后同设备回查，回查未确认不记成功
                val after = statusCall(account, device)
                if (after != null && after.status in 200..299) {
                    val afterNode = after.json?.let { unwrap(it) }
                    if (afterNode?.boolean("checked_in", "checkedIn", "did_checked_in") == true) {
                        return AccountActionResult(true, "签到成功")
                    }
                }
                return AccountActionResult(false, "签到领取后回查未确认，请稍后重试")
            }
            val already = code == 1001L || claimRoot?.text("message", "msg", "error_msg", "error")
                ?.let { text -> listOf("已签到", "已经签到", "明日再来", "今日已完成", "已领取", "already", "checked")
                    .any { text.contains(it, ignoreCase = true) } } == true
            if (already) return AccountActionResult(true, "今日已签到")
            return AccountActionResult(
                false,
                code?.let { businessMessage(it, claimRoot) } ?: "签到失败" + (code?.let { "（code=$it）" } ?: ""),
            )
        }
    }

    private suspend fun statusCall(account: Account, device: String): JsonResponse? = requestOrNull(
        HttpRequest(
            method = "POST",
            url = baseUrl(account) + "/trae/api/v2/ug/checkin_credits/status",
            headers = headers(account, device),
            body = "{}".toByteArray(Charsets.UTF_8),
            connectTimeoutMillis = 15_000,
            readTimeoutMillis = 30_000,
        ),
    )

    private fun businessCode(root: JsonObject?): Long? = listOfNotNull(root, root?.obj("data"), root?.obj("result"), root?.obj("Result"), root?.obj("error"))
        .firstNotNullOfOrNull { node -> node.long("code", "Code", "upstream_code", "upstreamCode") }

    private fun businessMessage(code: Long, root: JsonObject?): String? {
        val text = root?.text("message", "msg", "Message")
            ?: root?.obj("error")?.text("message", "msg")
        return when (code) {
            9074L -> "签到被拒：设备指纹未通过校验，请重新生成设备 ID 后重试"
            1001L, 20101L, 401L -> "凭证已失效，需要重新登录"
            4023L -> "当前签到通道不可用（4023）"
            4011L -> "请求过于频繁，已被上游限流"
            4008L -> "额度已耗尽，等每日重置或签到"
            1005L -> "该模型当前不可用（套餐权益拒绝）"
            else -> text?.takeIf { it.isNotBlank() }
        }
    }

    private fun findPackArray(root: JsonObject): List<kotlinx.serialization.json.JsonElement>? {
        val candidates = listOfNotNull(
            root,
            root.obj("data"),
            root.obj("result"),
            root.obj("Result"),
        )
        for (candidate in candidates) {
            candidate.array("user_entitlement_pack_list")?.let { return it }
        }
        return null
    }

    private fun unwrap(root: JsonObject): JsonObject =
        root.obj("data") ?: root.obj("result") ?: root.obj("Result") ?: root

    private fun baseUrl(account: Account): String = if (normalizedRegion(account) == "global") {
        material.globalBaseUrl
    } else {
        material.cnBaseUrl
    }

    private fun headers(account: Account, deviceId: String = material.deviceId): Map<String, String> = buildMap {
        val requestId = UUID.randomUUID().toString()
        val compact = requestId.replace("-", "")
        val trace = "00-" + randomHex(16) + "-" + compact.take(16) + "-01"
        put("Content-Type", "application/json")
        put("Accept", "application/json")
        if (material.appVersion.isNotBlank()) put("User-Agent", "Trae/${material.appVersion}")
        val token = (account.credential as? Credential.OAuth)?.accessToken.orEmpty()
        if (token.isBlank()) throw IllegalStateException("账号凭证无法解析")
        put("Authorization", "Cloud-IDE-JWT $token")
        put("X-User-Region", if (normalizedRegion(account) == "global") "US" else "CN")
        account.authUid.takeIf { it.isNotBlank() }?.let { put("X-Uid", it) }
        material.deviceBrand.takeIf { it.isNotBlank() }?.let { put("x-device-brand", it) }
        put("x-device-type", "windows")
        material.osVersion.takeIf { it.isNotBlank() }?.let { put("x-os-version", it) }
        material.appVersion.takeIf { it.isNotBlank() }?.let {
            put("x-app-version", it)
            put("x-ide-version", it)
            put("app-version", it)
        }
        material.versionCode.takeIf { it.isNotBlank() }?.let {
            put("x-app-version-code", it)
            put("x-ide-version-code", it)
        }
        put("x-ide-version-type", "stable")
        put("x-app-id", "6eefa01c-1036-4c7e-9ca5-d891f63bfcd8")
        put("request-traffic-type", "prod")
        put("x-plugin-channel", "icube-ai")
        put("x-request-id", requestId)
        put("x-trae-request-id", requestId)
        put("x-tt-trace-id", trace)
        put("accept-language", "zh-CN")
        put("package-type", "stable_cn")
        put("x-lgw-req-sdk-type", "3")
        put("x-market-client-id", "VSCode 1.107.1")
        deviceId.takeIf { it.isNotBlank() }?.let { put("x-device-id", it) }
    }

    private suspend fun requestOrNull(request: HttpRequest): JsonResponse? = try {
        request(request)
    } catch (_: Exception) {
        null
    }

    private fun String?.ifNullOrBlank(block: () -> String): String =
        if (isNullOrBlank()) block() else this

    private companion object {
        /** 明确 9074 时换新设备号的小步重试间隔，最多额外 2 次。 */
        val RETRY_9074_DELAYS_MS = longArrayOf(1_500L, 2_500L)

        private val RANDOM = java.security.SecureRandom()

        fun randomDeviceId(): String {
            val digits = StringBuilder(16)
            repeat(16) { digits.append(RANDOM.nextInt(10)) }
            return digits.toString()
        }

        fun randomHex(bytes: Int): String {
            val data = ByteArray(bytes)
            RANDOM.nextBytes(data)
            return data.joinToString("") { "%02x".format(it) }
        }
    }
}

/** Trae 版本/设备上下文材料，由宿主按实际环境注入；不从原 APK 复制固定值。 */
data class TraeRequestMaterial(
    val cnBaseUrl: String = "https://api.trae.cn",
    val globalBaseUrl: String = "https://ug-normal.trae.ai",
    val appVersion: String = "0.1.69",
    val versionCode: String = "20260917",
    val deviceBrand: String = "",
    val osVersion: String = "",
    val deviceId: String = "",
)
