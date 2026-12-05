package io.neta.music.data.lx

import android.content.Context
import android.os.SystemClock
import io.neta.music.data.CdnMirrors
import io.neta.music.data.Song
import io.neta.music.data.native.PlayableStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

object LxSources : LxPlayback {
    private data class EngineEntry(val hash: String, val engine: LxScriptEngine)
    private data class AttemptKey(val songKey: String, val scriptId: String, val scriptHash: String, val quality: String)
    private data class AttemptResult(val scriptId: String, val playback: LxPlaybackResult?)

    private const val HEAD_START_MS = 1_500L
    private const val ATTEMPT_TIMEOUT_MS = 15_000L
    private const val RETRY_AFTER_MS = 60_000L
    private const val MAX_ACTIVE_ATTEMPTS = 2
    private const val MAX_RECENT_FAILURES = 128

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()
    private val engines = ConcurrentHashMap<String, EngineEntry>()
    private val engineLocks = ConcurrentHashMap<String, Mutex>()
    private val importMutex = Mutex()
    private val notices = MutableStateFlow<List<LxUpdateNotice>>(emptyList())
    private val configurationGeneration = AtomicLong(0)
    private val failedLock = Any()
    private val failedScripts = LinkedHashMap<String, MutableSet<String>>()
    private val recentFailures = LinkedHashMap<AttemptKey, Long>()
    private val mirrors by lazy { appContext?.let { CdnMirrors.load(it) }.orEmpty() }

    @Volatile
    private var store: LxSourceStore? = null
    @Volatile
    private var appContext: Context? = null

    val updateNotices: StateFlow<List<LxUpdateNotice>> = notices.asStateFlow()
    val records: StateFlow<List<LxSourceRecord>> get() = requireStore().records
    override val generation: Long get() = configurationGeneration.get()

    fun attach(context: Context) {
        if (store != null) return
        synchronized(this) {
            if (store == null) {
                appContext = context.applicationContext
                store = LxSourceStore(context.applicationContext)
            }
        }
    }

    override fun supports(providerId: String): Boolean {
        val source = LxPlatform.sourceKey(providerId) ?: return false
        return store?.records?.value.orEmpty().any {
            it.enabled && it.capabilities[source]?.actions?.contains("musicUrl") == true
        }
    }

    override suspend fun resolve(song: Song, quality: String): PlayableStream? =
        resolve(listOf(song), quality)?.stream

