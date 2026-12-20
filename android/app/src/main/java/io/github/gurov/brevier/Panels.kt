package io.github.gurov.brevier

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.LeadingMarginSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** Пиксели из dp: подписи и поля интерфейса, а не статьи. */
fun Context.dp(value: Float): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics).toInt()

/** Кнопка-значок: без рамки, с отметкой нажатия в тёплом ряду бумаги. */
fun Context.iconButton(icon: Int, description: String, palette: Palette, click: () -> Unit): ImageButton =
    ImageButton(this).apply {
        setImageResource(icon)
        contentDescription = description
        tooltip(description)
        imageTintList = ColorStateList.valueOf(palette.ink)
        background = pressable(palette.touched, dp(20f).toFloat())
        val pad = dp(8f)
        setPadding(pad, pad, pad, pad)
        setOnClickListener { click() }
    }

fun View.tooltip(text: String) {
    if (android.os.Build.VERSION.SDK_INT >= 26) tooltipText = text
}

/** Фон, темнеющий под пальцем. */
fun pressable(touched: Int, radius: Float): StateListDrawable = StateListDrawable().apply {
    addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply {
        setColor(touched)
        cornerRadius = radius
    })
    addState(intArrayOf(), GradientDrawable().apply { setColor(0) })
}

/** Подпись интерфейса: гарнитура та же, что у статьи, — продукт один. */
fun Context.label(text: String, fonts: Fonts, color: Int, sp: Float = 15f, medium: Boolean = false): TextView =
    TextView(this).apply {
        this.text = text
        typeface = if (medium) fonts.medium else fonts.regular
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
    }

/** Строка полки: оглавление прокручивает, строка проекта и сайта уводит. */
sealed class ShelfRow {
    class Header(val title: String) : ShelfRow()
    /** `inner` — веха раздела, где читатель (#19): строка временная, своей доли у неё нет. */
    class Jump(
        val title: String,
        val level: Int,
        val at: Int,
        val heading: Boolean,
        val place: String? = null,
        val inner: Boolean = false,
    ) : ShelfRow()
    class Open(val title: String, val address: String, val dim: Boolean) : ShelfRow()
    /** Заметка (#39): начало цитаты и приписанное; нажатие — к месту в тексте. */
    class Note(val note: NoteSpot) : ShelfRow()
}

/**
 * Полка — оглавление и навигация, выдвижная справа. На десктопе она стоит
 * рядом со статьёй; на телефоне рядом места нет, и она выезжает поверх.
 *
 * Группы — в том же порядке, что в окне: точки входа в документацию проекта,
 * заметки читателя (#39), оглавление открытой страницы, ленты, навигация сайта. Группа проекта и группа
 * сайта подписаны всегда — их строки уводят со страницы, и знать об этом
 * читатель должен до нажатия.
 */
@SuppressLint("ViewConstructor")
class Shelf(context: Context, private val fonts: Fonts, private val pick: (ShelfRow) -> Unit) : FrameLayout(context) {
    private val scrim = View(context)
    private val panel = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val title: TextView
    private val list = ListView(context)
    private var rows: List<ShelfRow> = emptyList()
    private var here = -1
    /** Доли прочитанного по разделам (#19) — в порядке строк оглавления. */
    private var shares = FloatArray(0)
    /** Номер строки среди строк оглавления: по нему берётся её доля. */
    private var jumps = IntArray(0)
    /** Вехи какого раздела вставлены (#19) — номер среди строк оглавления — и их места. */
    private var split = -1
    private var splitAt = IntArray(0)
    private lateinit var palette: Palette

