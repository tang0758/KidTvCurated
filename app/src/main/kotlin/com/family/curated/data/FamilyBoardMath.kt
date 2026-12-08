package com.family.curated.data

/**
 * 家庭公告板与待办（RQ-009）纯计算逻辑。
 * 严禁依赖 android.* / org.json.*，保证纯 JVM JUnit 可直接单测。
 */
object FamilyBoardMath {

    const val DEFAULT_POLL_SECONDS = 60
    const val MIN_POLL_SECONDS = 15
    const val MAX_POLL_SECONDS = 3600

    data class Config(
        val url: String = "",
        val token: String = "",
        val pollSeconds: Int = DEFAULT_POLL_SECONDS
    ) {
        val isConfigured: Boolean get() = url.isNotBlank() && token.isNotBlank()
    }

    data class Notice(
        val id: String,
        val content: String,
        val author: String = "",
        val pinned: Boolean = false,
        val expireAtMs: Long = 0L,
        val createdAtMs: Long = 0L,
        val updatedAtMs: Long = 0L
    ) {
        fun isExpiredAt(nowMs: Long): Boolean = expireAtMs > 0L && expireAtMs <= nowMs
    }

    data class Todo(
        val id: String,
        val title: String,
        val author: String = "",
        val done: Boolean = false,
        val createdAtMs: Long = 0L,
        val updatedAtMs: Long = 0L
    )

    data class BoardSnapshot(
        val version: Int = 0,
        val notices: List<Notice> = emptyList(),
        val todos: List<Todo> = emptyList(),
        val syncedAtMs: Long = 0L
    )

    /** 规范化服务地址（补全 http:// 或保留 https://，去掉尾斜杠）；空白返回空串 */
    fun normalizeUrl(raw: String?): String {
        val trimmed = (raw ?: "").trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "http://$trimmed"
        }
    }

    fun clampPollSeconds(sec: Int): Int =
        if (sec <= 0) DEFAULT_POLL_SECONDS else sec.coerceIn(MIN_POLL_SECONDS, MAX_POLL_SECONDS)

    /** 过滤已过期公告，并按「置顶优先 + 最新更新优先」排序 */
    fun activeNotices(notices: List<Notice>, nowMs: Long): List<Notice> =
        notices.asSequence()
            .filter { it.content.isNotBlank() && !it.isExpiredAt(nowMs) }
            .sortedWith(
                compareByDescending<Notice> { it.pinned }
                    .thenByDescending { it.updatedAtMs }
                    .thenByDescending { it.createdAtMs }
            )
            .toList()

    /** 返回首页顶栏置顶提示条应显示的首条置顶公告；无有效置顶公告时返回 null */
    fun topPinnedNotice(notices: List<Notice>, nowMs: Long): Notice? =
        activeNotices(notices, nowMs).firstOrNull { it.pinned }

    /** 锁屏页卡片优先展示置顶公告，无置顶时退化为最新一条有效公告 */
    fun headlineNotice(notices: List<Notice>, nowMs: Long): Notice? =
        activeNotices(notices, nowMs).firstOrNull()

    /** 待办排序：未完成在前、已完成沉底，各自按最新更新优先 */
    fun sortedTodos(todos: List<Todo>): List<Todo> =
        todos.asSequence()
            .filter { it.title.isNotBlank() }
            .sortedWith(
                compareBy<Todo> { it.done }
                    .thenByDescending { it.updatedAtMs }
                    .thenByDescending { it.createdAtMs }
            )
            .toList()

    /** 抽取前 [limit] 条未完成待办，供锁屏只读卡片展示 */
    fun pendingTodos(todos: List<Todo>, limit: Int = 2): List<Todo> {
        if (limit <= 0) return emptyList()
        return sortedTodos(todos).filter { !it.done }.take(limit)
    }

    /** 计算公告剩余有效期小时数（0 表示长期，-1 表示已过期） */
    fun remainingHours(expireAtMs: Long, nowMs: Long): Long {
        if (expireAtMs <= 0L) return 0L
        val diff = expireAtMs - nowMs
        if (diff <= 0L) return -1L
        return (diff + 3_599_999L) / 3_600_000L
    }
}
