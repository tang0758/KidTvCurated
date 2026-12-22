package com.family.curated.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * NAS 连接配置
 */
data class NasConfig(
    val host: String,
    val port: Int = 445,
    val user: String,
    val password: String,
    val share: String,
    val gatewayPort: Int = 8765
)

/**
 * 片单里的一个条目。
 *
 * 两种用法（二选一）：
 *  - file   : 直接指向一个视频文件
 *  - folder : 指向一个文件夹，点进去后列出里面所有视频（适合整季动画）
 *
 * cover 可选：指向一张封面图。
 *  - "xxx.jpg"                相对视频共享的路径
 *  - "data:curated/covers/x.jpg"  带共享名前缀，用于视频共享只读、封面放在可写共享的情况
 *  - 不写则自动在视频同目录找同名 .jpg / .png / folder.jpg / poster.jpg / cover.jpg / 封面.jpg
 *  - 都找不到就显示标题文字占位卡
 */
/** 封面候选。share 为 null 表示用清单默认的视频共享 */
data class CoverRef(val path: String, val share: String? = null)

data class Item(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val file: String? = null,
    val folder: String? = null,
    val cover: String? = null,
    /** 非空表示这是一个第三方应用入口，值为包名或「包名/Activity」 */
    val app: String? = null,
    val skipIntroSec: Int = 0,
    val skipOutroSec: Int = 0
) {
    val isFolder: Boolean get() = folder != null
    fun key(): String = id.ifEmpty { (file ?: folder ?: app ?: title) }
}

/**
 * 分区。gate = true 表示这是"今日必修"，必须全部看完才解锁后面 requires 指向它的分区。
 */
data class Section(
    val key: String,
    val title: String,
    val gate: Boolean = false,
    val requires: String? = null,
    val columns: Int = 5,
    val items: List<Item> = emptyList(),
    /** 可选分区图标名（内置矢量，见 ui.SectionIcons）；空 = 不显示 */
    val icon: String? = null,
    /** 自动轮换：从这个文件夹里每天取 count 个，按天推进 */
    val autoFolder: String? = null,
    val autoCount: Int = 2,
    /** 自动轮换起始集数（1-based，默认第 1 集） */
    val autoStartEpisode: Int = 1,
    /** 8765 触发「从头轮换」时写入的重置令牌，变化时将天序号归零 */
    val autoResetToken: String = ""
)

/**
 * 清单自动刷新策略。写在 tv.json 顶层，不写就全部用默认值（开启 / 15 秒 / 清单优先）。
 *
 * - enabled        关掉后只在冷启动、家长菜单、广播时读清单
 * - intervalSeconds 前台轮询间隔（5~3600 秒）；只在内容真的变了才重绘
 * - followAppList  清单 apps 段变化时，自动清掉电视上家长菜单的本地勾选，
 *                  让网页里改的应用列表立刻生效（否则本地勾选会一直盖住 entries）
 */
data class AutoRefresh(
    val enabled: Boolean = true,
    val intervalSeconds: Int = 15,
    val followAppList: Boolean = true
) {
    companion object {
        fun parse(o: JSONObject?): AutoRefresh {
            if (o == null) return AutoRefresh()
            return AutoRefresh(
                enabled = o.optBoolean("enabled", true),
                intervalSeconds = o.optInt("intervalSeconds", 15).coerceIn(5, 3600),
                followAppList = o.optBoolean("followAppList", true)
            )
        }
    }
}

/**
 * 远程功能开关（tv.json 顶层 `features` 段）。
 *
 * 存在的意义只有一个：**新逻辑出问题时，家长在编辑器改一行、15 秒后生效，不用重装 APK**。
 * 所以约定：
 *  - 新功能一律默认关闭（缺字段 = 关闭），写错类型也不抛异常；
 *  - 已经在用的老行为保持默认开启（例如 kioskPullback），升级后行为不变；
 *  - 判断只写 `if (Extras.feature("xxx"))`，不要在业务代码里各自解析 JSON。
 */
