package io.github.gurov.brevier

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListPopupWindow
import android.widget.PopupWindow
import android.widget.TextView
import java.io.File

/**
 * Окно Brevier на телефоне: вкладки, адресная строка, статья, полка.
 *
 * Логика та же, что у окна на десктопе (`src/ui/gtk.rs`), и названия
 * функций там и здесь совпадают там, где совпадает работа: `open`,
 * `showDocument`, `step`, `sync`, `rememberSession`. Отличается раскладка:
 * корешков в ряд и полки рядом со статьёй на телефоне не уместить.
 */
class MainActivity : Activity(), ArticleHost {
    private val type by lazy { Typography.shared }
    private lateinit var fonts: Fonts
    private val main = Handler(Looper.getMainLooper())

    private var dark = false
    /** Высокий контраст (#44), если читатель выбрал; `null` — решает система. */
    private var contrast: Boolean? = null
    /** Просит ли высокий контраст система (`systemContrast`). */
    private var systemHigh = false
    /** Уезжает ли шапка, пока читают (#45): настройка, по умолчанию — да. */
    private var slideBar = true
    /**
     * Полный экран (#60): панели системы прячутся, пока читают. Настройка,
     * по умолчанию выключена.
     */
    private var fullScreen = false
    /** Чем листать страницу (#55). */
    private var turning = Turning()
    /** Касание только что включили — или зоны поменялись (#66): показать их, как вернёмся к статье. */
    private var zonesPending = false
    /**
     * Шапку (и в полном экране — панели системы) подняло касание середины (#66):
     * уйдут со следующим листанием, пальцем или вторым касанием середины.
     */
    private var called = false
    /** Своя строка User-Agent («For developers») и включена ли она. */
    private var ownAgent = false
    private var agent = ""
    /** Бумага светлой и тёмной темы (#53), именем: `ivory`, `warm`… */
    private var paper = "ivory"
    private var darkPaper = "warm"
    /** Карточки заметок под абзацами (#42): настройка, по умолчанию — да. */
    private var notesShown = true
    /** TTS включён: двойное касание читает предложение (настройка телефона). */
    private var tts = false
    private val speech by lazy { Speech(this) { notice(tr("Text to speech is not available on this phone")) } }
    /** Насколько шапка уехала вверх: 0 — на месте, её рост — вся. */
    private var hidden = 0f
    private var barMotion: android.animation.ValueAnimator? = null
    /** Куда шапка едет сейчас (`moveBar`). */
    private var barTarget = 0f
    /** Читатель выделяет текст: шапка на месте. */
    private var selecting = false
    /** Включены ли TalkBack или Switch Access (`assistance`): спрашиваем на `onResume`, не на каждом кадре. */
    private var assisted = false
    private var images = true
    /** Класть ли копию каждой прочитанной страницы в архив (#8). */
    private var archive = true
    private var zoom = 0
    /** Набор читателя (#4): в `settings.tsv`, в отличие от ступени масштаба. */
    private lateinit var reader: ReaderType

    private val tabs = mutableListOf<Tab>()
    private var current = 0
    private var nextId = 1L

    private lateinit var root: FrameLayout
    private lateinit var bar: LinearLayout
    private lateinit var back: ImageButton
    private lateinit var field: FrameLayout
    private lateinit var address: EditText
    private lateinit var insecure: ImageView
    private lateinit var clear: ImageButton
    private lateinit var contents: ImageButton
    private lateinit var tabCount: TextView
    private lateinit var more: ImageButton
    private lateinit var stage: FrameLayout
    private lateinit var findBar: LinearLayout
    private lateinit var needle: EditText
    private lateinit var tally: TextView
    private lateinit var notice: TextView
    /** Полоса прогресса под статьёй (#19). */
    private lateinit var strip: ProgressStrip
    /** Когда читатель последний раз трогал страницу: время чтения идёт, пока недавно (#19). */
    private var lastTouch = android.os.SystemClock.uptimeMillis()
    /** Тик чтения раз в секунду, пока приложение на экране (#19). */
    private val ticker = object : Runnable {
        override fun run() {
            tickReading()
            main.postDelayed(this, 1000)
        }
    }
    private lateinit var shelf: Shelf
    private lateinit var tabList: TabList
    private lateinit var settings: SettingsPage
    private lateinit var hints: ListPopupWindow
    /** Карточка под адресом, пока он в фокусе: страница и что с её адресом сделать (#29). */
    private var card: PopupWindow? = null

    /** Последнее касание экрана, в его координатах (`dispatchTouchEvent`). */
    private var touched = 0 to 0

    /** Строку адреса окно правит и само — пока правит, подсказки молчат. */
    private var quiet = false
    /** Строка подсказки: адрес, заголовок; `search` — «Search DuckDuckGo for …» (#50), без адреса. */
    private data class HintRow(val address: String, val title: String, val search: Boolean)

    private var hintRows: List<HintRow> = emptyList()

    /** Поиск: совпадения на открытой странице и на котором стоим. */
    private var hits: List<Hit> = emptyList()
    private var hit = 0

    private val theme: Theme get() = Theme(dark, contrast ?: systemHigh, paper, darkPaper)
    private val palette: Palette get() = type.palette(theme)

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        fonts = Fonts.of(this)
        val stored = Core.settings()
        dark = stored.optBoolean("dark")
        contrast = when (stored.optString("contrast")) {
            "high" -> true
            "usual" -> false
            else -> null
        }
        systemHigh = systemContrast()
        slideBar = stored.optBoolean("slideBar", true)
        fullScreen = stored.optBoolean("fullScreen", false)
        turning = Turning.of(stored.optString("turn"))
        // Касание включили до #66: середина больше не листает — показать зоны раз.
        if (turning.taps && !turning.zonesSeen) zonesPending = true
        ownAgent = stored.optBoolean("ownUserAgent", false)
        agent = stored.optString("userAgent", "")
        paper = stored.optString("paper", "ivory")
        darkPaper = stored.optString("darkPaper", "warm")
        notesShown = stored.optBoolean("notes", true)
        tts = getPreferences(MODE_PRIVATE).getBoolean("tts", false)
        assisted = assistance()
        images = stored.optBoolean("images", true)
        archive = stored.optBoolean("archive", true)
        reader = ReaderType.of(stored.getJSONObject("type"))
        zoom = type.zoomNormal