    init {
        visibility = GONE
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        scrim.setOnClickListener { hide() }
        title = TextView(context).apply {
            text = tr("Contents")
            typeface = fonts.medium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(context.dp(16f), context.dp(14f), context.dp(16f), context.dp(8f))
        }
        panel.addView(title)
        list.divider = null
        list.adapter = Adapter()
        list.setOnItemClickListener { _, _, position, _ ->
            val row = rows.getOrNull(position) ?: return@setOnItemClickListener
            if (row !is ShelfRow.Header) pick(row)
        }
        panel.addView(list, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        val width = minOf(context.dp(320f), (context.resources.displayMetrics.widthPixels * 0.82f).toInt())
        addView(panel, LayoutParams(width, LayoutParams.MATCH_PARENT, Gravity.END))
    }

    fun paint(palette: Palette) {
        this.palette = palette
        scrim.setBackgroundColor(0x55000000)
        panel.setBackgroundColor(palette.shelf)
        title.setTextColor(palette.dim)
        (list.adapter as Adapter).notifyDataSetChanged()
    }

    fun fill(rows: List<ShelfRow>) {
        this.rows = rows
        here = -1
        split = -1
        splitAt = IntArray(0)
        count()
        shares = FloatArray(0)
        (list.adapter as Adapter).notifyDataSetChanged()
    }

    /** Номера строк оглавления: вехи раздела в счёт не идут, доли у них нет. */
    private fun count() {
        var jump = 0
        jumps = IntArray(rows.size) { index ->
            val row = rows[index]
            if (row is ShelfRow.Jump && !row.inner) jump++ else -1
        }
    }

    /**
     * Вехи раздела, где читатель (#19), — под строкой этого раздела (`section` —
     * её номер среди строк оглавления); вехи прежнего раздела уходят. Те же
     * вехи — ничего не трогаем: полка не должна мигать на каждой прокрутке.
     */
    fun split(section: Int, marks: List<ShelfRow.Jump>) {
        val places = marks.map { it.at }.toIntArray()
        if (section == split && places.contentEquals(splitAt)) return
        val base = rows.filterNot { it is ShelfRow.Jump && it.inner }
        var at = -1
        var seen = 0
        for ((index, row) in base.withIndex()) {
            if (row is ShelfRow.Jump) {
                if (seen == section) { at = index; break }
                seen++
            }
        }
        rows = if (at < 0 || marks.isEmpty()) base else base.subList(0, at + 1) + marks + base.subList(at + 1, base.size)
        split = if (at < 0) -1 else section
        splitAt = if (at < 0) IntArray(0) else places
        here = -1
        count()
        (list.adapter as Adapter).notifyDataSetChanged()
    }

    /** Свежие доли прочитанного (#19). Перерисовываем, только если что-то сдвинулось. */
    fun shares(next: FloatArray) {
        if (next.contentEquals(shares)) return
        shares = next
        if (open) (list.adapter as Adapter).notifyDataSetChanged()
    }

    val empty: Boolean get() = rows.isEmpty()
    val open: Boolean get() = visibility == VISIBLE

    fun show() {
        visibility = VISIBLE
        reveal()
    }

    /** Довести список до строки, где читатель, — с парой строк над ней. */
    fun reveal() {
        if (here >= 0) list.setSelection(maxOf(0, here - 2))
    }

    fun hide() {
        visibility = GONE
    }

    /** Отметить строку того места, где читатель сейчас. */
    fun follow(offset: Int?) {
        var found = -1
        if (offset != null) {
            for ((index, row) in rows.withIndex()) {
                if (row is ShelfRow.Jump) {
                    if (row.at <= offset) found = index else break
                }
            }
        }
        if (found != here) {
            here = found
            (list.adapter as Adapter).notifyDataSetChanged()
        }
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun isEnabled(position: Int) = rows[position] !is ShelfRow.Header
        override fun getViewTypeCount() = 1
        override fun getItemViewType(position: Int) = 0

        override fun getView(position: Int, convert: View?, parent: ViewGroup): View {
            val view = (convert as? TextView) ?: TextView(context).apply {
                // Многоточие — только тому, что не влезло в пять строк: по
                // обрезанному заголовку раздел не опознать.
                maxLines = 5
                ellipsize = TextUtils.TruncateAt.END
            }
            val side = context.dp(16f)
            when (val row = rows[position]) {
                is ShelfRow.Header -> {
                    view.text = row.title
                    view.typeface = fonts.regular
                    view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    view.setTextColor(palette.dim)
                    view.setPadding(side, context.dp(14f), side, context.dp(4f))
                    view.background = null
                }
                is ShelfRow.Jump -> {
                    view.text = row.title
                    view.typeface = fonts.regular
                    view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    // Веха — не структура автора, а наша выжимка. Пусть это видно.
                    view.setTextColor(if (row.heading) palette.ink else palette.dim)
                    // Место вехи (#24) стоит справа, как номер страницы в оглавлении,
                    // — столбцом шириной «100%», чтобы текст под него не заходил.
                    val place = row.place?.let { PlaceMark(view, it, palette.dim, side) }
                    val right = side + (place?.let { it.room() + context.dp(8f) } ?: 0)
                    view.setPadding(side + context.dp(12f) * (row.level - 1).coerceAtLeast(0), context.dp(7f), right, context.dp(7f))
                    val base = if (position == here) GradientDrawable().apply { setColor(palette.chosen) } else pressable(palette.touched, 0f)
                    // Справа — тонкая полоска: сколько раздела прочитано (#19).
                    val share = shares.getOrNull(jumps.getOrElse(position) { -1 }) ?: 0f
                    val layers = listOfNotNull(
                        base,
                        place,
                        if (share > 0f) ShareMark(share, palette.rule, palette.dim, context.dp(3f), context.dp(7f)) else null,
                    )
                    view.background = if (layers.size == 1) base else android.graphics.drawable.LayerDrawable(layers.toTypedArray())
                }
                is ShelfRow.Open -> {
                    view.text = row.title
                    view.typeface = fonts.regular
                    view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    view.setTextColor(if (row.dim) palette.dim else palette.ink)
                    view.setPadding(side, context.dp(7f), side, context.dp(7f))
                    view.background = pressable(palette.touched, 0f)
                }
                is ShelfRow.Note -> {
                    // Цитата — краской, приписанное — приглушённо под ней;
                    // потерявшая место цитата приглушена вся.
                    val note = row.note
                    val text = android.text.SpannableStringBuilder(note.quote)
                    if (note.text.isNotEmpty()) {
                        val at = text.length
                        text.append("\n").append(note.text)
                        text.setSpan(android.text.style.ForegroundColorSpan(palette.dim), at, text.length, 0)
                        text.setSpan(android.text.style.RelativeSizeSpan(0.93f), at, text.length, 0)
                    }
                    view.text = text
                    view.typeface = fonts.regular
                    view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    view.setTextColor(if (note.placed) palette.ink else palette.dim)
                    view.setPadding(side + context.dp(8f), context.dp(7f), side, context.dp(7f))
                    // Слева — полоска цвета заметки: та же, что под текстом.
                    view.background = android.graphics.drawable.LayerDrawable(arrayOf(
                        pressable(palette.touched, 0f),
                        NoteMark(if (note.placed) palette.noteRule else palette.rule, side, context.dp(3f), context.dp(8f)),
                    ))
                }
            }
            return view
        }
    }
}

/**
 * Место вехи в тексте — «40%» (#24) — у правого края строки полки, на линии
 * первой строки: тем же кеглем и гарнитурой, что подпись, цифрами одной
 * ширины. Рисует фон, а не второй `TextView`: строка полки — один вид.
 */
class PlaceMark(
    private val view: TextView,
    private val text: String,
    color: Int,
    private val right: Int,
) : android.graphics.drawable.Drawable() {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        textSize = view.textSize
        typeface = view.typeface
        fontFeatureSettings = "tnum"
        textAlign = android.graphics.Paint.Align.RIGHT
    }

    /** Ширина столбца: самое длинное, что бывает, — «100%». */
    fun room() = kotlin.math.ceil(paint.measureText("100%")).toInt()