data class Features(val on: Map<String, Boolean> = emptyMap()) {

    val autoNext: Boolean get() = value("autoNext")
    val extWatchMs: Boolean get() = value("extWatchMs")
    val remoteControl: Boolean get() = value("remoteControl")
    val remainingNotice: Boolean get() = value("remainingNotice")
    val report: Boolean get() = value("report")
    val kioskPullback: Boolean get() = value("kioskPullback")
    val eyeCare: Boolean get() = value("eyeCare")
    val familyBoard: Boolean get() = value("familyBoard")
    val pinyinCheckIn: Boolean get() = value("pinyinCheckIn")

    fun value(name: String): Boolean = on[name] ?: defaultOf(name)

    fun toJsonString(): String = JSONObject().apply {
        DEFAULTS.keys.forEach { put(it, value(it)) }
    }.toString()

    companion object {
        /**
         * 已知开关与默认值。默认 true 的是「本来就有的行为」和「已在实机确认的 bug 修复」，
         * 其余全部 false —— 灰度、回滚都靠它。
         */
        val DEFAULTS: Map<String, Boolean> = linkedMapOf(
            "autoNext" to false,      // OPT-11 自动连播
            // 2026-11-10 实机确认：孩子从应用入口进优酷 2 小时不进账，等于绕过每日上限。
            // 这是修 bug 不是灰度新功能，装上就得生效；出问题改回 false，15 秒回滚。
            "extWatchMs" to true,     // OPT-04 外部应用计时
            "remoteControl" to false, // OPT-06 远程控制卡：新链路，先由家长在编辑器打开
            "remainingNotice" to true, // OPT-05 剩余时间预告，正式功能，装上即生效
            // OPT-08 周报只读、不改任何行为，默认开；出问题在设置页或 JSON 里关掉，入口立刻消失
            "report" to true,
            "kioskPullback" to true,  // 儿童锁「被切走后拉回」，老行为，默认开
            "eyeCare" to false,       // RQ-006 护眼模式：新功能，默认关，由家长在设置或 8765 开启
            "familyBoard" to false,   // RQ-009 家庭公告板与待办：新功能，默认关，配置公网服务后开启
            "pinyinCheckIn" to true   // RQ-016 每日拼音打卡：默认开，支持家长在设置页或 8765 随时开关
        )

        fun defaultOf(name: String): Boolean = DEFAULTS[name] ?: false

        fun parse(o: JSONObject?): Features {
            if (o == null) return Features()
            val m = LinkedHashMap<String, Boolean>()
            o.keys().forEach { k ->
                // 只认布尔；写成 "false" 字符串之类一律当默认值处理
                if (o.opt(k) is Boolean) m[k] = o.optBoolean(k)
            }
            return Features(m)
        }

        fun fromJson(s: String?): Features {
            if (s.isNullOrBlank()) return Features()
            return try {
                parse(JSONObject(s))
            } catch (e: Exception) {
                Features()
            }
        }
    }
}

/** 护眼配置 JSON 编解码（与 EyeCareMath.Config 解耦，保证 EyeCareMath 纯 JVM 无 org.json 依赖） */
object EyeCareConfigJson {
    fun toJson(c: EyeCareMath.Config): String = JSONObject().apply {
        put("scheduleMode", c.scheduleMode.key)
        put("window", c.window.ifBlank { EyeCareMath.DEFAULT_WINDOW })
        put("level", c.level.key)
    }.toString()

    fun parse(o: JSONObject?): EyeCareMath.Config {
        if (o == null) return EyeCareMath.Config()
        val mode = EyeCareMath.ScheduleMode.of(o.optString("scheduleMode", "all"))
        val rawWin = o.optString("window", EyeCareMath.DEFAULT_WINDOW).trim()
        val win = EyeCareMath.normalizeWindowText(rawWin) ?: EyeCareMath.DEFAULT_WINDOW
        val lvl = EyeCareMath.Level.of(o.optString("level", "medium"))
        return EyeCareMath.Config(scheduleMode = mode, window = win, level = lvl)
    }

