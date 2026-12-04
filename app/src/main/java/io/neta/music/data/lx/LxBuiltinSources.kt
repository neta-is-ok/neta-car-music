package io.neta.music.data.lx

/** 内置洛雪音源目录项：name 只用于下载前的列表展示，导入后仍以脚本 @name 头为准。 */
data class LxBuiltinSource(
    val name: String,
    val url: String,
    val detail: String = "",
    val hash: String = "",
    val testedPlatforms: Int = 0,
    val losslessPlatforms: Int = 0,
    val hiResPlatforms: Int = 0,
    val platformReports: Map<String, String> = emptyMap(),
    val usablePlatforms: Set<String> = emptySet(),
) {
    fun matches(record: LxSourceRecord): Boolean =
        record.sourceUrl == url && record.scriptHash == hash

    fun isAdded(records: List<LxSourceRecord>): Boolean = records.any(::matches)
}

/** 一次内置批量导入的结果：existing 为已存在跳过，skipped 为数量已满跳过，failed 为下载或校验失败。 */
data class BuiltinImportSummary(val imported: Int, val existing: Int, val skipped: Int, val failed: Int)
