package com.carya.jm.data.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import coil.Coil
import coil.ImageLoader
import coil.decode.ImageDecoderDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.carya.jm.data.python.PythonService
import com.carya.jm.data.settings.AppSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

data class DohPreset(
    val id: String,
    val label: String,
    val url: String,
    val bootstrapIps: List<String>,
)

data class DomainProbeResult(
    val domain: String,
    val resolvedIp: String = "",
    val viaDoh: Boolean = false,
    val minMs: Double? = null,
    val avgMs: Double? = null,
    val maxMs: Double? = null,
    val successCount: Int = 0,
    val totalProbes: Int = 3,
    val http2Supported: Boolean = false,
) {
    val success: Boolean get() = successCount > 0 && avgMs != null

    fun toJson(): JSONObject = JSONObject().apply {
        put("domain", domain)
        put("resolved_ip", resolvedIp)
        put("via_doh", viaDoh)
        if (minMs != null) put("min_ms", minMs) else put("min_ms", JSONObject.NULL)
        if (avgMs != null) put("avg_latency_ms", avgMs) else put("avg_latency_ms", JSONObject.NULL)
        if (maxMs != null) put("max_ms", maxMs) else put("max_ms", JSONObject.NULL)
        put("success_count", successCount)
        put("total_probes", totalProbes)
        put("http2", http2Supported)
        put("success", success)
    }

    companion object {
        fun fromJson(o: JSONObject): DomainProbeResult {
            val avg = if (o.isNull("avg_latency_ms")) null else o.optDouble("avg_latency_ms")
            val min = if (o.isNull("min_ms")) avg else o.optDouble("min_ms")
            val max = if (o.isNull("max_ms")) avg else o.optDouble("max_ms")
            val total = o.optInt("total_probes", 3).coerceAtLeast(1)
            val succ = o.optInt("success_count", if (avg != null) total else 0)
            return DomainProbeResult(
                domain = o.optString("domain"),
                resolvedIp = o.optString("resolved_ip", ""),
                viaDoh = o.optBoolean("via_doh", false),
                minMs = min,
                avgMs = avg,
                maxMs = max,
                successCount = succ,
                totalProbes = total,
                http2Supported = o.optBoolean("http2", false),
            )
        }

        fun parseList(json: String?): List<DomainProbeResult> {
            if (json.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(json)
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { fromJson(it) }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        fun toJsonString(list: List<DomainProbeResult>): String {
            val arr = JSONArray()
            list.forEach { arr.put(it.toJson()) }
            return arr.toString()
        }
    }
}

data class DohTestResult(
    val ok: Boolean,
    val latencyMs: Long,
    val resolvedIp: String,
    val error: String = "",
)

/**
 * 统一网络层与 Coil 图片引擎管理器：
 * - HTTP/2 连接复用（共享 ConnectionPool）
 * - DNS-over-HTTPS (RFC 8484 Wire + DNS-JSON 双栈，带内置引导 IP 防止死锁)
 * - 灵活分流模式（智能自动 / 直连 / 全局代理 / API代理·图直连 / 图代理·API直连 / 手动指定）
 * - 图片 CDN 域名重写与多线路自动故障切换
 * - 可配置的 Coil 内存缓存与封面磁盘缓存 + 原生 ImageDecoder（支持 GIF / 动图 WebP / AVIF / HEIF）
 */
object NetworkManager {

    val DOH_PRESETS = listOf(
        DohPreset("alidns", "阿里 AliDNS", "https://dns.alidns.com/resolve", listOf("223.5.5.5", "223.6.6.6")),
        DohPreset("dnspod", "腾讯 DNSPod", "https://doh.pub/dns-query", listOf("119.29.29.29")),
        DohPreset("cloudflare", "Cloudflare", "https://cloudflare-dns.com/dns-query", listOf("1.1.1.1", "1.0.0.1")),
        DohPreset("google", "Google", "https://dns.google/dns-query", listOf("8.8.8.8", "8.8.4.4")),
        DohPreset("quad9", "Quad9", "https://dns.quad9.net/dns-query", listOf("9.9.9.9", "149.112.112.112")),
        DohPreset("dnssb", "DNS.SB", "https://doh.dns.sb/dns-query", listOf("185.222.222.222", "45.11.45.11")),
    )

    val IMAGE_CDN_CANDIDATES = listOf(
        "cdn-msp.jmapiproxy1.cc",
        "cdn-msp.jmapiproxy2.cc",
        "cdn-msp.jmapiproxy3.cc",
        "cdn-msp.jmapiproxy4.cc",
        "cdn-msp2.jmapiproxy1.cc",
        "cdn-msp2.jmapiproxy2.cc",
        "cdn-msp2.jmapiproxy3.cc",
        "cdn-msp3.jmapiproxy2.cc",
        "cdn-msp.jmapinodeudzn.net",
        "cdn-msp3.jmapinodeudzn.net",
        "cdn-msp.jmdanjonproxy.xyz",
        "cdn-msp.18comic.vip",
    )

    val API_DOMAIN_CANDIDATES = listOf(
        "www.cdnhjk.net",
        "www.cdngwc.cc",
        "www.cdngwc.net",
        "www.cdngwc.club",
        "www.cdnutc.me",
        "www.cdnbtd.cc",
        "www.cdnutc.cc",
        "www.cdnmhws.cc",
        "www.cdnblackmyth.club",
        "www.cdnuc.vip",
        "www.jmapibranch2.cc",
        "www.jmapinode1.cc",
        "www.jmapinode2.cc",
        "www.jmapinode3.cc",
    )

    private val BOOTSTRAP_MAP: Map<String, List<String>> = mapOf(
        "cloudflare-dns.com" to listOf("1.1.1.1", "1.0.0.1"),
        "dns.google" to listOf("8.8.8.8", "8.8.4.4"),
        "dns.alidns.com" to listOf("223.5.5.5", "223.6.6.6"),
        "doh.pub" to listOf("119.29.29.29"),
        "dns.quad9.net" to listOf("9.9.9.9", "149.112.112.112"),
        "doh.dns.sb" to listOf("185.222.222.222", "45.11.45.11"),
    )

    private val JM_CDN_HOST_REGEX = Regex(
        """^cdn-msp\d*\.(jmapi|jmdanjon|18comic|jmcomic)[a-z0-9.-]*$""",
        RegexOption.IGNORE_CASE,
    )

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var sharedPool: ConnectionPool = ConnectionPool(16, 5, TimeUnit.MINUTES)

    @Volatile
    private var _apiClient: OkHttpClient? = null

    @Volatile
    private var _imageClient: OkHttpClient? = null

    @Volatile
    private var _imageLoader: ImageLoader? = null

    private data class DnsCacheEntry(
        val addresses: List<InetAddress>,
        val expiresAtMs: Long,
        val viaDoh: Boolean,
    )

    private val dnsCache = ConcurrentHashMap<String, DnsCacheEntry>()
    private val inFlightDownloads = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    private val bootstrapDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val preset = BOOTSTRAP_MAP[hostname.lowercase()]
            if (!preset.isNullOrEmpty()) {
                return preset.mapNotNull {
                    try {
                        InetAddress.getByName(it)
                    } catch (_: Exception) {
                        null
                    }
                }.ifEmpty { Dns.SYSTEM.lookup(hostname) }
            }
            return Dns.SYSTEM.lookup(hostname)
        }
    }

    private val dohHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(bootstrapDns)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(4, 3, TimeUnit.MINUTES))
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        rebuild()
    }

    val apiClient: OkHttpClient
        get() = _apiClient ?: buildClient(useProxy = shouldProxyApi(), attachCdnInterceptor = false)
            .also { _apiClient = it }

    val imageClient: OkHttpClient
        get() = _imageClient ?: buildClient(useProxy = shouldProxyImages(), attachCdnInterceptor = true)
            .also { _imageClient = it }

    /**
     * 当用户修改网络分流、代理、DoH、HTTP/2 或缓存设置后调用，
     * 立即重建 OkHttpClient 与 Coil ImageLoader。
     */
    fun rebuild() {
        dnsCache.clear()
        val oldPool = sharedPool
        sharedPool = ConnectionPool(16, 5, TimeUnit.MINUTES)
        try {
            oldPool.evictAll()
        } catch (_: Exception) {
        }

        val newApi = buildClient(useProxy = shouldProxyApi(), attachCdnInterceptor = false)
        val newImage = buildClient(useProxy = shouldProxyImages(), attachCdnInterceptor = true)
        _apiClient = newApi
        _imageClient = newImage

        val ctx = appContext ?: return
        val newLoader = buildImageLoader(ctx, newImage)
        _imageLoader = newLoader
        Coil.setImageLoader(newLoader)
    }

    /**
     * 预热当前选中的图片 CDN 与 API 主机的 HTTP/2 + TLS 长连接池，
     * 让用户打开第一本漫画时直接复用热连接（省去 300~500ms 冷握手延迟）。
     */
    fun warmUpActiveConnections() {
        val cdn = AppSettings.activeImageCdn()
        if (!cdn.isNullOrBlank() && isValidPublicDomain(cdn)) {
            try {
                val req = Request.Builder()
                    .url("https://$cdn/")
                    .head()
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                    .build()
                imageClient.newCall(req).execute().use { /* keep connection warm in pool */ }
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 将当前 Kotlin 侧网络配置、已缓存的 DoH 解析结果与按延迟排序的健康备用 API 列表
     * 同步到 Python 桥接层（建议在 Dispatchers.IO 调用）。
     */
    fun syncToPython() {
        try {
            val dohSnapshot = collectDohSnapshotForPython()
            val fallbackDomains = DomainProbeResult.parseList(AppSettings.domainTestResults)
                .filter { it.success }
                .map { it.domain }
                .distinct()
            PythonService().configureNetwork(
                routingMode = AppSettings.routingMode,
                proxyUrl = AppSettings.proxyUrl,
                apiDomain = AppSettings.activeApiDomain().orEmpty(),
                imageCdn = AppSettings.activeImageCdn().orEmpty(),
                dohEnabled = AppSettings.dohEnabled,
                dohUrl = AppSettings.dohUrl,
                http2Enabled = AppSettings.http2Enabled,
                dohHosts = dohSnapshot,
                fallbackDomains = fallbackDomains,
            )
        } catch (_: Exception) {
        }
    }

    private fun collectDohSnapshotForPython(): Map<String, String> {
        if (!AppSettings.dohEnabled || shouldProxyApi()) return emptyMap()
        val now = System.currentTimeMillis()
        val snapshot = LinkedHashMap<String, String>()
        // Include all fresh DoH entries already in Kotlin's DNS cache
        for ((host, entry) in dnsCache) {
            if (entry.viaDoh && entry.expiresAtMs > now) {
                entry.addresses.firstOrNull()?.hostAddress?.let { ip ->
                    snapshot[host] = ip
                }
            }
        }
        // Also seed from latest probe results if they were resolved via DoH
        val recentProbes = DomainProbeResult.parseList(AppSettings.domainTestResults) +
            DomainProbeResult.parseList(AppSettings.imageCdnTestResults)
        for (p in recentProbes) {
            if (p.viaDoh && p.resolvedIp.isNotBlank() && p.domain !in snapshot) {
                snapshot[p.domain.lowercase()] = p.resolvedIp
            }
        }
        return snapshot
    }

    fun shouldProxyApi(): Boolean {
        if (AppSettings.proxyUrl.isBlank()) return false
        return when (AppSettings.routingMode) {
            AppSettings.ROUTING_PROXY_ALL,
            AppSettings.ROUTING_SPLIT_API_PROXY,
            -> true
            else -> false
        }
    }

    fun shouldProxyImages(): Boolean {
        if (AppSettings.proxyUrl.isBlank()) return false
        return when (AppSettings.routingMode) {
            AppSettings.ROUTING_PROXY_ALL,
            AppSettings.ROUTING_SPLIT_IMG_PROXY,
            -> true
            else -> false
        }
    }

    fun isOnWifi(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    /** 检查当前网络是否为计费网络（移动流量 / 热点）。 */
    fun isMetered(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        return cm.isActiveNetworkMetered
    }

    /** 根据用户的省流模式偏好和当前网络状态判断省流模式是否生效。 */
    fun isDataSaverActive(context: Context): Boolean = when (AppSettings.dataSaverMode) {
        AppSettings.DATA_SAVER_ON -> true
        AppSettings.DATA_SAVER_OFF -> false
        else -> isMetered(context)
    }

    /** 计算当前生效的阅读器滑动预加载提前页数（省流时自动收窄至最多 2 页）。 */
    fun effectivePrefetchAhead(context: Context): Int {
        val configured = AppSettings.readerPrefetchPages
        return if (isDataSaverActive(context)) minOf(2, configured) else configured
    }

    /**
     * 生成与图片 CDN 主机名无关的稳定缓存 Key（例如 `jm_img:/media/albums/12345_3x4.jpg`），
     * 防止切换或优选不同 CDN 域名后导致 Coil 内存/磁盘封面缓存全部失效重下。
     */
    fun normalizeCoverCacheKey(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return ""
        return try {
            val parsed = trimmed.toHttpUrlOrNull()
            if (parsed != null && isJmImageHost(parsed.host)) {
                "jm_img:${parsed.encodedPath}"
            } else {
                trimmed
            }
        } catch (_: Exception) {
            trimmed
        }
    }

    // ---- Cache inspection & cleanup ---------------------------------------

    fun getMemoryCacheBytes(): Long {
        return try {
            _imageLoader?.memoryCache?.size?.toLong() ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    fun getMemoryCacheMaxBytes(): Long {
        return try {
            _imageLoader?.memoryCache?.maxSize?.toLong() ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    fun clearMemoryCache() {
        try {
            _imageLoader?.memoryCache?.clear()
        } catch (_: Exception) {
        }
    }

    fun getCoverDiskCacheDir(context: Context): File =
        File(context.cacheDir, "coil_cover_cache")

    fun getCoverDiskCacheBytes(context: Context): Long {
        val dir = getCoverDiskCacheDir(context)
        if (!dir.exists()) return 0L
        var total = 0L
        dir.walkTopDown().forEach { if (it.isFile) total += it.length() }
        return total
    }

    fun clearCoverDiskCache(context: Context) {
        try {
            _imageLoader?.diskCache?.clear()
        } catch (_: Exception) {
        }
        try {
            getCoverDiskCacheDir(context).deleteRecursively()
        } catch (_: Exception) {
        }
    }

    // ---- Async direct Kotlin image downloader (HTTP/2 + DoH + CDN fallback) ----

    /**
     * 直接在 Kotlin OkHttp 协程中异步下载原图到 [targetFile]：
     * - 绕过 Python GIL 竞争并完整复用 HTTP/2 连接池、DoH 与图片 CDN 分流策略
     * - 内置并发去重（同一目标文件正在下载时，后来协程直接等待结果，绝不重复消耗流量）
     */
    suspend fun downloadImageToFile(
        url: String,
        targetFile: File,
        referer: String = "https://18comic.vip/",
    ): Boolean = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext false
        if (targetFile.isFile && targetFile.length() > 64L) return@withContext true

        val key = try {
            targetFile.canonicalPath
        } catch (_: Exception) {
            targetFile.absolutePath
        }

        val ownDeferred = CompletableDeferred<Boolean>()
        val existing = inFlightDownloads.putIfAbsent(key, ownDeferred)
        if (existing != null) {
            return@withContext existing.await()
        }

        var ok = false
        try {
            if (targetFile.isFile && targetFile.length() > 64L) {
                ok = true
                return@withContext true
            }
            val client = imageClient
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0.0.0 Mobile Safari/537.36")
                .header("Referer", referer)
                .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
                .get()
                .build()

            targetFile.parentFile?.mkdirs()
            val tmpFile = File(targetFile.parentFile, ".tmp_${targetFile.name}_${System.nanoTime()}")
            try {
                client.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext false
                    val body = resp.body ?: return@withContext false
                    body.byteStream().use { input ->
                        FileOutputStream(tmpFile).use { output ->
                            val copied = input.copyTo(output)
                            if (copied < 64L) {
                                tmpFile.delete()
                                return@withContext false
                            }
                        }
                    }
                }
                if (targetFile.exists()) targetFile.delete()
                if (!tmpFile.renameTo(targetFile)) {
                    tmpFile.copyTo(targetFile, overwrite = true)
                    tmpFile.delete()
                }
                ok = true
                true
            } catch (_: Exception) {
                tmpFile.delete()
                false
            }
        } finally {
            inFlightDownloads.remove(key, ownDeferred)
            ownDeferred.complete(ok)
        }
    }

    // ---- Visual multi-probe latency tester ---------------------------------

    /**
     * 并发探测多个 API 或图片 CDN 域名的真实延迟（支持 DoH 解析与 HTTP/2 协议检测）。
     */
    suspend fun probeHosts(
        hosts: List<String>,
        probesPerHost: Int = 3,
        isImageCdn: Boolean = false,
    ): List<DomainProbeResult> = withContext(Dispatchers.IO) {
        val cleaned = hosts
            .map { it.trim().removePrefix("https://").removePrefix("http://").substringBefore("/") }
            .filter { isValidPublicDomain(it) }
            .distinct()

        if (cleaned.isEmpty()) return@withContext emptyList()

        val useDoh = AppSettings.dohEnabled
        val useProxy = if (isImageCdn) shouldProxyImages() else shouldProxyApi()
        val protocols = if (AppSettings.http2Enabled) {
            listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
        } else {
            listOf(Protocol.HTTP_1_1)
        }

        coroutineScope {
            cleaned.map { host ->
                async(Dispatchers.IO) {
                    probeSingleHost(
                        host = host,
                        probes = probesPerHost.coerceIn(1, 5),
                        useDoh = useDoh,
                        useProxy = useProxy,
                        protocols = protocols,
                    )
                }
            }.awaitAll()
        }.sortedWith(
            compareBy<DomainProbeResult>(
                { !it.success },
                { it.avgMs ?: Double.MAX_VALUE },
            ),
        )
    }

    private fun probeSingleHost(
        host: String,
        probes: Int,
        useDoh: Boolean,
        useProxy: Boolean,
        protocols: List<Protocol>,
    ): DomainProbeResult {
        var resolvedIp = ""
        var viaDoh = false
        val fixedAddresses: List<InetAddress>? = if (!useProxy) {
            val resolved = resolveHostInternal(host, preferDoh = useDoh, allowCache = false)
            if (resolved != null) {
                resolvedIp = resolved.first.firstOrNull()?.hostAddress.orEmpty()
                viaDoh = resolved.second
                resolved.first
            } else {
                null
            }
        } else {
            null
        }

        // Reuse a dedicated per-host pool across probes: 1st request warms TLS/HTTP2,
        // subsequent requests measure real warm HTTP/2 TTFB (reflecting actual browsing latency)
        val probeClient = OkHttpClient.Builder()
            .protocols(protocols)
            .connectionPool(ConnectionPool(2, 15, TimeUnit.SECONDS))
            .connectTimeout(3500, TimeUnit.MILLISECONDS)
            .readTimeout(3500, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .apply {
                if (fixedAddresses != null) {
                    dns(object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> =
                            if (hostname.equals(host, ignoreCase = true)) fixedAddresses else Dns.SYSTEM.lookup(hostname)
                    })
                }
                if (useProxy) {
                    applyProxyConfig(this, AppSettings.proxyUrl)
                }
            }
            .build()

        val latencies = mutableListOf<Double>()
        var sawHttp2 = false

        // Warm-up handshake when taking >= 2 probes so cold TLS (3x RTT) doesn't distort warm HTTP/2 latency
        val totalRounds = if (probes >= 2) probes + 1 else 1
        repeat(totalRounds) { round ->
            val startNs = System.nanoTime()
            try {
                val req = Request.Builder()
                    .url("https://$host/")
                    .head()
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                    .build()
                probeClient.newCall(req).execute().use { resp ->
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
                    if (resp.code in 200..499) {
                        if (resp.protocol == Protocol.HTTP_2) {
                            sawHttp2 = true
                        }
                        if (totalRounds == 1 || round > 0) {
                            latencies.add(elapsedMs)
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        try {
            probeClient.connectionPool.evictAll()
        } catch (_: Exception) {
        }

        return if (latencies.isEmpty()) {
            DomainProbeResult(
                domain = host,
                resolvedIp = resolvedIp,
                viaDoh = viaDoh,
                successCount = 0,
                totalProbes = probes,
                http2Supported = false,
            )
        } else {
            DomainProbeResult(
                domain = host,
                resolvedIp = resolvedIp,
                viaDoh = viaDoh,
                minMs = (latencies.min() * 10.0).roundToInt() / 10.0,
                avgMs = (latencies.average() * 10.0).roundToInt() / 10.0,
                maxMs = (latencies.max() * 10.0).roundToInt() / 10.0,
                successCount = latencies.size,
                totalProbes = probes,
                http2Supported = sawHttp2,
            )
        }
    }

    /** 测试当前或指定 DoH 服务器是否可用，并返回解析耗时与示例 IP。 */
    suspend fun testDohEndpoint(dohUrl: String = AppSettings.dohUrl): DohTestResult =
        withContext(Dispatchers.IO) {
            val cleaned = dohUrl.trim()
            if (!cleaned.startsWith("https://")) {
                return@withContext DohTestResult(false, 0, "", "DoH 地址必须以 https:// 开头")
            }
            val startNs = System.nanoTime()
            val ips = queryDoh(cleaned, "www.cdngwc.net")
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            if (!ips.isNullOrEmpty()) {
                DohTestResult(
                    ok = true,
                    latencyMs = elapsedMs.coerceAtLeast(1L),
                    resolvedIp = ips.first().hostAddress.orEmpty(),
                )
            } else {
                DohTestResult(
                    ok = false,
                    latencyMs = elapsedMs,
                    resolvedIp = "",
                    error = "DoH 查询失败或超时",
                )
            }
        }

    // ---- Internal OkHttp & Coil builders -----------------------------------

    private fun buildClient(
        useProxy: Boolean,
        attachCdnInterceptor: Boolean,
    ): OkHttpClient {
        val protocols = if (AppSettings.http2Enabled) {
            listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
        } else {
            listOf(Protocol.HTTP_1_1)
        }

        // 针对单图片 CDN 主机放开单主机并发至 12（HTTP/2 单条 TCP 连接多路复用，不增加握手开销）
        val customDispatcher = Dispatcher().apply {
            maxRequests = if (attachCdnInterceptor) 48 else 24
            maxRequestsPerHost = if (attachCdnInterceptor) 12 else 8
        }

        return OkHttpClient.Builder()
            .dispatcher(customDispatcher)
            .protocols(protocols)
            .connectionPool(sharedPool)
            .retryOnConnectionFailure(true)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .dns(SmartDohDns())
            .apply {
                if (useProxy) {
                    applyProxyConfig(this, AppSettings.proxyUrl)
                }
                if (attachCdnInterceptor) {
                    addInterceptor(ImageCdnFallbackInterceptor())
                }
            }
            .build()
    }

    private fun buildImageLoader(context: Context, okHttpClient: OkHttpClient): ImageLoader {
        val builder = ImageLoader.Builder(context)
            .okHttpClient(okHttpClient)
            .respectCacheHeaders(false)
            .crossfade(true)
            .components {
                // minSdk=29 >= 28: ImageDecoderDecoder handles animated GIF, animated WebP, HEIF, and AVIF (API 31+)
                add(ImageDecoderDecoder.Factory())
            }

        if (AppSettings.memCacheEnabled) {
            // Safe upper bound: never exceed 40% of app max heap to avoid OOM
            val maxHeapBytes = Runtime.getRuntime().maxMemory()
            val safeCapBytes = (maxHeapBytes * 0.40).toLong().coerceAtLeast(32L * 1024L * 1024L)
            val desiredBytes = AppSettings.memCacheMaxMb.toLong() * 1024L * 1024L
            val finalMemBytes = desiredBytes.coerceAtMost(safeCapBytes).toInt()
            builder.memoryCache {
                MemoryCache.Builder(context)
                    .maxSizeBytes(finalMemBytes)
                    .build()
            }
        } else {
            builder.memoryCache { null }
        }

        if (AppSettings.coverDiskCacheEnabled) {
            val diskBytes = AppSettings.coverDiskCacheMaxMb.toLong() * 1024L * 1024L
            builder.diskCache {
                DiskCache.Builder()
                    .directory(getCoverDiskCacheDir(context))
                    .maxSizeBytes(diskBytes)
                    .build()
            }
        } else {
            builder.diskCache { null }
        }

        return builder.build()
    }

    private fun applyProxyConfig(builder: OkHttpClient.Builder, rawProxy: String) {
        val trimmed = rawProxy.trim()
        if (trimmed.isEmpty()) return
        try {
            val uri = URI(trimmed)
            val host = uri.host ?: return
            val port = if (uri.port > 0) uri.port else when (uri.scheme?.lowercase()) {
                "socks5", "socks5h" -> 1080
                else -> 8080
            }
            val type = when (uri.scheme?.lowercase()) {
                "socks5", "socks5h" -> Proxy.Type.SOCKS
                "http", "https" -> Proxy.Type.HTTP
                else -> return
            }
            builder.proxy(Proxy(type, InetSocketAddress.createUnresolved(host, port)))
            val userInfo = uri.userInfo
            if (!userInfo.isNullOrBlank() && type == Proxy.Type.HTTP) {
                val parts = userInfo.split(":", limit = 2)
                val user = parts[0]
                val pass = parts.getOrElse(1) { "" }
                val cred = Credentials.basic(user, pass)
                builder.proxyAuthenticator { _, response ->
                    response.request.newBuilder()
                        .header("Proxy-Authorization", cred)
                        .build()
                }
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 图片 CDN 域名重写与故障自动切换拦截器：
     * 1. 若用户选定了优选图片 CDN，自动重写封面/漫画图请求主机。
     * 2. 若当前 CDN 失败或返回 5xx/403，自动轮询最多 2 个备用 CDN 线路。
     */
    private class ImageCdnFallbackInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val original = chain.request()
            val origHost = original.url.host
            if (!isJmImageHost(origHost)) {
                return chain.proceed(original)
            }

            val preferred = AppSettings.activeImageCdn()
            val candidates = LinkedHashSet<String>()
            if (!preferred.isNullOrBlank() && isValidPublicDomain(preferred)) {
                candidates.add(preferred)
            }
            candidates.add(origHost)
            IMAGE_CDN_CANDIDATES.forEach { candidates.add(it) }

            var lastException: IOException? = null
            var lastResponse: Response? = null
            var attempts = 0
            var notFoundRetries = 0

            for (host in candidates) {
                if (attempts >= 3) break
                attempts++
                val req = if (host.equals(origHost, ignoreCase = true)) {
                    original
                } else {
                    val newUrl = original.url.newBuilder().host(host).build()
                    original.newBuilder().url(newUrl).build()
                }
                try {
                    lastResponse?.close()
                    val resp = chain.proceed(req)
                    if (resp.isSuccessful || resp.code == 304) {
                        return resp
                    }
                    lastResponse = resp
                    // 404 资源缺失最多跨 1 个备用 CDN 复核，避免对真正不存在的封面/图片浪费 3 倍额度
                    if (resp.code == 404) {
                        notFoundRetries++
                        if (notFoundRetries >= 2) return resp
                        continue
                    }
                    if (resp.code !in listOf(403, 429, 500, 502, 503, 504)) {
                        return resp
                    }
                } catch (e: IOException) {
                    lastException = e
                }
            }

            lastResponse?.let { return it }
            throw lastException ?: IOException("All image CDNs failed for $origHost")
        }
    }

    private fun isJmImageHost(host: String): Boolean {
        if (JM_CDN_HOST_REGEX.matches(host)) return true
        val custom = AppSettings.customImageCdn.trim()
        if (custom.isNotEmpty() && host.equals(custom, ignoreCase = true)) return true
        return IMAGE_CDN_CANDIDATES.any { it.equals(host, ignoreCase = true) }
    }

    // ---- Smart DoH DNS implementation (RFC 8484 wire + JSON fallback) ------

    private class SmartDohDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val resolved = resolveHostInternal(
                hostname = hostname,
                preferDoh = AppSettings.dohEnabled,
                allowCache = true,
            )
            return resolved?.first ?: throw UnknownHostException("Unable to resolve $hostname")
        }
    }

    private fun resolveHostInternal(
        hostname: String,
        preferDoh: Boolean,
        allowCache: Boolean,
    ): Pair<List<InetAddress>, Boolean>? {
        val host = hostname.trim().lowercase()
        if (host.isEmpty()) return null

        // Literal IP address
        if (host.matches(Regex("""^\d{1,3}(\.\d{1,3}){3}$""")) || host.contains(":")) {
            return try {
                listOf(InetAddress.getByName(host)) to false
            } catch (_: Exception) {
                null
            }
        }

        val now = System.currentTimeMillis()
        if (allowCache) {
            val cached = dnsCache[host]
            if (cached != null && cached.expiresAtMs > now && cached.viaDoh == preferDoh) {
                return cached.addresses to cached.viaDoh
            }
        }

        if (preferDoh) {
            val dohIps = queryDoh(AppSettings.dohUrl, host)
            if (!dohIps.isNullOrEmpty()) {
                dnsCache[host] = DnsCacheEntry(dohIps, now + 5 * 60 * 1000L, viaDoh = true)
                return dohIps to true
            }
        }

        return try {
            val rawSys = Dns.SYSTEM.lookup(host)
            // EhViewer-style IPv4 preference: bypass broken/throttled IPv6 routes on image CDNs
            val v4 = rawSys.filterIsInstance<Inet4Address>()
            val sys = when {
                isJmImageHost(host) && v4.isNotEmpty() -> v4
                v4.isNotEmpty() -> v4 + rawSys.filter { it !is Inet4Address }
                else -> rawSys
            }
            if (sys.isNotEmpty()) {
                dnsCache[host] = DnsCacheEntry(sys, now + 2 * 60 * 1000L, viaDoh = false)
                sys to false
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun queryDoh(dohUrl: String, hostname: String): List<InetAddress>? {
        val url = dohUrl.trim()
        if (!url.startsWith("https://")) return null

        // AliDNS /resolve and custom JSON endpoints prefer DNS-JSON first; /dns-query prefers RFC 8484 wire first
        val preferJson = url.contains("/resolve") || url.contains("/parse")
        val first = if (preferJson) queryDohJson(url, hostname) else queryDohWire(url, hostname)
        if (!first.isNullOrEmpty()) return first
        return if (preferJson) queryDohWire(url, hostname) else queryDohJson(url, hostname)
    }

    private fun queryDohJson(dohUrl: String, hostname: String): List<InetAddress>? {
        return try {
            val httpUrl = dohUrl.toHttpUrlOrNull()?.newBuilder()
                ?.addQueryParameter("name", hostname)
                ?.addQueryParameter("type", "A")
                ?.build() ?: return null
            val req = Request.Builder()
                .url(httpUrl)
                .header("Accept", "application/dns-json")
                .get()
                .build()
            dohHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val json = JSONObject(body)
                val answers = json.optJSONArray("Answer") ?: return null
                val result = mutableListOf<InetAddress>()
                for (i in 0 until answers.length()) {
                    val rec = answers.optJSONObject(i) ?: continue
                    if (rec.optInt("type", 0) == 1) {
                        val ip = rec.optString("data", "").trim()
                        if (ip.isNotEmpty()) {
                            try {
                                result.add(InetAddress.getByName(ip))
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
                result.takeIf { it.isNotEmpty() }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun queryDohWire(dohUrl: String, hostname: String): List<InetAddress>? {
        return try {
            val wireQuery = buildDnsQueryPacket(hostname) ?: return null
            val mediaType = "application/dns-message".toMediaType()
            val req = Request.Builder()
                .url(dohUrl)
                .header("Accept", "application/dns-message")
                .post(wireQuery.toRequestBody(mediaType))
                .build()
            dohHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    // Some endpoints prefer GET ?dns=<base64url>
                    return queryDohWireGet(dohUrl, wireQuery)
                }
                val bytes = resp.body?.bytes() ?: return null
                parseDnsARecords(bytes).takeIf { it.isNotEmpty() }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun queryDohWireGet(dohUrl: String, wireQuery: ByteArray): List<InetAddress>? {
        return try {
            val encoded = Base64.encodeToString(
                wireQuery,
                Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP,
            )
            val httpUrl = dohUrl.toHttpUrlOrNull()?.newBuilder()
                ?.addQueryParameter("dns", encoded)
                ?.build() ?: return null
            val req = Request.Builder()
                .url(httpUrl)
                .header("Accept", "application/dns-message")
                .get()
                .build()
            dohHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                parseDnsARecords(bytes).takeIf { it.isNotEmpty() }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun buildDnsQueryPacket(hostname: String): ByteArray? {
        val labels = hostname.trim('.').split('.')
        if (labels.isEmpty()) return null
        val out = ByteArrayOutputStream()
        // Header: ID=0, Flags=0x0100 (RD=1), QDCOUNT=1, AN=0, NS=0, AR=0
        out.write(byteArrayOf(0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        for (label in labels) {
            val b = label.toByteArray(Charsets.US_ASCII)
            if (b.isEmpty() || b.size > 63) return null
            out.write(b.size)
            out.write(b)
        }
        out.write(0) // root terminator
        out.write(byteArrayOf(0, 1, 0, 1)) // QTYPE=A (1), QCLASS=IN (1)
        return out.toByteArray()
    }

    private fun parseDnsARecords(packet: ByteArray): List<InetAddress> {
        if (packet.size < 12) return emptyList()
        val qdCount = ((packet[4].toInt() and 0xFF) shl 8) or (packet[5].toInt() and 0xFF)
        val anCount = ((packet[6].toInt() and 0xFF) shl 8) or (packet[7].toInt() and 0xFF)
        if (anCount <= 0) return emptyList()

        var pos = 12
        fun skipName(start: Int): Int {
            var p = start
            var steps = 0
            while (p < packet.size && steps < 128) {
                val len = packet[p].toInt() and 0xFF
                if (len == 0) return p + 1
                if ((len and 0xC0) == 0xC0) return p + 2
                p += 1 + len
                steps++
            }
            return packet.size
        }

        repeat(qdCount) {
            pos = skipName(pos)
            pos += 4 // QTYPE + QCLASS
        }

        val result = mutableListOf<InetAddress>()
        repeat(anCount) {
            if (pos >= packet.size) return result
            pos = skipName(pos)
            if (pos + 10 > packet.size) return result
            val type = ((packet[pos].toInt() and 0xFF) shl 8) or (packet[pos + 1].toInt() and 0xFF)
            val rdLen = ((packet[pos + 8].toInt() and 0xFF) shl 8) or (packet[pos + 9].toInt() and 0xFF)
            pos += 10
            if (pos + rdLen > packet.size) return result
            if (type == 1 && rdLen == 4) {
                try {
                    val addr = packet.copyOfRange(pos, pos + 4)
                    result.add(InetAddress.getByAddress(addr))
                } catch (_: Exception) {
                }
            }
            pos += rdLen
        }
        return result
    }

    fun isValidPublicDomain(domain: String): Boolean {
        val host = domain.trim().lowercase()
        if (host.length !in 3..253) return false
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".internal")) {
            return false
        }
        return Regex("""^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$""").matches(host)
    }
}
