package com.carya.jm.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/**
 * Floating page-indicator pill that opens the EhViewer-style quick page-jump dialog.
 */
@Composable
fun PageJumpPill(
    startPage: Int,
    currentPage: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = if (startPage < currentPage) {
        "P.$startPage~$currentPage"
    } else {
        "第 $currentPage 页"
    }
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        shadowElevation = 4.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.SwapVert,
                contentDescription = "跳转页码",
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

/**
 * Top banner shown when the user jumped to a page > 1 so they can also step backward easily.
 */
@Composable
fun LoadPreviousPageBanner(
    startPage: Int,
    isLoadingPrev: Boolean,
    onLoadPrev: () -> Unit,
    onJumpFirst: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
            ) {
                if (isLoadingPrev) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "正在加载第 ${startPage - 1} 页…",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    TextButton(onClick = onLoadPrev) {
                        Icon(
                            imageVector = Icons.Filled.KeyboardArrowUp,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("加载上一页（第 ${startPage - 1} 页）")
                    }
                }
            }
            TextButton(onClick = onJumpFirst, enabled = !isLoadingPrev) {
                Text("回第 1 页")
            }
        }
    }
}

/**
 * EhViewer-style quick Jump-to-Page dialog:
 * supports direct numeric input, ±1 / ±5 / ±10 quick steps, jump to page 1,
 * and 1-tap resume to the last browsed page.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PageJumpDialog(
    startPage: Int,
    currentPage: Int,
    estimatedTotalPages: Int = 0,
    lastSavedPage: Int = 0,
    onJump: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var pageInput by remember(currentPage) { mutableStateOf(currentPage.toString()) }
    var errorText by remember { mutableStateOf<String?>(null) }

    fun submitInput() {
        val parsed = pageInput.trim().toIntOrNull()
        if (parsed == null || parsed < 1) {
            errorText = "请输入大于等于 1 的整数页码"
            return
        }
        onDismiss()
        onJump(parsed)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("快速跳转页码") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                val rangeText = if (startPage < currentPage) {
                    "当前已加载：第 $startPage ~ $currentPage 页"
                } else {
                    "当前所在：第 $currentPage 页"
                }
                val totalHint = if (estimatedTotalPages > 1) "（约 $estimatedTotalPages 页）" else ""
                Text(
                    text = "$rangeText$totalHint",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(modifier = Modifier.height(10.dp))

                OutlinedTextField(
                    value = pageInput,
                    onValueChange = { raw ->
                        pageInput = raw.filter { it.isDigit() }.take(5)
                        errorText = null
                    },
                    label = { Text("目标页码") },
                    placeholder = { Text("例如 10") },
                    singleLine = true,
                    isError = errorText != null,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Go,
                    ),
                    keyboardActions = KeyboardActions(onGo = { submitInput() }),
                    modifier = Modifier.fillMaxWidth(),
                )

                if (errorText != null) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = errorText!!,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (lastSavedPage > 1 && lastSavedPage != currentPage) {
                        FilterChip(
                            selected = false,
                            onClick = {
                                onDismiss()
                                onJump(lastSavedPage)
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Filled.BookmarkBorder,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                )
                            },
                            label = { Text("上次看到第 $lastSavedPage 页") },
                        )
                    }
                    if (currentPage != 1 || startPage != 1) {
                        FilterChip(
                            selected = false,
                            onClick = {
                                onDismiss()
                                onJump(1)
                            },
                            label = { Text("第 1 页") },
                        )
                    }
                    listOf(-10, -5, -1, 1, 5, 10, 20).forEach { delta ->
                        val target = (currentPage + delta).coerceAtLeast(1)
                        if (target != currentPage) {
                            val label = if (delta > 0) "+$delta (P.$target)" else "$delta (P.$target)"
                            FilterChip(
                                selected = false,
                                onClick = {
                                    onDismiss()
                                    onJump(target)
                                },
                                label = { Text(label) },
                            )
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
        confirmButton = {
            TextButton(onClick = { submitInput() }) { Text("立即跳转") }
        },
    )
}
