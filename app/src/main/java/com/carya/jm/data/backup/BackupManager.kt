package com.carya.jm.data.backup

import android.content.Context
import android.net.Uri
import com.carya.jm.data.cache.CacheManager
import com.carya.jm.data.network.NetworkManager
import com.carya.jm.data.settings.AppSettings
import org.json.JSONObject

data class BackupResult(
    val ok: Boolean,
    val message: String,
)

/**
 * 本地配置与阅读数据原子备份 / 恢复工具（严格不包含任何登录 Cookie 或密码）。
 */
object BackupManager {

    private const val SCHEMA_VERSION = "yomii_backup_v1"
    private const val MAX_BACKUP_BYTES = 10 * 1024 * 1024 // 10 MB safety cap

    fun exportToUri(context: Context, uri: Uri): BackupResult {
        return try {
            val payload = JSONObject().apply {
                put("schema", SCHEMA_VERSION)
                put("exported_at", System.currentTimeMillis())
                put("settings", AppSettings.exportSettingsJson())
                put("history", CacheManager.get().exportHistoryJson())
                put("reading_progress", CacheManager.get().exportReadingProgressJson())
            }
            val bytes = payload.toString(2).toByteArray(Charsets.UTF_8)
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: return BackupResult(false, "无法打开目标文件进行写入")

            val historyCount = payload.optJSONArray("history")?.length() ?: 0
            val progressCount = payload.optJSONObject("reading_progress")?.length() ?: 0
            BackupResult(true, "备份成功：包含设置、$historyCount 条历史和 $progressCount 本进度")
        } catch (e: Exception) {
            BackupResult(false, "备份失败：${e.message ?: "未知错误"}")
        }
    }

    fun importFromUri(context: Context, uri: Uri): BackupResult {
        return try {
            val rawBytes = context.contentResolver.openInputStream(uri)?.use { input ->
                val data = input.readBytes()
                if (data.size > MAX_BACKUP_BYTES) {
                    return BackupResult(false, "备份文件超过 10 MB 限制，已拒绝导入")
                }
                data
            } ?: return BackupResult(false, "无法读取备份文件")

            val root = JSONObject(String(rawBytes, Charsets.UTF_8))
            val schema = root.optString("schema", "")
            val settingsObj = root.optJSONObject("settings")
            val historyArr = root.optJSONArray("history")
            val progressObj = root.optJSONObject("reading_progress")

            if (schema != SCHEMA_VERSION && settingsObj == null && historyArr == null && progressObj == null) {
                return BackupResult(false, "无效的 YOMII 备份文件格式")
            }

            if (settingsObj != null) {
                AppSettings.importSettingsJson(settingsObj)
            }
            if (historyArr != null) {
                CacheManager.get().importHistoryJson(historyArr)
            }
            if (progressObj != null) {
                CacheManager.get().importReadingProgressJson(progressObj)
            }

            NetworkManager.rebuild()
            NetworkManager.syncToPython()

            val hCount = historyArr?.length() ?: 0
            val pCount = progressObj?.length() ?: 0
            BackupResult(true, "恢复完成：已导入设置、$hCount 条历史和 $pCount 本阅读进度")
        } catch (e: Exception) {
            BackupResult(false, "恢复失败：${e.message ?: "JSON 格式损坏"}")
        }
    }
}