    @OptIn(ExperimentalCoroutinesApi::class)
    override suspend fun resolve(songs: List<Song>, quality: String): LxPlaybackResult? {
        val sourceStore = store ?: return null
        val generation = configurationGeneration.get()
        fun keyFor(record: LxSourceRecord, songKey: String) = AttemptKey(songKey, record.id, record.scriptHash, quality)
        val (failures, suppressed) = synchronized(failedLock) {
            val now = SystemClock.elapsedRealtime()
            recentFailures.values.removeAll { it <= now }
            failedScripts.mapValues { it.value.toSet() } to recentFailures.keys.toSet()
        }
        val attempts = orderedLxAttempts(sourceStore.records.value, songs) { songKey, recordId ->
            failures[songKey]?.contains(recordId) == true
        }.filterNot { (record, song) -> keyFor(record, song.key) in suppressed }.toMutableList()
        if (attempts.isEmpty()) return null

        return coroutineScope {
            val jobs = mutableListOf<Job>()
            val results = Channel<AttemptResult>(Channel.UNLIMITED)
            val activeScripts = mutableSetOf<String>()
            var lastStartedAt = 0L

            fun start(attemptIndex: Int) {
                val (record, song) = attempts.removeAt(attemptIndex)
                activeScripts += record.id
                lastStartedAt = SystemClock.elapsedRealtime()
                jobs += launch {
                    val playback = withTimeoutOrNull(ATTEMPT_TIMEOUT_MS) {
                        try {
                            LxPlaybackResult(song, resolveFrom(record, song, quality).stream)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            null
                        }
                    }
                    ensureActive()
                    if (playback == null) synchronized(failedLock) {
                        if (configurationGeneration.get() == generation) {
                            recentFailures[keyFor(record, song.key)] = SystemClock.elapsedRealtime() + RETRY_AFTER_MS
                            while (recentFailures.size > MAX_RECENT_FAILURES) {
                                recentFailures.remove(recentFailures.keys.first())
                            }
                        }
                    }
                    results.send(AttemptResult(record.id, playback))
                }
            }

            try {
                start(0)
                while (activeScripts.isNotEmpty()) {
                    val nextIndex = attempts.indexOfFirst { (record, _) -> record.id !in activeScripts }
                    val canStart = nextIndex >= 0 && activeScripts.size < MAX_ACTIVE_ATTEMPTS
                    val remaining = HEAD_START_MS - (SystemClock.elapsedRealtime() - lastStartedAt)
                    val result = when {
                        !canStart -> results.receive()
                        remaining <= 0 -> results.tryReceive().getOrNull()
                        else -> select<AttemptResult?> {
                            results.onReceive { it }
                            onTimeout(remaining) { null }
                        }
                    }
                    if (result != null) {
                        activeScripts -= result.scriptId
                        result.playback?.let {
                            return@coroutineScope it.takeIf { configurationGeneration.get() == generation }
                        }
                    }
                    if (activeScripts.isEmpty() && attempts.isNotEmpty()) {
                        start(0)
                    } else if (result == null && canStart) {
                        start(nextIndex)
                    }
                }
                null
            } finally {
                jobs.forEach { it.cancel() }
                results.cancel()
            }
        }
    }

    suspend fun importOnline(url: String): LxSourceRecord {
        val normalized = normalizeUrl(url)
        val script = downloadScript(normalized)
        return importScript(script, normalized)
    }

    suspend fun importLocal(script: String, replaceId: String? = null): LxSourceRecord =
        importScript(script, "", replaceId)

    suspend fun update(record: LxSourceRecord): LxSourceRecord {
        require(record.sourceUrl.isNotBlank()) { "本地导入的音源请用“替换”选择新脚本" }
        val script = downloadScript(record.sourceUrl)
        return importScript(script, record.sourceUrl, record.id)
    }

    /** 首次冷启动自动导入内置音源：跳过已存在项、尊重数量上限，单个失败继续；结果供一次性标记判定。 */
    suspend fun importBuiltinAll(): BuiltinImportSummary {
        var imported = 0
        var existing = 0
        var skipped = 0
        var failed = 0
        for (source in LxBuiltinSources.all) {
            val records = requireStore().records.value
            if (records.any { it.sourceUrl == source.url }) {
                existing++
                continue
            }
            if (records.size >= MAX_LX_SOURCES) {
                skipped++
                continue
            }
            try {
                importOnline(source.url)
                imported++
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                failed++
            }
        }
        return BuiltinImportSummary(imported, existing, skipped, failed)
    }

    suspend fun setEnabled(id: String, enabled: Boolean) = importMutex.withLock {
        requireStore().setEnabled(id, enabled)
        if (!enabled) closeEngine(id)
        bumpGeneration()
    }

    suspend fun move(id: String, delta: Int) = importMutex.withLock {
        requireStore().move(id, delta)
        bumpGeneration()
    }

    suspend fun delete(id: String) = importMutex.withLock {
        closeEngine(id)
        engineLocks.remove(id)
        requireStore().delete(id)
        bumpGeneration()
    }

    fun dismissUpdateNotice(sourceId: String) {
        notices.update { current -> current.filterNot { it.sourceId == sourceId } }
    }

    fun reportPlaybackFailure(song: Song) {
        val id = song.extra["lx_source_id"] ?: return
        synchronized(failedLock) {
            val failures = failedScripts.getOrPut(song.key) { mutableSetOf() }
            failures += id
            while (failedScripts.size > 64) failedScripts.remove(failedScripts.keys.first())
        }
    }

