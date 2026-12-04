package io.neta.music.data.lx

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

internal data class LxCatalogState(
    val sources: List<LxBuiltinSource> = emptyList(),
    val generatedAt: String = "",
    val loading: Boolean = false,
    val error: String = "",
)

/** 仅同步目录元数据。脚本仍由用户在内置页选择后导入。 */
internal class LxHubCatalog(context: Context) {
    @Serializable
    private data class Feed(val generatedAt: String, val items: List<Item>)

    @Serializable
    private data class Item(
        val name: String, val url: String, val status: String = "", val sha256: String = "",
        val platforms: List<String> = emptyList(), val version: String = "",
        val platStatus: Map<String, PlatformCheck>? = null,
    )

    @Serializable
    private data class PlatformCheck(val status: String = "", val lossless: String? = null, val message: String = "")

    private val prefs by lazy { context.getSharedPreferences("lx_hub_catalog", Context.MODE_PRIVATE) }
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(LxCatalogState())
    val state = mutableState.asStateFlow()

    suspend fun refresh(force: Boolean = false) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val cached = prefs.getString("feed", null)?.let { text ->
                runCatching { json.decodeFromString<Feed>(text).toState() }.getOrNull()
            }
            val age = System.currentTimeMillis() - prefs.getLong("checkedAt", 0)
            if (!force && cached != null && age in 0 until REFRESH_MS) {
                mutableState.value = cached
                return@withLock
            }
            val previous = cached ?: mutableState.value
            mutableState.value = previous.copy(loading = true, error = "")
            try {
                val request = Request.Builder().url("https://zlyon.github.io/lx-hub/data.json").build()
                val feed = client.newCall(request).execute().use { response ->
                    check(response.isSuccessful) { "HTTP ${response.code}" }
                    val source = response.body.source()
                    check(!source.request(MAX_FEED_BYTES + 1)) { "目录文件过大" }
                    json.decodeFromString<Feed>(source.readUtf8())
                }
                val updated = feed.toState()
                prefs.edit().putString("feed", json.encodeToString(feed))
                    .putLong("checkedAt", System.currentTimeMillis()).apply()
                mutableState.value = updated
            } catch (error: CancellationException) {
                mutableState.value = previous.copy(loading = false)
                throw error
            } catch (error: Exception) {
                mutableState.value = previous.copy(loading = false, error = "目录更新失败（${error.localizedMessage ?: "网络异常"}）")
            }
        }
    }

    private fun Feed.toState(): LxCatalogState {
        require(generatedAt.isNotBlank()) { "缺少目录日期" }
        val sources = items.mapNotNull { item ->
            val url = item.url.toHttpUrlOrNull() ?: return@mapNotNull null
            if (item.status != "ok" || item.name.isBlank() || !HASH.matches(item.sha256) ||
                !url.isHttps || url.host != "raw.githubusercontent.com" || url.port != 443 ||
                url.username.isNotEmpty() || url.password.isNotEmpty()) return@mapNotNull null
            val checks = item.platStatus.orEmpty().filterKeys { it in LxPlatform.labels && it != "local" }
            val usable = checks.filterValues { it.status == "usable" }
            val reports = checks.mapValues { (_, check) ->
                val status = when (check.status) {
                    "usable" -> "取歌成功"
                    "failed" -> "取歌失败"
                    else -> "待验证"
                }
                val quality = when (check.lossless) {
                    "matched" -> "24bit+ FLAC"
                    "degraded" -> "16bit FLAC"
                    "mismatch" -> "音质不符"
                    "refused" -> "无损请求失败"
                    else -> ""
                }
                listOf(status, check.message.take(160), quality).filter { it.isNotBlank() }.joinToString(" · ")
            }
            val highRes = usable.filterValues { it.lossless == "matched" }.keys
            val cdQuality = usable.filterValues { it.lossless == "degraded" }.keys
            fun names(keys: Set<String>) = keys.mapNotNull(LxPlatform.labels::get).joinToString("、")
            val detail = listOfNotNull(
                if (usable.isNotEmpty()) "${usable.size} 个平台实测可用 · ${names(usable.keys)}"
                else if (checks.isNotEmpty()) "0 个平台实测可用"
                else "平台待验证 · ${item.platforms.joinToString("、")}",
                highRes.takeIf { it.isNotEmpty() }?.let { "24bit+ FLAC · ${names(it)}" },
                cdQuality.takeIf { it.isNotEmpty() }?.let { "16bit FLAC · ${names(it)}" },
                item.version.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            LxBuiltinSource(item.name, url.toString(), detail, item.sha256, usable.size,
                highRes.size + cdQuality.size, highRes.size, reports, usable.keys)
        }.filter { it.testedPlatforms > 0 }.sortedWith(compareByDescending<LxBuiltinSource> { it.testedPlatforms }
            .thenByDescending { it.losslessPlatforms }.thenByDescending { it.hiResPlatforms })
            .distinctBy { it.url }.distinctBy { it.hash }
        return LxCatalogState(sources, generatedAt)
    }

    private companion object {
        const val REFRESH_MS = 6 * 60 * 60 * 1000L
        const val MAX_FEED_BYTES = 4 * 1024 * 1024L
        val HASH = Regex("[0-9a-f]{64}")
        val client = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()
    }
}
