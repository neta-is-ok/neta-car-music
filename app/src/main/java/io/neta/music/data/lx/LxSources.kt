package io.neta.music.data.lx

import io.neta.music.MyMusicApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import android.content.Context
import io.neta.music.data.CdnMirrors
import io.neta.music.data.Song
import io.neta.music.data.native.PlayableStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()
    private val engines = ConcurrentHashMap<String, EngineEntry>()
    private val engineLocks = ConcurrentHashMap<String, Mutex>()
    private val migrationMutex = Mutex()
    private val importMutex = Mutex()
    private val notices = MutableStateFlow<List<LxUpdateNotice>>(emptyList())
    private val configurationGeneration = AtomicLong(0)
    private val failedLock = Any()
    private val failedScripts = LinkedHashMap<String, MutableSet<String>>()
    private val mirrors by lazy { appContext?.let { CdnMirrors.load(it) }.orEmpty() }

    @Volatile
    private var store: LxSourceStore? = null
    @Volatile
    private var appContext: Context? = null

    val updateNotices: StateFlow<List<LxUpdateNotice>> = notices.asStateFlow()
    internal lateinit var hub: LxHubCatalog
        private set
    val autoSelect: StateFlow<Boolean> get() = requireStore().autoSelect
    val records: StateFlow<List<LxSourceRecord>> get() = requireStore().records
    override val generation: Long get() = configurationGeneration.get()

    fun attach(context: Context) {
        if (store != null) return
        synchronized(this) {
            if (store == null) {
                appContext = context.applicationContext
                hub = LxHubCatalog(context.applicationContext)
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

    override suspend fun resolve(songs: List<Song>, quality: String): LxPlaybackResult? {
        val sourceStore = store ?: return null
        val failures = synchronized(failedLock) { failedScripts.mapValues { it.value.toSet() } }
        val attempts = orderedLxAttempts(sourceStore.records.value, songs) { songKey, recordId ->
            failures[songKey]?.contains(recordId) == true
        }
        for ((record, song) in attempts) {
            try {
                return LxPlaybackResult(song, resolveFrom(record, song, quality, engineFor(record)) { it.stream })
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                // 当前脚本无法处理这首歌时，先让它尝试其余匹配歌曲，再进入下一个脚本。
            }
        }
        return null
    }

    suspend fun importOnline(url: String): LxSourceRecord {
        val normalized = normalizeUrl(url)
        val script = downloadScript(normalized)
        return importScript(script)
    }

    suspend fun importBuiltin(source: LxBuiltinSource): LxSourceRecord {
        val url = normalizeUrl(source.url)
        val script = downloadScript(url, source.hash)
        return importScript(script)
    }

    suspend fun importLocal(script: String, replaceId: String? = null): LxSourceRecord =
        importScript(script, replaceId)

    suspend fun update(record: LxSourceRecord): LxSourceRecord {
        require(record.sourceUrl.isNotBlank()) { "本地导入的音源请用“替换”选择新脚本" }
        val source = hub.state.value.sources.firstOrNull { it.url == record.sourceUrl }
            ?: throw IllegalArgumentException("此音源不在当前可用目录中")
        return importScript(downloadScript(source.url, source.hash), record.id)
    }

    /** 首次冷启动自动导入内置音源：跳过已存在项、尊重数量上限，单个失败继续；结果供一次性标记判定。 */
    suspend fun importBuiltinAll(sources: List<LxBuiltinSource>): BuiltinImportSummary {
        var imported = 0
        var existing = 0
        var skipped = 0
        var failed = 0
        for (source in sources) {
            val records = requireStore().records.value
            if (source.isAdded(records)) {
                existing++
                continue
            }
            if (records.size >= MAX_LX_SOURCES) {
                skipped++
                continue
            }
            try {
                importBuiltin(source)
                imported++
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                failed++
            }
        }
        return BuiltinImportSummary(imported, existing, skipped, failed)
    }

    /** 旧版记录没有验证凭据，离线或失败保留脚本以供复测。 */
    internal suspend fun verifyPending() = migrationMutex.withLock {
        val store = requireStore()
        for (record in store.pending()) {
            if (store.records.value.size >= MAX_LX_SOURCES) break
            try {
                val current = store.get(record.id) ?: continue
                if (current.scriptHash != record.scriptHash || current.verifiedHash.isNotBlank()) continue
                val song = chooseTestSong(record)
                testStream(record, song)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // 仍留在过滤区，下次可重试。
            }
        }
    }

    internal suspend fun refreshRanking(force: Boolean = false) {
        hub.refresh(force)
        importMutex.withLock {
            val catalog = hub.state.value
            val store = requireStore()
            val before = store.records.value
            store.applyCatalog(if (catalog.generatedAt.isEmpty()) emptyList() else catalog.sources)
            selectionChanged(before)
        }
    }

    internal suspend fun setAutoSelect(enabled: Boolean) = importMutex.withLock {
        val store = requireStore()
        val before = store.records.value
        store.setAutoSelect(enabled)
        selectionChanged(before)
    }

    private suspend fun selectionChanged(before: List<LxSourceRecord>) {
        val after = requireStore().records.value
        if (before == after) return
        val active = after.filter { it.enabled }.map { it.id }.toSet()
        before.filter { it.enabled && it.id !in active }.forEach { closeEngine(it.id) }
        bumpGeneration()
    }

    suspend fun setEnabled(id: String, enabled: Boolean) = importMutex.withLock {
        if (autoSelect.value) return@withLock
        requireStore().setEnabled(id, enabled)
        if (!enabled) closeEngine(id)
        bumpGeneration()
    }

    suspend fun move(id: String, delta: Int) = importMutex.withLock {
        if (autoSelect.value) return@withLock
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

    /** 验证时只读响应前缀，不缓存或下载整首歌。 */
    private suspend fun probeStream(stream: PlayableStream): String = withContext(Dispatchers.IO) {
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
            val body = response.body.source()
            body.request(32)
            val head = body.readByteArray(minOf(body.buffer.size, 32L))
            val magic = head.toString(Charsets.ISO_8859_1)
            val audio = magic.startsWith("ID3") || magic.startsWith("fLaC") || magic.startsWith("OggS") ||
                (magic.startsWith("RIFF") && magic.startsWith("WAVE", 8)) || magic.startsWith("ftyp", 4) ||
                (head.size >= 4 && head[0] == 0xff.toByte() && (head[1].toInt() and 0xe0) == 0xe0) ||
                magic.trimStart().startsWith("#EXTM3U")
            require(audio) { if (head.isEmpty()) "媒体地址返回了空内容" else "响应缺少可识别的音频或播放清单文件头" }
            "HTTP ${response.code}" + (type.substringBefore(';').takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty())
        }
    }

    private suspend fun chooseTestSong(record: LxSourceRecord): Song {
        val app = appContext as MyMusicApp
        val current = withContext(Dispatchers.Main.immediate) {
            if (app.hasMusicViewModel) app.musicViewModel.state.value.current else null
        } ?: app.queueStore.load()?.current
        return findTestSong(record, current, app.settings.state.first().cookies)
    }

    internal suspend fun findTestSong(record: LxSourceRecord, current: Song?, cookies: Map<String, String>): Song {
        current?.takeIf { !it.isInvalid && it.id.isNotBlank() &&
            "musicUrl" in record.capabilities[LxPlatform.sourceKey(it.source)]?.actions.orEmpty() }?.let { return it }
        val usable = hub.state.value.sources.firstOrNull { it.hash == record.scriptHash }?.usablePlatforms.orEmpty()
        for (source in record.capabilities.keys.sortedByDescending { it in usable }) {
            val provider = LxPlatform.providerId(source) ?: continue
            if ("musicUrl" !in record.capabilities[source]?.actions.orEmpty()) continue
            try {
                (appContext as MyMusicApp).repository.searchSongs(provider, cookies[provider].orEmpty(), "晴天")
                    .firstOrNull { !it.isInvalid && it.id.isNotBlank() }?.let { return it }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) { continue }
        }
        throw IllegalStateException("未找到测试歌曲，请先播放一首该音源支持平台的歌曲后重试")
    }

    private suspend fun verifyMedia(record: LxSourceRecord, song: Song, engine: LxScriptEngine) =
        withTimeoutOrNull(90_000) {
            resolveFrom(record, song, "auto", engine) { result -> result to probeStream(result.stream) }
        } ?: throw IllegalStateException("取流验证超时")

    suspend fun testStream(record: LxSourceRecord, song: Song): Pair<LxResolvedStream, String> {
        val result = try {
            verifyMedia(record, song, engineFor(record))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            recordProbe(record, null)
            throw error
        }
        recordProbe(record, result.first.quality)
        return result
    }

    private suspend fun recordProbe(record: LxSourceRecord, quality: String?) = importMutex.withLock {
        val store = requireStore()
        if (store.get(record.id)?.scriptHash != record.scriptHash) return@withLock
        val before = store.records.value
        if (quality != null && before.none { it.id == record.id } && before.size >= MAX_LX_SOURCES) return@withLock
        store.recordProbe(record, quality)
        if (quality == null || store.get(record.id)?.enabled == false) closeEngine(record.id)
        selectionChanged(before)
    }

    private suspend fun <T> resolveFrom(
        record: LxSourceRecord,
        song: Song,
        audioQuality: String,
        engine: LxScriptEngine,
        accept: suspend (LxResolvedStream) -> T,
    ): T {
        val source = LxPlatform.sourceKey(song.source)
            ?: throw IllegalArgumentException("这个平台不能使用落雪音源")
        val capability = record.capabilities[source]
            ?: throw IllegalArgumentException("${record.name} 不支持 ${LxPlatform.labels[source] ?: song.source}")
        require("musicUrl" in capability.actions) { "${record.name} 没有声明取流能力" }
        val qualities = if (source == "local") listOf<String?>(null) else LxProtocol.preferredQualities(capability, audioQuality).map { it as String? }
        require(qualities.isNotEmpty()) { "${record.name} 不支持请求的音质" }
        val errors = mutableListOf<String>()
        for (quality in qualities) {
            try {
                val url = engine.musicUrl(source, quality, song)
                return accept(LxResolvedStream(record, quality.orEmpty(), LxProtocol.stream(url, quality.orEmpty(), record)))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                errors += "${quality ?: "默认"}：${error.readableMessage()}"
                if (engine.isClosed) break
            }
        }
        throw IllegalStateException(errors.joinToString("；").take(800).ifBlank { "脚本没有返回播放地址" })
    }

    private suspend fun importScript(script: String, replaceId: String? = null): LxSourceRecord {
        val metadata = LxScriptHeaders.parse(script)
        val hash = script.sha256()
        return importMutex.withLock {
            val sourceStore = requireStore()
            val catalog = hub.state.value
            require(catalog.generatedAt.isNotBlank()) { "可用目录尚未加载，请刷新目录后重试" }
            val sourceUrl = catalog.sources.firstOrNull { it.hash == hash }?.url
                ?: throw IllegalArgumentException("此脚本版本不在内置音源的可用目录中")
            if (replaceId != null) require(sourceStore.get(replaceId) != null) { "音源已删除，停止更新" }
            val existing = if (replaceId != null) {
                sourceStore.get(replaceId)
            } else {
                sourceUrl.takeIf { it.isNotBlank() }?.let(sourceStore::findByUrl)
                    ?: (sourceStore.records.value + sourceStore.pending()).firstOrNull { it.scriptHash == hash }
            }
            val visible = sourceStore.records.value
            require(visible.size < MAX_LX_SOURCES || visible.any { it.id == existing?.id }) {
                "最多保存 $MAX_LX_SOURCES 个自定义音源"
            }
            if (existing != null && existing.scriptHash == hash && existing.sourceUrl == sourceUrl && existing.verifiedHash == hash && replaceId == null) {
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
            val saved = try {
                val initialized = candidate.copy(capabilities = engine.start())
                val song = chooseTestSong(initialized)
                val (result, _) = verifyMedia(initialized, song, engine)
                initialized.copy(verifiedHash = hash, verifiedQuality = result.quality)
            } finally {
                engine.close()
            }
            val before = sourceStore.records.value
            val selected = sourceStore.save(saved, script)
            closeEngine(saved.id)
            selectionChanged(before)
            selected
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
        synchronized(failedLock) { failedScripts.clear() }
    }

    /** GitHub 直链在多数车机网络上不可达：先按 cdn-providers.json 线路逐条回退，全部失败再直连兜底一次。 */
    private suspend fun downloadScript(url: String, expectedHash: String = ""): String {
        suspend fun downloadVerified(address: String): String = download(address).also { script ->
            require(expectedHash.isEmpty() || script.sha256() == expectedHash) { "脚本与目录校验值不符" }
        }
        val host = url.toHttpUrl().host
        if (host != "raw.githubusercontent.com" && host != "github.com") return downloadVerified(url)
        var lastError: Throwable? = null
        for (mirror in mirrors) {
            try {
                return downloadVerified(CdnMirrors.url(mirror, url))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                lastError = error
            }
        }
        try {
            return downloadVerified(url)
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