    override fun draw(canvas: android.graphics.Canvas) {
        val baseline = view.baseline
        if (baseline < 0) return
        canvas.drawText(text, (bounds.right - right).toFloat(), (bounds.top + baseline).toFloat(), paint)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(filter: android.graphics.ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

/** Полоска цвета заметки у левого края строки полки (#39). */
class NoteMark(
    private val color: Int,
    private val left: Int,
    private val width: Int,
    private val inset: Int,
) : android.graphics.drawable.Drawable() {
    private val paint = android.graphics.Paint()

    override fun draw(canvas: android.graphics.Canvas) {
        val top = bounds.top + inset
        val bottom = bounds.bottom - inset
        if (bottom <= top) return
        paint.color = color
        val x = bounds.left + left
        canvas.drawRect(x.toFloat(), top.toFloat(), (x + width).toFloat(), bottom.toFloat(), paint)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(filter: android.graphics.ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

/**
 * Доля прочитанного раздела (#19) — тонкая полоска у правого края строки
 * оглавления: дорожка и залитое сверху. Молчит, пока раздел не начат.
 */
class ShareMark(
    private val share: Float,
    private val track: Int,
    private val fill: Int,
    private val width: Int,
    private val inset: Int,
) : android.graphics.drawable.Drawable() {
    private val paint = android.graphics.Paint()

    override fun draw(canvas: android.graphics.Canvas) {
        val right = bounds.right - inset
        val left = right - width
        val top = bounds.top + inset
        val bottom = bounds.bottom - inset
        if (bottom <= top) return
        paint.color = track
        canvas.drawRect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), paint)
        paint.color = fill
        canvas.drawRect(left.toFloat(), top.toFloat(), right.toFloat(), top + (bottom - top) * share.coerceIn(0f, 1f), paint)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(filter: android.graphics.ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

/**
 * Полоса внизу статьи (#19): тонкая линия, докуда дошли — темнее, начала
 * разделов — точками, как в читалках книг (CoolReader). Что рисовать,
 * отдаёт `source`: докуда дошли, длина текста и начала разделов — в UTF-16.
 * Заметки (#39) — квадратиками цвета заметки (`notes`).
 */
class ProgressStrip(context: Context) : View(context) {
    var palette: Palette? = null
        set(value) {
            field = value
            // Фон — бумага: полоса часть страницы, а не окна.
            value?.let { setBackgroundColor(it.paper) }
            invalidate()
        }
    var source: () -> Triple<Int, Int, List<Int>>? = { null }
    var notes: () -> List<Int> = { emptyList() }
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: android.graphics.Canvas) {
        val palette = palette ?: return
        val (reached, total, marks) = source() ?: return
        if (total <= 0) return
        val margin = context.dp(14f).toFloat()
        val span = (width - margin * 2).coerceAtLeast(1f)
        val y = height / 2f
        fun x(at: Int) = margin + span * (at.coerceIn(0, total).toFloat() / total)
        paint.color = palette.rule
        paint.strokeWidth = context.dp(1f).toFloat()
        canvas.drawLine(margin, y, margin + span, y, paint)
        paint.color = palette.dim
        paint.strokeWidth = context.dp(2f).toFloat()
        canvas.drawLine(margin, y, x(reached), y, paint)
        val radius = context.dp(1.6f).toFloat()
        for (at in marks) {
            paint.color = palette.dim
            paint.alpha = if (at <= reached) 230 else 110
            canvas.drawCircle(x(at), y, radius, paint)
        }
        paint.alpha = 255
        // Квадратик крупнее точки раздела: заметку ищут глазами.
        val side = context.dp(2.4f).toFloat()
        paint.color = palette.noteRule
        for (at in notes()) {
            canvas.drawRect(x(at) - side, y - side, x(at) + side, y + side, paint)
        }
    }
}

/** Список вкладок: на телефоне корешков в ряд не уместить, поэтому — листом. */
@SuppressLint("ViewConstructor")
class TabList(
    context: Context,
    private val fonts: Fonts,
    private val choose: (Int) -> Unit,
    private val close: (Int) -> Unit,
    private val fresh: () -> Unit,
    private val closeAll: () -> Unit,
) : LinearLayout(context) {
    private val head = LinearLayout(context)
    private val list = ListView(context)
    private val caption: TextView
    /**
     * «Close all N tabs» (#70) — внизу листа, словами и с числом: найти просто,
     * а случайно задеть трудно. Она далеко от крестиков строк, от «New tab»
     * и от крестика, закрывающего сам лист, и отделена чертой; промах всё равно
     * возвращается одним «Undo» (как одна вкладка в #52), без вопроса: на вопрос
     * отвечают «да» по привычке, не читая.
     */
    private val rule = View(context)
    private val foot = LinearLayout(context)
    private val everything: android.widget.Button
    private var items: List<Pair<String, String>> = emptyList()
    private var current = 0
    private lateinit var palette: Palette
    private var add: ImageButton? = null
    private var hide: ImageButton? = null

    init {
        orientation = VERTICAL
        visibility = GONE
        isClickable = true
        head.gravity = Gravity.CENTER_VERTICAL
        caption = TextView(context).apply {
            text = tr("Tabs")
            typeface = fonts.medium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        }
        head.setPadding(context.dp(16f), context.dp(8f), context.dp(8f), context.dp(8f))
        head.addView(caption, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(head)
        list.divider = null
        list.adapter = Adapter()
        list.setOnItemClickListener { _, _, position, _ -> choose(position) }
        addView(list, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        // Черта над низом: кнопка — не последняя строка списка.
        addView(rule, LayoutParams(LayoutParams.MATCH_PARENT, maxOf(1, context.dp(1f))))
        foot.gravity = Gravity.CENTER
        foot.setPadding(context.dp(16f), context.dp(12f), context.dp(16f), context.dp(12f))
        // Кнопка, а не подпись: TalkBack так её и называет.
        everything = android.widget.Button(context).apply {
            isAllCaps = false
            typeface = fonts.medium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            stateListAnimator = null
            minHeight = context.dp(48f)
            minimumHeight = context.dp(48f)
            val side = context.dp(20f)
            setPadding(side, context.dp(10f), side, context.dp(10f))
            setOnClickListener { closeAll() }
        }
        foot.addView(everything, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(foot, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun paint(palette: Palette) {
        this.palette = palette
        setBackgroundColor(palette.shelf)
        caption.setTextColor(palette.ink)
        add?.let { head.removeView(it) }
        hide?.let { head.removeView(it) }
        add = context.iconButton(R.drawable.ic_add, tr("New tab"), palette) { fresh() }.also { head.addView(it) }
        hide = context.iconButton(R.drawable.ic_close, tr("Close the list"), palette) { visibility = GONE }.also { head.addView(it) }
        rule.setBackgroundColor(palette.rule)
        everything.setTextColor(palette.ink)
        everything.background = android.graphics.drawable.LayerDrawable(arrayOf(
            GradientDrawable().apply {
                setStroke(context.dp(1f), palette.rule)
                cornerRadius = context.dp(6f).toFloat()
            },
            pressable(palette.touched, context.dp(6f).toFloat()),
        ))
        (list.adapter as Adapter).notifyDataSetChanged()
    }

    fun fill(items: List<Pair<String, String>>, current: Int) {
        this.items = items
        this.current = current
        (list.adapter as Adapter).notifyDataSetChanged()
        list.setSelection(maxOf(0, current - 2))
        // Одна вкладка закрывается своим крестиком; «все» — это две и больше.
        foot.visibility = if (items.size >= 2) VISIBLE else GONE
        rule.visibility = foot.visibility
        if (items.size >= 2) everything.text = trn("Close all {n} tab", "Close all {n} tabs", items.size)
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convert: View?, parent: ViewGroup): View {
            val row = SwipeRow(context) { close(position) }.apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(context.dp(16f), context.dp(6f), context.dp(4f), context.dp(6f))
                background = if (position == current) GradientDrawable().apply { setColor(palette.chosen) } else pressable(palette.touched, 0f)
            }
            val text = LinearLayout(context).apply { orientation = VERTICAL }
            val (title, address) = items[position]
            text.addView(context.label(title, fonts, palette.ink, 15f).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            if (address.isNotEmpty()) text.addView(context.label(address, fonts, palette.dim, 12f).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            row.addView(text, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            row.addView(context.iconButton(R.drawable.ic_close, tr("Close tab"), palette) { close(position) })
            // Нажатие — на самой строке: в строке с кнопкой `ListView` своё
            // нажатие строке не отдаёт.
            row.setOnClickListener { choose(position) }
            return row
        }
    }
}

/**
 * Строка, которую смахивают вбок (#52), как вкладки у Chrome и Firefox:
 * смахивают там, где палец, — высота строк, которые съезжают на место
 * закрытой, больше не важна. Нажатие и крестик внутри работают как прежде;
 * крестик остаётся для TalkBack и для тех, кто не смахивает.
 *
 * Смахиванием считается движение, где вбок заметно больше, чем вверх-вниз:
 * иначе это прокрутка списка, и её забирает `ListView`.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class SwipeRow(context: Context, private val swiped: () -> Unit) : LinearLayout(context) {
    private val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    private val fling = android.view.ViewConfiguration.get(context).scaledMinimumFlingVelocity * 4
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var gone = false
    private var tracker: android.view.VelocityTracker? = null

    override fun onInterceptTouchEvent(event: android.view.MotionEvent): Boolean {
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> start(event)
            android.view.MotionEvent.ACTION_MOVE -> {
                tracker?.addMovement(event)
                if (sideways(event)) return true
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> stop()
        }
        return false
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (gone) return true
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> start(event)
            android.view.MotionEvent.ACTION_MOVE -> {
                tracker?.addMovement(event)
                if (!dragging && sideways(event)) {
                    // Нажатие строки, которое уже началось, — отменить.
                    val cancel = android.view.MotionEvent.obtain(event).apply { action = android.view.MotionEvent.ACTION_CANCEL }
                    super.onTouchEvent(cancel)
                    cancel.recycle()
                }
                if (dragging) {
                    translationX = event.rawX - downX
                    alpha = 1f - minOf(1f, Math.abs(translationX) / width.coerceAtLeast(1))
                    return true
                }
            }
            android.view.MotionEvent.ACTION_UP -> if (dragging) {
                tracker?.addMovement(event)
                tracker?.computeCurrentVelocity(1000)
                val velocity = tracker?.xVelocity ?: 0f
                val far = Math.abs(translationX) > width / 3f
                val thrown = Math.abs(velocity) > fling && Math.signum(velocity) == Math.signum(translationX)
                stop()
                if (far || thrown) away() else back()
                return true
            }
            android.view.MotionEvent.ACTION_CANCEL -> if (dragging) {
                stop()
                back()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun start(event: android.view.MotionEvent) {
        downX = event.rawX
        downY = event.rawY
        dragging = false
        tracker?.recycle()
        tracker = android.view.VelocityTracker.obtain().apply { addMovement(event) }
    }

    private fun sideways(event: android.view.MotionEvent): Boolean {
        if (dragging) return true
        val dx = Math.abs(event.rawX - downX)
        val dy = Math.abs(event.rawY - downY)
        if (dx > slop && dx > dy * 2) {
            dragging = true
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        return dragging
    }

    private fun stop() {
        tracker?.recycle()
        tracker = null
    }

    private fun back() {
        dragging = false
        animate().translationX(0f).alpha(1f).setDuration(150).start()
    }

    private fun away() {
        dragging = false
        gone = true
        val edge = if (translationX < 0) -width.toFloat() else width.toFloat()
        animate().translationX(edge).alpha(0f).setDuration(150).withEndAction { swiped() }.start()
    }
}

/**
 * Настройки — страницей поверх статьи, как вкладка настроек на десктопе:
 * у каждой строки место для причины, которую в переключатель не положить.
 */
@SuppressLint("ViewConstructor", "UseSwitchCompatOrMaterialCode")
class SettingsPage(
    context: Context,
    private val fonts: Fonts,
    private val changed: (dark: Boolean, images: Boolean) -> Unit,
    private val contrasted: (high: Boolean) -> Unit,
    private val papered: (name: String) -> Unit,
    private val languageChosen: (code: String) -> Unit,
    private val colorsChosen: () -> Unit,
    private val colorsForgotten: () -> Unit,
    private val slid: (on: Boolean) -> Unit,
    private val fullScreened: (on: Boolean) -> Unit,
    private val turned: (Turning) -> Unit,
    private val agentChanged: (own: Boolean, agent: String) -> Unit,
    private val notesUnder: (on: Boolean) -> Unit,
    private val keepCopies: (on: Boolean) -> Unit,
    private val forget: () -> Unit,
    private val browser: () -> Unit,
    private val typeChanged: (ReaderType) -> Unit,
    private val metricsOf: (ReaderType) -> Metrics,
    private val webDavChanged: (url: String, user: String, password: String) -> Unit,
    private val webDavSave: () -> Unit,
    private val localChoose: () -> Unit,
    private val localSave: () -> Unit,
) : ScrollView(context) {
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var dark = false
    private var theme = Theme(dark = false, high = false)
    private var images = true
    /** Развёрнута ли тонкая настройка набора; `null` — по набору: свой — да. */
    private var fineTune: Boolean? = null

    init {
        visibility = GONE
        isClickable = true
        isFillViewport = true
        addView(column)
    }

    fun show(
        palette: Palette, theme: Theme, images: Boolean, archive: Boolean, isBrowser: Boolean, reader: ReaderType,
        slideBar: Boolean, notes: Boolean, fullScreen: Boolean, turning: Turning,
        ownAgent: Boolean, agent: String,
        webDavUrl: String, webDavUser: String, webDavPassword: String, localFolder: String,
    ) {
        this.dark = theme.dark
        this.theme = theme
        this.images = images
        setBackgroundColor(palette.shelf)
        column.removeAllViews()
        val pad = context.dp(18f)
        column.setPadding(pad, context.dp(8f), pad, pad)

        val head = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(context.label(tr("Settings"), fonts, palette.ink, 17f, medium = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(context.iconButton(R.drawable.ic_close, tr("Close settings"), palette) { visibility = GONE })
        column.addView(head)

        val stored = Core.settings()
        column.addView(section(tr("Reading"), palette))
        language(palette, stored)
        column.addView(row(
            tr("Dark theme"), tr("Warm dark, in the same row as the ivory paper."),
            switch(palette, dark) { on -> this.dark = on; changed(this.dark, this.images) }, palette,
        ))
        // Бумага той темы, что сейчас (#53); у другой темы — своя.
        val tones = stored.getJSONArray(if (dark) "darkPapers" else "papers")
        val toneNames = (0 until tones.length()).map { tones.getJSONObject(it).getString("name") }
        val toneLabels = (0 until tones.length()).map { tones.getJSONObject(it).getString("label") }
        column.addView(row(
            tr("Paper"),
            if (dark) {
                tr("The dark theme's paper: warm, grey, or black for OLED screens. The light theme keeps its own. High contrast sets its own paper over any of them.")
            } else {
                tr("Ivory, white, grey or sepia; each comes with its own ink. The dark theme keeps its own. High contrast sets its own paper over any of them.")
            },
            choice(palette, tr("Paper"), toneLabels, toneNames.indexOf(if (dark) theme.darkPaper else theme.paper).coerceAtLeast(0)) { at ->
                papered(toneNames[at])
            },
            palette,
        ))
        ownColors(palette, stored.optJSONObject("ownColors"))
        // Тронул — выбрал: с этой минуты решает читатель, а не система (#44).
        column.addView(row(
            tr("High contrast"),
            tr("Black ink on white paper, or white on black in the dark theme. Until you choose, Brevier follows your system's contrast setting."),
            switch(palette, theme.high) { on -> contrasted(on) }, palette,
        ))
        column.addView(row(
            tr("Images"),
            tr("Off means no decoding at all: after JavaScript is gone, the image decoder is the one serious attack surface left."),
            switch(palette, images) { on -> this.images = on; changed(this.dark, this.images) }, palette,
        ))
        column.addView(row(
            tr("Slide the bar away"),
            tr("Reading down, the bar at the top moves out of the text's way as far as your finger goes; reading back up brings it back. Off: it stays put."),
            switch(palette, slideBar) { on -> slid(on) }, palette,
        ))
        column.addView(row(
            tr("Full screen"),
            tr("While you read, the system's status and navigation bars go away and the bar at the top slides away with them. A swipe from the edge brings them back for a moment."),
            switch(palette, fullScreen) { on -> fullScreened(on) }, palette,
        ))
        column.addView(row(
            tr("Notes under their paragraphs"),
            tr("Your words and pictures stand right under the passage they belong to, set apart by a green rule. Off: only the highlight stays, and a tap on it shows the note."),
            switch(palette, notes) { on -> notesUnder(on) }, palette,
        ))

        // Листание (#55): каждое своим переключателем, всё выключено.
        var turn = turning
        column.addView(section(tr("Turning the page"), palette))
        column.addView(row(
            tr("Tap to turn"),
            tr("A tap on the text turns a whole screen forward; on the left third, back. A tap in the middle shows the bar, and the very edges, where you hold the phone, do nothing. Links, pictures and notes work as before."),
            switch(palette, turning.taps) { on -> turn = turn.copy(taps = on); turned(turn) }, palette,
        ))
        column.addView(row(
            tr("Left hand"),
            tr("Taps swap sides: the right third turns back."),
            switch(palette, turning.leftHand) { on -> turn = turn.copy(leftHand = on); turned(turn) }, palette,
        ))
        column.addView(row(
            tr("Swipe sideways"),
            tr("Right to left turns forward, left to right back. Tables and code that scroll sideways still scroll."),
            switch(palette, turning.swipes) { on -> turn = turn.copy(swipes = on); turned(turn) }, palette,
        ))
        column.addView(row(
            tr("Volume keys"),
            tr("Volume down turns forward, up back, while a page is open. Everywhere else they change the volume."),
            switch(palette, turning.keys) { on -> turn = turn.copy(keys = on); turned(turn) }, palette,
        ))

        typeSection(palette, reader)

        column.addView(section(tr("Links"), palette))
        column.addView(row(
            tr("Default browser"),
            if (isBrowser) {
                tr("Brevier is your browser: links from other apps open here, as new tabs. " +
                    "What needs JavaScript or a login goes on to your other browser — Open in your browser, in the menu.")
            } else {
                tr("Links from other apps would open here, as new tabs. " +
                    "What needs JavaScript or a login goes on to your other browser — Open in your browser, in the menu.")
            },
            button(if (isBrowser) tr("Change") else tr("Make default"), palette.ink, palette) { browser() }, palette,
        ))

        column.addView(section(tr("History"), palette))
        column.addView(row(
            tr("Keep a copy of every page you read"),
            tr("Each article you read is kept as a compressed Markdown file — your copy, next to the page in the history — so you can read it and search it even when the site is gone. Off: new pages are not kept; what is there stays."),
            switch(palette, archive) { on -> keepCopies(on) }, palette,
        ))
        column.addView(row(
            tr("Forget everything you have read"),
            tr("The list at brevier:history goes away, the address bar stops suggesting those pages, and the copies of what you read are deleted. Bookmarks, with their copies, and open tabs stay."),
            button(tr("Forget"), 0xffb3261e.toInt(), palette) { forget() }, palette,
        ))
        savingSection(palette, webDavUrl, webDavUser, webDavPassword, localFolder)
        developerSection(palette, ownAgent, agent)
        visibility = VISIBLE
    }

    /**
     * Куда сохранять страницы в markdown: папка на сервере читателя по
     * WebDAV (http разрешён — домашний сервер часто без сертификата)
     * и папка на самом телефоне. Пароль живёт в приватных настройках
     * приложения; адрес и имя — там же, полями ниже.
     */
    private fun savingSection(palette: Palette, url: String, user: String, password: String, localFolder: String) {
        var address = url
        var name = user
        var secret = password
        fun changed() = webDavChanged(address, name, secret)
        column.addView(section(tr("Saving pages"), palette))
        column.addView(context.label(
            tr("Save the page you are reading as Markdown, to a folder on your own WebDAV server or to a folder on this phone."),
            fonts, palette.dim, 13f,
        ).apply { setPadding(0, context.dp(4f), 0, context.dp(8f)) })
        column.addView(field(palette, tr("WebDAV folder URL"), address, "http://192.168.1.10/dav/notas") {
            address = it; changed()
        })
        column.addView(field(palette, tr("WebDAV user"), name, "") { name = it; changed() })
        column.addView(field(palette, tr("WebDAV password"), secret, "", password = true) { secret = it; changed() })
        column.addView(row(
            tr("Save to WebDAV"),
            tr("The page as a Markdown file in the folder above. The password stays in the app's private storage on this phone."),
            button(tr("Save to WebDAV"), palette.ink, palette) { webDavSave() }, palette,
        ))
        column.addView(row(
            tr("Local folder"),
            if (localFolder.isEmpty()) tr("No folder chosen yet. Android will ask for permission to write there.")
            else fillIn(tr("Chosen folder: {name}"), "name" to localFolder),
            button(tr("Choose folder"), palette.ink, palette) { localChoose() }, palette,
        ))
        column.addView(row(
            tr("Save to local folder"),
            tr("The page as a Markdown file in the chosen folder on this phone."),
            button(tr("Save to local folder"), palette.ink, palette) { localSave() }, palette,
        ))
    }

    /** Поле настройки с подписью сверху; правка сразу уходит вызывающему. */
    private fun field(
        palette: Palette, label: String, value: String, hintText: String,
        password: Boolean = false, edited: (String) -> Unit,
    ): View {
        val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        box.addView(context.label(label, fonts, palette.ink, 15f).apply {
            setPadding(0, context.dp(10f), 0, 0)
        })
        box.addView(android.widget.EditText(context).apply {
            setText(value)
            hint = hintText
            isSingleLine = true
            typeface = fonts.regular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(palette.ink)
            setHintTextColor(palette.dim)
            inputType = if (password) {
                android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) = edited(s?.toString()?.trim() ?: "")
            })
        })
        return box
    }

    /**
     * Своя строка User-Agent — в самом низу, «для разработчиков» (мейнтейнер,
     * 3 ноября 2026, по просьбе читателя). Включил — под полем предупреждение:
     * мы советуем строку Brevier. Текст — тот же, что у окна (`fetch.rs`).
     */
    private fun developerSection(palette: Palette, ownAgent: Boolean, agent: String) {
        var own = ownAgent
        var line = agent
        column.addView(section(tr("For developers"), palette))
        // Цветом чисел кода: тёплый, в каждой теме с проверенным контрастом.
        val warning = context.label(AGENT_WARNING, fonts, palette.number, 13f).apply {
            visibility = if (own) VISIBLE else GONE
            setPadding(0, context.dp(6f), 0, context.dp(12f))
        }
        column.addView(row(
            tr("Your own User-Agent"),
            tr("Brevier tells every site that it is Brevier. On, it sends the line below instead."),
            switch(palette, own) { on ->
                own = on
                warning.visibility = if (on) VISIBLE else GONE
                agentChanged(own, line)
            },
            palette,
        ))
        val field = android.widget.EditText(context).apply {
            setText(agent)
            hint = "Mozilla/5.0 (…)"
            isSingleLine = true
            typeface = fonts.regular
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(palette.ink)
            setHintTextColor(palette.dim)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    val typed = s?.toString()?.trim() ?: ""
                    // Невидимые знаки заголовком не уйдут: такую строку не берём.
                    if (typed.any { it != ' ' && (it < '!' || it > '~') }) return
                    line = typed
                    agentChanged(own, line)
                }
            })
        }
        column.addView(field)
        column.addView(warning)
    }

    /**
     * Набор читателя (#4): гарнитура, кегль, мера, интерлиньяж и выключка —
     * раз и для всех сайтов. Значения и подписи — из ядра; над выбором —
     * образец, набранный выбранным.
     */
    private fun typeSection(palette: Palette, reader: ReaderType) {
        val stored = Core.settings()
        column.addView(section(tr("Type"), palette))

        // Готовые наборы — кнопками в ряд, горит совпавший; свой набор
        // не зажигает ни одной. Ряд прокручивается, если экран узкий.
        val styles = stored.getJSONArray("styles")
        val style = stored.optInt("style", -1)
        val strip = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        for (at in 0 until styles.length()) {
            val item = styles.getJSONObject(at)
            val set = ReaderType.of(item.getJSONObject("type"))
            strip.addView(
                chip(item.getString("name"), at == style, palette) { if (at != style) typeChanged(set) }.apply {
                    contentDescription = fillIn(tr("{name}: {note}"), "name" to item.getString("name"), "note" to item.getString("note"))
                },
                LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = context.dp(8f)
                },
            )
        }
        column.addView(context.label(tr("Four ready-made looks; the sample below shows the one you pick."), fonts, palette.dim, 13f).apply {
            setPadding(0, context.dp(4f), 0, context.dp(8f))
        })
        column.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(strip)
        })
        val note = if (style >= 0) styles.getJSONObject(style).getString("note") else tr("Your own, fine-tuned below.")
        column.addView(context.label(note, fonts, palette.dim, 13f).apply {
            setPadding(0, context.dp(8f), 0, context.dp(4f))
        })
        column.addView(sample(palette, reader))

        // Тонкая настройка свёрнута, пока набор — один из готовых: пять
        // выборов подряд пугают того, кому хватит кнопки. Раскрыл — так
        // и остаётся, пока открыты настройки.
        val open = fineTune ?: (style < 0)
        val fine = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (open) VISIBLE else GONE
        }
        val toggle = button(if (open) tr("Hide") else tr("Show"), palette.ink, palette) {}
        toggle.setOnClickListener {
            val now = fine.visibility != VISIBLE
            fineTune = now
            fine.visibility = if (now) VISIBLE else GONE
            toggle.text = if (now) tr("Hide") else tr("Show")
        }
        column.addView(row(tr("Fine-tune"), tr("Face, size, line length, spacing and justified text, one by one."), toggle, palette))
        column.addView(fine)

        val faces = stored.getJSONArray("faces")
        val faceLabels = (0 until faces.length()).map { faces.getJSONObject(it).getString("label") }
        val faceNames = (0 until faces.length()).map { faces.getJSONObject(it).getString("name") }
        fine.addView(row(
            tr("Typeface"),
            tr("Noto Sans comes with Brevier and looks the same everywhere. The others are whatever your system calls serif and sans."),
            choice(palette, tr("Typeface"), faceLabels, faceNames.indexOf(reader.face)) { at -> typeChanged(reader.copy(face = faceNames[at])) },
            palette,
        ))
        fine.addView(row(
            tr("Size"), tr("Headings and code grow with it; the margins stay narrow, so the text keeps the screen. Zoom stays on top, for this run only."),
            numbers(palette, tr("Size"), stored.getJSONArray("sizes"), reader.size) { value -> typeChanged(reader.copy(size = value)) },
            palette,
        ))
        fine.addView(row(
            tr("Line length"), tr("Kept in ems, so a line holds the same number of letters at any size. On a phone the screen is usually narrower."),
            numbers(palette, tr("Line length"), stored.getJSONArray("measures"), reader.measure) { value -> typeChanged(reader.copy(measure = value)) },
            palette,
        ))
        fine.addView(row(
            tr("Line spacing"), tr("In parts of the size."),
            numbers(palette, tr("Line spacing"), stored.getJSONArray("leadings"), reader.leading) { value -> typeChanged(reader.copy(leading = value)) },
            palette,
        ))
        fine.addView(row(
            tr("Paragraph spacing"), tr("Space between paragraphs, in lines. Or none, the way books do it: each new paragraph starts a little to the right instead."),
            numbers(palette, tr("Paragraph spacing"), stored.getJSONArray("paragraphs"), reader.paragraphs) { value -> typeChanged(reader.copy(paragraphs = value)) },
            palette,
        ))
        fine.addView(row(
            tr("Justified text"), tr("Even right edges. Bearable only with hyphenation, which Brevier does when the page names its language."),
            switch(palette, reader.justify) { on -> typeChanged(reader.copy(justify = on)) }, palette,
        ))
    }

    /** Кнопка готового набора: выбранная — залита, как выделение. */
    private fun chip(label: String, chosen: Boolean, palette: Palette, act: () -> Unit) =
        button(label, palette.ink, palette, act).apply {
            isSelected = chosen
            if (chosen) {
                (background as GradientDrawable).setColor(palette.chosen)
                typeface = fonts.medium
            }
        }

    /** Образец: заголовок и абзац, набранные выбранным, на бумаге статьи. */
    private fun sample(palette: Palette, reader: ReaderType): View {
        val m = metricsOf(reader)
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = m.text.toInt()
            setPadding(pad, pad / 2, pad, pad)
            background = GradientDrawable().apply {
                setColor(m.type.palette(theme).paper)
                cornerRadius = context.dp(6f).toFloat()
            }
        }
        val heading = TextView(context).apply {
            text = tr("The type is yours")
            typeface = fonts.pick(false, m.type.headingWeights[2], false, reader.face).typeface
            setTextSize(TypedValue.COMPLEX_UNIT_PX, m.text * m.type.headings[2])
            setTextColor(palette.ink)
            setPadding(0, 0, 0, m.extra.toInt())
        }
        // Два абзаца — чтобы видно было и воздух между ними (#59).
        fun paragraph(words: String, continued: Boolean) = TextView(context).apply {
            text = if (continued && m.indent > 0f) {
                SpannableString(words).apply {
                    setSpan(LeadingMarginSpan.Standard(m.indent.toInt(), 0), 0, length, Spanned.SPAN_PARAGRAPH)
                }
            } else {
                words
            }
            if (!continued) setPadding(0, 0, 0, (m.extra + m.gap).toInt())
            typeface = fonts.pick(false, 400, false, reader.face).typeface
            setTextSize(TypedValue.COMPLEX_UNIT_PX, m.text)
            setTextColor(palette.ink)
            setLineSpacing(m.extra, 1f)
            maxWidth = m.measure.toInt()
            // Образец английский — пусть Android и переносит его по-английски.
            textLocale = Locale.ENGLISH
            if (Build.VERSION.SDK_INT >= 23) {
                breakStrategy = Layout.BREAK_STRATEGY_HIGH_QUALITY
                // Как в статье (`ArticleView`): по ширине — переносы чаще, иначе дыры.
                hyphenationFrequency = if (reader.justify) Layout.HYPHENATION_FREQUENCY_FULL else Layout.HYPHENATION_FREQUENCY_NORMAL
            }
            if (Build.VERSION.SDK_INT >= 26) {
                justificationMode = if (reader.justify) Layout.JUSTIFICATION_MODE_INTER_WORD else Layout.JUSTIFICATION_MODE_NONE
            }
        }
        box.addView(heading)
        box.addView(paragraph(SAMPLE[0], continued = false))
        box.addView(paragraph(SAMPLE[1], continued = true))
        return box.also {
            it.layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(4f)
                bottomMargin = context.dp(6f)
            }
        }
    }

    /** Кнопка со значением; нажатие — список на выбор. */
    private fun choice(palette: Palette, title: String, labels: List<String>, at: Int, picked: (Int) -> Unit) =
        button(labels.getOrElse(at) { labels.first() }, palette.ink, palette) {
            AlertDialog.Builder(context)
                .setTitle(title)
                .setSingleChoiceItems(labels.toTypedArray(), at) { dialog, which ->
                    dialog.dismiss()
                    if (which != at) picked(which)
                }
                .show()
        }

    /**
     * Язык интерфейса: как в системе или свой. С Android 13 выбор хранит
     * система — он же в её «Язык приложения», — и читается у неё.
     */
    private fun language(palette: Palette, stored: JSONObject) {
        val list = stored.getJSONArray("languages")
        val codes = (0 until list.length()).map { list.getJSONObject(it).getString("code") }
        val names = (0 until list.length()).map { list.getJSONObject(it).getString("name") }
        val locales = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.getSystemService(android.app.LocaleManager::class.java)
        } else {
            null
        }
        val chosen = if (locales != null) {
            val own = locales.applicationLocales
            if (own.isEmpty) "" else own[0].language
        } else {
            stored.optString("language")
        }
        // Язык системы — тот, что ядро взяло бы без выбора читателя. С Android 13
        // `Resources.getSystem()` уже отдаёт язык приложения — только `systemLocales`.
        val system = locales?.systemLocales ?: android.content.res.Resources.getSystem().configuration.locales
        val systemCode = (0 until system.size()).map { system[it].language }.firstOrNull { it in codes } ?: "en"
        val labels = listOf(fillIn(tr("Like the system ({language})"), "language" to names[codes.indexOf(systemCode).coerceAtLeast(0)])) + names
        column.addView(row(
            tr("Language"),
            tr("Menus, buttons and Brevier's own pages. Web pages keep their own language."),
            choice(palette, tr("Language"), labels, codes.indexOf(chosen) + 1) { at ->
                languageChosen(if (at == 0) "" else codes[at - 1])
            },
            palette,
        ))
    }

    private fun numbers(palette: Palette, title: String, items: JSONArray, current: Float, picked: (Float) -> Unit): View {
        val values = (0 until items.length()).map { items.getJSONObject(it).getDouble("value").toFloat() }
        val labels = (0 until items.length()).map { items.getJSONObject(it).getString("label") }
        val at = values.indexOfFirst { Math.abs(it - current) < 0.001f }.coerceAtLeast(0)
        return choice(palette, title, labels, at) { which -> picked(values[which]) }
    }

    /**
     * Свои цвета (#67): файл, а не палитра на экране, — его выбирают, ядро
     * кладёт к себе. Под строкой — что в нём не так; снять — второй кнопкой.
     */
    private fun ownColors(palette: Palette, own: JSONObject?) {
        val notes = own?.optJSONArray("notes")
        val why = if (own == null) {
            tr("A file of your own colours, one per line, like “paper #1e1e2e”, under [light] or [dark]. " +
                "Each section joins the papers of its theme; what you leave out comes from the paper and the ink.")
        } else {
            buildString {
                append(tr("Under Paper, as “Your colours”. Replace takes another file instead."))
                for (at in 0 until (notes?.length() ?: 0)) append("\n• ").append(notes!!.getString(at))
            }
        }
        val buttons = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END }
        buttons.addView(button(if (own == null) tr("Choose a file") else tr("Replace"), palette.ink, palette) { colorsChosen() })
        if (own != null) {
            buttons.addView(button(tr("Remove"), palette.ink, palette) { colorsForgotten() }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(6f) })
        }
        column.addView(row(tr("Your colours"), why, buttons, palette))
    }

