package io.neta.music.data.lx

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

internal const val MAX_LX_SOURCES = 5

/** 元数据与脚本分开落盘，避免把几百 KB 的 JavaScript 塞进首屏设置快照。 */
class LxSourceStore(context: Context) {
    private val directory = File(context.filesDir, "lx-sources")
    private val metadataFile = File(directory, "sources.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    private val mutex = Mutex()
    private val preferences = context.getSharedPreferences("lx_selection", Context.MODE_PRIVATE)
    private val mutableAutoSelect = MutableStateFlow(preferences.getBoolean("auto_top_five", true))
    val autoSelect = mutableAutoSelect.asStateFlow()
    @Volatile private var catalog = emptyList<LxBuiltinSource>()
    private val installed = MutableStateFlow(readRecords())
    internal fun pending() = installed.value.filter { isListed(it) && !it.isVerified() }
    private fun isListed(record: LxSourceRecord) = catalog.any { it.matches(record) }
    private fun LxSourceRecord.isVerified() = scriptHash.isNotBlank() && verifiedHash == scriptHash
    private val mutableRecords = MutableStateFlow(emptyList<LxSourceRecord>())
    val records: StateFlow<List<LxSourceRecord>> = mutableRecords.asStateFlow()

    fun get(id: String): LxSourceRecord? = installed.value.firstOrNull { it.id == id }
    fun findByUrl(url: String): LxSourceRecord? = installed.value.firstOrNull {
        it.sourceUrl.isNotBlank() && it.sourceUrl == url
    }

    suspend fun readScript(id: String): String = withContext(Dispatchers.IO) {
        val record = get(id) ?: throw IllegalArgumentException("音源不存在或已删除")
        val file = scriptFile(id, record.scriptHash)
        val bytes = try {
            AtomicFile(file).openRead().use { it.readBytes() }
        } catch (_: java.io.IOException) {
            throw IllegalArgumentException("音源脚本文件不存在，请重新导入")
        }
        require(bytes.size <= MAX_SCRIPT_BYTES) { "音源脚本文件超过大小限制" }
        decodeUtf8(bytes)
    }

    suspend fun save(record: LxSourceRecord, script: String): LxSourceRecord = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = installed.value
            require(record.id.isNotBlank() && record.name.isNotBlank()) { "音源信息不完整" }
            require(isListed(record)) { "此版本不在当前可用目录中，请刷新目录" }
            require(records.value.any { it.id == record.id } || records.value.size < MAX_LX_SOURCES) {
                "最多保存 $MAX_LX_SOURCES 个自定义音源"
            }
            require(script.toByteArray(Charsets.UTF_8).size <= MAX_SCRIPT_BYTES) { "脚本超过 2 MB，无法导入" }
            val target = scriptFile(record.id, record.scriptHash)
            atomicWrite(target, script.toByteArray(Charsets.UTF_8))
            val updated = current.indexOfFirst { it.id == record.id }.let { index ->
                if (index >= 0) current.toMutableList().apply { this[index] = record } else current + record
            }
            writeRecords(updated)
            directory.listFiles()?.filter { it.name.startsWith("${record.id}-") && it.name != target.name }
                ?.forEach { it.delete() }
            mutableRecords.value.first { it.id == record.id }
        }
    }

    suspend fun recordProbe(record: LxSourceRecord, quality: String?) = update(record.id) { current ->
        if (current.scriptHash != record.scriptHash) current else current.copy(
            verifiedHash = if (quality == null) "" else current.scriptHash,
            verifiedQuality = quality.orEmpty(),
        )
    }

    suspend fun setEnabled(id: String, enabled: Boolean) = update(id) { it.copy(enabled = enabled) }

    suspend fun move(id: String, delta: Int) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = installed.value.toMutableList()
            val from = current.indexOfFirst { it.id == id }
            if (from < 0) return@withLock
            val to = (from + delta).coerceIn(0, current.lastIndex)
            if (from == to) return@withLock
            val item = current.removeAt(from)
            current.add(to, item)
            writeRecords(current)
        }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = installed.value
            if (current.none { it.id == id }) return@withLock
            writeRecords(current.filterNot { it.id == id })
            directory.listFiles()?.filter { it.name.startsWith("$id-") }?.forEach { it.delete() }
        }
    }

    private suspend fun update(id: String, transform: (LxSourceRecord) -> LxSourceRecord) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val current = installed.value
                val index = current.indexOfFirst { it.id == id }
                if (index < 0) return@withLock
                val updated = current.toMutableList()
                updated[index] = transform(updated[index])
                writeRecords(updated)
            }
        }
    }

    private fun readRecords(): List<LxSourceRecord> = runCatching {
        val text = AtomicFile(metadataFile).openRead().use { it.readBytes().toString(Charsets.UTF_8) }
        json.decodeFromString<List<LxSourceRecord>>(text)
            .filter { it.id.isNotBlank() && it.name.isNotBlank() }
    }.getOrDefault(emptyList())

    suspend fun applyCatalog(sources: List<LxBuiltinSource>) = withContext(Dispatchers.IO) {
        mutex.withLock {
            catalog = sources
            writeRecords(installed.value)
        }
    }

    suspend fun setAutoSelect(enabled: Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock {
            writeRecords(installed.value, automatic = enabled)
            preferences.edit().putBoolean("auto_top_five", enabled).apply()
            mutableAutoSelect.value = enabled
        }
    }

    /** 仅对本机验证通过的脚本排名，同版本的目录实测提供跨平台音质信息。 */
    private fun topFive(records: List<LxSourceRecord>): List<LxSourceRecord> {
        val ranked = records.sortedWith(compareBy<LxSourceRecord> { record ->
            catalog.indexOfFirst { source -> source.hash == record.scriptHash && source.testedPlatforms > 0 }.takeIf { it >= 0 } ?: Int.MAX_VALUE
        }.thenByDescending { it.verifiedQuality in setOf("flac", "flac24bit") })
        return ranked.mapIndexed { index, record -> record.copy(enabled = index < MAX_LX_SOURCES) }
    }

    private fun writeRecords(records: List<LxSourceRecord>, automatic: Boolean = autoSelect.value) {
        val (passed, pending) = records.partition { isListed(it) && it.isVerified() }
        val ordered = if (automatic) topFive(passed) else passed
        // 旧版超过上限的脚本保留在本地，有空位时按当前顺序递补。
        val all = ordered + pending
        if (all != installed.value) {
            atomicWrite(metadataFile, json.encodeToString(all).toByteArray(Charsets.UTF_8))
            installed.value = all
        }
        mutableRecords.value = ordered.take(MAX_LX_SOURCES)
    }

    private fun scriptFile(id: String, hash: String): File {
        require(id.all { it.isLetterOrDigit() || it == '_' || it == '-' }) { "非法音源 ID" }
        require(hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }) { "非法脚本哈希" }
        return File(directory, "$id-$hash.js")
    }

    private fun atomicWrite(file: File, bytes: ByteArray) {
        directory.mkdirs()
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(bytes)
            output.flush()
            atomic.finishWrite(output)
        } catch (error: Throwable) {
            atomic.failWrite(output)
            throw error
        }
    }
}
