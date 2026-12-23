package com.carya.jm.ui.category

/**
 * 分类页条目：描述一个可点击的分类/排行榜/标签或多标签组合。
 *
 * [kind] 决定加载方式：
 *  - "filter"：走 categories_filter 接口（[category] + [orderBy] + [time]）
 *  - "search"：走 search 接口按标签/多标签交集搜索（[query]，main_tag=3）
 */
data class CategoryEntry(
    val label: String,
    val kind: String,
    val category: String = "0",
    val orderBy: String = "mr",
    val time: String = "a",
    val query: String = "",
)

/** 分类页分组。 */
data class CategoryGroup(
    val title: String,
    val entries: List<CategoryEntry>,
)

/**
 * 高质量精选多标签组合（走后端并发多标签精确交集 + 排除引擎）：
 * 支持 `+` 交集与 `-` 排除，避免单标签结果杂乱。
 */
val POPULAR_TAG_COMBOS: List<CategoryEntry> = listOf(
    CategoryEntry("纯爱 + 全彩", kind = "search", orderBy = "mv", query = "纯爱 + 全彩"),
    CategoryEntry("纯爱 + 校园", kind = "search", orderBy = "mv", query = "纯爱 + 校园"),
    CategoryEntry("纯爱 -NTR", kind = "search", orderBy = "mv", query = "纯爱 -NTR"),
    CategoryEntry("全彩 + 汉化", kind = "search", orderBy = "mv", query = "全彩 + 汉化"),
    CategoryEntry("无修正 + 汉化", kind = "search", orderBy = "mv", query = "无修正 + 汉化"),
    CategoryEntry("韩漫 + 全彩", kind = "search", orderBy = "mv", query = "韩漫 + 全彩"),
    CategoryEntry("御姐 + 黑丝", kind = "search", orderBy = "mv", query = "御姐 + 黑丝"),
    CategoryEntry("女仆 + 纯爱", kind = "search", orderBy = "mv", query = "女仆 + 纯爱"),
    CategoryEntry("后宫 + 全彩", kind = "search", orderBy = "mv", query = "后宫 + 全彩"),
    CategoryEntry("日常 + 搞笑", kind = "search", orderBy = "mv", query = "日常 + 搞笑"),
    CategoryEntry("长篇 + 完结", kind = "search", orderBy = "mv", query = "长篇 + 完结"),
    CategoryEntry("奇幻 + 异世界", kind = "search", orderBy = "mv", query = "奇幻 + 异世界"),
    CategoryEntry("同人 + 全彩", kind = "search", orderBy = "mv", query = "同人 + 全彩"),
)

/**
 * 站点侧栏的完整分类、排行榜、同人作品与标签体系。
 */
val CATEGORY_GROUPS: List<CategoryGroup> = listOf(
    CategoryGroup(
        title = "精选多标签组合",
        entries = POPULAR_TAG_COMBOS,
    ),
    CategoryGroup(
        title = "更多分类",
        entries = listOf(
            CategoryEntry("最新A漫", kind = "filter", category = "0", orderBy = "mr"),
            CategoryEntry("同人", kind = "filter", category = "doujin", orderBy = "mr"),
            CategoryEntry("单本", kind = "filter", category = "single", orderBy = "mr"),
            CategoryEntry("短篇", kind = "filter", category = "short", orderBy = "mr"),
            CategoryEntry("韩漫", kind = "filter", category = "hanman", orderBy = "mr"),
            CategoryEntry("美漫", kind = "filter", category = "meiman", orderBy = "mr"),
            CategoryEntry("Cosplay", kind = "filter", category = "another_cosplay", orderBy = "mr"),
            CategoryEntry("3D", kind = "filter", category = "3D", orderBy = "mr"),
            CategoryEntry("禁漫汉化组", kind = "search", query = "禁漫汉化组"),
            CategoryEntry("其他类", kind = "filter", category = "another", orderBy = "mr"),
        ),
    ),
    CategoryGroup(
        title = "漫画排行榜",
        entries = listOf(
            CategoryEntry("最新", kind = "filter", category = "0", orderBy = "mr"),
            CategoryEntry("最多喜欢", kind = "filter", category = "0", orderBy = "tf"),
            CategoryEntry("总排名", kind = "filter", category = "0", orderBy = "mv", time = "a"),
            CategoryEntry("月排名", kind = "filter", category = "0", orderBy = "mv", time = "m"),
            CategoryEntry("周排名", kind = "filter", category = "0", orderBy = "mv", time = "w"),
            CategoryEntry("日排名", kind = "filter", category = "0", orderBy = "mv", time = "t"),
        ),
    ),
    CategoryGroup(
        title = "画风与规格",
        entries = listOf(
            "全彩", "无修正", "汉化", "长篇", "单行本", "完结", "CG集", "生肉",
        ).map { CategoryEntry(it, kind = "search", query = it) },
    ),
    CategoryGroup(
        title = "热门同人作品",
        entries = listOf(
            "碧蓝档案", "原神", "崩坏", "明日方舟", "碧蓝航线", "Fate",
            "东方", "舰娘", "胜利女神", "绝区零", "赛马娘", "初音未来",
        ).map { CategoryEntry(it, kind = "search", query = it) },
    ),
    CategoryGroup(
        title = "主题与剧情",
        entries = listOf(
            "纯爱", "校园", "剧情向", "后宫", "日常", "搞笑", "异世界", "奇幻",
            "姐系", "人妻", "师生", "近亲", "百合", "YAOI", "性转", "NTR",
            "痴女", "女性向",
        ).map { CategoryEntry(it, kind = "search", query = it) },
    ),
    CategoryGroup(
        title = "角色与服饰",
        entries = listOf(
            "御姐", "黑丝", "白丝", "JK", "女仆", "兔女郎", "泳装", "眼镜",
            "和服", "护士", "教师", "巨乳", "贫乳", "兽耳", "精灵", "萝莉",
            "熟女", "正太", "伪娘", "女王", "连裤袜", "其他制服",
        ).map { CategoryEntry(it, kind = "search", query = it) },
    ),
    CategoryGroup(
        title = "特殊PLAY",
        entries = listOf(
            "群交", "足交", "SM", "肛交", "阿黑颜", "药物", "扶他",
            "调教", "野外露出", "催眠", "自慰", "触手", "兽交",
        ).map { CategoryEntry(it, kind = "search", query = it) },
    ),
    CategoryGroup(
        title = "其他",
        entries = listOf(
            "重口", "猎奇", "非日", "血腥暴力",
        ).map { CategoryEntry(it, kind = "search", query = it) },
    ),
)

/** 所有条目展平（用于按 label 查找）。 */
val ALL_CATEGORY_ENTRIES: List<CategoryEntry> = CATEGORY_GROUPS.flatMap { it.entries }

/** 按显示名查找分类条目。 */
fun findCategoryEntry(label: String): CategoryEntry? =
    ALL_CATEGORY_ENTRIES.firstOrNull { it.label == label }