    private fun button(label: String, ink: Int, palette: Palette, act: () -> Unit) = TextView(context).apply {
        text = label
        typeface = fonts.medium
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(ink)
        val side = context.dp(14f)
        setPadding(side, context.dp(8f), side, context.dp(8f))
        background = GradientDrawable().apply {
            setStroke(context.dp(1f), palette.rule)
            cornerRadius = context.dp(6f).toFloat()
        }
        setOnClickListener { act() }
    }

    private fun section(title: String, palette: Palette) =
        context.label(title, fonts, palette.dim, 13f, medium = true).apply {
            setPadding(0, context.dp(18f), 0, context.dp(4f))
        }

    private fun row(title: String, why: String, control: View, palette: Palette): View {
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dp(10f), 0, context.dp(10f))
        }
        val text = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        text.addView(context.label(title, fonts, palette.ink, 15f))
        text.addView(context.label(why, fonts, palette.dim, 13f).apply { setPadding(0, context.dp(2f), context.dp(12f), 0) })
        row.addView(text, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(control)
        return row
    }

    private fun switch(palette: Palette, on: Boolean, flip: (Boolean) -> Unit) = Switch(context).apply {
        isChecked = on
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(states, intArrayOf(palette.link, palette.dim))
        trackTintList = ColorStateList(states, intArrayOf(palette.chosen, palette.rule))
        setOnCheckedChangeListener { _, checked -> flip(checked) }
    }
}