    fun fromJson(raw: String?): EyeCareMath.Config {
        if (raw.isNullOrBlank()) return EyeCareMath.Config()
        return try {
            parse(JSONObject(raw))
        } catch (_: Exception) {
            EyeCareMath.Config()
        }
    }
}

/** 家庭公告板公网服务配置 JSON 编解码（与 FamilyBoardMath.Config 解耦，保证纯 JVM 单测无 org.json 依赖） */
object FamilyBoardConfigJson {
    fun toJson(c: FamilyBoardMath.Config): String = JSONObject().apply {
        put("url", FamilyBoardMath.normalizeUrl(c.url))
        put("token", c.token.trim())
        put("pollSeconds", FamilyBoardMath.clampPollSeconds(c.pollSeconds))
    }.toString()

    fun parse(o: JSONObject?): FamilyBoardMath.Config {
        if (o == null) return FamilyBoardMath.Config()
        return FamilyBoardMath.Config(
            url = FamilyBoardMath.normalizeUrl(o.optString("url", "")),
            token = o.optString("token", "").trim(),
            pollSeconds = FamilyBoardMath.clampPollSeconds(
                o.optInt("pollSeconds", FamilyBoardMath.DEFAULT_POLL_SECONDS)
            )
        )
    }

    fun fromJson(raw: String?): FamilyBoardMath.Config {
        if (raw.isNullOrBlank()) return FamilyBoardMath.Config()
        return try {
            parse(JSONObject(raw))
        } catch (_: Exception) {
            FamilyBoardMath.Config()
        }
    }
}

data class Playlist(
    val nas: NasConfig?,
    val sections: List<Section>,
    val pin: String = "1234",
    val passRatio: Float = 0.92f,  // 播放进度达到这个比例就算"看完"
    val schedule: Schedule? = null, // 可用时段 / 每日时长上限；不写就不限制
    val learning: Learning? = null,  // 锁屏右侧学习角；不写 = 启用内置题库
    val kiosk: Kiosk = Kiosk(),      // 儿童锁；不写 = 关闭，行为与旧版一致
    val apps: AppsConfig = AppsConfig(), // 家长允许的应用入口；不写 = 不显示
    val autoRefresh: AutoRefresh = AutoRefresh(), // 清单变更自动同步策略
    val features: Features = Features(),  // 远程功能开关；缺字段 = 默认值
    val eyeCare: EyeCareMath.Config = EyeCareMath.Config(), // RQ-006 护眼配置（全天/定时、时段、强度）
    val familyBoard: FamilyBoardMath.Config = FamilyBoardMath.Config(), // RQ-009 家庭公告板公网服务配置
    val configVersion: String = ""        // 配置版本号（由编辑器/电视端写入时自动打时间戳）
) {
    val gateSections: List<Section> get() = sections.filter { it.gate }
}

object PlaylistParser {

    /**
     * 兼容简写：也可以直接把 allowed / dailyLimitMinutes / lockMessage / pin 写在顶层。
     * 有 schedule 段时以 schedule 为准。
     */
    private fun scheduleFromLegacy(root: JSONObject): JSONObject? {
        val hasAny = root.has("allowed") || root.has("allowedHours") ||
            root.has("dailyLimitMinutes") || root.has("lockMessage")
        if (!hasAny) return null
        return JSONObject().apply {
            put("enabled", true)
            val arr = root.optJSONArray("allowed") ?: root.optJSONArray("allowedHours")
            if (arr != null) {
                put("weekday", arr)
                put("weekend", arr)
            }
            put("dailyLimitMinutes", root.optInt("dailyLimitMinutes", 0))
            if (root.has("lockMessage")) put("lockMessage", root.optString("lockMessage"))
            if (root.has("pin")) put("pin", root.optString("pin"))
        }
    }

