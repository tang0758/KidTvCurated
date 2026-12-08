package com.family.curated

import android.graphics.Paint
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.family.curated.data.ClockGuard
import com.family.curated.data.Extras
import com.family.curated.data.FamilyBoardMath
import com.family.curated.data.FamilyBoardStore
import com.family.curated.data.KioskKeys
import com.family.curated.data.Store
import com.family.curated.databinding.ActivityFamilyBoardBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 家庭公告板与待办双栏大屏（RQ-009）：
 *  - 左侧：有效公告与备忘录（置顶优先，自动隐藏已过期项）；
 *  - 右侧：家庭待办列表，遥控器选中按 OK 一键勾选完成 / 撤销；
 *  - 严守规则：免 PIN 查看，不启动 WatchClock，不联动看片时长与奖励加时。
 */
class FamilyBoardActivity : AppCompatActivity() {

    private lateinit var b: ActivityFamilyBoardBinding
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.CHINA)

    private var notices: List<FamilyBoardMath.Notice> = emptyList()
    private var todos: List<FamilyBoardMath.Todo> = emptyList()
    private var togglingId: String? = null

    private val boardListener = FamilyBoardStore.Listener {
        if (!isFinishing && !isDestroyed) render()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (KioskKeys.systemBlocked(keyCode)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        Extras.init(this)
        FamilyBoardStore.init(this)
        b = ActivityFamilyBoardBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.rvNotices.layoutManager = LinearLayoutManager(this)
        b.rvTodos.layoutManager = LinearLayoutManager(this)

        b.btnBoardRefresh.setOnFocusChangeListener { v, has ->
            v.animate().scaleX(if (has) 1.04f else 1f).scaleY(if (has) 1.04f else 1f)
                .setDuration(100).start()
        }
        b.btnBoardRefresh.setOnClickListener {
            b.tvBoardStatus.text = getString(R.string.family_board_status_syncing)
            FamilyBoardStore.refreshNowAsync { ok ->
                if (isFinishing || isDestroyed) return@refreshNowAsync
                Toast.makeText(
                    this,
                    getString(if (ok) R.string.family_board_refresh_ok else R.string.family_board_refresh_fail),
                    Toast.LENGTH_SHORT
                ).show()
                render()
            }
        }

        render()
        FamilyBoardStore.refreshNowAsync {
            if (!isFinishing && !isDestroyed) render()
        }
        b.btnBoardRefresh.post {
            when {
                todos.isNotEmpty() -> b.rvTodos.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    ?: b.btnBoardRefresh.requestFocus()
                notices.isNotEmpty() -> b.rvNotices.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    ?: b.btnBoardRefresh.requestFocus()
                else -> b.btnBoardRefresh.requestFocus()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        FamilyBoardStore.register(boardListener)
    }

    override fun onStop() {
        FamilyBoardStore.unregister(boardListener)
        super.onStop()
    }

    private fun render() {
        val cfg = Extras.familyBoard()
        val snap = FamilyBoardStore.current()
        val nowMs = ClockGuard.now()

        b.tvBoardStatus.text = when {
            !cfg.isConfigured -> getString(R.string.family_board_status_unconfigured)
            snap.syncedAtMs > 0L -> getString(R.string.family_board_status_synced, timeFmt.format(Date(snap.syncedAtMs)))
            else -> getString(R.string.family_board_status_syncing)
        }

        notices = FamilyBoardMath.activeNotices(snap.notices, nowMs)
        todos = FamilyBoardMath.sortedTodos(snap.todos)

        b.tvNoticesHeader.text = getString(R.string.family_board_sec_notices, notices.size)
        b.tvNoticesEmpty.visibility = if (notices.isEmpty()) View.VISIBLE else View.GONE
        b.rvNotices.adapter = NoticeAdapter(notices, nowMs)

        val pendingCount = todos.count { !it.done }
        b.tvTodosHeader.text = getString(R.string.family_board_sec_todos, pendingCount, todos.size)
        b.tvTodosEmpty.visibility = if (todos.isEmpty()) View.VISIBLE else View.GONE
        b.rvTodos.adapter = TodoAdapter(todos) { todo -> onToggleTodo(todo) }
    }

    private fun onToggleTodo(todo: FamilyBoardMath.Todo) {
        if (togglingId != null) return
        togglingId = todo.id
        FamilyBoardStore.toggleTodoAsync(todo.id) { ok, newDone ->
            togglingId = null
            if (isFinishing || isDestroyed) return@toggleTodoAsync
            val msg = when {
                !ok -> getString(R.string.family_board_todo_toggle_fail)
                newDone -> getString(R.string.family_board_todo_done_toast, todo.title)
                else -> getString(R.string.family_board_todo_undone_toast, todo.title)
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            render()
        }
    }

    private fun formatExpire(expireAtMs: Long, nowMs: Long): String {
        val h = FamilyBoardMath.remainingHours(expireAtMs, nowMs)
        return when {
            h <= 0L -> getString(R.string.family_board_expire_forever)
            h <= 24L -> getString(R.string.family_board_expire_hours, h)
            else -> getString(R.string.family_board_expire_days, (h + 23L) / 24L)
        }
    }

    private fun formatShortTime(tsMs: Long, nowMs: Long): String {
        if (tsMs <= 0L) return ""
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = tsMs }
        val nowCal = java.util.Calendar.getInstance().apply { timeInMillis = nowMs }
        val hm = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(tsMs))
        val sameYear = cal.get(java.util.Calendar.YEAR) == nowCal.get(java.util.Calendar.YEAR)
        val dayDiff = if (sameYear) {
            nowCal.get(java.util.Calendar.DAY_OF_YEAR) - cal.get(java.util.Calendar.DAY_OF_YEAR)
        } else {
            -1
        }
        return when (dayDiff) {
            0 -> getString(R.string.family_board_time_today, hm)
            1 -> getString(R.string.family_board_time_yesterday, hm)
            else -> SimpleDateFormat("M/d HH:mm", Locale.getDefault()).format(Date(tsMs))
        }
    }

    private inner class NoticeAdapter(
        private val items: List<FamilyBoardMath.Notice>,
        private val nowMs: Long
    ) : RecyclerView.Adapter<NoticeAdapter.VH>() {

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val root: View = v.findViewById(R.id.noticeRowRoot)
            val tvContent: TextView = v.findViewById(R.id.tvNoticeContent)
            val tvMeta: TextView = v.findViewById(R.id.tvNoticeMeta)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_family_notice, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val n = items[position]
            holder.tvContent.text = if (n.pinned) "📌 ${n.content}" else n.content
            holder.tvContent.setTextColor(
                if (n.pinned) getColor(R.color.accent) else getColor(R.color.text_primary)
            )
            val exp = formatExpire(n.expireAtMs, nowMs)
            val ts = formatShortTime(if (n.createdAtMs > 0L) n.createdAtMs else n.updatedAtMs, nowMs)
            holder.tvMeta.text = listOf(n.author, ts, exp).filter { it.isNotBlank() }.joinToString(" · ")
            holder.root.setOnFocusChangeListener { v, has ->
                v.animate().scaleX(if (has) 1.02f else 1f).scaleY(if (has) 1.02f else 1f)
                    .setDuration(90).start()
            }
        }
    }

    private inner class TodoAdapter(
        private val items: List<FamilyBoardMath.Todo>,
        private val onClick: (FamilyBoardMath.Todo) -> Unit
    ) : RecyclerView.Adapter<TodoAdapter.VH>() {

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val root: View = v.findViewById(R.id.todoRowRoot)
            val tvCheck: TextView = v.findViewById(R.id.tvTodoCheck)
            val tvTitle: TextView = v.findViewById(R.id.tvTodoTitle)
            val tvMeta: TextView = v.findViewById(R.id.tvTodoMeta)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_family_todo, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val t = items[position]
            holder.tvCheck.text = if (t.done) "✅" else "☐"
            holder.tvTitle.text = t.title
            if (t.done) {
                holder.tvTitle.paintFlags = holder.tvTitle.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                holder.tvTitle.setTextColor(getColor(R.color.text_secondary))
            } else {
                holder.tvTitle.paintFlags = holder.tvTitle.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
                holder.tvTitle.setTextColor(getColor(R.color.text_primary))
            }
            val ts = formatShortTime(
                if (t.createdAtMs > 0L) t.createdAtMs else t.updatedAtMs,
                System.currentTimeMillis()
            )
            val metaText = listOf(t.author, ts).filter { it.isNotBlank() }.joinToString(" · ")
            if (metaText.isNotBlank()) {
                holder.tvMeta.visibility = View.VISIBLE
                holder.tvMeta.text = metaText
            } else {
                holder.tvMeta.visibility = View.GONE
            }
            holder.root.setOnClickListener { onClick(t) }
            holder.root.setOnFocusChangeListener { v, has ->
                v.animate().scaleX(if (has) 1.02f else 1f).scaleY(if (has) 1.02f else 1f)
                    .setDuration(90).start()
            }
        }
    }
}
