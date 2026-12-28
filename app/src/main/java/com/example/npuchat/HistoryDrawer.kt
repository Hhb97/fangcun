package com.example.npuchat

import android.app.Activity
import android.app.AlertDialog
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.drawerlayout.widget.DrawerLayout
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 左侧的历史对话：可以搜索，按日期分组，点垃圾桶删除，长按改名或删除。 */
class HistoryDrawer(private val activity: Activity, private val session: ChatSession) {
    private val drawer = activity.findViewById<DrawerLayout>(R.id.drawer)
    private val list = activity.findViewById<LinearLayout>(R.id.history_list)
    private val search = activity.findViewById<EditText>(R.id.history_search)

    val isOpen get() = drawer.isDrawerOpen(Gravity.START)

    init {
        activity.findViewById<View>(R.id.history_new).setOnClickListener {
            session.newChat()
            close()
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = refresh()
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        })
        drawer.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerStateChanged(state: Int) {
                // 从边缘滑出来时也要显示最新内容
                if (state != DrawerLayout.STATE_IDLE && !isOpen) refresh()
            }

            override fun onDrawerClosed(view: View) {
                search.text.clear()
                hideKeyboard()
            }
        })
    }

    fun open() {
        hideKeyboard()
        refresh()
        drawer.openDrawer(Gravity.START)
    }

    fun close() = drawer.closeDrawer(Gravity.START)

    private fun refresh() {
        list.removeAllViews()
        val query = search.text.toString().trim()
        val chats = session.search(query)
        if (chats.isEmpty()) {
            addLabel(if (query.isEmpty()) "还没有对话" else "没有找到“$query”")
            return
        }
        val today = LocalDate.now()
        chats.groupBy { group(it.updatedAt, today, ZoneId.systemDefault()) }.forEach { (label, group) ->
            addLabel(label)
            group.forEach(::addChat)
        }
        if (query.isEmpty()) {
            val clear = activity.layoutInflater.inflate(R.layout.history_clear, list, false)
            clear.setOnClickListener { confirmClear(chats.size) }
            list.addView(clear)
        }
    }

    private fun addLabel(text: String) {
        val label = activity.layoutInflater.inflate(R.layout.history_label, list, false) as TextView
        label.text = text
        list.addView(label)
    }

    private fun addChat(chat: Chat) {
        val row = activity.layoutInflater.inflate(R.layout.history_row, list, false)
        row.findViewById<TextView>(R.id.history_title).text = chat.title
        row.findViewById<View>(R.id.history_delete).apply {
            contentDescription = "${activity.getString(R.string.delete)}“${chat.title}”"
            setOnClickListener { confirmDelete(chat) }
        }
        row.isSelected = chat.id == session.chat.id
        row.setOnClickListener {
            session.open(chat)
            close()
        }
        row.setOnLongClickListener {
            PopupMenu(activity, row).apply {
                menu.add(R.string.rename).setOnMenuItemClickListener { rename(chat); true }
                menu.add(R.string.delete).setOnMenuItemClickListener { confirmDelete(chat); true }
                show()
            }
            true
        }
        list.addView(row)
    }

    private fun rename(chat: Chat) {
        val input = EditText(activity).apply {
            setText(chat.title)
            setSelectAllOnFocus(true)
            maxLines = 1
            isSingleLine = true
        }
        val margin = (20 * activity.resources.displayMetrics.density).toInt()
        val frame = FrameLayout(activity).apply {
            setPadding(margin, margin / 2, margin, 0)
            addView(input)
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.rename)
            .setView(frame)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                session.rename(chat, input.text.toString())
                refresh()
            }
            .show()
        input.requestFocus()
    }

    private fun confirmDelete(chat: Chat) {
        AlertDialog.Builder(activity)
            .setTitle("删除这个对话？")
            .setMessage("“${chat.title}”连同里面的图片和语音，都会被永久删除，无法恢复。")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                session.delete(chat)
                refresh()
            }
            .show()
    }

    private fun confirmClear(count: Int) {
        AlertDialog.Builder(activity)
            .setTitle("清空全部历史？")
            .setMessage("全部 $count 个对话，连同里面的图片和语音，都会被永久删除，无法恢复。模型不受影响。")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.clear) { _, _ ->
                session.deleteAll()
                refresh()
            }
            .show()
    }

    private fun hideKeyboard() {
        activity.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(drawer.windowToken, 0)
    }

    companion object {
        fun group(time: Long, today: LocalDate, zone: ZoneId): String {
            val day = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
            return when {
                !day.isBefore(today) -> "今天"
                day == today.minusDays(1) -> "昨天"
                day.isAfter(today.minusDays(7)) -> "过去 7 天"
                else -> "更早"
            }
        }
    }
}
