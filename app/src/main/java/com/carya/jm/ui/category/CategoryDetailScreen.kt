package com.carya.jm.ui.category

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import com.carya.jm.ui.home.ComicQuery
import com.carya.jm.ui.home.HomeScreen
import com.carya.jm.ui.home.HomeViewModel

/**
 * 分类/标签详情页：
 * 复用 [HomeScreen] 的漫画网格 UI，并完整启用排序/人气、日期筛选、主分类/子分类和搜索入口。
 */
@Composable
fun CategoryDetailScreen(
    label: String,
    onComicClick: (com.carya.jm.data.model.ComicItem) -> Unit,
    onBack: () -> Unit,
    onSearchClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val entry = findCategoryEntry(label)
    val query = if (entry != null) {
        ComicQuery(
            kind = entry.kind,
            category = entry.category,
            orderBy = entry.orderBy,
            time = entry.time,
            query = entry.query,
            mainTag = if (entry.kind == "search") 3 else 0,
        )
    } else {
        ComicQuery(category = "0", orderBy = "mr")
    }

    val vm: HomeViewModel = viewModel(
        key = "category_detail_${entry?.kind ?: 'f'}_${entry?.query ?: entry?.category ?: label}",
        factory = HomeViewModel.factory(query, useCache = false),
    )

    HomeScreen(
        onComicClick = onComicClick,
        modifier = modifier,
        viewModel = vm,
        title = label,
        showFilters = true,
        onBack = onBack,
        onSearchClick = onSearchClick,
    )
}
