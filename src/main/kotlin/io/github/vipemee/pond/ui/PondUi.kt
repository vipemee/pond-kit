package io.github.vipemee.pond.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.vipemee.pond.Cloud
import io.github.vipemee.pond.R
import io.github.vipemee.pond.pond

fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

/** The name of the app, as on its icon. */
val Context.appName: String get() = applicationInfo.loadLabel(packageManager).toString()

/** Why something failed, for a message on the screen. */
internal fun Context.reason(e: Throwable): String =
    pond.host.explain(e) ?: (e as? Cloud.Refused)?.detail?.ifEmpty { null } ?: e.message ?: e.javaClass.simpleName

fun Context.color(id: Int) = ContextCompat.getColor(this, id)

/** A screen: the dark top bar, a scrolling column that syncs when pulled down, and optionally something pinned below. */
class Page(val activity: AppCompatActivity, title: String, back: Boolean, val bottom: View? = null) {
    val bar = Toolbar(activity)
    val column = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(activity.dp(12), activity.dp(12), activity.dp(12), activity.dp(24))
    }

    /** What pulling the page down does once signed in; calls back when all is done. */
    var onPull: (done: () -> Unit) -> Unit = ::sync
    private val puller = SwipeRefreshLayout(activity)
    private var pulls = 0

    val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

    init {
        bar.setBackgroundColor(activity.color(R.color.hm_topbar))
        bar.setTitleTextColor(activity.color(R.color.hm_on_topbar))
        activity.setSupportActionBar(bar)
        activity.supportActionBar?.title = title
        activity.supportActionBar?.setDisplayHomeAsUpEnabled(back)
        bar.navigationIcon?.setTint(activity.color(R.color.hm_on_topbar))
        bar.overflowIcon?.mutate()?.setTint(activity.color(R.color.hm_on_topbar)) // the menu dots
        bar.setNavigationOnClickListener { activity.finish() }
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        puller.setColorSchemeColors(activity.color(R.color.hm_primary))
        puller.setProgressBackgroundColorSchemeColor(activity.color(R.color.hm_surface))
        puller.addView(ScrollView(activity).apply { addView(column) }, ViewGroup.LayoutParams(-1, -1))
        puller.setOnRefreshListener { pulled() }
        activity.lifecycle.addObserver(LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) released() })
        root.addView(puller, LinearLayout.LayoutParams(-1, 0, 1f))
        bottom?.let { root.addView(it) }
        // Android 15 draws under the system bars: keep the content and the keyboard clear of them.
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val i = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(i.left, i.top, i.right, i.bottom)
            WindowInsetsCompat.CONSUMED
        }
        activity.setContentView(root)
    }

    fun clear() = column.removeAllViews()

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    private fun released() {
        pulls++ // what still runs for an earlier pull no longer concerns this screen
        puller.isRefreshing = false
    }

    private fun pulled() {
        if (activity.pond.account == null) {
            released()
            toast(activity.getString(R.string.pond_pull_signed_out))
            return
        }
        val pull = ++pulls
        onPull { if (pull == pulls) released() }
    }

    private fun sync(done: () -> Unit) {
        if (activity.pond.nothingToSync) {
            toast(activity.getString(R.string.pond_pull_no_group))
            return done()
        }
        val pull = pulls
        activity.pond.sync { error ->
            if (error != null && pull == pulls) toast(activity.getString(R.string.pond_sync_failed, activity.reason(error)))
            done()
        }
    }

    fun add(view: View, top: Int = 0) {
        val p = LinearLayout.LayoutParams(-1, -2)
        p.setMargins(0, activity.dp(top), 0, activity.dp(8))
        column.addView(view, p)
    }

    fun heading(text: String) = add(activity.label(text, muted = true, size = 13f).apply { setTypeface(typeface, Typeface.BOLD) }, top = 8)

    fun note(text: String) = add(activity.label(text, muted = true))

    fun button(text: String, outlined: Boolean = false, onClick: () -> Unit) = add(activity.button(text, outlined, onClick))
}

fun Context.label(text: CharSequence, muted: Boolean = false, size: Float = 16f) = TextView(this).apply {
    this.text = text
    textSize = size
    setTextColor(color(if (muted) R.color.hm_on_surface_variant else R.color.hm_on_surface))
}

