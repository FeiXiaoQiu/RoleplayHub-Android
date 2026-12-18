package com.roleplayhub.app

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 玻璃质感的原生弹层：悬浮菜单、提示框、进度框统一走这里。
 * Android 12 及以上会额外对背后的画面做模糊，形成液态玻璃效果。
 */
object GlassUi {
    data class Item(val title: String, val subtitle: String, val action: () -> Unit)

    data class Action(val text: String, val primary: Boolean = false, val onClick: (() -> Unit)? = null)

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun stylize(dialog: Dialog, widthRatio: Float) {
        val window = dialog.window ?: return
        val ctx = dialog.context
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setDimAmount(0.32f)
        window.setLayout(
            (ctx.resources.displayMetrics.widthPixels * widthRatio).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            window.setBackgroundBlurRadius(dp(ctx, 20))
        }
    }

    /** 通用提示框：按钮从右到左排列，primary 放最右。 */
    fun message(context: Context, title: String, text: String, actions: List<Action>): Dialog {
        val dialog = Dialog(context, R.style.GlassDialog)
        dialog.setContentView(R.layout.dialog_glass)
        dialog.findViewById<TextView>(R.id.glass_title).text = title
        val messageView = dialog.findViewById<TextView>(R.id.glass_message)
        messageView.text = text
        val buttons = dialog.findViewById<LinearLayout>(R.id.glass_buttons)
        if (actions.isEmpty()) {
            buttons.visibility = View.GONE
        } else {
            actions.forEach { action ->
                buttons.addView(buildButton(dialog, action), buttonParams(context, buttons.childCount))
            }
        }
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()
        stylize(dialog, 0.88f)
        limitScroll(dialog, 320)
        return dialog
    }

    /** 进度框：不可取消，正文用 updateProgress 更新。 */
    fun progress(context: Context, title: String, text: String = ""): Dialog {
        val dialog = Dialog(context, R.style.GlassDialog)
        dialog.setContentView(R.layout.dialog_glass)
        dialog.findViewById<TextView>(R.id.glass_title).text = title
        val messageView = dialog.findViewById<TextView>(R.id.glass_message)
        messageView.text = text
        if (text.isEmpty()) messageView.visibility = View.GONE
        dialog.findViewById<LinearLayout>(R.id.glass_buttons).visibility = View.GONE
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        stylize(dialog, 0.76f)
        return dialog
    }

    fun updateProgress(dialog: Dialog, text: String) {
        dialog.findViewById<TextView>(R.id.glass_message)?.apply {
            visibility = View.VISIBLE
            this.text = text
        }
    }

    /** 悬浮菜单：贴底弹出的玻璃卡片。 */
    fun menu(context: Context, items: List<Item>): Dialog {
        val dialog = Dialog(context, R.style.GlassDialog)
        dialog.setContentView(R.layout.dialog_glass_menu)
        val container = dialog.findViewById<LinearLayout>(R.id.glass_menu_items)
        val inflater = LayoutInflater.from(context)
        items.forEachIndexed { index, item ->
            val row = inflater.inflate(R.layout.item_glass_menu, container, false)
            row.findViewById<TextView>(R.id.glass_item_title).text = item.title
            row.findViewById<TextView>(R.id.glass_item_subtitle).text = item.subtitle
            row.setOnClickListener {
                dialog.dismiss()
                item.action()
            }
            container.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { if (index > 0) topMargin = dp(context, 2) })
        }
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()
        stylize(dialog, 0.88f)
        dialog.window?.apply {
            setGravity(Gravity.BOTTOM)
            setLayout(
                (context.resources.displayMetrics.widthPixels * 0.88f).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            decorView.setPadding(0, 0, 0, dp(context, 90))
        }
        return dialog
    }

    private fun buildButton(dialog: Dialog, action: Action): TextView {
        val context = dialog.context
        return TextView(context).apply {
            text = action.text
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(if (action.primary) Color.WHITE else Color.parseColor("#3F4252"))
            setBackgroundResource(
                if (action.primary) R.drawable.glass_button_primary else R.drawable.glass_button_secondary
            )
            setPadding(dp(context, 18), dp(context, 10), dp(context, 18), dp(context, 10))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                dialog.dismiss()
                action.onClick?.invoke()
            }
        }
    }

    private fun buttonParams(context: Context, index: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { if (index > 0) marginStart = dp(context, 8) }

    /** 正文过长时把滚动区限制在合理高度，避免撑满屏幕。 */
    private fun limitScroll(dialog: Dialog, maxDp: Int) {
        val scroll = dialog.findViewById<ScrollView>(R.id.glass_scroll) ?: return
        val messageView = dialog.findViewById<TextView>(R.id.glass_message) ?: return
        val max = dp(dialog.context, maxDp)
        scroll.post {
            if (messageView.height > max) {
                val params = scroll.layoutParams
                params.height = max
                scroll.layoutParams = params
            }
        }
    }
}