        build()
        applyTheme()
        // «Назад» с Android 13 — через диспетчер (`enableOnBackInvokedCallback`
        // в манифесте): на Android 16 при target 36 `onBackPressed` система уже
        // не зовёт. Ниже 13 диспетчера нет — там `onBackPressed`.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            ) { onBack() }
        }
        // На старте клавиатуру не поднимаем: программу открыли читать, а не печатать.
        if (!restoreSession()) newTab(null, ask = false)
        handle(intent)
        if (reopenSettings) {
            reopenSettings = false
            showSettings()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    /**
     * Поворот экрана: строки переливаются под новую ширину, и пиксели
     * прокрутки означают уже другое место. Держим смещение в тексте.
     */
    override fun onConfigurationChanged(config: android.content.res.Configuration) {
        // Язык сменили, пока Brevier открыт (в системе или только для него,
        // Android 13+): `locale` в configChanges, и активность сама
        // не пересоздаётся — подписи остались бы прежними до перезапуска.
        val before = Words.language
        Words.load(Core.catalog(App.languages(config.locales.toLanguageTags())))
        if (Words.language != before) {
            super.onConfigurationChanged(config)
            // Язык выбрали в наших настройках — после пересоздания они на месте.
            if (settings.visibility == View.VISIBLE) reopenSettings = true
            recreate()
            return
        }
        val view = currentTab()?.view
        val place = view?.takeIf { currentTab()?.shown != null }?.place()
        super.onConfigurationChanged(config)
        if (view != null && place != null) view.post { view.settle(place, 0f) }
    }

    override fun onDestroy() {
        speech.shutdown()
        super.onDestroy()
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(ticker)
        currentTab()?.let { leaveReading(it) }
        rememberSession()
    }

    override fun onResume() {
        super.onResume()
        // Контраст и дикторов включают в настройках системы — и возвращаются сюда.
        assisted = assistance()
        if (assisted) showBar()
        fitSystemBars()
        val high = systemContrast()
        if (high != systemHigh) {
            val was = theme
            systemHigh = high
            if (theme != was) retheme()
        }
        main.removeCallbacks(ticker)
        main.postDelayed(ticker, 1000)
        lastTouch = android.os.SystemClock.uptimeMillis()
    }

    /**
     * Адрес снаружи открывается вкладкой, а не окном: ссылка означает «покажи
     * ещё одну страницу». Так же и на десктопе.
     */
    private fun handle(intent: Intent?) {
        val asked = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data?.takeIf { it.scheme == "content" }?.let(::copyIn)
                ?: intent.dataString
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)?.let(::firstLink)
            else -> null
        } ?: return
        intent?.action = null
        val parsed = Core.parse(asked)
        if (!parsed.optBoolean("ok")) return
        val address = parsed.getString("address")
        // Ссылку прислали посмотреть: что бы ни лежало поверх статьи, когда
        // читатель уходил, — список вкладок, настройки, полка, — новая
        // страница не должна оказаться под ним.
        closePanels()
        // Пустая начальная вкладка — не чья-то страница: адрес занимает её,
        // а не заводит рядом вторую. Так или иначе вкладка — «снаружи»:
        // по Brevier читатель не ходил, и «назад» на начальную ему не нужен.
        val blank = currentTab()?.takeIf { it.current() == null && !it.loading }
        if (blank != null) {
            blank.outside = true
            open(blank, address, remember = true)
        } else {
            newTab(address, outside = true)
        }
    }

    /** Убрать всё, что лежит поверх статьи. */
    private fun closePanels() {
        if (hints.isShowing) hints.dismiss()
        settings.visibility = View.GONE
        tabList.visibility = View.GONE
        if (shelf.open) shelf.hide()
        if (findBar.visibility == View.VISIBLE) closeFind()
    }

    /**
     * Файл снаружи — лента, markdown или сохранённый архив из загрузок,
     * из файлового менеджера. Ядро открывает файл путём, а Android отдаёт
     * поток (`content://`), поэтому кладём копию в кэш приложения и открываем
     * её. Имя оставляем прежним: по нему видно, что открыто, а ядро узнаёт
     * ленту и архив по содержимому. Потолок тот же, что у страницы из сети;
     * у архива — выше: в нём и картинки (`packed` в ядре читает их оттуда).
     */
    private fun copyIn(uri: Uri): String? {
        val name = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }.getOrNull() ?: uri.lastPathSegment ?: "opened"
        val safe = name.replace(Regex("""[/\\:\u0000]"""), "_").take(120)
        val archive = safe.endsWith(".zip", ignoreCase = true) ||
            runCatching { contentResolver.getType(uri) }.getOrNull()?.contains("zip") == true
        val limit = if (archive) MAX_ARCHIVE else MAX_FILE
        val target = File(File(cacheDir, "opened").apply { mkdirs() }, safe)
        return runCatching {
            contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > limit) error("too big")
                        output.write(buffer, 0, read)
                    }
                }
                target.absolutePath
            }
        }.getOrNull()
    }

    /** «Поделиться» приносит текст вокруг ссылки — берём саму ссылку. */
    private fun firstLink(text: String): String? =
        Regex("""https?://\S+""").find(text)?.value ?: text.trim().ifEmpty { null }

    // ── сборка окна ─────────────────────────────────────────────────────────

    private fun build() {
        root = FrameLayout(this)
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(column, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // Шапка — поверх статьи, а не над ней (#45): уезжая, она не отдаёт
        // статье места, и строки под глазами не сдвигаются. Статья оставляет
        // под неё поле сверху (`ArticleView.reserve`).
        bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
            addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if (bottom - top != oldBottom - oldTop) fitUnderBar()
            }
        }

        stage = FrameLayout(this)
        column.addView(stage, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        strip = ProgressStrip(this)
        strip.source = { stripSource() }
        strip.notes = { currentTab()?.notes?.filter { it.placed }?.map { it.from } ?: emptyList() }
        column.addView(strip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(7f)))

        findBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(12f), dp(2f), dp(4f), dp(2f))
        }
        column.addView(findBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        notice = TextView(this).apply {
            visibility = View.GONE
            typeface = fonts.regular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
        }
        root.addView(notice, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(20f)
            leftMargin = dp(16f)
            rightMargin = dp(16f)
        })

        shelf = Shelf(this, fonts) { row -> pickShelf(row) }
        root.addView(shelf, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        tabList = TabList(this, fonts,
            choose = { index -> tabList.visibility = View.GONE; switchTo(index) },
            close = { index -> closeTab(index, undoable = true); fillTabList() },
            fresh = { tabList.visibility = View.GONE; newTab(null) },
            closeAll = { tabList.visibility = View.GONE; closeAllTabs() },
        )
        root.addView(tabList, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        settings = SettingsPage(this, fonts,
            changed = { dark, images -> changeSettings(dark, images) },
            contrasted = { on -> changeContrast(on) },
            papered = { name -> changePaper(name) },
            languageChosen = { code -> changeLanguage(code) },
            colorsChosen = { askForColors() },
            colorsForgotten = { forgetColors() },
            slid = { on -> changeSlideBar(on) },
            fullScreened = { on -> changeFullScreen(on) },
            turned = { chosen -> changeTurning(chosen) },
            agentChanged = { own, line -> ownAgent = own; agent = line; saveSettings() },
            notesUnder = { on -> changeNotesShown(on) },
            keepCopies = { on -> archive = on; saveSettings() },
            forget = { forgetEverything() },
            browser = { askToBeBrowser() },
            typeChanged = { chosen -> changeType(chosen) },
            metricsOf = { chosen -> Metrics(this, type, type.zoomSteps[zoom], chosen) },
            webDavChanged = { url, user, password ->
                getPreferences(MODE_PRIVATE).edit()
                    .putString("webdav_url", url).putString("webdav_user", user)
                    .putString("webdav_password", password).apply()
            },
            webDavSave = { saveToWebDav() },
            localChoose = { chooseLocalFolder() },
            localSave = { saveToLocalFolder() },
        )
        root.addView(settings, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        address = EditText(this).apply {
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            // Сначала — что поиск есть (#50); поисковик назовёт строка
            // подсказки: «Search DuckDuckGo or type an address» сюда не влезает.
            hint = tr("Search or type an address")
            typeface = fonts.regular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setSelectAllOnFocus(true)
            ellipsize = TextUtils.TruncateAt.END
            setOnEditorActionListener { _, action, event ->
                val go = action == EditorInfo.IME_ACTION_GO ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                if (go) go(text.toString())
                go
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (!quiet && hasFocus()) {
                        // Начали печатать — карточка уступает подсказкам;
                        // стёрли всё — она возвращается, как у браузеров.
                        val typed = s.toString()
                        if (typed.isEmpty()) {
                            hints.dismiss()
                            showCard()
                        } else {
                            hideCard()
                            offerHints(typed)
                        }
                    }
                    padAddress()
                }
            })
            setOnFocusChangeListener { _, focused ->
                fitSystemBars()
                if (focused) {
                    showBar()
                    showCard()
                } else {
                    hints.dismiss()
                    hideCard()
                    // Ушли из строки, не открыв набранное, — в ней снова адрес
                    // страницы, а не недописанный текст.
                    setAddress(currentTab()?.current() ?: "")
                }
                padAddress()
            }
        }
        insecure = ImageView(this).apply {
            setImageResource(R.drawable.ic_insecure)
            visibility = View.GONE
            contentDescription = tr(INSECURE)
            tooltip(tr(INSECURE))
            setOnClickListener { notice(tr(INSECURE)) }
        }
        // Крестик в конце строки — стереть набранное, пока строка в работе.
        clear = iconButton(R.drawable.ic_close, tr("Clear"), palette) {
            address.setText("")
            showKeyboard(address)
        }.apply {
            visibility = View.GONE
            val pad = dp(9f)
            setPadding(pad, pad, pad, pad)
        }
        field = FrameLayout(this)
        field.addView(address, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL))
        field.addView(insecure, FrameLayout.LayoutParams(dp(18f), dp(18f), Gravity.CENTER_VERTICAL or Gravity.START).apply { leftMargin = dp(10f) })
        field.addView(clear, FrameLayout.LayoutParams(dp(36f), dp(36f), Gravity.CENTER_VERTICAL or Gravity.END).apply { rightMargin = dp(2f) })

        hints = ListPopupWindow(this).apply {
            // Под панелью во всю её ширину, как и карточка: подсказки сменяют
            // её на том же месте, а не прыгают в узкий столбец под полем.
            anchorView = bar
            isModal = false
            inputMethodMode = ListPopupWindow.INPUT_METHOD_NEEDED
            setOnItemClickListener { _, _, position, _ ->
                val chosen = hintRows.getOrNull(position) ?: return@setOnItemClickListener
                dismiss()
                go(chosen.address)
            }
        }

        tabCount = TextView(this).apply {
            gravity = Gravity.CENTER
            typeface = fonts.medium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            contentDescription = tr("Tabs")
            tooltip(tr("Tabs"))
            setOnClickListener { showTabList() }
        }

        setContentView(root)
        root.setOnApplyWindowInsetsListener { view, insets -> fitInsets(view, insets) }
        // Полный экран (#60): поверх статьи открылось или закрылось своё —
        // настройки, вкладки, полка, клавиатура, — и раскладка пересчиталась.
        root.viewTreeObserver.addOnGlobalLayoutListener {
            fitSystemBars()
            refitHints()
            if (zonesPending && turning().taps && readingOnly() && currentTab()?.let { !it.loading && it.view?.page != null } == true) {
                zonesPending = false
                root.post { showZones() }
            }
        }
        // Под вырез камеры окно заходит, когда панели спрятаны: бумага до края,
        // а текст от выреза отодвигает `fitInsets`. С Android 15 так и так.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    /**
     * Под edge-to-edge (с target 35) системные панели лежат поверх окна:
     * отступаем от них сами, и от клавиатуры тоже.
     */
    private fun fitInsets(view: View, insets: WindowInsets): WindowInsets {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            // Панели спрятаны (#60) — у края экрана скруглённые углы: строку
            // у края колонки они не должны срезать.
            val (top, bottom) = corners(insets)
            view.setPadding(bars.left, maxOf(bars.top, top), bars.right, maxOf(bars.bottom, ime.bottom, bottom))
        } else {
            @Suppress("DEPRECATION")
            view.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
        }
        return insets
    }

    /**
     * Насколько скруглённые углы экрана заходят сверху и снизу туда, где
     * начинается строка: поле колонки — кегль от края (`fit_column`), и угол
     * радиуса больше поля срезал бы первые буквы. Только с Android 12: раньше
     * углов система не называла.
     */
    private fun corners(insets: WindowInsets): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !barsAway) return 0 to 0
        val margin = metrics().text.toDouble()
        fun rise(position: Int): Int {
            val radius = insets.getRoundedCorner(position)?.radius?.toDouble() ?: return 0
            if (margin >= radius) return 0
            val across = radius - margin
            return Math.ceil(radius - Math.sqrt(radius * radius - across * across)).toInt()
        }
        val top = maxOf(rise(android.view.RoundedCorner.POSITION_TOP_LEFT), rise(android.view.RoundedCorner.POSITION_TOP_RIGHT))
        val bottom = maxOf(rise(android.view.RoundedCorner.POSITION_BOTTOM_LEFT), rise(android.view.RoundedCorner.POSITION_BOTTOM_RIGHT))
        return top to bottom
    }

    /** Панель: назад, адрес, полка, вкладки, меню. Значки перекрашиваются с темой. */
    private fun fillBar() {
        bar.removeAllViews()
        val p = palette
        back = iconButton(R.drawable.ic_back, tr("Back"), p) { step(backwards = true) }
        bar.addView(back)
        bar.addView(field, LinearLayout.LayoutParams(0, dp(40f), 1f).apply {
            leftMargin = dp(2f)
            rightMargin = dp(2f)
        })
        contents = iconButton(R.drawable.ic_contents, tr("Contents"), p) { toggleShelf() }
        bar.addView(contents)
        bar.addView(tabCount, LinearLayout.LayoutParams(dp(40f), dp(40f)))
        more = iconButton(R.drawable.ic_menu, tr("Menu"), p) { showMenu() }
        bar.addView(more)
    }

    private fun fillFindBar() {
        findBar.removeAllViews()
        val p = palette
        needle = EditText(this).apply {
            isSingleLine = true
            hint = tr("find on page")
            typeface = fonts.regular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setTextColor(p.ink)
            setHintTextColor(p.dim)
            background = null
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) = find(s.toString(), restart = true)
            })
            setOnEditorActionListener { _, _, _ -> stepHit(forward = true); true }
        }
        tally = label("", fonts, p.dim, 13f)
        findBar.addView(needle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        findBar.addView(tally)
        findBar.addView(iconButton(R.drawable.ic_up, tr("Previous"), p) { stepHit(forward = false) })
        findBar.addView(iconButton(R.drawable.ic_down, tr("Next"), p) { stepHit(forward = true) })
        findBar.addView(iconButton(R.drawable.ic_close, tr("Close search"), p) { closeFind() })
    }

    // ── тема ────────────────────────────────────────────────────────────────

    /**
     * Тема. Шапка и поля — в тот же тёплый ряд, что и бумага: холодная панель
     * системы рядом со слоновой костью выдаёт склейку.
     */
    private fun applyTheme() {
        val p = palette
        root.setBackgroundColor(p.shelf)
        bar.setBackgroundColor(p.shelf)
        findBar.setBackgroundColor(p.shelf)
        address.setTextColor(p.ink)
        address.setHintTextColor(p.dim)
        address.highlightColor = p.chosen
        field.background = GradientDrawable().apply {
            setColor(p.paper)
            setStroke(dp(1f), p.rule)
            cornerRadius = dp(20f).toFloat()
        }
        address.background = null
        insecure.imageTintList = ColorStateList.valueOf(p.dim)
        clear.imageTintList = ColorStateList.valueOf(p.dim)
        clear.background = pressable(p.touched, dp(18f).toFloat())
        tabCount.setTextColor(p.ink)
        tabCount.background = GradientDrawable().apply {
            setStroke(dp(1.5f), p.ink)
            cornerRadius = dp(4f).toFloat()
        }.let { frame ->
            android.graphics.drawable.InsetDrawable(frame, dp(9f))
        }
        notice.setTextColor(p.paper)
        notice.background = GradientDrawable().apply {
            setColor(p.ink)
            cornerRadius = dp(6f).toFloat()
        }
        fillBar()
        fillFindBar()
        shelf.paint(p)
        strip.palette = p
        tabList.paint(p)
        // Панели системы прозрачные (тема), окно рисуется под ними на любой
        // версии, а не только на Android 15, где это обязательно: отступы от
        // панелей тогда считает одна `fitInsets`, и нигде не удваиваются.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // На Android 15 это и так всегда `false`, оттуда и пометка «устарело».
            @Suppress("DEPRECATION")
            window.setDecorFitsSystemWindows(false)
            val light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (dark) 0 else light, light)
        } else {
            legacySystemBars()
        }
        sync()
    }

    private fun metrics() = Metrics(this, type, type.zoomSteps[zoom], reader)

    // ── вкладки ─────────────────────────────────────────────────────────────

    /**
     * `ask` — поднять клавиатуру к адресу: читатель сам попросил пустую вкладку.
     * `outside` — адрес пришёл из другой программы (`Tab.outside`).
     */
    private fun newTab(address: String?, switch: Boolean = true, ask: Boolean = true, outside: Boolean = false) {
        val tab = Tab(nextId++)
        tab.outside = outside
        tabs += tab
        // Пустая вкладка — не пустой экран: `render` покажет начальную страницу,
        // тем же трактом, что и статью.
        if (switch) switchTo(tabs.size - 1)
        if (address != null) {
            open(tab, address, remember = true)
        } else if (switch && ask) {
            this.address.requestFocus()
            showKeyboard(this.address)
        }
        rememberSession()
    }

    /**
     * Закрыть вкладку. `undoable` — читатель закрыл её сам, и несколько секунд
     * её можно вернуть (#52): промах по крестику не должен стоить вкладки.
     * `ask` — как у `newTab`: закрылась последняя, и пустой взамен нужна ли
     * клавиатура. При `undoable` — нет.
     */
    private fun closeTab(index: Int, undoable: Boolean = false, ask: Boolean = true) {
        if (index !in tabs.indices) return
        val wasCurrent = index == current
        val tab = tabs.removeAt(index)
        leaveReading(tab)
        // Уходя, бросаем загрузку: слушать её больше некому. Место в тексте —
        // запомнить: вернувшаяся вкладка встаёт туда же.
        tab.generation += 1
        release(tab)
        if (undoable) offerUndo(Closed(listOf(index to tab), tab.takeIf { wasCurrent }))
        if (tabs.isEmpty()) {
            current = 0
            // Закрыли, что можно вернуть, — адрес не фокусируем: карточка под
            // ним (#29) съела бы касание, которое шло к «Undo».
            newTab(null, ask = ask && !undoable)
            return
        }
        if (index < current || current >= tabs.size) current -= 1
        current = current.coerceIn(0, tabs.size - 1)
        switchTo(current)
        rememberSession()
    }

    /**
     * Закрыть все вкладки разом (#70), из списка вкладок. Без вопроса, как одна
     * вкладка (#52): закрыть сразу и дать вернуть все одним «Undo». Остаётся
     * пустая вкладка с начальной страницей — как после закрытия последней.
     */
    private fun closeAllTabs() {
        if (tabs.size < 2) return
        val front = currentTab()
        val gone = tabs.mapIndexed { index, tab -> index to tab }
        for (tab in tabs) {
            leaveReading(tab)
            tab.generation += 1
            release(tab)
        }
        tabs.clear()
        current = 0
        offerUndo(Closed(gone, front))
        // Адрес не фокусируем: клавиатура закрыла бы «Undo».
        newTab(null, ask = false)
    }

    /**
     * Закрытые вкладки, которые ещё можно вернуть: каждая со своим местом
     * в ряду, и та, что была впереди (если была среди них).
     */
    private class Closed(val tabs: List<Pair<Int, Tab>>, val front: Tab?)

    private var closed: Closed? = null

    /**
     * «Tab closed · Undo» внизу экрана (#52), как у Chrome, Firefox и Safari:
     * закрыть сразу и дать вернуть, а не спрашивать. Над списком вкладок тоже —
     * закрывают чаще всего оттуда. Закрытых разом (#70) ждём дольше: промах
     * стоит дороже.
     */
    private fun offerUndo(gone: Closed) {
        closed = gone
        val count = gone.tabs.size
        val said = if (count == 1) tr("Tab closed · Undo") else trn("{n} tab closed · Undo", "{n} tabs closed · Undo", count)
        // Подчёркнуто действие — то, что после «·», на любом языке.
        val action = said.substringAfterLast('·').trimStart()
        notice.text = android.text.SpannableString(said).apply {
            setSpan(android.text.style.UnderlineSpan(), said.length - action.length, said.length, 0)
        }
        notice.contentDescription = if (count == 1) tr("Tab closed. Tap to undo") else trn("{n} tab closed. Tap to undo", "{n} tabs closed. Tap to undo", count)
        notice.visibility = View.VISIBLE
        notice.bringToFront()
        notice.setOnClickListener {
            notice.visibility = View.GONE
            notice.setOnClickListener(null)
            reopenClosed()
        }
        main.removeCallbacksAndMessages(NOTICE)
        main.postAtTime({
            if (closed === gone) closed = null
            if (notice.text.toString() == said) {
                notice.visibility = View.GONE
                notice.setOnClickListener(null)
            }
        }, NOTICE, android.os.SystemClock.uptimeMillis() + if (count == 1) UNDO_MS else UNDO_ALL_MS)
    }

    /** Вернуть закрытые вкладки на их места в ряду, с их историей и местом в тексте. */
    private fun reopenClosed() {
        val gone = closed ?: return
        closed = null
        // Закрыли последнюю (или все), и на её месте встала пустая: вернувшиеся её заменяют.
        val blank = tabs.singleOrNull()?.takeIf { it.current() == null && !it.loading && it.shown == null }
        if (blank != null) {
            release(blank)
            tabs.clear()
            current = 0
        }
        for ((index, tab) in gone.tabs.sortedBy { it.first }) {
            // Загрузку закрытие бросило — вкладка догрузится, когда её покажут.
            if (tab.loading) {
                tab.loading = false
                tab.pending = tab.current() != null
            }
            val at = index.coerceIn(0, tabs.size)
            tabs.add(at, tab)
            if (tabs.size > 1 && at <= current) current += 1
        }
        val front = gone.front?.let { tabs.indexOf(it) } ?: -1
        // Пустая ушла со сцены — на сцену нужна вернувшаяся.
        when {
            front >= 0 -> switchTo(front)
            blank != null -> switchTo(current)
            else -> rememberSession()
        }
        if (tabList.visibility == View.VISIBLE) fillTabList()
        sync()
    }

    /**
     * Вывести вкладку на экран. Виджет статьи есть только у видимой вкладки:
     * фоновая отдаёт его, запомнив место чтения, а вернувшись — рисуется
     * заново из памяти, сразу в текущих теме и масштабе. Десять вкладок
     * с Википедией иначе держали бы десять деревьев виджетов, и система
     * выгрузила бы приложение.
     */
    private fun switchTo(index: Int) {
        if (index !in tabs.indices) return
        val tab = tabs[index]
        val old = tabs.getOrNull(current)
        if (old != null && old !== tab) release(old)
        current = index
        val fresh = tab.view == null
        val view = tab.view ?: ArticleView(this, this).also { tab.view = it }
        view.cards = notesShown
        if (view.parent !== stage) {
            // Фокус был у прежней статьи — переходит к новой. Иначе Android
            // отдаёт его первому, кто может взять, — полю адреса, и `setAddress`
            // оставлял в нём адрес прежней вкладки, будто читатель печатает:
            // так открывалась ссылка из другого приложения после нажатия в статье.
            val reading = stage.hasFocus()
            stage.removeAllViews()
            (view.parent as? ViewGroup)?.removeView(view)
            stage.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            if (reading) view.requestFocus()
        }
        view.reserve(bar.height)
        showBar()
        if (tab.pending) wakeTab(tab) else if (fresh) render(tab)
        closeFind()
        sync()
        rememberSession()
    }

    /** Отпустить виджет фоновой вкладки, запомнив, где в ней читали. */
    private fun release(tab: Tab) {
        val view = tab.view ?: return
        if (tab.shown != null && tab.resume == null) tab.resume = view.place()
        tab.view = null
    }

    private fun currentTab(): Tab? = tabs.getOrNull(current)

    /** Открыть вкладку, которая до сих пор была только вкладкой. */
    private fun wakeTab(tab: Tab) {
        if (!tab.pending) return
        tab.pending = false
        tab.current()?.let { open(tab, it, remember = false) }
    }

    private fun showTabList() {
        showBar()
        fillTabList()
        tabList.visibility = View.VISIBLE
        hideKeyboard()
    }

    private fun fillTabList() {
        tabList.fill(tabs.map { it.title to (it.current() ?: "") }, current)
    }

    // ── открытие ────────────────────────────────────────────────────────────

    /** Набранное в строке: разобрать, открыть в текущей вкладке. */
    private fun go(typed: String) {
        val text = typed.trim()
        if (text.isEmpty()) return
        hints.dismiss()
        hideCard()
        currentTab()?.view?.requestFocus()
        address.clearFocus()
        hideKeyboard()
        val parsed = Core.parse(text)
        val tab = currentTab() ?: return
        if (!parsed.optBoolean("ok")) {
            val failure = Loaded.of(parsed, text)
            tab.shown = failure
            tab.title = failure.title
            render(tab)
            sync()
            return
        }
        open(tab, parsed.getString("address"), remember = true)
    }

    private fun open(tab: Tab, address: String, remember: Boolean, fresh: Boolean = false) {
        leaveReading(tab)
        // Предложить продолжить — только странице, открытой заново и без якоря (#19).
        tab.freshVisit = remember && !address.contains('#')
        if (remember) {
            // Место на покидаемой странице — чтобы «назад» вернул сюда.
            val view = tab.view
            if (tab.shown != null && view != null) tab.setPlace(view.place())
            tab.visit(address)
            tab.prune()
        }
        tab.generation += 1
        val generation = tab.generation
        // «Назад» и «вперёд» по уже показанной странице — из памяти, без сети.
        // Свежий заход кэш обходит: там читатель просит именно новую загрузку.
        // Снимок Wayback (#9) — страница из сети, как любая: из памяти и он.
        val own = address.startsWith("brevier:") && !address.startsWith("brevier:wayback/")
        val cached = if (!remember && !fresh && !own) tab.pages[address] else null
        if (cached != null) {
            showDocument(tab, cached)
            return
        }

        tab.loading = true
        tab.shown = null
        tab.title = tr("Loading…")
        sync()
        tickLoading(tab, generation, 1)

        App.work.execute {
            val loaded = try {
                Loaded.of(Core.open(address, fresh), address)
            } catch (failure: Throwable) {
                null
            }
            main.post {
                if (tab.generation != generation || tab !in tabs) return@post
                when {
                    loaded == null -> {
                        tab.loading = false
                        tab.title = tr("The load fell through")
                        tab.view?.show(message(tr("The load fell through")), metrics(), theme, eager = false)
                        sync()
                    }
                    loaded.ok -> {
                        if (!loaded.internal) tab.pages[address] = loaded
                        showDocument(tab, loaded)
                    }
                    else -> showDocument(tab, loaded)
                }
            }
        }
    }

    /** «Loading» с точками: признак жизни, а не доля загруженного. */
    private fun tickLoading(tab: Tab, generation: Long, dots: Int) {
        if (tab.generation != generation || !tab.loading) return
        tab.dots = dots
        tab.view?.show(message(tr("Loading") + ".".repeat(dots)), metrics(), theme, eager = false)
        main.postDelayed({ tickLoading(tab, generation, dots % LOADING_DOTS + 1) }, 350)
    }

    /** Страница-сообщение, собранная здесь: для загрузки ядро не нужно. */
    private fun message(text: String) = Page(text, listOf(Run(0, text.length, listOf("h2"))), emptyList(), emptyList(), emptyList(), emptyList())

    /**
     * Нарисовать вкладку тем, что у неё есть: документом, загрузкой или
     * начальной страницей. Место — отложенное (`resume`), иначе решётка
     * из адреса, если страница только что приехала.
     */
    private fun render(tab: Tab) {
        val view = tab.view ?: return
        if (tab == currentTab()) {
            showBar()
            showing = tab.current()
        }
        // Упала раскладка у самого телефона (модель, которой он не ждал) —
        // объяснение на месте страницы, а не закрытое приложение со всеми
        // вкладками. Упавшее в ядре сюда не доходит: его заменяет само ядро
        // (`Page::guarded`) или `Core.ask`.
        try {
            draw(tab, view)
        } catch (failure: RuntimeException) {
            Log.w("Brevier", "drawing ${tab.current()} failed", failure)
            tab.notes = emptyList()
            view.show(message(tr(TRIPPED)), metrics(), theme, eager = false)
        }
    }

    private fun draw(tab: Tab, view: ArticleView) {
        val shown = tab.shown
        when {
            shown != null -> {
                // Заметки (#39) — у ядра, на каждый показ: их могли оставить
                // в другой вкладке на той же странице. До показа: по ним
                // режется колонка под карточки (#42).
                tab.notes = if (readable(tab) != null) Core.notes(shown.address) else emptyList()
                view.show(shown.page, metrics(), theme, eager = images && shown.ok, offer = shown.offer, ways = shown.ways, notes = tab.notes, address = shown.address)
                val resume = tab.resume
                tab.resume = null
                val anchor = if (tab.anchorPending) shown.anchor?.let { shown.page.anchor(it) } else null
                tab.anchorPending = false
                when {
                    resume != null && resume > 0 -> view.settle(resume, 0f)
                    anchor != null -> view.settle(anchor, ANCHOR_ALIGN)
                }
            }
            tab.loading || tab.pending -> view.show(message(tr("Loading") + ".".repeat(tab.dots)), metrics(), theme, eager = false)
            tab.current() == null -> {
                // У ядра, на каждый показ: наверху недавнее из журнала, а он растёт.
                val intro = Core.intro()
                tab.title = intro.optString("title", "Brevier")
                view.show(Page.of(intro.getJSONObject("page")), metrics(), theme, eager = false)
            }
        }
    }

    /**
     * Разложить готовый документ по вкладке и привести окно в порядок. Общий
     * путь для свежей загрузки и показа из кэша «назад/вперёд». Фоновая
     * вкладка только запоминает документ — нарисуется, когда её покажут.
     */
    private fun showDocument(tab: Tab, loaded: Loaded) {
        if (tab == currentTab()) speech.stop()
        tab.loading = false
        tab.shown = loaded
        tab.title = loaded.title.ifEmpty { loaded.address }
        tab.anchorPending = true
        render(tab)
        if (tab == currentTab()) {
            // Список ссылок показываем как есть, но говорим, что это он.
            if (loaded.listing) notice(tr(LISTING))
            // Из копии — не то, что на сайте сейчас; об этом строкой.
            else if (loaded.copy != null) notice(fillIn(tr("{copy} Reload, in the menu, loads the page afresh."), "copy" to loaded.copy))
            else if (loaded.served) notice(tr(SERVED_MARKDOWN))
        }
        if (loaded.ok) seekEntries(tab, loaded)
        // Продолжить с прошлого места — предложение, а не прыжок (#19).
        val at = loaded.continueAt
        if (tab.freshVisit && at != null && tab == currentTab()) offerContinue(tab, at, loaded.continueShare)
        tab.freshVisit = false
        sync()
        rememberSession()
        strip.invalidate()
    }

    /** Перерисовать видимую вкладку под новую ступень или тему, не теряя места чтения. */
    private fun redraw(tab: Tab) {
        val view = tab.view ?: return
        if (tab.shown != null) tab.resume = view.place()
        render(tab)
        if (hits.isNotEmpty() && tab == currentTab()) find(needle.text.toString(), restart = false)
    }

    /** Загрузить открытую страницу заново, из сети, на том же месте. */
    private fun reload() {
        val tab = currentTab() ?: return
        val address = tab.current() ?: return
        val view = tab.view
        if (tab.shown != null && view != null) tab.resume = view.place()
        open(tab, address, remember = false, fresh = true)
    }

    /** Шаг по истории текущей вкладки, с возвратом на прежнее место. */
    private fun step(backwards: Boolean) {
        val tab = currentTab() ?: return
        val view = tab.view ?: return
        leaveReading(tab)
        if (tab.shown != null) tab.setPlace(view.place())
        val moved = if (backwards) tab.back() else tab.forward()
        if (!moved) return
        // Назад с первой страницы — на начальную: она корень истории вкладки.
        val address = tab.current() ?: return showStart(tab)
        val place = tab.place()
        tab.resume = if (place > 0) place else null
        open(tab, address, remember = false)
    }

    /**
     * Вернуть вкладку на начальную страницу (#26). Загрузку, если она шла,
     * бросаем: её ответ показывать уже некуда.
     */
    private fun showStart(tab: Tab) {
        tab.generation++
        tab.loading = false
        tab.resume = null
        tab.shown = null
        render(tab)
        sync()
        rememberSession()
    }

    /**
     * Точки входа в документацию проекта — фоном: статья уже на экране,
     * полка дополнится, когда ответ придёт. Ищем на проект, а не на файл.
     */
    private fun seekEntries(tab: Tab, loaded: Loaded) {
        val project = loaded.project
        if (project == null) {
            tab.entries = emptyList()
            tab.entriesFor = null
            return
        }
        if (tab.entriesFor == project) return
        tab.entries = emptyList()
        tab.entriesFor = project
        val asked = loaded.address
        App.work.execute {
            val found = try {
                Core.docs(asked).map { Loaded.entry(it as org.json.JSONObject) }
            } catch (failure: Throwable) {
                emptyList()
            }
            main.post {
                if (tab.entriesFor != project) return@post
                tab.entries = found
                if (tab == currentTab()) sync()
            }
        }
    }

    // ── окно под вкладку ────────────────────────────────────────────────────

    /** Привести окно в соответствие с открытой вкладкой. */
    private fun sync() {
        val tab = currentTab() ?: return
        if (!::back.isInitialized) return
        val shown = tab.shown
        back.isEnabled = tab.canGoBack()
        back.alpha = if (tab.canGoBack()) 1f else 0.35f
        // Стрелка остаётся стрелкой и на первой странице; куда она ведёт — в подписи.
        val backSays = if (tab.atFirst() && tab.canGoBack()) tr("Back to the start page") else tr("Back")
        if (back.contentDescription != backSays) {
            back.contentDescription = backSays
            back.tooltip(backSays)
        }
        setAddress(tab.current() ?: "")
        val insecureNow = (tab.current() ?: "").startsWith("http://")
        insecure.visibility = if (insecureNow) View.VISIBLE else View.GONE
        padAddress()
        tabCount.text = if (tabs.size > 99) ":D" else tabs.size.toString()
        title = if (tab.current() == null) "Brevier" else fillIn(tr("{title} — Brevier"), "title" to tab.title)
        fillShelf(tab, shown)
        contents.isEnabled = !shelf.empty
        contents.alpha = if (shelf.empty) 0.35f else 1f
        if (tabList.visibility == View.VISIBLE) fillTabList()
    }

    /**
     * Поля строки: слева место значку «Not secure», справа — крестику.
     * Крестик виден, пока строка в фокусе и в ней есть что стирать.
     */
    private fun padAddress() {
        if (!::clear.isInitialized) return
        val clearing = address.hasFocus() && address.text.isNotEmpty()
        clear.visibility = if (clearing) View.VISIBLE else View.GONE
        val left = if (insecure.visibility == View.VISIBLE) dp(34f) else dp(14f)
        address.setPadding(left, 0, if (clearing) dp(40f) else dp(12f), 0)
    }

    private fun setAddress(text: String) {
        if (address.hasFocus()) return
        quiet = true
        address.setText(text)
        quiet = false
    }

    /**
     * Полка: проект, заметки, оглавление, ленты, сайт. Группы проекта, лент
     * и сайта подписаны всегда — их строки уводят со страницы; оглавление
     * подписывается, когда над ним есть другая группа. Заметки (#39) — выше
     * оглавления: оно бывает длинным, и под ним они терялись бы. Ленты выше
     * меню: меню бывает в полсотни строк.
     */
    private fun fillShelf(tab: Tab, shown: Loaded?) {
        val rows = mutableListOf<ShelfRow>()
        val project = tab.entries + listOfNotNull(shown?.directory)
        val marks = shown?.page?.contents ?: emptyList()
        if (project.isNotEmpty()) {
            rows += ShelfRow.Header(tr("In this repository"))
            project.forEach { rows += ShelfRow.Open(it.title, it.address, dim = false) }
        }
        val notes = if (shown != null) tab.notes else emptyList()
        if (notes.isNotEmpty()) {
            rows += ShelfRow.Header(tr("Your notes"))
            notes.forEach { rows += ShelfRow.Note(it) }
        }
        if ((project.isNotEmpty() || notes.isNotEmpty()) && marks.isNotEmpty()) rows += ShelfRow.Header(tr("On this page"))
        // Веха несёт своё место в подписи (#19): «40% · Начало абзаца…».
        val length = shown?.page?.text?.length ?: 0
        marks.forEach {
            // У вехи — её место в тексте, справа (#24); у заголовка есть имя.
            val place = if (it.heading || length == 0) null else "${Math.round(it.at * 100f / length)}%"
            rows += ShelfRow.Jump(it.title, it.level, it.at, it.heading, place)
        }
        val feeds = shown?.feeds ?: emptyList()
        if (feeds.isNotEmpty()) {
            rows += ShelfRow.Header(if (feeds.size == 1) tr("This site has a feed") else tr("This site has feeds"))
            feeds.forEach { rows += ShelfRow.Open(it.title, it.address, dim = false) }
        }
        val site = shown?.site ?: emptyList()
        if (site.isNotEmpty()) {
            rows += ShelfRow.Header(tr("On this site"))
            site.forEach { rows += ShelfRow.Open(it.title, it.address, dim = true) }
        }
        shelf.fill(rows)
        if (shelf.empty) shelf.hide()
        scrolled()
    }

    private fun toggleShelf() {
        if (shelf.open) shelf.hide() else if (!shelf.empty) {
            showBar()
            shelf.show()
            scrolled()
            // Вехи раздела (#19) вставлены только что — строка, где читатель, сдвинулась.
            shelf.reveal()
            hideKeyboard()
        }
    }

    private fun pickShelf(row: ShelfRow) {
        shelf.hide()
        when (row) {
            is ShelfRow.Jump -> currentTab()?.view?.settle(row.at, ANCHOR_ALIGN)
            is ShelfRow.Open -> currentTab()?.let { open(it, row.address, remember = true) }
            // Цитаты на странице больше нет — прыгать некуда; меню скажет это
            // и даст убрать заметку.
            is ShelfRow.Note -> if (row.note.placed) currentTab()?.view?.settle(row.note.from, ANCHOR_ALIGN)
                else noteMenu(row.note.id, touched.first, touched.second)
            is ShelfRow.Header -> {}
        }
    }

    // ── ArticleHost ─────────────────────────────────────────────────────────

    override fun follow(target: String, fresh: Boolean) {
        val tab = currentTab() ?: return
        val answer = Core.follow(tab.current() ?: "", target)
        val jump = answer.optString("jump").ifEmpty { null }
        if (jump != null) {
            val page = tab.view?.page
            val at = page?.anchor(jump)
            if (at != null) {
                tab.view?.settle(at, ANCHOR_ALIGN)
                return
            }
            // Такого якоря на странице нет — ссылка отрабатывает как обычная.
            val parsed = Core.parse(target)
            if (parsed.optBoolean("ok")) openLink(tab, parsed.getString("address"), fresh)
            return
        }
        val address = answer.optString("open").ifEmpty { null }
        if (address != null) openLink(tab, address, fresh)
        else notice(answer.optString("error", tr("Not a link we can open")))
    }

    private fun openLink(tab: Tab, address: String, fresh: Boolean) {
        if (fresh) {
            newTab(address, switch = false)
            notice(tr("Opened in a new tab"))
            sync()
        } else {
            // Ссылка на ту же страницу («Open it again» после падения, #57) —
            // загрузка на месте, а не второй такой же шаг истории.
            open(tab, address, remember = address != tab.current())
        }
    }

    /**
     * Что сделать со ссылкой. Сверху — куда она ведёт: на десктопе адрес
     * показывает подсказка при наведении, а у пальца наведения нет.
     */
    override fun linkMenu(target: String, x: Int, y: Int) {
        val menu = Menu(this, fonts, palette)
        menu.caption(target)
        menu.item(tr("Open in a new tab")) { follow(target, fresh = true) }
        menu.item(tr("Copy link")) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(null, target))
            notice(tr("Link copied"))
        }
        menu.item(tr("Open in your browser")) { openOutside(target) }
        menu.showAt(root, x, y)
    }

    // ── заметки (#39) ───────────────────────────────────────────────────────

    override fun mark(from: Int, to: Int, write: Boolean) {
        val tab = currentTab() ?: return
        val shown = readable(tab) ?: return notice(tr("Notes are kept for articles"))
        val keep = { text: String ->
            val result = Core.addNote(shown.address, from, to, text)
            if (result.optBoolean("ok")) {
                refreshNotes(tab)
                notice(if (text.isEmpty()) tr("Highlighted · it is on the shelf") else tr("Note kept · it is on the shelf"))
            } else {
                notice(result.optString("headline", tr("Not kept")))
            }
        }
        if (write) askNoteText("", tr("Note"), keep) else keep("")
    }

    override fun noteMenu(id: Long, x: Int, y: Int) {
        val tab = currentTab() ?: return
        val note = tab.notes.firstOrNull { it.id == id } ?: return
        val menu = Menu(this, fonts, palette)
        val said = note.text.ifEmpty { "“${note.quote}”" }
        menu.caption(if (note.placed) said else fillIn(tr("No longer on the page: {note}"), "note" to said))
        menu.item(if (note.text.isEmpty()) tr("Add a note") else tr("Edit the note")) {
            askNoteText(note.text, if (note.text.isEmpty()) tr("Note") else tr("Edit the note")) { text ->
                Core.editNote(id, text)
                refreshNotes(tab)
            }
        }
        menu.item(tr("Add a picture")) { pickNotePicture(id) }
        menu.item(tr("Remove")) {
            Core.removeNote(id)
            refreshNotes(tab)
            notice(tr("Note removed"))
        }
        menu.showAt(root, x, y)
    }

    /**
     * Картинку — к заметке (#42): системный выбор фото, без разрешений
     * (Android 13+ — Photo Picker, раньше — выбор файла). Выбранная едет
     * в кэш приложения, оттуда её берёт ядро и кладёт к заметкам.
     */
    private fun pickNotePicture(id: Long) {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Intent(android.provider.MediaStore.ACTION_PICK_IMAGES).setType("image/*")
        } else {
            Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
        }
        pendingNotePicture = id
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, NOTE_PICTURE)
        } catch (failure: ActivityNotFoundException) {
            pendingNotePicture = null
            notice(tr("No app offers pictures"))
        }
    }

    private var pendingNotePicture: Long? = null

    /** Выбранную картинку — в заметку: копия в кэш, остальное — ядро. */
    private fun attachNotePicture(id: Long, uri: Uri) {
        val tab = currentTab() ?: return
        notice(tr("Adding the picture…"))
        App.work.execute {
            val target = File(File(cacheDir, "picked").apply { mkdirs() }, "picture-${System.currentTimeMillis()}")
            val copied = runCatching {
                contentResolver.openInputStream(uri)?.use { input ->
                    target.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > MAX_PICTURE) error("too big")
                            output.write(buffer, 0, read)
                        }
                    }
                    true
                } ?: false
            }.getOrDefault(false)
            val result = if (copied) Core.attachPicture(id, target.path) else null
            target.delete()
            main.post {
                when {
                    result == null -> notice(tr("The picture could not be read"))
                    result.optBoolean("ok") -> {
                        refreshNotes(tab)
                        notice(tr("Picture added to the note"))
                    }
                    else -> notice(result.optString("headline", tr("The picture could not be kept")))
                }
            }
        }
    }

    /**
     * Картинка заметки крупно (#42) — во весь экран, поверх статьи. Убрать
     * её из заметки — здесь же: картинку убирают, глядя на неё.
     */
    override fun notePicture(id: Long, path: String) {
        val tab = currentTab() ?: return
        val image = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = tr("Your picture")
        }
        val dialog = AlertDialog.Builder(this)
            .setView(image)
            .setNegativeButton(tr("Remove")) { _, _ ->
                Core.detachPicture(id, path)
                refreshNotes(tab)
                notice(tr("Picture removed"))
            }
            .setPositiveButton(tr("Close"), null)
            .create()
        dialog.show()
        val width = resources.displayMetrics.widthPixels
        val paper = theme.copy(dark = false).let { type.palette(it).paper } and 0xffffff
        App.work.execute {
            val bitmap = Core.holdingPicture {
                val bytes = try {
                    Core.image(path, "", width, paper, 0, metrics().text, false)
                } catch (failure: Throwable) {
                    null
                }
                Core.raster(bytes).bitmap
            }
            main.post { if (bitmap != null) image.setImageBitmap(bitmap) }
        }
    }

    /**
     * Заметки — наружу (#42): конспект в markdown, с картинками — `.zip`,
     * в «Поделиться»: Obsidian, почта, мессенджер, «Файлы». `all` — все
     * заметки, иначе — открытой страницы.
     */
    private fun shareNotes(all: Boolean) {
        val address = if (all) "" else currentTab()?.let { readable(it) }?.address ?: run {
            notice(tr("No notes on this page"))
            return
        }
        val dir = File(cacheDir, Shared.DIR).apply { mkdirs() }
        Shared.sweep(dir)
        App.work.execute {
            val result = Core.exportNotes(address, dir.path)
            main.post {
                if (!result.optBoolean("ok")) {
                    notice(result.optString("headline", tr("No notes yet")))
                    return@post
                }
                val file = File(result.getString("path"))
                val uri = Shared.uri(this, file)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = if (file.name.endsWith(".zip")) "application/zip" else "text/markdown"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_TITLE, file.name)
                    clipData = ClipData.newRawUri(null, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                try {
                    startActivity(Intent.createChooser(send, null))
                } catch (failure: ActivityNotFoundException) {
                    notice(tr("No app takes files"))
                }
            }
        }
    }

    /** Карточки заметок под абзацами (#42) — включить или выключить. */
    private fun changeNotesShown(on: Boolean) {
        notesShown = on
        saveSettings()
        for (tab in tabs) tab.view?.showCards(on)
    }

    /** Заметки заново — после правки: подсветка, полка, полоса. */
    private fun refreshNotes(tab: Tab) {
        val shown = readable(tab)
        tab.notes = if (shown != null) Core.notes(shown.address) else emptyList()
        tab.view?.notes(tab.notes)
        if (tab == currentTab()) {
            fillShelf(tab, tab.shown)
            contents.isEnabled = !shelf.empty
            contents.alpha = if (shelf.empty) 0.35f else 1f
            strip.invalidate()
        }
    }

    /** Спросить слова к заметке. Пустые — тоже ответ: заметка станет отметкой. */
    private fun askNoteText(initial: String, title: String, done: (String) -> Unit) {
        showBar()
        val field = EditText(this).apply {
            setText(initial)
            setSelection(initial.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 2
            maxLines = 8
            hint = tr("A few words next to the passage")
        }
        val frame = FrameLayout(this).apply {
            setPadding(dp(20f), dp(8f), dp(20f), 0)
            addView(field)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(frame)
            .setNegativeButton(tr("Cancel"), null)
            .setPositiveButton(tr("Keep")) { _, _ -> done(field.text.toString()) }
            .create()
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        field.requestFocus()
    }

    /**
     * Что сделать с картинкой (#38). Меню, а не сохранение сразу: касание
     * на ходу прокрутки иначе оставляло бы в галерее файлы, которых читатель
     * не просил. Браузер — последним: он покажет то же самое, только чужим окном.
     */
    override fun pictureMenu(source: String) {
        val menu = Menu(this, fonts, palette)
        menu.caption(source)
        menu.item(tr("Save image")) { keepPicture(source, share = false) }
        menu.item(tr("Share image")) { keepPicture(source, share = true) }
        if (source.startsWith("http://") || source.startsWith("https://")) {
            menu.item(tr("Open in your browser")) { openOutside(source) }
        }
        menu.showAt(root, touched.first, touched.second)
    }

    /**
     * Картинку — в галерею или в «Поделиться». Байты кладёт ядро (из памяти,
     * если картинка на экране), дальше их несёт система: Android 10 и новее —
     * `MediaStore`, в `Pictures/Brevier`, без разрешений; старше — диалог
     * «куда сохранить», тоже без разрешений.
     */
    private fun keepPicture(source: String, share: Boolean) {
        val dir = File(cacheDir, if (share) Shared.DIR else "pictures")
        if (share) Shared.sweep(dir)
        App.work.execute {
            val kept = Core.keepPicture(source, dir.path)
            main.post {
                if (!kept.optBoolean("ok")) {
                    notice(fillIn(tr("Not saved: {why}"), "why" to kept.optString("headline")))
                    return@post
                }
                val file = File(kept.getString("path"))
                val name = kept.getString("name")
                val mime = kept.getString("mime")
                when {
                    share -> sharePicture(file, mime)
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> storePicture(file, name, mime)
                    else -> askWhereToPut(file, name, mime)
                }
            }
        }
    }

    private fun sharePicture(file: File, mime: String) {
        val uri = Shared.uri(this, file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            // Право прочесть — через ClipData: без неё Android 10+ его
            // не передаёт приложению, выбранному в окне выбора.
            clipData = ClipData.newRawUri(null, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(send, null))
        } catch (failure: ActivityNotFoundException) {
            notice(tr("No app takes pictures"))
        }
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.Q)
    private fun storePicture(file: File, name: String, mime: String) {
        // Вектор галерея не покажет, а `MediaStore.Images` его и не примет:
        // svg — в загрузки.
        val picture = mime.startsWith("image/") && mime != "image/svg+xml"
        val collection = if (picture) android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            else android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val folder = (if (picture) android.os.Environment.DIRECTORY_PICTURES else android.os.Environment.DIRECTORY_DOWNLOADS) + "/Brevier"
        App.work.execute {
            val said = try {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, folder)
                    put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(collection, values) ?: throw java.io.IOException("no row")
                contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                values.clear()
                values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                // Имя могло смениться: «chart (1).png», если такое уже есть.
                fillIn(tr("Saved to {folder} as {name}"), "folder" to folder, "name" to (displayName(uri) ?: name))
            } catch (failure: Throwable) {
                tr("Not saved: the write was interrupted")
            } finally {
                file.delete()
            }
            main.post { notice(said) }
        }
    }

    private fun askWhereToPut(file: File, name: String, mime: String) {
        pendingPicture = file
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mime
            putExtra(Intent.EXTRA_TITLE, name)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, PICTURE)
        } catch (failure: ActivityNotFoundException) {
            file.delete()
            pendingPicture = null
            notice(tr("Not saved: there is no place to save files"))
        }
    }

    private var pendingPicture: File? = null

    private fun putPicture(uri: Uri, file: File) {
        App.work.execute {
            val said = try {
                contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                fillIn(tr("Saved as {name}"), "name" to (displayName(uri) ?: file.name))
            } catch (failure: Throwable) {
                tr("Not saved: the write was interrupted")
            } finally {
                file.delete()
            }
            main.post { notice(said) }
        }
    }

    /**
     * Отдать адрес браузеру системы — но не нам самим: если Brevier выбран
     * браузером по умолчанию, простой `VIEW` вернулся бы сюда же.
     *
     * Браузер выбирается нашим меню, а не системным окном выбора: когда
     * браузер по умолчанию — Brevier, система на веб-ссылку отвечает только
     * им, и её окно выбора, из которого мы себя вычли, выходило пустым —
     * «No apps can perform this action» (на Xiaomi — строкой внизу экрана).
     * Проверено на эмуляторе 2 октября 2026.
     */
    override fun openOutside(target: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(target)).addCategory(Intent.CATEGORY_BROWSABLE)
        // `MATCH_ALL`, а не умолчание: когда браузер по умолчанию выбран,
        // Android на веб-ссылку отвечает только им — то есть нами же,
        // и остальных браузеров без этого флага не видно вовсе.
        val handlers = packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            .filter { it.activityInfo.packageName != packageName }
            .distinctBy { it.activityInfo.packageName }
        when (handlers.size) {
            0 -> notice(tr("No other browser is registered for links"))
            // Другой браузер один — им и открываем, без лишнего вопроса.
            1 -> launch(intent, handlers[0])
            // Несколько — «твой браузер» уже не один: спрашиваем там, где палец.
            else -> {
                val menu = Menu(this, fonts, palette)
                menu.caption(tr("Open with"))
                for (handler in handlers.sortedBy { it.loadLabel(packageManager).toString().lowercase() }) {
                    menu.item(handler.loadLabel(packageManager).toString()) { launch(intent, handler) }
                }
                menu.showAt(root, touched.first, touched.second)
            }
        }
    }

    /** Открыть адрес названным приложением — явным компонентом, мимо выбора системы. */
    private fun launch(intent: Intent, handler: ResolveInfo) {
        val explicit = Intent(intent)
            .setComponent(ComponentName(handler.activityInfo.packageName, handler.activityInfo.name))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(explicit)
        } catch (failure: ActivityNotFoundException) {
            notice(tr("No other browser is registered for links"))
        } catch (failure: SecurityException) {
            notice(tr("No other browser is registered for links"))
        }
    }

    /**
     * Где палец коснулся экрана в последний раз: там выбор браузера и встанет —
     * у кнопки под отказом, у ссылки, у меню.
     */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) touched = event.rawX.toInt() to event.rawY.toInt()
        lastTouch = android.os.SystemClock.uptimeMillis()
        return super.dispatchTouchEvent(event)
    }

    override fun scrolled() {
        strip.invalidate()
        val view = currentTab()?.view ?: return
        if (atEnd(view)) revealBar()
        if (!shelf.open) return
        // Мерим не по верхней кромке, а по той строке, куда ставит заголовок
        // прыжок по оглавлению, плюс полстроки запаса.
        val probe = view.visibleTop() + (view.visibleHeight() * ANCHOR_ALIGN).toInt() + (metrics().text * reader.leading / 2).toInt()
        val at = view.offsetAt(probe)
        splitSection(at)
        shelf.follow(at)
    }

    /**
     * Вехи раздела, где читатель (#19): длинный ли он и где делить — решает
     * ядро по тому, сколько текста видно разом; полка ставит их под его строкой.
     */
    private fun splitSection(at: Int?) {
        val tab = currentTab() ?: return
        val shown = readable(tab)
        val view = tab.view
        if (shown == null || view == null || at == null) {
            shelf.split(-1, emptyList())
            return
        }
        val (section, marks) = Core.readingInner(shown.address, at, view.screenUnits())
        shelf.split(section, marks)
    }

    override fun zoom(step: Int) {
        val next = (zoom + step).coerceIn(0, type.zoomSteps.size - 1)
        if (next == zoom) return
        zoom = next
        currentTab()?.let { redraw(it) }
        notice(fillIn(tr("Zoom {zoom}"), "zoom" to zoomLabel()))
    }

    private fun zoomLabel() = "${Math.round(type.zoomSteps[zoom] * 100)}%"

    // ── карточка под адресом (#29) ───────────────────────────────────────────

    /**
     * Под адресом, пока он в фокусе, — что открыто и что с этим адресом
     * сделать: поделиться, скопировать, править (как у мобильных браузеров:
     * нажатие выделяет адрес целиком, и новый набор его заменяет, а «править»
     * ставит курсор в конец). Ниже — «Paste and go», если в буфере что-то
     * есть. Сам буфер не читаем, пока не нажали: на Android 12 и новее каждое
     * чтение система объявляет строкой «Brevier pasted from your clipboard»,
     * а описание буфера (`primaryClipDescription`) читается молча.
     *
     * Делимся и копируем внешний адрес страницы (`external`), а не наш:
     * `gh:owner/repo` за пределами Brevier ничего не значит, а ссылку
     * на GitHub Brevier и так узнаёт.
     */
    private fun showCard() {
        hideCard()
        val tab = currentTab() ?: return
        val shown = tab.shown
        val outside = shown?.external?.takeIf { it.isNotEmpty() && !shown.internal }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val pasteable = clipboard.hasPrimaryClip() &&
            clipboard.primaryClipDescription?.hasMimeType("text/*") == true
        if (outside == null && !pasteable) return
        if (bar.width == 0) return
        val p = palette
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4f), 0, dp(4f))
            background = GradientDrawable().apply {
                setColor(p.shelf)
                setStroke(dp(1f), p.rule)
                cornerRadius = dp(8f).toFloat()
            }
        }
        if (outside != null) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14f), dp(4f), dp(4f), dp(4f))
            }
            val text = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            if (tab.title.isNotEmpty()) text.addView(label(tab.title, fonts, p.ink, 14f).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            text.addView(label(outside, fonts, p.dim, 12f).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            row.addView(text, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(iconButton(R.drawable.ic_share, tr("Share"), p) { shareAddress(outside, tab.title) })
            row.addView(iconButton(R.drawable.ic_copy, tr("Copy link"), p) { copyAddress(outside) })
            row.addView(iconButton(R.drawable.ic_edit, tr("Edit"), p) { editAddress() })
            column.addView(row)
        }
        if (pasteable) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
                background = pressable(p.touched, 0f)
                contentDescription = tr("Paste and go")
                setOnClickListener { pasteAndGo() }
            }
            row.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_paste)
                imageTintList = ColorStateList.valueOf(p.dim)
            }, LinearLayout.LayoutParams(dp(20f), dp(20f)).apply { rightMargin = dp(12f) })
            row.addView(label(tr("Paste and go"), fonts, p.ink, 14f))
            column.addView(row)
        }
        // Во всю ширину панели, а не поля: в поле шириной в полэкрана рядом
        // с тремя кнопками от заголовка и адреса оставалось по слову.
        card = PopupWindow(column, bar.width - 2 * dropMargin, LinearLayout.LayoutParams.WRAP_CONTENT, false).apply {
            // Не фокусируемая: набор идёт в строку, а не в карточку.
            inputMethodMode = PopupWindow.INPUT_METHOD_NEEDED
            elevation = dp(4f).toFloat()
            showAsDropDown(bar, dropMargin, 0)
        }
    }

    /**
     * Поиск по архиву (#8) — адресом `brevier:archive?q=`: форм у Brevier нет,
     * а строка адреса уже умеет набор и Enter. Начало адреса ставим сами,
     * курсор за ним — остаётся набрать слова. Карточка страницы тут ни к чему.
     */
    private fun searchArchive() {
        quiet = true
        address.setText(ARCHIVE_SEARCH)
        quiet = false
        address.requestFocus()
        hideCard()
        address.setSelection(address.text.length)
        padAddress()
        showKeyboard(address)
    }

    /** Отступ карточки и подсказок от краёв панели. */
    private val dropMargin get() = dp(6f)

    private fun hideCard() {
        card?.dismiss()
        card = null
    }

    /** Уйти из строки: карточка и клавиатура закрываются, фокус — статье. */
    private fun leaveAddress() {
        hideCard()
        hints.dismiss()
        currentTab()?.view?.requestFocus()
        address.clearFocus()
        hideKeyboard()
    }

    private fun shareAddress(target: String, title: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, target)
        if (title.isNotEmpty()) send.putExtra(Intent.EXTRA_TITLE, title)
        val chooser = Intent.createChooser(send, null)
        // Себя из списка — вон: Brevier принимает `SEND`, и «поделиться»
        // открытой страницей с самим собой — пустой круг.
        if (Build.VERSION.SDK_INT >= 24) {
            chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(this, MainActivity::class.java)))
        }
        leaveAddress()
        try {
            startActivity(chooser)
        } catch (failure: ActivityNotFoundException) {
            notice(tr("Nothing to share with"))
        }
    }

    private fun copyAddress(target: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(null, target))
        leaveAddress()
        notice(tr("Link copied"))
    }

    /**
     * Править адрес, а не набирать заново: адрес страницы в строку (его могли
     * стереть крестиком), выделение снять, курсор в конец.
     */
    private fun editAddress() {
        hideCard()
        val page = currentTab()?.current() ?: ""
        if (address.text.toString() != page) {
            quiet = true
            address.setText(page)
            quiet = false
        }
        address.setSelection(address.text.length)
        padAddress()
        showKeyboard(address)
    }

    /** Открыть то, что в буфере: ссылку — как ссылку, слова — поиском. */
    private fun pasteAndGo() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()
        val target = text?.let(::firstLink)
        if (target == null) {
            hideCard()
            notice(tr("Nothing to paste"))
            return
        }
        go(target)
    }

    // ── прогресс чтения (#19) ────────────────────────────────────────────────

    /** Страница, у которой есть что считать: статья, а не список и не своя. */
    private fun readable(tab: Tab): Loaded? =
        tab.shown?.takeIf { it.ok && !it.internal && !it.listing && tab.view != null }

    /**
     * Секунда чтения: приложение на экране, страницу трогали в последние
     * минуты — видимое уходит ядру, доли возвращаются полке, полоса
     * перерисовывается.
     */
    private fun tickReading() {
        val tab = currentTab() ?: return
        val shown = readable(tab) ?: return
        val view = tab.view ?: return
        val present = hasWindowFocus() &&
            android.os.SystemClock.uptimeMillis() - lastTouch < PRESENT_MS
        if (!present || tab.loading) return
        val from = view.offsetAt(view.visibleTop()) ?: return
        val to = view.offsetAt(view.visibleBottom()) ?: shown.page.text.length
        shelf.shares(Core.readingTick(shown.address, from, to))
        strip.invalidate()
    }

    /** Уходя со страницы, сказать ядру, где остановились: запомненная запишется. */
    private fun leaveReading(tab: Tab) {
        val shown = readable(tab) ?: return
        val view = tab.view ?: return
        Core.readingLeave(shown.address, view.place())
    }

    /** Что рисовать полосе: докуда дошли, длина текста, начала разделов. */
    private fun stripSource(): Triple<Int, Int, List<Int>>? {
        val tab = currentTab() ?: return null
        val shown = readable(tab) ?: return null
        val view = tab.view ?: return null
        // Страница в экран — пути нет.
        val content = view.getChildAt(0)?.height ?: 0
        if (content + view.paddingTop <= view.height) return null
        val total = shown.page.text.length
        val reached = view.offsetAt(view.visibleBottom()) ?: total
        return Triple(reached, total, shown.page.contents.map { it.at })
    }

    /**
     * «Continue from 45%» — строкой, которую можно нажать: страница открыта
     * сверху, а продолжить или перечитать — решает читатель. Висит минуту.
     */
    private fun offerContinue(tab: Tab, at: Int, share: Int) {
        val said = fillIn(tr("Continue from {share}%"), "share" to share.toString())
        notice.contentDescription = null
        notice.text = android.text.SpannableString(said).apply {
            setSpan(android.text.style.UnderlineSpan(), 0, said.length, 0)
        }
        notice.visibility = View.VISIBLE
        notice.setOnClickListener {
            notice.visibility = View.GONE
            notice.setOnClickListener(null)
            if (tab == currentTab()) tab.view?.settle(at, ANCHOR_ALIGN)
        }
        main.removeCallbacksAndMessages(NOTICE)
        main.postAtTime({
            if (notice.text.toString() == said) {
                notice.visibility = View.GONE
                notice.setOnClickListener(null)
            }
        }, NOTICE, android.os.SystemClock.uptimeMillis() + 60_000)
    }

    // ── подсказки ───────────────────────────────────────────────────────────

    private fun offerHints(typed: String) {
        if (typed.isBlank()) {
            hints.dismiss()
            return
        }
        val found = Core.suggest(typed)
        hintRows = found.map { item ->
            val hint = item as org.json.JSONObject
            HintRow(hint.getString("address"), hint.getString("title"), hint.optBoolean("search"))
        }
        if (hintRows.isEmpty()) {
            hints.dismiss()
            return
        }
        hints.setAdapter(HintAdapter())
        hints.setBackgroundDrawable(GradientDrawable().apply {
            setColor(palette.shelf)
            setStroke(dp(1f), palette.rule)
            cornerRadius = dp(8f).toFloat()
        })
        hints.width = bar.width - 2 * dropMargin
        hints.horizontalOffset = dropMargin
        hints.height = hintsHeight()
        hints.show()
    }

    /**
     * Высота списка подсказок — по строкам (пустой хвост закрывал страницу
     * и ничего не предлагал), но не ниже клавиатуры. Не влезший список
     * система не режет, а поднимает — на строку адреса, и напечатанного
     * не видно, пока клавиатура открыта (мейнтейнер, 3 ноября 2026).
     * Поместилось не всё — список листается.
     */
    private fun hintsHeight(): Int {
        val wanted = hintRows.sumOf { dp(if (it.title.isNotEmpty() && !it.search) 60f else 40f) } + dp(8f)
        // Низ корня — верх клавиатуры: `fitInsets` отступает от неё снизу.
        val rootAt = IntArray(2).also { root.getLocationInWindow(it) }
        val barAt = IntArray(2).also { bar.getLocationInWindow(it) }
        val room = rootAt[1] + root.height - root.paddingBottom - (barAt[1] + bar.height) - dp(8f)
        return minOf(wanted, room).coerceAtLeast(dp(40f))
    }

    /** Клавиатура встала, сменила высоту или ушла — список под неё. */
    private fun refitHints() {
        if (!::hints.isInitialized || !hints.isShowing || hintRows.isEmpty()) return
        val height = hintsHeight()
        if (height != hints.height) {
            hints.height = height
            hints.show()
        }
    }

    private inner class HintAdapter : BaseAdapter() {
        override fun getCount() = hintRows.size
        override fun getItem(position: Int) = hintRows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convert: View?, parent: ViewGroup): View {
            val row = hintRows[position]
            return LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
                if (row.title.isNotEmpty()) addView(label(row.title, fonts, palette.ink, 14f).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                // Адрес выдачи читателю ничего не скажет — у строки поиска его нет.
                if (!row.search) addView(label(row.address, fonts, palette.dim, 12f).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                })
            }
        }
    }

    // ── меню ────────────────────────────────────────────────────────────────

    private fun showMenu() {
        hideKeyboard()
        val tab = currentTab()
        val shown = tab?.shown
        val menu = Menu(this, fonts, palette)
        menu.icon(R.drawable.ic_forward, tr("Forward"), enabled = tab?.canGoForward() == true) { step(backwards = false) }
        val keepable = shown != null && shown.ok && !shown.internal
        val kept = keepable && Core.kept(tab!!.current() ?: "")
        menu.icon(if (kept) R.drawable.ic_star else R.drawable.ic_star_border, tr("Keep this page"), enabled = keepable) { keepPage() }
        menu.icon(R.drawable.ic_save, tr("Save the article"), enabled = shown != null && shown.ok) { askWhereToSave() }
        menu.icon(R.drawable.ic_search, tr("Find on page"), enabled = tab?.view?.page != null) { openFind() }
        menu.item(tr("New tab")) { newTab(null) }
        menu.zoom({ zoomLabel() }) { step -> zoom(step) }
        menu.item(tr("Open in your browser")) {
            val target = tab?.shown?.external?.ifEmpty { null }
            if (target == null) notice(tr("Nothing to open outside")) else openOutside(target)
        }
        // Тот же адрес, что и в карточке под строкой (#29): внешний.
        menu.item(tr("Share")) {
            val target = tab?.shown?.external?.ifEmpty { null }
            if (target == null || shown?.internal == true) notice(tr("Nothing to share"))
            else shareAddress(target, tab?.title ?: "")
        }
        menu.item(tr("Reload")) { reload() }
        // Отчёт — новой вкладкой: его читают рядом со страницей, а не вместо неё.
        menu.item(tr("Check this page")) {
            val target = tab?.shown?.check
            if (target == null) notice(tr("Only a web page can be checked")) else newTab(target)
        }
        menu.item(tr("History")) { newTab("brevier:history") }
        menu.item(tr("Bookmarks")) { newTab("brevier:bookmarks") }
        menu.item(if (speech.speaking) tr("Stop reading") else tr("Read aloud")) { readPage() }
        menu.item(if (tts) tr("TTS ON") else tr("TTS OFF")) { toggleTts() }
        menu.item(tr("Your notes")) { newTab("brevier:notes") }
        menu.item(tr("Save to WebDAV")) { saveToWebDav() }
        menu.item(tr("Save to local folder")) { saveToLocalFolder() }
        // Заметки — наружу (#42): эти и все.
        menu.item(tr("Share this page's notes")) { shareNotes(all = false) }
        menu.item(tr("Share all notes")) { shareNotes(all = true) }
        // Архива списком нет: он — история и закладки с текстом (13 октября 2026).
        menu.item(tr("Search what you've read")) { searchArchive() }
        menu.item(tr("Settings")) { showSettings() }
        menu.show(more)
    }

    private fun showSettings() {
        showBar()
        val prefs = getPreferences(MODE_PRIVATE)
        settings.show(
            palette, theme, images, archive, isBrowser(), reader, slideBar, notesShown, fullScreen, turning, ownAgent, agent,
            prefs.getString("webdav_url", "") ?: "", prefs.getString("webdav_user", "") ?: "",
            prefs.getString("webdav_password", "") ?: "", localFolderName(),
        )
    }

    /**
     * Язык интерфейса: код или пусто — как в системе. С Android 13 выбор
     * хранит система (тот же «язык приложения», что в её настройках), и она
     * сама присылает `onConfigurationChanged`; раньше — `settings.tsv`
     * и пересоздание здесь.
     */
    private fun changeLanguage(code: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getSystemService(android.app.LocaleManager::class.java).applicationLocales =
                if (code.isEmpty()) android.os.LocaleList.getEmptyLocaleList() else android.os.LocaleList.forLanguageTags(code)
            showSettings()
            return
        }
        Core.saveLanguage(code)
        val before = Words.language
        Words.load(Core.catalog(App.languages(android.os.LocaleList.getDefault().toLanguageTags())))
        if (Words.language == before) {
            showSettings()
            return
        }
        reopenSettings = true
        recreate()
    }

    /** Шапке — уезжать или стоять (#45). */
    private fun changeSlideBar(on: Boolean) {
        slideBar = on
        saveSettings()
        if (!on) showBar()
    }

    /** Новый набор: на диск, открытой вкладке — сразу; фоновые набираются при показе. */
    private fun changeType(chosen: ReaderType) {
        if (chosen == reader) return
        reader = chosen
        Core.saveType(chosen)
        showSettings()
        currentTab()?.let { redraw(it) }
    }

    /**
     * Brevier ли браузер по умолчанию. С Android 10 это роль, у которой
     * есть держатель; раньше — то, кого система выберет для веб-ссылки.
     */
    private fun isBrowser(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            getSystemService(android.app.role.RoleManager::class.java)
                ?.isRoleHeld(android.app.role.RoleManager.ROLE_BROWSER) == true
        } else {
            val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).addCategory(Intent.CATEGORY_BROWSABLE)
            packageManager.resolveActivity(web, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName == packageName
        }

    /**
     * Попросить систему сделать Brevier браузером. Решает читатель, в диалоге
     * системы; если диалога нет (Android до 10, оболочка производителя, два
     * отказа подряд) — открываем экран приложений по умолчанию.
     */
    private fun askToBeBrowser() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roles = getSystemService(android.app.role.RoleManager::class.java)
            if (roles != null && roles.isRoleAvailable(android.app.role.RoleManager.ROLE_BROWSER) &&
                !roles.isRoleHeld(android.app.role.RoleManager.ROLE_BROWSER)
            ) {
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(roles.createRequestRoleIntent(android.app.role.RoleManager.ROLE_BROWSER), ROLE)
                    return
                } catch (failure: ActivityNotFoundException) {
                    // Дальше — экран настроек.
                }
            }
        }
        try {
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        } catch (failure: ActivityNotFoundException) {
            notice(tr("Choose the browser in the system settings, under default apps"))
        }
    }

    /** Закладку ставят руками — звёздочкой, про ту страницу, что на экране. */
    private fun keepPage() {
        val tab = currentTab() ?: return
        val address = tab.current() ?: return
        val kept = Core.bookmark(address, tab.title)
        notice(if (kept) tr("Kept in bookmarks") else tr("Removed from bookmarks"))
    }

    private fun changeSettings(dark: Boolean, images: Boolean) {
        val themeChanged = dark != this.dark
        val imagesOn = images && !this.images
        this.dark = dark
        this.images = images
        saveSettings()
        if (themeChanged) retheme()
        if (imagesOn) currentTab()?.view?.loadAll()
    }

    /** Контраст выбран руками (#44): с этой минуты система его не меняет. */
    private fun changeContrast(high: Boolean) {
        val was = theme
        contrast = high
        saveSettings()
        if (theme != was) retheme()
    }

    /** Все настройки разом — на диск, в `settings.tsv`. */
    private fun saveSettings() =
        Core.saveSettings(dark, images, archive, contrast, slideBar, notesShown, paper, darkPaper, fullScreen, turning, ownAgent, agent)

    /** Листание (#55): включили касание — зоны покажутся над статьёй. */
    private fun changeTurning(chosen: Turning) {
        if (chosen.taps && (!turning.taps || chosen.leftHand != turning.leftHand)) zonesPending = true
        if (!chosen.taps) zonesPending = false
        // Панель настроек собрана раньше, чем зоны показали, — пометку не теряем.
        turning = chosen.copy(zonesSeen = chosen.zonesSeen || turning.zonesSeen)
        saveSettings()
    }

    override fun turning(): Turning = if (assisted) Turning() else turning

    override fun ttsOn(): Boolean = tts

    /** Двойное касание при TTS: предложение под пальцем — голосом, подсвеченным. */
    override fun readAt(offset: Int) {
        val tab = currentTab() ?: return
        val page = tab.shown?.page ?: return
        val range = Speech.sentenceRange(page.text, offset)
        val sentence = ArticleView.plain(page.text.substring(range.first, range.last + 1))
        if (sentence.isBlank()) {
            notice(tr("No text to read"))
            return
        }
        val view = tab.view
        view?.speechMark(range.first, range.last + 1)
        speech.speak(sentence, Words.language) { view?.clearSpeechMark() }
    }

    /**
     * «Leer en voz alta»: весь текст страницы по абзацам, таблицы на своих
     * местах; звучащий абзац подсвечен и подведён на экран. Ещё раз — стоп.
     */
    private fun readPage() {
        if (speech.speaking) {
            speech.stop()
            return
        }
        val tab = currentTab() ?: return
        val page = tab.shown?.page
        if (page == null || page.text.isBlank()) {
            notice(tr("No text to read"))
            return
        }
        // Куски — абзацы с их границами в тексте; таблица — кусок без
        // границ: её текст живёт в ячейках, подсвечивать нечего.
        val parts = mutableListOf<Pair<String, IntRange?>>()
        var at = 0
        for (paragraph in page.text.split('\n')) {
            val clean = ArticleView.plain(paragraph)
            if (clean.isNotBlank()) parts += clean to (at until at + paragraph.length)
            at += paragraph.length + 1
        }
        for (table in page.blocks.filterIsInstance<Block.Table>()) {
            val rows = table.rows.joinToString("\n") { row -> row.cells.joinToString(". ") { it.text } }
            val place = parts.indexOfFirst { (_, range) -> range != null && range.first > table.at }
            val part = ArticleView.plain(rows) to null
            if (place < 0) parts += part else parts.add(place, part)
        }
        val view = tab.view
        speech.speakParts(parts.map { it.first }, Words.language, { index ->
            val range = parts.getOrNull(index)?.second
            if (range != null) view?.speechMark(range.first, range.last + 1, scroll = true)
            else view?.clearSpeechMark()
        }) { view?.clearSpeechMark() }
    }

    /** TTS ON/OFF: значение хранится на телефоне и переживает перезапуск. */
    private fun toggleTts() {
        tts = !tts
        getPreferences(MODE_PRIVATE).edit().putBoolean("tts", tts).apply()
        if (!tts) speech.stop()
        notice(if (tts) tr("TTS ON") else tr("TTS OFF"))
    }

    /**
     * Листнули за конец страницы (#55). Дальше листание само не уходит:
     * следующую страницу (#35) предлагает строка внизу, нажать — перейти.
     */
    override fun pageEnd() {
        val next = currentTab()?.shown?.next
        if (next == null) {
            notice(tr("The end of the page"))
            return
        }
        val said = fillIn(tr("Next page: {title}"), "title" to next.title.ifEmpty { next.address })
        notice.contentDescription = null
        notice.text = android.text.SpannableString(said).apply {
            setSpan(android.text.style.UnderlineSpan(), 0, said.length, 0)
        }
        notice.visibility = View.VISIBLE
        notice.setOnClickListener {
            notice.visibility = View.GONE
            notice.setOnClickListener(null)
            go(next.address)
        }
        main.removeCallbacksAndMessages(NOTICE)
        main.postAtTime({
            if (notice.text.toString() == said) {
                notice.visibility = View.GONE
                notice.setOnClickListener(null)
            }
        }, NOTICE, android.os.SystemClock.uptimeMillis() + 8000)
    }

    /**
     * Зоны касания (#55, #66) — поверх статьи на полторы секунды, когда касание
     * только что включили или зоны поменялись с обновлением: где «назад», где
     * «вперёд», где шапка. Полосы у краёв пустые — там касание не листает.
     * Раскладка — та же `tapZones`, что у касания, на месте статьи.
     */
    private fun showZones() {
        val view = currentTab()?.view ?: return
        val leftHand = turning.leftHand
        // Середина зовёт шапку, только если ей есть куда уезжать; иначе — пусто.
        val middle = !barPinned() || (fullScreen && !assisted)
        val fill = (palette.chosen and 0xffffff) or 0xb0000000.toInt()
        val faint = (palette.chosen and 0xffffff) or 0x60000000
        val edge = dp(ArticleView.EDGE_DP).toFloat()
        val seam = dp(1f).toFloat()
        val shade = android.graphics.Paint()
        val label = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            typeface = fonts.medium
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 18f, resources.displayMetrics)
            color = palette.ink
            textAlign = android.graphics.Paint.Align.CENTER
        }
        val zones = object : View(this) {
            override fun onDraw(canvas: android.graphics.Canvas) {
                val at = IntArray(2)
                val own = IntArray(2)
                view.getLocationInWindow(at)
                getLocationInWindow(own)
                canvas.translate((at[0] - own[0]).toFloat(), (at[1] - own[1]).toFloat())
                var forwardSaid = false
                for ((zone, rect) in tapZones(view.width.toFloat(), view.height.toFloat(), edge, leftHand)) {
                    if (zone == TapZone.MIDDLE && !middle) continue
                    shade.color = if (zone == TapZone.MIDDLE) faint else fill
                    canvas.drawRect(rect.left + seam, rect.top + seam, rect.right - seam, rect.bottom - seam, shade)
                    // «Forward» — один раз, на высокой полосе у края.
                    val word = when (zone) {
                        TapZone.BACK -> tr("Back")
                        TapZone.MIDDLE -> tr("Menu")
                        TapZone.FORWARD -> if (forwardSaid) null else tr("Forward").also { forwardSaid = true }
                    } ?: continue
                    canvas.drawText(word, rect.centerX(), rect.centerY() - (label.descent() + label.ascent()) / 2, label)
                }
            }
        }.apply {
            isClickable = false
            alpha = 0f
        }
        root.addView(zones, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        zones.animate().alpha(1f).setDuration(150).withEndAction {
            zones.animate().alpha(0f).setStartDelay(1500).setDuration(300).withEndAction { root.removeView(zones) }
        }
        if (!turning.zonesSeen) {
            turning = turning.copy(zonesSeen = true)
            saveSettings()
        }
    }

    /**
     * Касание середины (#66): шапку — показать или спрятать, в полном экране —
     * вместе с панелями системы. Шапка закреплена и экран не полный — нечего.
     */
    override fun middle() {
        val slides = !barPinned()
        val bars = fullScreen && !assisted
        if (!slides && !bars) return
        if (called || (slides && hidden <= 0f && !bars)) {
            called = false
            if (slides) moveBar(bar.height.toFloat())
        } else {
            called = true
            if (slides) moveBar(0f)
        }
        fitSystemBars()
    }

    /** Листают (#55): поднятое касанием середины уходит сразу, до расчёта шага. */
    override fun aboutToTurn() {
        if (!called) return
        called = false
        if (!barPinned()) {
            barMotion?.cancel()
            barMotion = null
            placeBar(bar.height.toFloat())
        }
        fitSystemBars()
    }

    /** Полный экран (#60): включили — панели уходят, как только читатель вернётся к статье. */
    private fun changeFullScreen(on: Boolean) {
        fullScreen = on
        saveSettings()
        fitSystemBars()
    }

    /** Бумага текущей темы (#53): у светлой и тёмной — каждая своя. */
    private fun changePaper(name: String) {
        val was = theme
        if (dark) darkPaper = name else paper = name
        saveSettings()
        if (theme != was) retheme()
    }

    /**
     * Свои цвета (#67) — файлом: на телефоне его не положить к файлам
     * приложения руками, поэтому читатель выбирает его, а ядро кладёт на место.
     */
    private fun askForColors() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            // `.tsv` и `.txt` разные программы зовут по-разному — берём любой текст
            // и всё, что не назвало себя: проверит ядро.
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/*", "application/octet-stream"))
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, COLORS)
        } catch (failure: ActivityNotFoundException) {
            notice(tr("There is no way to choose a file here"))
        }
    }

    private fun takeColors(uri: Uri) {
        App.work.execute {
            val text = try {
                contentResolver.openInputStream(uri)?.use { input ->
                    // Файл цветов — пара сотен байт; больше — не он.
                    // `readNBytes` — только с Android 13.
                    val out = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(8192)
                    while (out.size() <= MAX_COLORS) {
                        val read = input.read(chunk)
                        if (read < 0) break
                        out.write(chunk, 0, read)
                    }
                    if (out.size() > MAX_COLORS) null else out.toString("UTF-8")
                }
            } catch (failure: Exception) {
                null
            }
            main.post {
                if (text == null) {
                    notice(tr("That file could not be read as colours"))
                    return@post
                }
                val said = Core.saveColors(text)
                coloursChanged(said, chosen = true)
            }
        }
    }

    private fun forgetColors() {
        coloursChanged(Core.forgetColors(), chosen = false)
    }

    /** Свои цвета пришли или ушли: тона бумаги заново, взятые — сразу на бумагу. */
    private fun coloursChanged(said: org.json.JSONObject, chosen: Boolean) {
        type.papersChanged()
        val own = said.optJSONObject("own")
        when {
            own == null -> notice(tr("Your colours are gone; the paper is Brevier's again"))
            chosen -> {
                val notes = own.optJSONArray("notes")
                val count = notes?.length() ?: 0
                notice(if (count == 0) tr("Your colours are in; choose them under Paper") else trn("Your colours are in, with {n} remark in the settings", "Your colours are in, with {n} remarks in the settings", count))
            }
        }
        retheme()
    }

    /** Тема сменилась: перекрасить окно, открытые настройки и статью — с картинками на новой бумаге. */
    private fun retheme() {
        applyTheme()
        if (settings.visibility == View.VISIBLE) showSettings()
        currentTab()?.let { redraw(it) }
    }

    /**
     * Высокий ли контраст просит система. С Android 14 это уровень контраста
     * (`UiModeManager.getContrast`: 0 — обычный, 0.5 — средний, 1 — высокий);
     * раньше системного уровня нет, а «текст высокой контрастности» —
     * закрытый вызов, и его не спросить.
     */
    private fun systemContrast(): Boolean =
        Build.VERSION.SDK_INT >= 34 &&
            (getSystemService(android.app.UiModeManager::class.java)?.contrast ?: 0f) > 0f

    /** Забыть всё прочитанное — с вопросом, потому что назад это не отыграть. */
    private fun forgetEverything() {
        AlertDialog.Builder(this)
            .setTitle(tr("Forget everything you have read?"))
            .setMessage(tr("The list of pages goes away, the address bar stops suggesting them, and the copies of what you read are deleted. Bookmarks and notes, with their copies, and open tabs stay."))
            .setNegativeButton(tr("Cancel"), null)
            .setPositiveButton(tr("Forget")) { _, _ ->
                Core.forget()
                // Недавнее на начальной странице — тот же журнал: забытое не должно остаться на экране.
                currentTab()?.takeIf { it.current() == null && !it.loading && !it.pending }?.let { render(it) }
                notice(tr("The list of pages you have read is empty now"))
            }
            .show()
    }

    // ── шапка уходит с дороги (#45) ─────────────────────────────────────────
    //
    // Правила те же, что у Firefox на Android (android-components,
    // `EngineViewScrollingGesturesBehavior`): шапка идёт за пальцем на столько
    // же, на сколько ушёл текст, отпустили — доезжает к ближнему краю за 150 мс;
    // бросок после отпускания и прыжки её не двигают; при щипке встаёт сразу;
    // с TalkBack и Switch Access стоит на месте. Своё сверх того: наверху
    // страницы и в её конце она на месте, на коротких и своих страницах
    // не уезжает вовсе.

    /**
     * Где шапке стоять на месте: всё, что не чтение длинной статьи. В полном
     * экране (#60) она уезжает и без своей настройки: место для чтения —
     * ровно то, о чём просили, включив его.
     */
    private fun barPinned(): Boolean {
        if ((!slideBar && !fullScreen) || selecting || assisted) return true
        if (address.hasFocus() || findBar.visibility == View.VISIBLE) return true
        if (shelf.open || tabList.visibility == View.VISIBLE || settings.visibility == View.VISIBLE) return true
        val tab = currentTab() ?: return true
        val shown = tab.shown ?: return true
        if (tab.loading || shown.address.startsWith("brevier:")) return true
        val view = tab.view ?: return true
        val content = view.getChildAt(0)?.height ?: 0
        return content < 2 * view.height
    }

    /**
     * Читают ли страницу дикторы и переключатели: им шапка нужна на месте —
     * TalkBack ходит по экрану касанием, Switch Access — по рамкам, и уехавшей
     * кнопки они не найдут. Как у Firefox (`shouldUseFixedTopToolbar`), только
     * проверка жестов — по биту, а не сравнением с единицей.
     */
    private fun assistance(): Boolean {
        val manager = getSystemService(android.view.accessibility.AccessibilityManager::class.java) ?: return false
        if (manager.isTouchExplorationEnabled) return true
        return manager.getEnabledAccessibilityServiceList(android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { it.capabilities and android.accessibilityservice.AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES != 0 }
    }

    override fun dragged(dy: Int) {
        // Палец повёл страницу — поднятые касанием середины панели уходят (#66);
        // шапка дальше идёт за пальцем, как всегда.
        if (called) {
            called = false
            fitSystemBars()
        }
        if (barPinned()) {
            if (hidden > 0f) showBar()
            return
        }
        val view = currentTab()?.view ?: return
        if (atEnd(view)) return revealBar()
        barMotion?.cancel()
        placeBar(hidden + dy)
    }

    /** Конец страницы: дальше листать некуда, и шапка нужна — пальцем ли дошли или броском. */
    private fun atEnd(view: ArticleView) = !view.canScrollVertically(1)

    private fun revealBar() {
        if (hidden <= 0f || (barMotion?.isRunning == true && barTarget == 0f)) return
        moveBar(0f)
    }

    override fun released(pinch: Boolean) {
        val height = bar.height.toFloat()
        if (hidden <= 0f || hidden >= height) return
        val to = if (hidden > height / 2f) height else 0f
        if (pinch) placeBar(to) else moveBar(to)
    }

    override fun selecting(on: Boolean) {
        selecting = on
        if (on) showBar()
    }

    /**
     * Поставить шапку: уехала на `to` пикселей, но не дальше, чем прокручена
     * страница, — наверху статьи её начало под шапкой не прячется.
     */
    private fun placeBar(to: Float) {
        val view = currentTab()?.view
        val most = minOf(bar.height.toFloat(), (view?.scrollY ?: 0).toFloat())
        hidden = to.coerceIn(0f, maxOf(0f, most))
        bar.translationY = -hidden
        view?.covered = bar.height - hidden.toInt()
    }

    /** Довести шапку до места коротким движением — после отпускания пальца. */
    private fun moveBar(to: Float) {
        barMotion?.cancel()
        barTarget = to
        if (to == hidden) return
        barMotion = android.animation.ValueAnimator.ofFloat(hidden, to).apply {
            duration = BAR_SETTLE_MS
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { placeBar(it.animatedValue as Float) }
            start()
        }
    }

    /** Шапку — на место сразу: новая страница, поиск, адрес, полка. */
    private fun showBar() {
        barMotion?.cancel()
        barMotion = null
        placeBar(0f)
    }

    // ── полный экран (#60) ──────────────────────────────────────────────────
    //
    // Панели системы прячутся, пока читают статью; свайп от края показывает
    // их на миг поверх текста (`BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE`),
    // и страница под ними не сдвигается. Возвращаются они, пока поверх статьи
    // что-то своё: адрес с клавиатурой, поиск, настройки, вкладки, полка, —
    // и с TalkBack и Switch Access, как шапка (#45). Диалогам — сами: у диалога
    // своё окно, и панели при нём показывает система. Текст от выреза камеры отодвигает
    // `fitInsets`: отступ — от выреза, а не от панелей, которых нет.

    /** Читают ли статью: ничего своего поверх неё нет. */
    private fun readingOnly(): Boolean =
        !address.hasFocus() && findBar.visibility != View.VISIBLE &&
            settings.visibility != View.VISIBLE && tabList.visibility != View.VISIBLE && !shelf.open

    /** Последнее, о чём попросили систему: прятать панели или нет. */
    private var barsAway = false

    private fun fitSystemBars() {
        if (!::findBar.isInitialized) return
        // Фокус окна здесь не спрашиваем: у диалога своё окно, и пока он
        // в фокусе, панели показывает сама система. А подсказка системы
        // «Viewing full screen» тоже окно — с проверкой фокуса панели
        // прятались и показывались по кругу, раз в полторы секунды.
        // Поверх статьи открылось своё — поднятое касанием середины (#66) забыто.
        if (called && !readingOnly()) called = false
        val away = fullScreen && !assisted && readingOnly() && !called
        if (away == barsAway) return
        barsAway = away
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val controller = window.insetsController ?: return
            if (away) {
                controller.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsets.Type.systemBars())
            } else {
                controller.show(WindowInsets.Type.systemBars())
            }
        } else {
            legacySystemBars()
        }
    }

    /** До Android 11 панели и их вид — одним набором флагов. */
    @Suppress("DEPRECATION")
    private fun legacySystemBars() {
        var flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        if (!dark) flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        if (barsAway) {
            flags = flags or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        }
        window.decorView.systemUiVisibility = flags
    }

    /** Шапка сменила рост (поворот, кегль системы): статья оставляет под неё поле заново. */
    private fun fitUnderBar() {
        currentTab()?.view?.reserve(bar.height)
        placeBar(hidden)
    }

    // ── поиск ───────────────────────────────────────────────────────────────

    private fun openFind() {
        showBar()
        findBar.visibility = View.VISIBLE
        needle.requestFocus()
        showKeyboard(needle)
        if (needle.text.isNotEmpty()) find(needle.text.toString(), restart = true)
    }

    private fun closeFind() {
        if (!::needle.isInitialized || findBar.visibility != View.VISIBLE) return
        // Фокус — статье, до того как поле поиска спрячется: иначе Android
        // отдаёт его адресной строке, и та, занятая, перестаёт показывать
        // адрес — после смены вкладки в ней оставался прежний.
        currentTab()?.view?.requestFocus()
        findBar.visibility = View.GONE
        hits = emptyList()
        currentTab()?.view?.highlight(hits, -1)
        hideKeyboard()
    }

    /** Найти всё и встать на ближайшее совпадение от того места, что видно. */
    private fun find(text: String, restart: Boolean) {
        val view = currentTab()?.view ?: return
        val page = view.page ?: return
        hits = if (text.isEmpty()) emptyList() else hitsOf(page, text)
        val total = hits.size
        if (restart) {
            val top = view.place()
            hit = (0 until total).firstOrNull { hits[it].at >= top } ?: 0
        } else {
            hit = hit.coerceIn(0, maxOf(0, total - 1))
        }
        showHit()
    }

    /**
     * Совпадения по порядку документа: в тексте, в ячейках таблиц (#10) —
     * ячейки там, где знак их таблицы, — и в нарисованных формулах (#16):
     * формула находится по тому, что на ней видно (`Block.Image.find`),
     * и совпадение — её знак целиком. Ищет ядро, по тексту каждой ячейки
     * и формулы так же, как по тексту страницы; сортировка устойчивая,
     * и порядок внутри таблицы — порядок чтения.
     */
    private fun hitsOf(page: Page, text: String): List<Hit> {
        val found = mutableListOf<Hit>()
        val flat = Core.search(page.text, text)
        for (index in 0 until flat.size / 2) found += Hit.Text(flat[index * 2], flat[index * 2 + 1])
        for (block in page.blocks) {
            if (block is Block.Image && block.find.isNotEmpty() && Core.search(block.find, text).isNotEmpty()) {
                found += Hit.Text(block.at, block.at + 1)
            }
            if (block !is Block.Table) continue
            var number = 0
            for (row in block.rows) for (cell in row.cells) {
                val pairs = Core.search(cell.text, text)
                for (index in 0 until pairs.size / 2) found += Hit.Cell(block, number, pairs[index * 2], pairs[index * 2 + 1])
                number += 1
            }
        }
        return found.sortedBy { it.at }
    }

    private fun stepHit(forward: Boolean) {
        val total = hits.size
        if (total == 0) return
        hit = if (forward) (hit + 1) % total else (hit + total - 1) % total
        showHit()
    }

    private fun showHit() {
        val view = currentTab()?.view ?: return
        val total = hits.size
        tally.text = when {
            total == 0 && needle.text.isNotEmpty() -> tr("no matches")
            total == 0 -> ""
            else -> "${hit + 1} of $total"
        }
        view.highlight(hits, if (total == 0) -1 else hit)
    }

    // ── сохранение ──────────────────────────────────────────────────────────

    /**
     * Спросить, куда класть статью. Имя предлагает ядро: есть картинки —
     * архив, нет — просто текст. Читатель волен переименовать, и расширение
     * из диалога старше нашего.
     */
    /**
     * Страница файлом markdown во временном месте: имя предлагает ядро,
     * расширение всегда `.md` — картинки в архив здесь не нужны.
     * `null` — сохранять нечего или ядро отказало.
     */
    private fun pageMarkdown(): Pair<File, String>? {
        val address = currentTab()?.shown?.address ?: return null
        val suggested = Core.saveName(address) ?: return null
        val name = suggested.removeSuffix(".zip").removeSuffix(".md") + ".md"
        val temp = File(cacheDir, name)
        val result = Core.save(address, temp.path)
        if (!result.optBoolean("ok")) {
            temp.delete()
            return null
        }
        return temp to name
    }

    /** «Guardar WebDAV»: страница markdown — в папку сервера из настроек. */
    private fun saveToWebDav() {
        val prefs = getPreferences(MODE_PRIVATE)
        val url = prefs.getString("webdav_url", "")?.trim() ?: ""
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            notice(tr("Set the WebDAV folder URL in Settings first"))
            showSettings()
            return
        }
        val user = prefs.getString("webdav_user", "") ?: ""
        val password = prefs.getString("webdav_password", "") ?: ""
        notice(tr("Saving…"))
        App.work.execute {
            val made = pageMarkdown()
            val said = if (made == null) {
                tr("Nothing to save yet")
            } else try {
                val (temp, name) = made
                val code = WebDav.put(url, user, password, name, temp)
                temp.delete()
                if (code in 200..299) fillIn(tr("Saved to WebDAV as {name}"), "name" to name)
                else fillIn(tr("Not saved to WebDAV: the server answered {code}"), "code" to code.toString())
            } catch (failure: Throwable) {
                made.first.delete()
                tr("Not saved to WebDAV: the server did not answer")
            }
            main.post { notice(said) }
        }
    }

    /** Выбрать папку на телефоне (SAF): право на запись переживает перезапуск. */
    private fun chooseLocalFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
            )
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, LOCAL_FOLDER)
        } catch (failure: ActivityNotFoundException) {
            notice(tr("Not saved: there is no place to save files"))
        }
    }

    /** Имя выбранной локальной папки для настроек; пусто — не выбрана. */
    private fun localFolderName(): String {
        val uri = getPreferences(MODE_PRIVATE).getString("local_folder", null)?.let { Uri.parse(it) } ?: return ""
        return try {
            val doc = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
            displayName(doc) ?: uri.lastPathSegment ?: ""
        } catch (failure: Throwable) {
            ""
        }
    }

    /** Страница markdown — в выбранную папку телефона. */
    private fun saveToLocalFolder() {
        val stored = getPreferences(MODE_PRIVATE).getString("local_folder", null)
        if (stored == null) {
            notice(tr("Choose a local folder in Settings first"))
            showSettings()
            return
        }
        val tree = Uri.parse(stored)
        notice(tr("Saving…"))
        App.work.execute {
            val made = pageMarkdown()
            val said = if (made == null) {
                tr("Nothing to save yet")
            } else try {
                val (temp, name) = made
                val parent = DocumentsContract.buildDocumentUriUsingTree(
                    tree, DocumentsContract.getTreeDocumentId(tree),
                )
                val target = DocumentsContract.createDocument(contentResolver, parent, "text/markdown", name)
                    ?: throw IllegalStateException("no document")
                contentResolver.openOutputStream(target)?.use { out ->
                    temp.inputStream().use { it.copyTo(out) }
                } ?: throw IllegalStateException("no stream")
                temp.delete()
                fillIn(tr("Saved as {name}"), "name" to name)
            } catch (failure: Throwable) {
                made.first.delete()
                tr("Not saved: the write was interrupted")
            }
            main.post { notice(said) }
        }
    }

    private fun askWhereToSave() {
        val address = currentTab()?.shown?.address ?: run {
            notice(tr("Nothing to save yet"))
            return
        }
        val name = Core.saveName(address) ?: run {
            notice(tr("Nothing to save yet"))
            return
        }
        pendingSave = address
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (name.endsWith(".zip")) "application/zip" else "text/markdown"
            putExtra(Intent.EXTRA_TITLE, name)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, SAVE)
        } catch (failure: ActivityNotFoundException) {
            notice(tr("Not saved: there is no place to save files"))
        }
    }

    private var pendingSave: String? = null

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == ROLE) {
            if (settings.visibility == View.VISIBLE) showSettings()
            if (isBrowser()) notice(tr("Links from other apps now open in Brevier"))
            return
        }
        if (requestCode == NOTE_PICTURE) {
            val id = pendingNotePicture ?: return
            pendingNotePicture = null
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) attachNotePicture(id, uri)
            return
        }
        if (requestCode == COLORS) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) takeColors(uri)
            return
        }
        if (requestCode == PICTURE) {
            val file = pendingPicture ?: return
            pendingPicture = null
            val uri = data?.data
            if (resultCode != RESULT_OK || uri == null) file.delete() else putPicture(uri, file)
            return
        }
        if (requestCode == LOCAL_FOLDER) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                } catch (failure: SecurityException) {
                    // Право не дали надолго: папка всё равно запомнится,
                    // запись честно откажет, когда право кончится.
                }
                getPreferences(MODE_PRIVATE).edit().putString("local_folder", uri.toString()).apply()
                notice(fillIn(tr("Chosen folder: {name}"), "name" to localFolderName()))
                if (settings.visibility == View.VISIBLE) showSettings()
            }
            return
        }
        if (requestCode != SAVE) return
        val uri = data?.data
        val address = pendingSave
        pendingSave = null
        if (resultCode != RESULT_OK || uri == null || address == null) return
        saveTo(uri, address)
    }

    /** Записать статью: ядро пишет во временный файл, сюда же копируем в выбранное место. */
    private fun saveTo(uri: Uri, address: String) {
        notice(tr("Saving…"))
        val name = displayName(uri) ?: "article.md"
        App.work.execute {
            val temp = File(cacheDir, name)
            val said = try {
                val result = Core.save(address, temp.path)
                if (!result.optBoolean("ok")) {
                    fillIn(tr("Not saved: {why}"), "why" to result.optString("headline"))
                } else {
                    contentResolver.openOutputStream(uri)?.use { out -> temp.inputStream().use { it.copyTo(out) } }
                    val images = result.optInt("images")
                    val missed = result.optInt("missed")
                    buildString {
                        append(fillIn(tr("Saved as {name}"), "name" to name))
                        if (images > 0) append(" · ").append(trn("{n} image", "{n} images", images))
                        if (missed > 0) append(" · ").append(trn("{n} image could not be fetched", "{n} images could not be fetched", missed))
                    }
                }
            } catch (failure: Throwable) {
                tr("Not saved: the write was interrupted")
            } finally {
                temp.delete()
            }
            main.post { notice(said) }
        }
    }

    private fun displayName(uri: Uri): String? =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

    // ── сессия ──────────────────────────────────────────────────────────────

    /** Запомнить открытое: вкладки, их путь и место в тексте. */
    private fun rememberSession() {
        val tabs = tabs.map { tab ->
            Core.Opened(
                current = tab == currentTab(),
                at = maxOf(0, tab.at),
                // Место, которое ещё не применили, старше того, что показывает
                // виджет: у вкладки, которая пока не грузилась, он ответит «ноль».
                place = tab.resume ?: tab.view?.takeIf { tab.shown != null }?.place() ?: 0,
                addresses = tab.addresses.toList(),
            )
        }
        App.session.execute { Core.remember(tabs) }
    }

    /**
     * Открыть заново то, что было открыто. Грузим ровно одну вкладку — ту,
     * что была впереди; остальные ждут, пока на них переключатся.
     */
    private fun restoreSession(): Boolean {
        val session = App.session.submit<org.json.JSONArray> { Core.session() }.get()
        var front = -1
        for (index in 0 until session.length()) {
            val item = session.getJSONObject(index)
            val path = item.getJSONArray("addresses").map { it as String }
            if (path.isEmpty()) continue
            val tab = Tab(nextId++)
            tab.restore(path, item.getInt("at"))
            tab.resume = item.getInt("place").takeIf { it > 0 }
            tab.pending = true
            tab.title = tab.current()?.let { Core.titleOf(it) ?: it } ?: tr("New tab")
            tabs += tab
            if (item.getBoolean("current")) front = tabs.size - 1
        }
        if (tabs.isEmpty()) return false
        switchTo(if (front >= 0) front else 0)
        return true
    }

    // ── мелочи ──────────────────────────────────────────────────────────────

    /** Строка состояния внизу: сама и убирается. */
    private fun notice(said: String) {
        // Обычная строка не нажимается: предложение «Continue» (#19)
        // и «Undo» (#52) ушли.
        notice.setOnClickListener(null)
        notice.contentDescription = null
        notice.text = said
        notice.visibility = View.VISIBLE
        main.removeCallbacksAndMessages(NOTICE)
        main.postAtTime({ if (notice.text == said) notice.visibility = View.GONE }, NOTICE, android.os.SystemClock.uptimeMillis() + 8000)
    }

    private fun showKeyboard(view: View) {
        view.post {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideKeyboard() {
        val focus = currentFocus ?: root
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(focus.windowToken, 0)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = onBack()

    /** «Назад»: сперва закрыть то, что поверх статьи, потом шаг по истории, потом уйти. */
    private fun onBack() {
        when {
            hints.isShowing -> hints.dismiss()
            settings.visibility == View.VISIBLE -> settings.visibility = View.GONE
            tabList.visibility == View.VISIBLE -> tabList.visibility = View.GONE
            shelf.open -> shelf.hide()
            findBar.visibility == View.VISIBLE -> closeFind()
            address.hasFocus() -> {
                currentTab()?.view?.requestFocus()
                address.clearFocus()
                hideKeyboard()
                sync()
            }
            currentTab()?.canGoBack() == true -> step(backwards = true)
            // Вкладки и место в них уже в сессии: уходим, не закрываясь.
            // С вкладки, открытой снаружи, это и есть возврат туда, откуда
            // пришла ссылка, — и она закрывается (#52), как в Chrome: прочитал
            // присланное и вернулся — самый частый путь, и вкладки копились
            // именно так. Страница остаётся в истории и в архиве.
            else -> {
                val tab = currentTab()
                if (tab != null && tab.outside && tab.at <= 0) closeTab(current, ask = false)
                moveTaskToBack(true)
            }
        }
    }

    /** Клавиатура — у планшетов и телефонов с чехлом: те же сочетания, что на десктопе. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        lastTouch = android.os.SystemClock.uptimeMillis()
        if (event.action == KeyEvent.ACTION_DOWN && event.isCtrlPressed) {
            val done = when (event.keyCode) {
                KeyEvent.KEYCODE_L -> { address.requestFocus(); address.selectAll(); true }
                KeyEvent.KEYCODE_T -> { newTab(null); true }
                KeyEvent.KEYCODE_W -> { closeTab(current, undoable = true); true }
                KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_PAGE_DOWN -> {
                    val step = if (event.isShiftPressed || event.keyCode == KeyEvent.KEYCODE_PAGE_UP) -1 else 1
                    switchTo((current + step + tabs.size) % tabs.size); true
                }
                KeyEvent.KEYCODE_PAGE_UP -> { switchTo((current - 1 + tabs.size) % tabs.size); true }
                KeyEvent.KEYCODE_F -> { openFind(); true }
                KeyEvent.KEYCODE_S -> { askWhereToSave(); true }
                KeyEvent.KEYCODE_H -> { newTab("brevier:history"); true }
                KeyEvent.KEYCODE_D -> { keepPage(); true }
                KeyEvent.KEYCODE_R -> { reload(); true }
                KeyEvent.KEYCODE_O -> { currentTab()?.shown?.external?.ifEmpty { null }?.let(::openOutside); true }
                KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_NUMPAD_ADD -> { zoom(+1); true }
                KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> { zoom(-1); true }
                KeyEvent.KEYCODE_0 -> { zoom(type.zoomNormal - zoom); true }
                else -> false
            }
            if (done) return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_F5) {
            reload()
            return true
        }
        // Клавиши громкости листают (#55), пока на экране статья и ничего
        // поверх; иначе — громкость, как всегда. Забираем и нажатие,
        // и отпускание, иначе система покажет ползунок громкости.
        val volume = event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || event.keyCode == KeyEvent.KEYCODE_VOLUME_UP
        if (volume && turning().keys && readingOnly()) {
            val view = currentTab()?.view
            if (view?.page != null) {
                // Удержание не листает очередью: страница за нажатие.
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    view.turn(forward = event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
                }
                return true
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.isAltPressed) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { step(backwards = true); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { step(backwards = false); return true }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    companion object {
        private const val SAVE = 1
        private const val ROLE = 2
        private const val PICTURE = 3
        private const val NOTE_PICTURE = 4
        private const val COLORS = 5
        private const val LOCAL_FOLDER = 6
        /** Файл своих цветов больше этого — не файл цветов. */
        private const val MAX_COLORS = 64 * 1024

        /** Самая большая картинка, которую берём в заметку из галереи. */
        const val MAX_PICTURE = 64L * 1024 * 1024
        private val NOTICE = Any()
        /** Сколько закрытую вкладку можно вернуть (#52): как у Chrome — несколько секунд. */
        private const val UNDO_MS = 6_000L
        private const val UNDO_ALL_MS = 10_000L
        /** Докуда растёт «Loading…», прежде чем начать сначала. */
        private const val LOADING_DOTS = 10
        /** Куда по высоте окна ставить заголовок, к которому прыгнули. */
        const val ANCHOR_ALIGN = 0.1f
        /** Доезд шапки к краю после отпускания (#45) — как у Firefox. */
        const val BAR_SETTLE_MS = 150L
        const val LISTING = "A list of links, not an article — pick one to read."
        /**
         * Адрес страницы на экране — для обработчика падений (`App`, #57):
         * он зовётся из любого потока, когда активности уже не до вопросов.
         */
        @Volatile
        var showing: String? = null

        /** Открыть настройки после пересоздания: в них сменили язык. */
        private var reopenSettings = false

        /** Как `failure::TRIPPED` в ядре: страница, которую не удалось нарисовать. */
        const val TRIPPED = "Brevier tripped over this page"
        /** Потолок файла снаружи — тот же, что у тела страницы из сети. */
        const val MAX_FILE = 8L * 1024 * 1024
        /**
         * Потолок сохранённого архива: статья с картинками весит больше
         * страницы (на Хабре с 29 снимками — около 12 МБ). Копируется
         * на главном потоке, поэтому не сотни мегабайт.
         */
        const val MAX_ARCHIVE = 64L * 1024 * 1024
        const val SERVED_MARKDOWN = "Served as Markdown by the site — the author's exact text."
        const val INSECURE = "Not secure: this page came over plain http, so anyone on the way can read and change it."
        /** Сколько читатель «здесь» после последнего касания (#19): три минуты. */
        const val PRESENT_MS = 180_000L
        /** Начало адреса поиска по архиву (#8). */
        const val ARCHIVE_SEARCH = "brevier:archive?q="
    }
}