/** The title of what an app shares with a group, for the rows of [io.github.vipemee.pond.PondHost.groupRows]. */
fun Context.sharedHeading() = label(getString(R.string.pond_shared_with), muted = true, size = 13f).apply { setTypeface(typeface, Typeface.BOLD) }

fun Context.button(text: String, outlined: Boolean = false, onClick: () -> Unit): MaterialButton {
    val style = if (outlined) com.google.android.material.R.attr.materialButtonOutlinedStyle else com.google.android.material.R.attr.materialButtonStyle
    return MaterialButton(this, null, style).apply {
        this.text = text
        setOnClickListener { onClick() }
    }
}

/** A bordered row or card: [start] view, a title with an optional second line, [end] view. */
fun Context.card(title: CharSequence, subtitle: CharSequence? = null, start: View? = null, end: View? = null, onClick: (() -> Unit)? = null) =
    LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(52)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = GradientDrawable().apply {
            setColor(color(R.color.hm_surface))
            setStroke(dp(1), color(R.color.hm_outline))
            cornerRadius = dp(10).toFloat()
        }
        start?.let { addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(10) }) }
        val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(label(title))
        if (!subtitle.isNullOrEmpty()) texts.addView(label(subtitle, muted = true, size = 13f))
        addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        end?.let { addView(it) }
        if (onClick != null) setOnClickListener { onClick() }
    }

fun Context.animal(index: Int) = ImageView(this).apply {
    setImageBitmap(AnimalStyles.bitmap(index, resources.displayMetrics.density * 0.9f))
    contentDescription = getString(AnimalStyles.style(index).nameRes)
}

/** In the order of [io.github.vipemee.pond.GroupColors]. */
private val GROUP_COLORS = listOf(
    R.color.pond_group_green to R.string.pond_color_green,
    R.color.pond_group_blue to R.string.pond_color_blue,
    R.color.pond_group_orange to R.string.pond_color_orange,
    R.color.pond_group_purple to R.string.pond_color_purple,
    R.color.pond_group_pink to R.string.pond_color_pink,
    R.color.pond_group_turquoise to R.string.pond_color_turquoise,
    R.color.pond_group_brown to R.string.pond_color_brown,
    R.color.pond_group_grey to R.string.pond_color_grey,
)

fun Context.groupColor(index: Int) = color(GROUP_COLORS[index].first)

fun Context.groupColorName(index: Int) = getString(GROUP_COLORS[index].second)

/**
 * The sign of what is shared with a group, in the colour of that group ([io.github.vipemee.pond.GroupView.color]).
 * Colour alone is not enough: where it stands for a group, [description] names it.
 */
fun Context.groupMark(color: Int, description: String? = null) = ImageView(this).apply {
    setImageResource(R.drawable.pond_ic_group)
    setColorFilter(groupColor(color))
    contentDescription = description
}

fun Context.input(hint: String, value: String = "", type: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES) =
    EditText(this).apply {
        this.hint = hint
        inputType = type
        setText(value)
        setSingleLine()
        if (type and InputType.TYPE_MASK_VARIATION == InputType.TYPE_TEXT_VARIATION_PASSWORD) inputType = type
    }

fun Context.padded(vararg views: View) = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(24), dp(8), dp(24), 0)
    views.forEach { addView(it, ViewGroup.LayoutParams(-1, -2)) }
}

fun Context.confirm(message: String, action: String, onConfirm: () -> Unit) {
    MaterialAlertDialogBuilder(this).setMessage(message)
        .setPositiveButton(action) { _, _ -> onConfirm() }
        .setNegativeButton(R.string.pond_cancel, null).show()
}

fun Context.ask(
    title: String,
    hint: String,
    value: String = "",
    type: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
    onText: (String) -> Unit,
) {
    val field = input(hint, value, type)
    MaterialAlertDialogBuilder(this).setTitle(title).setView(padded(field))
        .setPositiveButton(R.string.pond_ok) { _, _ -> onText(field.text.toString()) }
        .setNegativeButton(R.string.pond_cancel, null).show()
}