    fun parse(json: String): Playlist {
        val root = JSONObject(json)

        val nas = root.optJSONObject("nas")?.let {
            NasConfig(
                host = it.optString("host", "192.168.31.72"),
                port = it.optInt("port", 445),
                user = it.optString("user", ""),
                password = it.optString("password", ""),
                share = it.optString("share", ""),
                gatewayPort = it.optInt("gatewayPort", 8765)
            )
        }

        val arr: JSONArray = root.optJSONArray("sections") ?: JSONArray()
        val sections = ArrayList<Section>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.getJSONObject(i)
            val key = s.optString("key", "section$i")
            val itemsArr = s.optJSONArray("items") ?: JSONArray()
            val items = ArrayList<Item>(itemsArr.length())
            for (j in 0 until itemsArr.length()) {
                val o = itemsArr.getJSONObject(j)
                val file = o.optString("file").ifBlank { null }
                val folder = o.optString("folder").ifBlank { null }
                val app = o.optString("app").ifBlank { o.optString("package").ifBlank { null } }
                if (file == null && folder == null && app == null) continue
                // 没写 id 时，用「路径」派生稳定 id，绝对不要用下标：
                // key() 是封面缓存、观看进度、今日完成标记的键，用 key_j 的话
                // 家长在编辑器里上下调一次顺序，所有封面和进度就整体错位了。
                val autoId = (file ?: folder ?: app).orEmpty().trimEnd('/').let {
                    if (it.isNotEmpty()) "p:" + it else key + "_" + j
                }
                items.add(
                    Item(
                        id = o.optString("id").ifBlank { autoId },
                        title = o.optString("title").ifBlank {
                            if (app != null) app.substringBefore('/')
                            else (file ?: folder ?: "").substringAfterLast('/')
                        },
                        subtitle = o.optString("subtitle").ifBlank { null },
                        file = file,
                        folder = folder,
                        cover = o.optString("cover").ifBlank { null },
                        app = app,
                        skipIntroSec = o.optInt("skipIntroSec", 0),
                        skipOutroSec = o.optInt("skipOutroSec", 0)
                    )
                )
            }
            val auto = s.optJSONObject("auto")
            sections.add(
                Section(
                    key = key,
                    title = s.optString("title", key),
                    gate = s.optBoolean("gate", false),
                    requires = s.optString("requires").ifBlank { null },
                    columns = s.optInt("columns", 5),
                    items = items,
                    icon = s.optString("icon").ifBlank { null },
                    autoFolder = auto?.optString("folder")?.ifBlank { null },
                    autoCount = auto?.optInt("count", 2) ?: 2,
                    autoStartEpisode = (auto?.optInt("startEpisode", 1) ?: 1).coerceAtLeast(1),
                    autoResetToken = auto?.optString("resetToken", "")?.trim().orEmpty()
                )
            )
        }

        return Playlist(
            nas = nas,
            sections = sections,
            pin = root.optString("pin", "1234"),
            passRatio = root.optDouble("passRatio", 0.92).toFloat(),
            schedule = Schedule.parse(
                root.optJSONObject("schedule") ?: scheduleFromLegacy(root)
            ),
            learning = Learning.parse(root.optJSONObject("learning")),
            kiosk = Kiosk.parse(root.optJSONObject("kiosk")),
            apps = AppsConfig.parse(root.optJSONObject("apps")),
            autoRefresh = AutoRefresh.parse(root.optJSONObject("autoRefresh")),
            features = Features.parse(root.optJSONObject("features")),
            eyeCare = EyeCareConfigJson.parse(root.optJSONObject("eyeCare")),
            familyBoard = FamilyBoardConfigJson.parse(root.optJSONObject("familyBoard")),
            configVersion = root.optString("configVersion", "").trim()
        )
    }
}
