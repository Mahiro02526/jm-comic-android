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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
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
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * Floating page-indicator pill that opens the EhViewer-style quick page-jump dialog.
 * Stays visible even while loading or on empty/error pages so users never get stranded.
 */
@Composable
fun PageJumpPill(
    startPage: Int,
    currentPage: Int,
    visiblePage: Int = currentPage,
    isLoading: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = when {
        isLoading -> "跳转第 $startPage 页…"
        startPage < currentPage -> "P.$visiblePage ($startPage~$currentPage)"
        else -> "第 $visiblePage 页"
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
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.SwapVert,
                    contentDescription = "跳转页码",
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(16.dp),
                )
            }
            Spacer(modifier = Modifier.width(5.dp))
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
 * - Pre-selected numeric input (typing replaces immediately instead of appending)
 * - Direct -1 / +1 stepper buttons and inline clear button
 * - Live-synced page slider for effortless visual jumping
 * - Quick delta chips and 1-tap resume to last browsed page
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PageJumpDialog(
    startPage: Int,
    currentPage: Int,
    visiblePage: Int = currentPage,
    estimatedTotalPages: Int = 0,
    lastSavedPage: Int = 0,
    onJump: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val anchorPage = visiblePage.coerceAtLeast(1)
    val initialText = anchorPage.toString()
    var pageField by remember(anchorPage) {
        mutableStateOf(
            TextFieldValue(
                text = initialText,
                selection = TextRange(0, initialText.length),
            )
        )
    }
    var errorText by remember { mutableStateOf<String?>(null) }

    val sliderMax = remember(estimatedTotalPages, currentPage, anchorPage) {
        if (estimatedTotalPages > 1) {
            estimatedTotalPages.coerceIn(2, 500)
        } else {
            maxOf(currentPage + 20, anchorPage + 20, 50).coerceAtMost(500)
        }
    }

    fun setPageNumber(pageNum: Int) {
        val clamped = pageNum.coerceIn(1, 99999)
        val s = clamped.toString()
        pageField = TextFieldValue(s, TextRange(0, s.length))
        errorText = null
    }

    fun submitInput() {
        val parsed = pageField.text.trim().toIntOrNull()
        if (parsed == null || parsed < 1) {
            errorText = "请输入大于等于 1 的整数页码"
            return
        }
        onDismiss()
        onJump(parsed)
    }

    val currentParsed = pageField.text.trim().toIntOrNull()?.coerceAtLeast(1) ?: anchorPage

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("快速跳转页码") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                val rangeText = if (startPage < currentPage) {
                    "当前浏览：第 $anchorPage 页（已加载 $startPage~$currentPage 页）"
                } else {
                    "当前所在：第 $anchorPage 页"
                }
                val totalHint = if (estimatedTotalPages > 1) " · 约 $estimatedTotalPages 页" else ""
                Text(
                    text = "$rangeText$totalHint",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    IconButton(
                        onClick = { setPageNumber((currentParsed - 1).coerceAtLeast(1)) },
                        enabled = currentParsed > 1,
                    ) {
                        Icon(Icons.Filled.Remove, contentDescription = "上一页")
                    }
                    OutlinedTextField(
                        value = pageField,
                        onValueChange = { raw ->
                            val filtered = raw.text.filter { it.isDigit() }.take(5)
                            val newSel = TextRange(
                                raw.selection.start.coerceIn(0, filtered.length),
                                raw.selection.end.coerceIn(0, filtered.length),
                            )
                            pageField = raw.copy(text = filtered, selection = newSel)
                            errorText = null
                        },
                        label = { Text("目标页码") },
                        placeholder = { Text("1 ~ $sliderMax") },
                        singleLine = true,
                        isError = errorText != null,
                        trailingIcon = if (pageField.text.isNotEmpty()) {
                            {
                                IconButton(
                                    onClick = {
                                        pageField = TextFieldValue("")
                                        errorText = null
                                    },
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Close,
                                        contentDescription = "清空",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        } else null,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Go,
                        ),
                        keyboardActions = KeyboardActions(onGo = { submitInput() }),
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = { setPageNumber(currentParsed + 1) },
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = "下一页")
                    }
                }

                if (errorText != null) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = errorText!!,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                // Live-synced quick slider for effortless visual page picking
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "滑动选页：第 ${currentParsed.coerceIn(1, sliderMax)} 页",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "1 ~ $sliderMax",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Slider(
                    value = currentParsed.coerceIn(1, sliderMax).toFloat(),
                    onValueChange = { v ->
                        setPageNumber(v.roundToInt().coerceIn(1, sliderMax))
                    },
                    valueRange = 1f..sliderMax.toFloat(),
                    modifier = Modifier.fillMaxWidth(),
                )

                Spacer(modifier = Modifier.height(4.dp))

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (lastSavedPage > 1 && lastSavedPage != anchorPage) {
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
                    if (anchorPage != 1 || startPage != 1) {
                        FilterChip(
                            selected = false,
                            onClick = {
                                onDismiss()
                                onJump(1)
                            },
                            label = { Text("第 1 页") },
                        )
                    }
                    listOf(-10, -5, 5, 10, 20).forEach { delta ->
                        val target = (anchorPage + delta).coerceAtLeast(1)
                        if (target != anchorPage) {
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
