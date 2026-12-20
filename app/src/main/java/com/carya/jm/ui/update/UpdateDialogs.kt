package com.carya.jm.ui.update

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.carya.jm.data.update.ReleaseInfo
import com.carya.jm.data.update.UpdateManager
import com.carya.jm.data.update.UpdateUiState

/**
 * 更新弹窗统一挂载点：在 MainActivity 根部按状态渲染对应弹窗。
 * 状态由 [UpdateManager] 单一持有，Activity 重建不会产生重复弹窗。
 */
@Composable
fun UpdateDialogHost(state: UpdateUiState) {
    when (state) {
        UpdateUiState.Idle -> Unit

        UpdateUiState.Checking -> CheckingUpdateDialog()

        is UpdateUiState.UpToDate -> UpToDateDialog(state.currentVersion)

        is UpdateUiState.CheckFailed -> CheckFailedDialog(state.message)

        is UpdateUiState.UpdateAvailable -> UpdateAvailableDialog(
            release = state.release,
            currentVersion = state.currentVersion,
        )
    }
}

/** 手动检查更新中。 */
@Composable
private fun CheckingUpdateDialog() {
    AlertDialog(
        onDismissRequest = { UpdateManager.dismiss() },
        title = { Text("检查更新") },
        text = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    modifier = Modifier.width(24.dp).height(24.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onSurface,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                )
                Spacer(modifier = Modifier.width(16.dp))
                Text("正在检查更新…")
            }
        },
        confirmButton = {},
        properties = DialogProperties(dismissOnClickOutside = false),
    )
}

/** 已是最新版本。 */
@Composable
private fun UpToDateDialog(currentVersion: String) {
    AlertDialog(
        onDismissRequest = { UpdateManager.dismiss() },
        title = { Text("当前已是最新版本") },
        text = { Text("当前版本：v$currentVersion") },
        confirmButton = {
            TextButton(onClick = { UpdateManager.dismiss() }) { Text("确定") }
        },
    )
}

/** 检查失败（手动检查时）。 */
@Composable
private fun CheckFailedDialog(message: String) {
    AlertDialog(
        onDismissRequest = { UpdateManager.dismiss() },
        title = { Text("检查更新失败") },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = { UpdateManager.dismiss() }) { Text("确定") }
        },
    )
}

/** 发现新版本：展示版本信息与更新说明，引导前往官方 GitHub Release 页面。 */
@Composable
private fun UpdateAvailableDialog(
    release: ReleaseInfo,
    currentVersion: String,
) {
    AlertDialog(
        onDismissRequest = { UpdateManager.postponeUpdate() },
        title = { Text("发现新版本") },
        text = {
            Column {
                Text(
                    text = "当前版本：v$currentVersion",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "最新版本：${release.tagName}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                )

                if (release.notes.isNotBlank()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "更新内容：",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 240.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Text(
                                text = formatNotes(release.notes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                release.publishedAt?.let { published ->
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "发布时间：$published",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { UpdateManager.postponeUpdate() }) { Text("暂不更新") }
        },
        confirmButton = {
            TextButton(onClick = { UpdateManager.openReleasePage() }) {
                Text("前往 GitHub 查看")
            }
        },
        properties = DialogProperties(dismissOnClickOutside = false),
    )
}

/**
 * 更新说明格式化：非空行前统一加「• 」前缀（Release Notes 常为 markdown 列表，
 * 已有 - / * / • 开头的行去掉原符号后统一替换）。
 */
internal fun formatNotes(notes: String): String {
    return notes
        .lines()
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .joinToString("\n") { line ->
            val stripped = line.trimStart('-', '*', '•', ' ', '\t')
            "• $stripped"
        }
}