/** Образец набора в настройках — тот же, что в окне. */
private val SAMPLE get() = listOf(
    tr("Choose the face, the size, the length of the line and the space between lines once, " +
        "and every page you open is set the same way: a news site, a blog, the documentation of a library."),
    tr("The site decides what to say; how it reads is up to you."),
)

/**
 * Меню под «⋮»: ряд значков для того, что трогают часто, и список — для
 * того, что редко. Панель телефона не свалка: на ней то, что нужно на каждой
 * странице, остальное здесь.
 */
class Menu(
    private val context: Context,
    private val fonts: Fonts,
    private val palette: Palette,
) {
    private val popup = PopupWindow(context)
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val icons = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }

    /**
     * Меню прокручивается: выше экрана оно бывает на невысоком телефоне,
     * крупным шрифтом и по-русски — длинные пункты в две строки, и последний,
     * «Настройки», уходил за низ экрана (Android 9, 1920 точек).
     */
    private val scroller = ScrollView(context)

    init {
        scroller.background = GradientDrawable().apply {
            setColor(palette.shelf)
            setStroke(context.dp(1f), palette.rule)
            cornerRadius = context.dp(8f).toFloat()
        }
        scroller.clipToOutline = true
        column.setPadding(context.dp(4f), context.dp(4f), context.dp(4f), context.dp(6f))
        column.addView(icons)
        scroller.addView(column)
        popup.contentView = scroller
        popup.isFocusable = true
        popup.isOutsideTouchable = true
        popup.setBackgroundDrawable(null)
        popup.width = context.dp(250f)
        popup.height = ViewGroup.LayoutParams.WRAP_CONTENT
        if (android.os.Build.VERSION.SDK_INT >= 21) popup.elevation = context.dp(6f).toFloat()
    }

    fun icon(icon: Int, description: String, enabled: Boolean = true, act: () -> Unit) {
        val button = context.iconButton(icon, description, palette) {
            popup.dismiss()
            act()
        }
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else 0.35f
        icons.addView(button, LinearLayout.LayoutParams(0, context.dp(48f), 1f))
    }

    fun item(title: String, act: () -> Unit) {
        val row = context.label(title, fonts, palette.ink, 15f).apply {
            setPadding(context.dp(16f), context.dp(11f), context.dp(16f), context.dp(11f))
            background = pressable(palette.touched, context.dp(4f).toFloat())
            setOnClickListener {
                popup.dismiss()
                act()
            }
        }
        column.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    /** Строка масштаба: «−  100%  +», меню при нажатии не закрывается. */
    fun zoom(level: () -> String, step: (Int) -> Unit) {
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(16f), 0, context.dp(4f), 0)
        }
        val shown = context.label(level(), fonts, palette.ink, 15f)
        row.addView(context.label(tr("Zoom"), fonts, palette.ink, 15f), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(context.iconButton(R.drawable.ic_remove, tr("Zoom out"), palette) { step(-1); shown.text = level() })
        row.addView(shown.apply { gravity = Gravity.CENTER; minWidth = context.dp(52f) })
        row.addView(context.iconButton(R.drawable.ic_add, tr("Zoom in"), palette) { step(+1); shown.text = level() })
        column.addView(row)
    }

    /** Подпись над пунктами: адрес ссылки, одной строкой, с многоточием в середине. */
    fun caption(text: String) {
        column.removeView(icons)
        val row = context.label(text, fonts, palette.dim, 12f).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(context.dp(16f), context.dp(10f), context.dp(16f), context.dp(6f))
        }
        column.addView(row, 0)
        popup.width = minOf(context.dp(300f), context.resources.displayMetrics.widthPixels - context.dp(32f))
    }

    fun show(anchor: View) {
        popup.showAsDropDown(anchor, -context.dp(206f), -context.dp(4f))
    }

    /** Показать у точки на экране — там, где палец. Не за краем экрана. */
    fun showAt(root: View, x: Int, y: Int) {
        val screen = context.resources.displayMetrics
        column.measure(
            View.MeasureSpec.makeMeasureSpec(popup.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val height = minOf(column.measuredHeight, screen.heightPixels - context.dp(48f))
        val left = x.coerceIn(context.dp(8f), maxOf(context.dp(8f), screen.widthPixels - popup.width - context.dp(8f)))
        val top = if (y + height + context.dp(16f) > screen.heightPixels) maxOf(context.dp(24f), y - height) else y
        popup.showAtLocation(root, Gravity.NO_GRAVITY, left, top)
    }
}

/** Предупреждение под своей строкой User-Agent — то же, что у окна (`fetch::READERS_AGENT_WARNING`). */
val AGENT_WARNING get() = tr(
    "We recommend Brevier's own User-Agent. With another one, sites may show pages wrongly or not at all: " +
        "many tell Brevier from a browser by more than this line, and a browser's name on a client that is not one looks like a bot. " +
        "Meant for developers checking how a site answers."
)
