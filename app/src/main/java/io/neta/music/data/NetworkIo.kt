package io.neta.music.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Response

/** OkHttp 取消或关闭时可能需要关闭 TLS 连接，避免在调用方的主线程上等待。 */
internal object NetworkIo {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun cancel(call: Call) {
        scope.launch { runCatching { call.cancel() } }
    }

    fun close(response: Response) {
        scope.launch { runCatching { response.close() } }
    }
}
