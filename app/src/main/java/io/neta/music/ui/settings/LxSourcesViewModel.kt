package io.neta.music.ui.settings

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.neta.music.MyMusicApp
import io.neta.music.data.Song
import io.neta.music.data.lx.LxBuiltinSource
import io.neta.music.data.lx.LxPlatform
import io.neta.music.data.lx.LxSourceRecord
import io.neta.music.data.lx.LxSources
import io.neta.music.data.lx.LxUpdateNotice
import io.neta.music.data.lx.MAX_SCRIPT_BYTES
import io.neta.music.data.lx.decodeUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class LxOperationsUi(
    val busy: Set<String> = emptySet(),
    val errors: Map<String, String> = emptyMap(),
    val tests: Map<String, String> = emptyMap(),
    val message: String = "",
)

internal class LxSourcesViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as MyMusicApp
    private val mutableOperations = MutableStateFlow(LxOperationsUi())
    private val mutableNotice = MutableStateFlow<LxUpdateNotice?>(null)
    val operations = mutableOperations.asStateFlow()
    val notice = mutableNotice.asStateFlow()
    val records = LxSources.records
    val autoSelect = LxSources.autoSelect
    val catalog = LxSources.hub.state

    fun refreshCatalog(force: Boolean = false) {
        viewModelScope.launch { LxSources.refreshRanking(force) }
    }

    init {
        viewModelScope.launch { LxSources.updateNotices.collect { mutableNotice.value = it.firstOrNull() } }
    }

    fun importOnline(url: String, onSuccess: () -> Unit) = operate("import", "音源已添加", onSuccess, timeoutMs = 600_000) {
        LxSources.importOnline(url)
    }

    fun importBuiltin(source: LxBuiltinSource, onSuccess: () -> Unit = {}) =
        operate("builtin:${source.url}", "音源已添加", onSuccess, timeoutMs = 600_000) {
            LxSources.importBuiltin(source)
        }

    /** 一键补齐内置音源：跳过已添加项，单个失败继续，结束后汇总结果。 */
    fun importAllBuiltin(sources: List<LxBuiltinSource>) = operate("builtin:all", "", timeoutMs = 900_000) {
        val result = LxSources.importBuiltinAll(sources)
        mutableOperations.update {
            it.copy(message = "已添加 ${result.imported} 个 · 已有 ${result.existing} 个 · 超出上限跳过 ${result.skipped} 个 · 失败 ${result.failed} 个")
        }
        result
    }

    fun importLocal(uri: Uri, replaceId: String? = null, onSuccess: () -> Unit) =
        operate(if (replaceId == null) "import" else "update:$replaceId", if (replaceId == null) "音源已添加" else "音源已更新", onSuccess) {
            val script = readScript(uri)
            LxSources.importLocal(script, replaceId)
        }

    fun update(record: LxSourceRecord) = operate("update:${record.id}", "音源已更新", timeoutMs = 600_000) {
        LxSources.update(record)
    }

    fun setAutoSelect(enabled: Boolean) = operate("autoSelection", "") {
        LxSources.setAutoSelect(enabled)
    }

    fun setEnabled(record: LxSourceRecord, enabled: Boolean) = operate("toggle:${record.id}", "") {
        LxSources.setEnabled(record.id, enabled)
    }

    fun move(record: LxSourceRecord, delta: Int) = operate("move:${record.id}", "") {
        LxSources.move(record.id, delta)
    }

    fun delete(record: LxSourceRecord) = operate("delete:${record.id}", "已删除 ${record.name}") {
        LxSources.delete(record.id)
    }

    fun test(record: LxSourceRecord, current: Song?, cookies: Map<String, String>) =
        operate("test:${record.id}", "", timeoutMs = 180_000) {
            val started = System.currentTimeMillis()
            val song = LxSources.findTestSong(record, current, cookies)
            val (result, media) = try {
                LxSources.testStream(record, song)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val platform = LxPlatform.labels[LxPlatform.sourceKey(song.source)] ?: song.source
                mutableOperations.update { it.copy(message = "${record.name} 已过滤 · $platform · ${song.title} · ${error.message}") }
                throw error
            }
            val elapsed = (System.currentTimeMillis() - started) / 1000.0
            val platform = LxPlatform.labels[LxPlatform.sourceKey(song.source)].orEmpty()
            val quality = result.quality.ifBlank { "默认音质" }
            mutableOperations.update {
                it.copy(tests = it.tests + (record.id to "媒体读取成功 · $platform · $quality · ${"%.1f".format(elapsed)} 秒\n${song.title}\n$media"))
            }
        }

    fun dismissNotice() {
        mutableNotice.value?.let { LxSources.dismissUpdateNotice(it.sourceId) }
        mutableNotice.value = null
    }
    fun clearMessage() { mutableOperations.update { it.copy(message = "") } }

    fun retryFiltered() = operate("retryFiltered", "复测完成，列表仅显示取流通过的音源", timeoutMs = 1_800_000) {
        LxSources.verifyPending()
    }

    private suspend fun readScript(uri: Uri): String = withContext(Dispatchers.IO) {
        val bytes = app.contentResolver.openInputStream(uri)?.use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > MAX_SCRIPT_BYTES) throw IllegalArgumentException("脚本超过 2 MB，无法导入")
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        } ?: throw IllegalArgumentException("无法读取所选文件")
        decodeUtf8(bytes)
    }

    private fun operate(
        key: String,
        successMessage: String,
        onSuccess: (() -> Unit)? = null,
        timeoutMs: Long = 120_000,
        block: suspend () -> Any?,
    ) {
        if (key in mutableOperations.value.busy) return
        mutableOperations.update {
            val clearTest = key.takeIf { it.startsWith("test:") }?.substringAfter(':')
            it.copy(
                busy = it.busy + key,
                errors = it.errors - key,
                tests = if (clearTest == null) it.tests else it.tests - clearTest,
                message = "",
            )
        }
        viewModelScope.launch {
            try {
                // 在线下载会按 CDN 线路逐条回退，最坏远超单次请求时长，导入/更新类操作放宽超时。
                withTimeoutOrNull(timeoutMs) { block() } ?: throw IllegalStateException("操作超时，请稍后重试")
                if (key.startsWith("update:")) {
                    mutableOperations.update { it.copy(tests = it.tests - key.substringAfter(':')) }
                }
                if (successMessage.isNotBlank()) mutableOperations.update { it.copy(message = successMessage) }
                onSuccess?.invoke()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                val message = error.message?.lineSequence()?.firstOrNull()?.take(500) ?: "操作失败"
                mutableOperations.update { it.copy(errors = it.errors + (key to message)) }
            } finally {
                mutableOperations.update { it.copy(busy = it.busy - key) }
            }
        }
    }
}