    fun clearPlaybackFailures(songKey: String) {
        synchronized(failedLock) { failedScripts.remove(songKey) }
    }

    /** 设置页的“测试”会额外读取真实媒体，避免把 example.invalid 之类的字符串当成成功。 */
    suspend fun probeStream(stream: PlayableStream): String = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(stream.url)
            .header("Range", "bytes=0-2047")
            .header("Accept", "*/*")
            .build()
        val probeClient = client.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()
        probeClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("媒体地址返回 HTTP ${response.code}")
            val type = response.header("Content-Type").orEmpty()
            if (type.contains("text/html", true) || type.contains("json", true)) {
                throw IllegalStateException("媒体地址返回的是 ${type.substringBefore(';')}，不是音频")
            }
            if (response.body.byteStream().read() < 0) throw IllegalStateException("媒体地址返回了空内容")
            "HTTP ${response.code}" + (type.substringBefore(';').takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty())
        }
    }

    suspend fun resolveFrom(record: LxSourceRecord, song: Song, audioQuality: String = "auto"): LxResolvedStream {
        val source = LxPlatform.sourceKey(song.source)
            ?: throw IllegalArgumentException("这个平台不能使用落雪音源")
        val capability = record.capabilities[source]
            ?: throw IllegalArgumentException("${record.name} 不支持 ${LxPlatform.labels[source] ?: song.source}")
        require("musicUrl" in capability.actions) { "${record.name} 没有声明取流能力" }
        val qualities = if (source == "local") listOf<String?>(null) else LxProtocol.preferredQualities(capability, audioQuality).map { it as String? }
        require(qualities.isNotEmpty()) { "${record.name} 不支持请求的音质" }
        val engine = engineFor(record)
        val errors = mutableListOf<String>()
        for (quality in qualities) {
            try {
                val url = engine.musicUrl(source, quality, song)
                return LxResolvedStream(record, quality.orEmpty(), LxProtocol.stream(url, quality.orEmpty(), record))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                errors += "${quality ?: "默认"}：${error.readableMessage()}"
                if (engine.isClosed) break
            }
        }
        throw IllegalStateException(errors.joinToString("；").take(800).ifBlank { "脚本没有返回播放地址" })
    }

    private suspend fun importScript(script: String, sourceUrl: String, replaceId: String? = null): LxSourceRecord {
        val metadata = LxScriptHeaders.parse(script)
        val hash = script.sha256()
        return importMutex.withLock {
            val sourceStore = requireStore()
            if (replaceId != null) require(sourceStore.get(replaceId) != null) { "音源已删除，停止更新" }
            val existing = if (replaceId != null) {
                sourceStore.get(replaceId)
            } else {
                sourceUrl.takeIf { it.isNotBlank() }?.let(sourceStore::findByUrl)
                    ?: sourceStore.records.value.firstOrNull { it.scriptHash == hash }
            }
            if (existing != null && existing.scriptHash == hash && existing.sourceUrl == sourceUrl && replaceId == null) {
                return@withLock existing
            }
            val now = System.currentTimeMillis()
            val candidate = LxSourceRecord(
                id = existing?.id ?: "lx_${UUID.randomUUID().toString().replace("-", "")}",
                name = metadata.name,
                description = metadata.description,
                version = metadata.version,
                author = metadata.author,
                homepage = metadata.homepage,
                sourceUrl = sourceUrl,
                scriptHash = hash,
                enabled = existing?.enabled ?: true,
                importedAt = existing?.importedAt ?: now,
                updatedAt = now,
            )
            val engine = newEngine(candidate, script)
            val capabilities = try {
                engine.start()
            } finally {
                engine.close()
            }
            val saved = candidate.copy(capabilities = capabilities)
            sourceStore.save(saved, script)
            closeEngine(saved.id)
            bumpGeneration()
            saved
        }
    }

    private suspend fun engineFor(record: LxSourceRecord): LxScriptEngine {
        engines[record.id]?.takeIf { it.hash == record.scriptHash && !it.engine.isClosed }?.let { return it.engine }
        val mutex = engineLocks.getOrPut(record.id) { Mutex() }
        return mutex.withLock {
            engines[record.id]?.takeIf { it.hash == record.scriptHash && !it.engine.isClosed }?.let { return@withLock it.engine }
            val script = requireStore().readScript(record.id)
            val engine = newEngine(record, script)
            try {
                engine.start()
            } catch (error: Throwable) {
                engine.close()
                throw error
            }
            val current = requireStore().get(record.id)
            if (current == null || current.scriptHash != record.scriptHash || (!current.enabled && record.enabled)) {
                engine.close()
                throw IllegalStateException("音源已在初始化期间被更新或关闭")
            }
            engines.put(record.id, EngineEntry(record.scriptHash, engine))?.takeIf { it.engine != engine }?.engine?.close()
            engine
        }
    }

    private fun newEngine(record: LxSourceRecord, script: String): LxScriptEngine = LxScriptEngine(
        appContext = appContext ?: throw IllegalStateException("自定义音源尚未初始化"),
        sourceId = record.id,
        metadata = LxScriptMetadata(record.name, record.description, record.version, record.author, record.homepage),
        rawScript = script,
        client = client,
        onUpdateNotice = { notice ->
            notices.update { current -> current.filterNot { it.sourceId == notice.sourceId } + notice }
        },
    )

    private suspend fun closeEngine(id: String) {
        val lock = engineLocks[id]
        if (lock == null) {
            engines.remove(id)?.engine?.close()
        } else {
            lock.withLock { engines.remove(id)?.engine?.close() }
        }
    }

    private fun bumpGeneration() {
        configurationGeneration.incrementAndGet()
        synchronized(failedLock) {
            failedScripts.clear()
            recentFailures.clear()
        }
    }

    /** GitHub 直链在多数车机网络上不可达：先按 cdn-providers.json 线路逐条回退，全部失败再直连兜底一次。 */
    private suspend fun downloadScript(url: String): String {
        val host = url.toHttpUrl().host
        if (host != "raw.githubusercontent.com" && host != "github.com") return download(url)
        var lastError: Throwable? = null
        for (mirror in mirrors) {
            try {
                return download(CdnMirrors.url(mirror, url))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                lastError = error
            }
        }
        try {
            return download(url)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            lastError = error
        }
        val detail = lastError?.message?.lineSequence()?.firstOrNull().orEmpty()
        throw IllegalStateException("所有下载线路均不可用${if (detail.isBlank()) "" else "：$detail"}")
    }

    private suspend fun download(url: String): String = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url).header("Accept", "text/javascript,text/plain,*/*").build())
            .execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException("下载失败：HTTP ${response.code}")
                val body = response.body
                if (body.contentLength() > MAX_SCRIPT_BYTES) throw IllegalStateException("脚本超过 2 MB，无法导入")
                val bytes = body.byteStream().use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > MAX_SCRIPT_BYTES) throw IllegalStateException("脚本超过 2 MB，无法导入")
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }
                decodeUtf8(bytes)
            }
    }

    private fun normalizeUrl(value: String): String {
        var url = value.trim()
        if (url.isNotBlank() && !url.contains("://")) url = "https://$url"
        require(url.startsWith("https://") || url.startsWith("http://")) { "请输入 HTTP/HTTPS 脚本地址" }
        require(url.length <= 8192) { "脚本地址过长" }
        return url.toHttpUrl().toString()
    }

    private fun requireStore(): LxSourceStore = store ?: throw IllegalStateException("自定义音源尚未初始化")
}

internal fun decodeUtf8(bytes: ByteArray): String = try {
    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()
} catch (_: CharacterCodingException) {
    throw IllegalArgumentException("脚本必须使用 UTF-8 编码")
}

internal fun String.sha256(): String = MessageDigest.getInstance("SHA-256").digest(toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }
