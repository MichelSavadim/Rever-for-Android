package com.rever.reader

import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.view.DragEvent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.RectF
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Environment
import android.os.StatFs
import android.provider.OpenableColumns
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.text.Editable
import android.text.TextWatcher
import android.text.TextUtils
import android.util.JsonReader
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.View
import android.widget.BaseAdapter
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.Switch
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.HorizontalScrollView
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.text.InputType
import androidx.core.content.FileProvider
import org.json.JSONObject
import org.json.JSONArray
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import java.io.File
import java.security.MessageDigest
import java.text.Collator
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private data class Book(
        val id: String, val title: String, val pageCount: Int, val folder: File,
        val addedAt: Long, val lastReadAt: Long
    ) {
        val pdf: File get() = File(folder, "document.pdf")
    }

    private val titleParts = Regex("\\d+|\\D+")
    private val titleCollator = Collator.getInstance(Locale("pt", "BR")).apply { strength = Collator.PRIMARY }
    private val librarySortKeys = arrayOf(
        "name_asc", "name_desc", "added_desc", "added_asc",
        "read_desc", "read_asc", "pages_desc", "pages_asc"
    )
    private val librarySortLabels = arrayOf(
        "Nome (A–Z)", "Nome (Z–A)", "Adicionado recentemente", "Adicionado há mais tempo",
        "Lido recentemente", "Lido há mais tempo", "Mais páginas", "Menos páginas"
    )

    private val importRequest = 1001
    private val saveExportRequest = 1002
    private val chooseStorageRequest = 1103
    private val createBackupRequest = 1104
    private val restoreBackupRequest = 1105
    private val io = Executors.newSingleThreadExecutor()
    private val reverSyncIo = Executors.newSingleThreadExecutor()
    private val developerHandler = Handler(Looper.getMainLooper())
    private var developerUnlocked = false
    private val reverSyncHandler = Handler(Looper.getMainLooper())
    private val reverSyncRunning = AtomicBoolean(false)
    @Volatile private var pendingReverPublish = false
    @Volatile private var pendingPlayingBookId: String? = null
    @Volatile private var reverStateGeneration = 0L
    private val scheduledReverSync = Runnable {
        val publish = pendingReverPublish
        pendingReverPublish = false
        syncWithPc(false, publish)
    }
    private val reverSyncPoll = object : Runnable {
        override fun run() {
            if ((inForeground || mediaController?.isPlaying == true) &&
                getPreferences(MODE_PRIVATE).getBoolean("rever_sync_enabled", false)) {
                syncWithPc(false, false)
                reverSyncHandler.postDelayed(this, 60_000)
            }
        }
    }
    private fun queueReverSync(publish: Boolean = false, immediate: Boolean = false,
                               delayMs: Long = 3_000) {
        if (!getPreferences(MODE_PRIVATE).getBoolean("rever_sync_enabled", false)) return
        if (publish) pendingReverPublish = true
        reverSyncHandler.removeCallbacks(scheduledReverSync)
        reverSyncHandler.postDelayed(scheduledReverSync, if (immediate) 0 else delayMs)
    }
    private val searchWorker = Executors.newSingleThreadExecutor()
    private val searchHandler = Handler(Looper.getMainLooper())
    @Volatile private var searchToken = 0
    private var pendingSearch: Runnable? = null
    private val backup by lazy { ReverBackup(this) }
    private val location by lazy { LibraryLocation(this) }
    private val storageHandler = Handler(Looper.getMainLooper())
    private val syncStorage = Runnable {
        if (!io.isShutdown) io.execute {
            try { location.sync() }
            catch (error: Exception) { android.util.Log.e("ReverStorage", "Falha ao sincronizar a pasta", error) }
        }
    }
    private fun queueStorageSync() {
        if (location.selectedUri() == null) return
        storageHandler.removeCallbacks(syncStorage)
        storageHandler.postDelayed(syncStorage, 3_000)
    }
    private val readingStats by lazy { ReadingStats(this) }
    private val statsHandler = Handler(Looper.getMainLooper())
    private var readingTickAt = 0L
    private var pendingReadingMs = 0L
    private var pendingReadingEndedAt = Instant.EPOCH
    private var inForeground = false
    private fun flushReadingTime() {
        if (pendingReadingMs > 0) activeBook?.let {
            readingStats.addDuration(it.id, "reading_ms", pendingReadingMs, pendingReadingEndedAt)
        }
        pendingReadingMs = 0L
    }
    private val readingTick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            val reading = inForeground && hasWindowFocus() && screenMode == "reader" &&
                activeBook != null && mediaController?.isPlaying != true &&
                (getSystemService(POWER_SERVICE) as PowerManager).isInteractive
            if (reading && readingTickAt > 0L) {
                pendingReadingMs += (now - readingTickAt).coerceAtMost(2_000)
                pendingReadingEndedAt = Instant.now()
                if (pendingReadingMs >= 15_000) flushReadingTime()
            } else flushReadingTime()
            readingTickAt = if (reading) now else 0L
            statsHandler.postDelayed(this, 1_000)
        }
    }
    private lateinit var root: FrameLayout
    private lateinit var viewer: PdfCanvasView
    private lateinit var title: TextView
    private lateinit var page: TextView
    private lateinit var pageControls: LinearLayout
    private lateinit var playerBar: LinearLayout
    private val readerStyle by lazy { ReaderStyle(this) }
    private lateinit var playButton: ImageButton
    private lateinit var audioProgress: SeekBar
    private lateinit var audioDetails: LinearLayout
    private lateinit var playbackOptions: LinearLayout
    private lateinit var chapterSubtitle: TextView
    private lateinit var pageFooter: TextView
    private lateinit var readerToolbar: LinearLayout
    private var scrubbingAudio = false
    private var audioProgressTotal = 0L
    private var outline: Result<List<PdfChapter>>? = null
    private val outlineWorker = Executors.newSingleThreadExecutor()
    private var outlineTask: java.util.concurrent.Future<*>? = null
    private var refreshChapterPanel: (() -> Unit)? = null
    private lateinit var speedButton: Button
    private lateinit var audioTime: TextView
    private lateinit var searchRow: LinearLayout
    private lateinit var readerSearchInput: EditText
    private lateinit var readerHeader: LinearLayout
    private var screenMode = "reader"
    private var settingsReturn = "library"
    private var librarySearchOpen = false
    private var libraryQuery = ""
    private var libraryScroll: ScrollView? = null
    private var pendingLibraryOffset: Int? = null
    private var readerLibraryOffset: Int? = null
    private var librarySelection: Book? = null
    private val librarySelections = linkedSetOf<String>()
    private val categoryStore: CategoryStore by lazy { CategoryStore(filesDir, library) }
    private var categoriesReturn = "settings"
    private val categoryAutoAssignIds = linkedSetOf<String>()
    private var pendingImportCategory: String? = null
    private val updateManager by lazy { UpdateManager(this) }
    private var latestRelease: ReverRelease? = null
    private var updateCheckRunning = false
    private var lastUpdateCheckElapsed = 0L
    private var wasStopped = false
    private var pendingInstallApk: File? = null
    private var messagesReturn = "settings"
    private var panelContent: View? = null
    private var panelOnLeft = true
    private var gestureDownX = 0f
    private var gestureDownY = 0f
    private var gestureHadMultiplePointers = false
    private var mediaController: MediaController? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var playbackSpeed = 1f
    private var playbackPitch = 1f
    private var audioParagraphIndex = -1
    private var activeBook: Book? = null
    private var activeStateTimestamp = 0L
    private var timeline: DurationTimeline? = null
    private var bookLoadToken = 0
    private var restoringReaderPage = false
    private var paragraphs: List<Paragraph> = emptyList()
    private var ignoredTexts: Set<String> = emptySet()
    private var selectedParagraph: Paragraph? = null
    private var audioExceptions: AudioExceptions? = null
    private var voicePreview: MediaPlayer? = null
    private var voicePreviewFile: File? = null
    private var centerSelectionAfterRotation = false
    private val hidePageControls = Runnable { pageControls.visibility = View.GONE }
    private var searchActive = false
    private var currentPage = 1
    private var panel: View? = null
    private var pendingExportSave: File? = null
    private var exporting = false
    private val library: File by lazy { File(filesDir, "library").apply { mkdirs() } }
    private val density: Float get() = resources.displayMetrics.density

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        backup.recoverIfNeeded()
        root = FrameLayout(this)
        root.setBackgroundColor(ReaderStyle.chrome)
        viewer = PdfCanvasView(this).apply {
            setDarkMode(darkMode())
            onVisiblePageChanged = { number ->
                currentPage = number
                updatePageLabel()
                if (!restoringReaderPage) {
                    activeBook?.let { readingStats.markPage(it.id, number, it.pageCount, mediaController?.isPlaying != true) }
                }
            }
            onViewportMoved = { showPageControls() }
            onPageTap = { number, x, y ->
                val onPage = paragraphs.filter { it.page == number && !it.box.isEmpty }
                val hit = onPage.firstOrNull { paragraph ->
                    RectF(paragraph.box).apply { inset(-6f, -6f) }.contains(x, y)
                } ?: onPage.minByOrNull { paragraph ->
                    val box = paragraph.box
                    val dx = when { x < box.left -> box.left - x; x > box.right -> x - box.right; else -> 0f }
                    val dy = when { y < box.top -> box.top - y; y > box.bottom -> y - box.bottom; else -> 0f }
                    dx * dx + dy * dy
                }?.takeIf { paragraph ->
                    val box = paragraph.box
                    x >= box.left - 24f && x <= box.right + 24f &&
                        y >= box.top - 24f && y <= box.bottom + 24f
                }
                if (hit != null) {
                    selectedParagraph = if (selectedParagraph?.page == hit.page &&
                        selectedParagraph?.index == hit.index) null else hit
                    refreshHighlight()
                    if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
                        selectedParagraph?.let(::followParagraph)
                    saveReaderState()
                }
            }
        }
        root.addView(viewer, FrameLayout.LayoutParams(-1, -1))
        readerHeader = makeReaderHeader()
        root.addView(readerHeader, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        playerBar = makePlayerBar()
        root.addView(playerBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        pageFooter = readerStyle.label(size = 11f, color = ReaderStyle.paperInk).apply {
            gravity = Gravity.CENTER
            setBackgroundColor(ReaderStyle.paper)
            contentDescription = "Ir para uma página"
            setOnClickListener { promptPage() }
        }
        root.addView(pageFooter, FrameLayout.LayoutParams(-1, dp(24), Gravity.BOTTOM))
        updateReaderLayout()
        page = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(0xDD263746.toInt())
            }
            elevation = dp(5).toFloat()
            contentDescription = "Ir para uma página"
            setOnClickListener { promptPage() }
        }
        val pageHandle = TextView(this).apply {
            text = "⌃\n⌄"
            textSize = 20f
            includeFontPadding = false
            gravity = Gravity.CENTER
            setLineSpacing(-dp(11).toFloat(), 1f)
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xDD263746.toInt())
            }
            elevation = dp(5).toFloat()
            contentDescription = "Arrastar para navegar pelas páginas"
        }
        pageControls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(page, LinearLayout.LayoutParams(dp(86), dp(44)).apply { rightMargin = dp(4) })
            addView(pageHandle, LinearLayout.LayoutParams(dp(52), dp(52)))
        }
        var pageDown = 0f
        var pageAtDown = 1
        pageHandle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pageDown = event.rawY
                    pageAtDown = currentPage
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    activeBook?.let { book ->
                        if (book.pageCount > 1) {
                            val fraction = ((pageAtDown - 1).toFloat() / (book.pageCount - 1) +
                                (event.rawY - pageDown) / pageControlTravel().coerceAtLeast(1)).coerceIn(0f, 1f)
                            val target = 1 + (fraction * (book.pageCount - 1)).toInt()
                            if (target != currentPage) {
                                currentPage = target
                                viewer.showPage(target)
                                updatePageLabel()
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
                else -> true
            }
        }
        root.addView(pageControls, FrameLayout.LayoutParams(dp(142), dp(52), Gravity.END or Gravity.TOP).apply {
            topMargin = dp(68)
            rightMargin = -dp(14)
        })
        setContentView(root)
        applySystemBarTheme()
        connectPlayer()
        backup.schedule()
        val books = loadBooks()
        val last = getPreferences(MODE_PRIVATE).getString("last_book_id", null)
        val startup = getPreferences(MODE_PRIVATE).getString("startup_screen", "library")
        getPreferences(MODE_PRIVATE).edit().remove("startup_screen").apply()
        when (startup) {
            "settings" -> {
                val returnTo = getPreferences(MODE_PRIVATE).getString("settings_return", "library") ?: "library"
                if (returnTo == "reader") books.firstOrNull { it.id == last }?.let(::showBook)
                showSettings()
                settingsReturn = returnTo
            }
            "library" -> showLibrary()
            else -> showLibrary()
        }
        updatePageLabel()
        if (location.selectedUri() != null) io.execute {
            try {
                location.sync()
                runOnUiThread { if (screenMode == "library") showLibrary(keepScroll = true) }
            } catch (error: Exception) {
                runOnUiThread { Toast.makeText(this,
                    "Pasta de armazenamento indisponível: ${error.message}", Toast.LENGTH_LONG).show() }
            }
        }
        latestRelease = getPreferences(MODE_PRIVATE).getString("latest_release", null)?.let {
            try { ReverRelease.fromJson(JSONObject(it)) } catch (_: Exception) { null }
        }
        if (intent.getBooleanExtra("open_messages", false)) showMessages()
        showStartupChangelog()
    }

    private fun makeReaderHeader() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(ReaderStyle.chrome)
        readerToolbar = LinearLayout(this@MainActivity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
            addView(readerStyle.icon(R.drawable.ic_reader_menu, "Abrir painel da biblioteca") { openPanel(true) },
                LinearLayout.LayoutParams(dp(44), dp(44)))
            val heading = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            title = readerStyle.label("Rever", 16f, bold = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            chapterSubtitle = readerStyle.label(size = 12f, color = ReaderStyle.muted).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            heading.addView(title)
            heading.addView(chapterSubtitle)
            addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
            addView(readerStyle.icon(R.drawable.ic_reader_search, "Pesquisar no PDF") { toggleReaderSearch() },
                LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(readerStyle.icon(R.drawable.ic_reader_settings, "Configurações") { showSettings() },
                LinearLayout.LayoutParams(dp(44), dp(44)))
        }
        addView(readerToolbar, LinearLayout.LayoutParams(-1, dp(60)))
        searchRow = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(6), dp(8), 0)
        }
        addView(searchRow, LinearLayout.LayoutParams(-1, dp(94)))
        val queryRow = LinearLayout(this@MainActivity).apply { gravity = Gravity.CENTER_VERTICAL }
        readerSearchInput = readerStyle.search("Pesquisar termo no PDF").apply {
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        }
        queryRow.addView(readerSearchInput, LinearLayout.LayoutParams(0, dp(40), 1f))
        queryRow.addView(readerStyle.icon(R.drawable.ic_reader_close, "Fechar pesquisa") { toggleReaderSearch() },
            LinearLayout.LayoutParams(dp(44), dp(44)))
        searchRow.addView(queryRow)
        val resultRow = LinearLayout(this@MainActivity).apply { gravity = Gravity.CENTER_VERTICAL }
        val status = readerStyle.label("Digite um termo", 12f, ReaderStyle.muted)
        resultRow.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        var matches: List<PdfSearchMatch> = emptyList()
        var selectedMatch = -1
        fun moveMatch(step: Int) {
            if (matches.isEmpty()) return
            selectedMatch = Math.floorMod(selectedMatch + step, matches.size)
            val match = matches[selectedMatch]
            viewer.setActiveSearchMatch(match)
            viewer.centerOn(match.page, match.boxes.first())
            status.text = "${selectedMatch + 1} / ${matches.size} resultados"
        }
        val previous = readerStyle.icon(R.drawable.ic_reader_up, "Resultado anterior") { moveMatch(-1) }
        val next = readerStyle.icon(R.drawable.ic_reader_down, "Próximo resultado") { moveMatch(1) }
        fun enableNavigation(enabled: Boolean) {
            for (control in listOf(previous, next)) {
                control.isEnabled = enabled
                control.alpha = if (enabled) 1f else .4f
            }
        }
        resultRow.addView(previous, LinearLayout.LayoutParams(dp(44), dp(44)))
        resultRow.addView(next, LinearLayout.LayoutParams(dp(44), dp(44)))
        searchRow.addView(resultRow)
        enableNavigation(false)
        readerSearchInput.watchText { value ->
            val query = value.trim()
            searchActive = query.isNotEmpty() && searchRow.visibility == View.VISIBLE
            matches = emptyList()
            selectedMatch = -1
            enableNavigation(false)
            viewer.setSearchBoxes(emptyMap())
            viewer.setActiveSearchMatch(null)
            refreshHighlight()
            if (!searchActive) {
                cancelSearch()
                status.text = "Digite um termo"
                return@watchText
            }
            status.text = "Pesquisando…"
            queueSearch(query) { result ->
                if (searchRow.visibility != View.VISIBLE || readerSearchInput.text.toString().trim() != query)
                    return@queueSearch
                if (result == null) {
                    status.text = "Falha na pesquisa"
                    return@queueSearch
                }
                matches = result.matches
                viewer.setSearchBoxes(result.boxes)
                if (matches.isEmpty()) status.text = "Nenhum resultado" else {
                    enableNavigation(true)
                    moveMatch(1)
                }
            }
        }
        readerSearchInput.setOnEditorActionListener { _, action, _ ->
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) false else {
                hideReaderKeyboard(readerSearchInput)
                true
            }
        }
    }

    private fun makePlayerBar() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), 0, dp(10), dp(4))
        setBackgroundColor(ReaderStyle.chrome)
        audioDetails = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        audioProgress = SeekBar(this@MainActivity).apply {
            max = 1000
            setPadding(dp(8), 0, dp(8), 0)
            progressTintList = ColorStateList.valueOf(ReaderStyle.accent)
            progressBackgroundTintList = ColorStateList.valueOf(ReaderStyle.divider)
            thumb = readerStyle.shape(ReaderStyle.accent, 20).apply { setSize(dp(12), dp(12)) }
            thumbOffset = dp(6)
            splitTrack = false
            contentDescription = "Posição na narração do PDF"
            isEnabled = false
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(seekBar: SeekBar) { scrubbingAudio = true }
                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    scrubbingAudio = false
                    seekNarration(seekBar.progress)
                    renderAudioTime()
                }
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    if (scrubbingAudio) audioTime.text =
                        "${clock(progress * audioProgressTotal / seekBar.max)} / ${clock(audioProgressTotal)}"
                    else seekNarration(progress)
                }
            })
        }
        audioDetails.addView(audioProgress, LinearLayout.LayoutParams(-1, dp(24)))
        audioTime = readerStyle.label("00:00:00 / ≈ 00:00:00", 11f, ReaderStyle.muted).apply {
            setPadding(dp(7), 0, 0, 0)
            maxLines = 1
        }
        audioDetails.addView(audioTime, LinearLayout.LayoutParams(-1, dp(17)))
        addView(audioDetails)
        val controls = LinearLayout(this@MainActivity).apply { gravity = Gravity.CENTER_VERTICAL }
        fun addControl(resource: Int, label: String, click: () -> Unit) {
            controls.addView(readerStyle.icon(resource, label, click),
                LinearLayout.LayoutParams(0, dp(46), 1f))
        }
        addControl(R.drawable.ic_reader_previous_page, "Página anterior") { jumpPage(-1) }
        addControl(R.drawable.ic_reader_previous, "Parágrafo anterior") { jumpParagraph(-1) }
        addControl(R.drawable.ic_reader_back_10, "Voltar 10 segundos") { seekBy(-10_000) }
        val primary = FrameLayout(this@MainActivity)
        playButton = readerStyle.icon(R.drawable.ic_reader_play, "Reproduzir") { togglePlayback() }.apply {
            background = readerStyle.ripple(ReaderStyle.accent, 25)
        }
        primary.addView(playButton, FrameLayout.LayoutParams(dp(46), dp(46), Gravity.CENTER))
        controls.addView(primary, LinearLayout.LayoutParams(0, dp(50), 1.25f))
        addControl(R.drawable.ic_reader_forward_10, "Avançar 10 segundos") { seekBy(10_000) }
        addControl(R.drawable.ic_reader_next, "Próximo parágrafo") { jumpParagraph(1) }
        addControl(R.drawable.ic_reader_next_page, "Próxima página") { jumpPage(1) }
        addView(controls, LinearLayout.LayoutParams(-1, dp(50)))

        playbackOptions = LinearLayout(this@MainActivity).apply { gravity = Gravity.CENTER_VERTICAL }
        playbackOptions.addView(readerStyle.icon(R.drawable.ic_reader_page, "Reproduzir página específica") {
            promptPageAudio()
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        speedButton = readerStyle.action(speedLabel(), 0) { cycleSpeed() }.apply {
            gravity = Gravity.CENTER
            contentDescription = "Velocidade de reprodução: ${speedLabel()}"
        }
        playbackOptions.addView(speedButton, LinearLayout.LayoutParams(dp(62), dp(36)))
        playbackOptions.addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
        playbackOptions.addView(readerStyle.icon(R.drawable.ic_reader_tools, "Abrir capítulos e ferramentas") {
            openPanel(false, toolsFirst = true)
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        addView(playbackOptions, LinearLayout.LayoutParams(-1, dp(44)))
    }

    private fun updateReaderLayout() {
        val searching = searchRow.visibility == View.VISIBLE
        val compact = searching || resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        audioDetails.visibility = if (searching) View.GONE else View.VISIBLE
        audioProgress.visibility = if (compact) View.GONE else View.VISIBLE
        playbackOptions.visibility = if (searching) View.GONE else View.VISIBLE
        val playerHeight = dp(if (searching) 54 else if (compact) 115 else 139)
        val headerHeight = dp(if (searching) 94 else 60)
        readerHeader.layoutParams = (readerHeader.layoutParams as FrameLayout.LayoutParams).apply { height = headerHeight }
        playerBar.layoutParams = (playerBar.layoutParams as FrameLayout.LayoutParams).apply { height = playerHeight }
        pageFooter.layoutParams = (pageFooter.layoutParams as FrameLayout.LayoutParams).apply { bottomMargin = playerHeight }
        viewer.layoutParams = (viewer.layoutParams as FrameLayout.LayoutParams).apply {
            topMargin = headerHeight
            bottomMargin = playerHeight + dp(24)
        }
        root.requestLayout()
    }

    private fun setPlayIcon(playing: Boolean = false, loading: Boolean = false) {
        playButton.setImageResource(when {
            loading -> R.drawable.ic_reader_wait
            playing -> R.drawable.ic_reader_pause
            else -> R.drawable.ic_reader_play
        })
        playButton.contentDescription = when {
            loading -> "Preparando narração"
            playing -> "Pausar"
            else -> "Reproduzir"
        }
    }

    private fun seekNarration(progress: Int) {
        val target = timeline?.targetAt(progress.toDouble() / audioProgress.max) ?: return
        val controller = mediaController ?: return
        if (controller.currentMediaItem?.mediaId == target.index.toString()) controller.seekTo(target.offsetMs)
        else startParagraph(target.index, offsetMs = target.offsetMs, autoplay = controller.isPlaying)
    }

    private fun EditText.watchText(onChange: (String) -> Unit) {
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) =
                onChange(s?.toString().orEmpty())
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    private fun hideReaderKeyboard(input: EditText) {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
        input.clearFocus()
    }

    private fun connectPlayer() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            try {
                val controller = future.get()
                mediaController = controller
                val prefs = getPreferences(MODE_PRIVATE)
                playbackSpeed = prefs.getFloat("playback_speed", controller.playbackParameters.speed)
                playbackPitch = prefs.getFloat("playback_pitch", controller.playbackParameters.pitch)
                controller.setPlaybackParameters(PlaybackParameters(playbackSpeed, playbackPitch))
                updateSpeedButton()
                controller.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        setPlayIcon(playing = isPlaying)
                        refreshHighlight()
                        queueReverSync(immediate = true)
                        reverSyncHandler.removeCallbacks(reverSyncPoll)
                        if (inForeground || isPlaying) reverSyncHandler.postDelayed(reverSyncPoll, 60_000)
                    }

                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        val index = mediaItem?.mediaId?.toIntOrNull() ?: return
                        if (index in paragraphs.indices) {
                            audioParagraphIndex = index
                            selectedParagraph = paragraphs[index]
                            refreshHighlight()
                            followParagraph(paragraphs[index])
                            saveReaderState(playing = true)
                        }
                    }
                })
                controller.currentMediaItem?.mediaId?.toIntOrNull()?.let { index ->
                    if (index in paragraphs.indices) {
                        audioParagraphIndex = index
                        selectedParagraph = paragraphs[index]
                        refreshHighlight()
                    }
                }
                updateAudioTime()
            } catch (error: Exception) {
                Toast.makeText(this, "Player indisponível: ${error.message}", Toast.LENGTH_LONG).show()
            }
        }, mainExecutor)
    }

    private fun updateAudioTime() {
        renderAudioTime()
        audioTime.postDelayed({ if (!isFinishing && !isDestroyed) updateAudioTime() }, 1000)
    }

    private fun renderAudioTime() {
        val controller = mediaController
        val currentTimeline = timeline
        if (currentTimeline == null) {
            audioTime.text = "00:00:00 / ≈ 00:00:00"
            audioProgressTotal = 0
            audioProgress.isEnabled = false
            audioProgress.progress = 0
            return
        }
        val index = controller?.currentMediaItem?.mediaId?.toIntOrNull() ?: -1
        val duration = controller?.duration ?: 0L
        if (duration > 0L && currentTimeline.recordDuration(index, duration)) {
            val snapshot = currentTimeline.snapshot()
            val file = currentTimeline.file
            if (!io.isShutdown) io.execute { writeTextAtomic(file, snapshot) }
        }
        val speed = controller?.playbackParameters?.speed ?: playbackSpeed
        val position = currentTimeline.positionMs(index, controller?.currentPosition ?: 0L, speed)
        val total = currentTimeline.totalMs(speed)
        audioProgressTotal = total
        audioProgress.isEnabled = total > 0 && playButton.isEnabled
        if (!scrubbingAudio) {
            audioTime.text = "${clock(position)} / ${if (currentTimeline.isExact) "" else "≈ "}${clock(total)}"
            audioProgress.progress = if (total == 0L) 0 else
                ((position.toDouble() / total) * audioProgress.max).toInt()
        }
    }

    private fun clock(ms: Long): String {
        val seconds = ms / 1000
        return "%02d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
    }

    private fun togglePlayback() {
        val controller = mediaController ?: return
        if (controller.isPlaying) {
            controller.pause()
            return
        }
        val selected = selectedParagraph
        val selectedIndex = if (selected == null) -1 else paragraphs.indexOfFirst {
            it.page == selected.page && it.index == selected.index
        }
        val currentIndex = controller.currentMediaItem?.mediaId?.toIntOrNull() ?: -1
        if (currentIndex >= 0 && (selectedIndex < 0 || selectedIndex == currentIndex)) {
            controller.play()
            return
        }
        val start = if (selectedIndex >= 0) selectedIndex else paragraphs.indexOfFirst { it.page >= currentPage }
        if (start >= 0) startParagraph(start, manual = selectedIndex >= 0)
    }

    private fun startParagraph(index: Int, manual: Boolean = false, offsetMs: Long = 0,
                               autoplay: Boolean = true) {
        val book = activeBook ?: return
        val paragraph = paragraphs.getOrNull(index) ?: return
        if (!NarrationFiles.hasSpeech(paragraph.text) ||
            audioExceptions?.contains(paragraph, if (manual) emptySet() else ignoredTexts) == true ||
            !manual && audioExceptions == null && paragraph.text in ignoredTexts) {
            val next = ((index + 1) until paragraphs.size).firstOrNull {
                NarrationFiles.automaticSpeech(paragraphs[it], ignoredTexts, audioExceptions)
            }
            if (next != null) startParagraph(next, autoplay = autoplay)
            return
        }
        playButton.isEnabled = false
        setPlayIcon(loading = true)
        val bookId = book.id
        val voice = currentVoice()
        CrashReporter.markNarration(this, bookId, paragraph, "initial_tts")
        io.execute {
            try {
                val path = NarrationFiles.playable(book.folder, voice, paragraph)
                    ?: NarrationFiles.temporary(book.folder, voice, paragraph).also {
                        NarrationEngine.generate(this, paragraph, it, voice)
                    }
                runOnUiThread {
                    if (activeBook?.id == bookId) {
                        startService(Intent(this, PlaybackService::class.java).apply {
                            action = PlaybackService.ACTION_CONFIGURE
                            putExtra(PlaybackService.EXTRA_BOOK_ID, bookId)
                            putExtra(PlaybackService.EXTRA_VOICE, voice)
                        })
                        val item = MediaItem.Builder()
                            .setMediaId(index.toString())
                            .setUri(Uri.fromFile(path))
                            .setMediaMetadata(MediaMetadata.Builder()
                                .setTitle("${book.title} — página ${paragraph.page}, parágrafo ${paragraph.index}")
                                .setArtist("Rever")
                                .build())
                            .build()
                        mediaController?.run {
                            playWhenReady = autoplay
                            setMediaItem(item, offsetMs)
                            prepare()
                            setPlaybackParameters(PlaybackParameters(playbackSpeed, playbackPitch))
                        }
                        selectedParagraph = paragraph
                        audioParagraphIndex = index
                        refreshHighlight()
                        followParagraph(paragraph)
                        saveReaderState(playing = autoplay)
                        playButton.isEnabled = true
                        setPlayIcon(playing = autoplay)
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    playButton.isEnabled = true
                    setPlayIcon()
                    reportNarrationError(error)
                }
            }
        }
    }

    private fun seekBy(offset: Long) {
        mediaController?.let { it.seekTo((it.currentPosition + offset).coerceAtLeast(0)) }
    }

    private fun jumpParagraph(delta: Int) {
        if (paragraphs.isEmpty()) return
        val current = mediaController?.currentMediaItem?.mediaId?.toIntOrNull()
            ?: paragraphs.indexOfFirst { it == selectedParagraph }.takeIf { it >= 0 }
            ?: paragraphs.indexOfFirst { it.page >= currentPage }
        val target = (if (delta >= 0) ((current + 1)..paragraphs.lastIndex).firstOrNull {
            NarrationFiles.automaticSpeech(paragraphs[it], ignoredTexts, audioExceptions)
        } else if (current > 0) (current - 1 downTo 0).firstOrNull {
            NarrationFiles.automaticSpeech(paragraphs[it], ignoredTexts, audioExceptions)
        } else null) ?: return
        if (target in paragraphs.indices) startParagraph(target)
    }

    private fun jumpPage(delta: Int) {
        val current = mediaController?.currentMediaItem?.mediaId?.toIntOrNull()
            ?.let { paragraphs.getOrNull(it)?.page } ?: currentPage
        val targetPage = current + delta
        val target = if (delta >= 0) paragraphs.indexOfFirst {
            it.page >= targetPage && NarrationFiles.automaticSpeech(it, ignoredTexts, audioExceptions)
        } else paragraphs.indexOfLast {
            it.page <= targetPage && NarrationFiles.automaticSpeech(it, ignoredTexts, audioExceptions)
        }
        if (target >= 0) startParagraph(target)
    }

    private fun cycleSpeed() {
        val speeds = floatArrayOf(0.75f, 1f, 1.25f, 1.5f, 2f)
        setPlaybackTuning(speed = speeds.firstOrNull { it > playbackSpeed + .001f } ?: speeds.first())
    }

    private fun setPlaybackTuning(speed: Float = playbackSpeed, pitch: Float = playbackPitch) {
        playbackSpeed = speed
        playbackPitch = pitch
        getPreferences(MODE_PRIVATE).edit().putFloat("playback_speed", speed).putFloat("playback_pitch", pitch).apply()
        mediaController?.setPlaybackParameters(PlaybackParameters(speed, pitch))
        updateSpeedButton()
        renderAudioTime()
    }

    private fun updateSpeedButton() {
        speedButton.text = speedLabel()
        speedButton.contentDescription = "Velocidade de reprodução: ${speedLabel()}"
    }

    private fun speedLabel(): String =
        String.format(Locale.ROOT, "%.2f", playbackSpeed).trimEnd('0').trimEnd('.') + "×"

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                gestureDownX = event.rawX
                gestureDownY = event.rawY
                gestureHadMultiplePointers = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> gestureHadMultiplePointers = true
            MotionEvent.ACTION_UP -> {
                if (screenMode == "reader" && !gestureHadMultiplePointers) {
                    val dx = event.rawX - gestureDownX
                    val dy = event.rawY - gestureDownY
                    val origin = IntArray(2)
                    root.getLocationOnScreen(origin)
                    val insideViewer = gestureDownY >= origin[1] + readerHeader.height &&
                        gestureDownY <= origin[1] + pageFooter.top
                    if ((panel != null || (insideViewer && !viewer.isZoomed)) &&
                        kotlin.math.abs(dx) > dp(72) && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.45f) {
                        super.dispatchTouchEvent(event)
                        if (panel == null) openPanel(dx > 0)
                        else if ((panelOnLeft && dx < 0) || (!panelOnLeft && dx > 0)) closePanel()
                        return true
                    }
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    private fun openPanel(left: Boolean, toolsFirst: Boolean = false) {
        if (screenMode != "reader" || activeBook == null) return
        closePanel(immediate = true)
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(0x88070C14.toInt())
            setOnClickListener { closePanel() }
            alpha = 0f
            elevation = dp(8).toFloat()
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setBackgroundColor(ReaderStyle.panel)
            isClickable = true
            isFocusableInTouchMode = true
        }
        if (left) populateLibraryPanel(content) else populateToolsPanel(content, toolsFirst)
        val width = minOf(dp(352), (resources.displayMetrics.widthPixels * .81f).toInt())
        overlay.addView(content, FrameLayout.LayoutParams(width, -1, if (left) Gravity.START else Gravity.END))
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        panel = overlay
        panelContent = content
        panelOnLeft = left
        content.requestFocus()
        content.translationX = if (left) -width.toFloat() else width.toFloat()
        overlay.animate().alpha(1f).setDuration(220).start()
        content.animate().translationX(0f).setDuration(220).start()
    }

    private fun populateLibraryPanel(content: LinearLayout) {
        val search = readerStyle.search("Pesquisar livros…").apply {
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, action, _ ->
                if (action != android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) false else {
                    hideReaderKeyboard(this)
                    true
                }
            }
        }
        content.addView(search, LinearLayout.LayoutParams(-1, dp(42)))
        val heading = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        heading.addView(readerStyle.label("Biblioteca", 16f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        heading.addView(readerStyle.icon(R.drawable.ic_reader_library, "Abrir biblioteca completa") {
            closePanel(immediate = true)
            showLibrary()
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        content.addView(heading)
        val books = loadBooks()
        val progress = readingStats.libraryProgress()
        val list = ListView(this).apply {
            divider = null
            cacheColorHint = Color.TRANSPARENT
        }
        val empty = readerStyle.label("Nenhum PDF encontrado.", 13f, ReaderStyle.muted).apply {
            gravity = Gravity.CENTER
        }
        val results = FrameLayout(this).apply {
            addView(list, FrameLayout.LayoutParams(-1, -1))
            addView(empty, FrameLayout.LayoutParams(-1, -1))
        }
        content.addView(results, LinearLayout.LayoutParams(-1, 0, 1f))
        val adapter = object : BaseAdapter() {
            var filtered = books
            override fun getCount() = filtered.size
            override fun getItem(position: Int) = filtered[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = convertView as? DrawerBookRow ?: DrawerBookRow()
                val book = getItem(position)
                row.bind(book, progress[book.id], book.id == activeBook?.id)
                return row
            }
        }
        list.adapter = adapter
        list.emptyView = empty
        list.setOnItemClickListener { _, _, position, _ ->
            hideReaderKeyboard(search)
            closePanel()
            showBook(adapter.getItem(position))
        }
        search.watchText { value ->
            val query = value.trim()
            adapter.filtered = books.filter { it.title.contains(query, ignoreCase = true) }
            adapter.notifyDataSetChanged()
        }
        addDrawerAction(content, "Capítulos do PDF aberto", R.drawable.ic_reader_page) {
            hideReaderKeyboard(search)
            openPanel(false)
        }
        addDrawerAction(content, "Adicionar PDF", R.drawable.ic_reader_add) {
            hideReaderKeyboard(search)
            closePanel()
            choosePdf()
        }
    }

    private inner class DrawerBookRow : LinearLayout(this@MainActivity) {
        private val cover = ImageView(this@MainActivity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = readerStyle.shape(ReaderStyle.field, 5)
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val name = readerStyle.label(size = 13f, bold = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val progress = readerStyle.progress("Progresso de leitura").apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val details = readerStyle.label(size = 11f, color = ReaderStyle.muted)

        init {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), dp(6), dp(5), dp(6))
            addView(cover, LayoutParams(dp(42), dp(58)))
            val description = LinearLayout(this@MainActivity).apply {
                orientation = VERTICAL
                setPadding(dp(10), 0, dp(4), 0)
                addView(name)
                addView(progress, LayoutParams(-1, dp(6)))
                addView(details)
            }
            addView(description, LayoutParams(0, -2, 1f))
        }

        fun bind(book: Book, reading: ReadingStats.BookProgress?, selected: Boolean) {
            val percent = readPercent(book, reading)
            val file = File(book.folder, "thumbnail.png")
            cover.setImageBitmap(if (file.isFile) BitmapFactory.decodeFile(file.absolutePath) else null)
            name.text = book.title
            progress.progress = percent * 10
            details.text = "${book.pageCount} pág. · $percent% lido"
            background = if (selected) readerStyle.shape(ReaderStyle.field) else null
        }
    }

    private fun populateToolsPanel(content: LinearLayout, toolsFirst: Boolean) {
        val book = activeBook ?: return
        val tabRow = LinearLayout(this)
        content.addView(tabRow)
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        content.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val chapters = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tools = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(chapters)
        body.addView(tools)
        lateinit var tabs: List<Pair<TextView, View>>
        fun selectTab(index: Int) {
            tabs.forEachIndexed { tabIndex, (label, indicator) ->
                val selected = index == tabIndex
                label.isSelected = selected
                label.setTextColor(if (selected) ReaderStyle.accentText else ReaderStyle.muted)
                indicator.setBackgroundColor(if (selected) ReaderStyle.accent else ReaderStyle.divider)
            }
        }
        fun tab(label: String, section: View, index: Int): Pair<TextView, View> {
            val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val title = readerStyle.label(label, 14f, bold = true).apply {
                gravity = Gravity.CENTER
                background = readerStyle.ripple(radius = 0)
                setOnClickListener {
                    selectTab(index)
                    scroll.smoothScrollTo(0, section.top)
                }
            }
            val indicator = View(this)
            container.addView(title, LinearLayout.LayoutParams(-1, dp(44)))
            container.addView(indicator, LinearLayout.LayoutParams(-1, dp(2)))
            tabRow.addView(container, LinearLayout.LayoutParams(0, -2, 1f))
            return title to indicator
        }
        tabs = listOf(tab("Capítulos", chapters, 0), tab("Ferramentas", tools, 1))
        selectTab(if (toolsFirst) 1 else 0)
        scroll.setOnScrollChangeListener { _, _, y, _, _ ->
            val toolsOffset = minOf(tools.top, body.height - scroll.height)
            if (toolsOffset > dp(12)) selectTab(if (y >= toolsOffset - dp(8)) 1 else 0)
        }
        refreshChapterPanel = { fillChapters(chapters) }
        fillChapters(chapters)
        addDrawerHeading(tools, "Ferramentas de áudio")
        addDrawerAction(tools, "Gerar áudio completo", R.drawable.ic_reader_play) {
            closePanel()
            showFullAudioOptions(book)
        }
        addDrawerAction(tools, "Gerar por páginas selecionadas", R.drawable.ic_reader_page) { showExportDialog() }
        addDrawerAction(tools, "Exceção", R.drawable.ic_reader_alert) { closePanel(); addAudioException() }
        addDrawerAction(tools, "Lista de exceções", R.drawable.ic_reader_alert) { closePanel(); showAudioExceptions() }
        addDrawerAction(tools, "Pronúncia", R.drawable.ic_reader_voice) {
            closePanel()
            PronunciationDialog.show(this, AppUi(this, darkMode()), library, book.folder) {
                queueStorageSync()
                queueReverSync(immediate = true)
            }
        }
        addDrawerAction(tools, "Abrir pasta do PDF", R.drawable.ic_reader_folder) {
            closePanel()
            showBookFiles(book)
        }
        if (toolsFirst) scroll.post { scroll.scrollTo(0, tools.top) }
    }

    private fun fillChapters(container: LinearLayout) {
        container.removeAllViews()
        addDrawerHeading(container, "Capítulos")
        val entries = outline?.getOrNull().orEmpty()
        if (entries.isEmpty()) {
            val message = when {
                outline == null -> "Carregando capítulos…"
                outline?.isFailure == true -> "Não foi possível ler o sumário interno."
                else -> "Este PDF não tem capítulos no sumário interno."
            }
            container.addView(readerStyle.label(message, 13f, ReaderStyle.muted))
            return
        }
        val active = currentChapter()
        val paragraphStarts = mutableMapOf<Int, Int>()
        paragraphs.forEachIndexed { index, paragraph -> paragraphStarts.putIfAbsent(paragraph.page, index) }
        for (chapter in entries) {
            val selected = chapter == active
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10 + chapter.depth.coerceAtMost(5) * 9), dp(9), dp(8), dp(9))
                background = readerStyle.ripple(if (selected) ReaderStyle.field else Color.TRANSPARENT)
                isSelected = selected
                setOnClickListener {
                    closePanel()
                    viewer.showPage(chapter.page)
                }
            }
            row.addView(readerStyle.label(chapter.title, 13f, bold = true))
            val time = paragraphStarts[chapter.page]?.let { timeline?.positionMs(it, 0L, playbackSpeed) }
            val pageLabel = "Pág. ${chapter.page}"
            row.addView(readerStyle.label(if (time == null) pageLabel else "${clock(time)} · $pageLabel",
                11f, ReaderStyle.muted))
            container.addView(row, LinearLayout.LayoutParams(-1, -2))
            container.addView(View(this).apply { setBackgroundColor(ReaderStyle.divider) },
                LinearLayout.LayoutParams(-1, dp(1)))
        }
    }

    private fun addDrawerHeading(container: LinearLayout, label: String) {
        container.addView(readerStyle.label(label, 16f, bold = true).apply {
            setPadding(0, dp(12), 0, dp(8))
        })
    }

    private fun addDrawerAction(container: LinearLayout, label: String, icon: Int, action: () -> Unit) {
        container.addView(readerStyle.action(label, icon, action),
            LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(6) })
    }

    private fun currentChapter(): PdfChapter? = outline?.getOrNull()
        ?.asSequence()?.filter { it.page <= currentPage }?.maxByOrNull { it.page }

    private fun loadOutline(book: Book, token: Int) {
        outline = null
        outlineTask?.cancel(false)
        outlineTask = outlineWorker.submit {
            val result = try {
                Result.success(PdfChapters.read(applicationContext, book.pdf))
            } catch (error: Exception) {
                android.util.Log.w("ReverChapters", "Falha ao ler os capítulos do PDF", error)
                Result.failure(error)
            }
            runOnUiThread {
                if (token == bookLoadToken && !isDestroyed) {
                    outline = result
                    updatePageLabel()
                    refreshChapterPanel?.invoke()
                }
            }
        }
    }

    private fun edgeVoiceSelected(): Boolean = getPreferences(MODE_PRIVATE)
        .getString("tts_engine", "android") == "edge"

    private fun currentVoice(): String = if (edgeVoiceSelected()) EdgeTts.PREFIX +
        (getPreferences(MODE_PRIVATE).getString("tts_edge_voice", EdgeTts.DEFAULT_VOICE)
            ?: EdgeTts.DEFAULT_VOICE)
    else getPreferences(MODE_PRIVATE)
        .getString("tts_voice", AndroidTts.DEFAULT_LANGUAGE) ?: AndroidTts.DEFAULT_LANGUAGE

    private fun currentLanguage(): String = getPreferences(MODE_PRIVATE)
        .getString(if (edgeVoiceSelected()) "tts_edge_language" else "tts_language",
            AndroidTts.DEFAULT_LANGUAGE) ?: AndroidTts.DEFAULT_LANGUAGE

    private fun darkMode() = getPreferences(MODE_PRIVATE).getBoolean("dark_mode", true)
    private fun surfaceColor() = if (darkMode()) 0xFF202833.toInt() else Color.WHITE
    private fun backgroundColor() = if (darkMode()) 0xFF121922.toInt() else 0xFFE7EAEF.toInt()
    private fun textColor() = if (darkMode()) Color.WHITE else 0xFF192026.toInt()

    private fun toggleReaderSearch() {
        if (activeBook == null) return
        setReaderSearchVisible(searchRow.visibility != View.VISIBLE)
    }

    private fun setReaderSearchVisible(visible: Boolean) {
        searchRow.visibility = if (visible) View.VISIBLE else View.GONE
        readerToolbar.visibility = if (visible) View.GONE else View.VISIBLE
        updateReaderLayout()
        if (visible) {
            closePanel(immediate = true)
            pageControls.visibility = View.GONE
            readerSearchInput.requestFocus()
            readerSearchInput.post {
                if (searchRow.visibility == View.VISIBLE && screenMode == "reader")
                    getSystemService(InputMethodManager::class.java)
                        .showSoftInput(readerSearchInput, InputMethodManager.SHOW_IMPLICIT)
            }
        } else {
            hideReaderKeyboard(readerSearchInput)
            readerSearchInput.text.clear()
            cancelSearch()
            searchActive = false
            viewer.setSearchBoxes(emptyMap())
            viewer.setActiveSearchMatch(null)
            refreshHighlight()
        }
    }

    private fun showLibrary(keepScroll: Boolean = false) {
        val returningFromReader = screenMode == "reader"
        val scrollOffset = if (returningFromReader) readerLibraryOffset else if (keepScroll)
            pendingLibraryOffset ?: libraryScroll?.scrollY else null
        readerLibraryOffset = null
        pendingLibraryOffset = scrollOffset
        flushReadingTime()
        readingTickAt = 0L
        bookLoadToken++
        restoringReaderPage = false
        closePanel()
        if (returningFromReader) {
            if (scrollOffset == null) {
                librarySearchOpen = false
                libraryQuery = ""
            }
            librarySelection = null
            librarySelections.clear()
        }
        if (activeBook != null) {
            timeline?.let { current ->
                val snapshot = current.snapshot()
                if (!io.isShutdown) io.execute { writeTextAtomic(current.file, snapshot) }
            }
            mediaController?.pause()
            mediaController?.clearMediaItems()
            startService(Intent(this, PlaybackService::class.java).apply {
                action = PlaybackService.ACTION_CLEAR
            })
            viewer.closeDocument()
            activeBook = null
            paragraphs = emptyList()
            ignoredTexts = emptySet()
            audioExceptions = null
            timeline = null
            selectedParagraph = null
            cancelSearch()
            searchActive = false
            audioParagraphIndex = -1
        }
        renderAudioTime()
        screenMode = "library"
        CrashReporter.markScreen(this, "library")
        queueStorageSync()
        val ui = AppUi(this, darkMode())
        val screen = ui.column().apply {
            setPadding(dp(15), dp(8), dp(15), 0)
            setBackgroundColor(ui.background)
            isFocusableInTouchMode = true
        }
        val heading = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val label = ui.label("Biblioteca", 25f, bold = true).apply { gravity = Gravity.CENTER_VERTICAL }
        heading.addView(label, LinearLayout.LayoutParams(0, dp(56), 1f))
        val searchField = ui.search()
        val resultsLabel = ui.label("", 13f, ui.muted).apply { setPadding(0, 0, 0, dp(10)) }
        val searchButton = ui.icon(R.drawable.ic_reader_search, "Pesquisar livros") {}
        val searchBox = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = ui.shape(ui.surface, line = true)
            addView(searchField, LinearLayout.LayoutParams(0, -1, 1f))
        }
        heading.addView(searchBox, LinearLayout.LayoutParams(0, dp(45), 1f))
        heading.addView(searchButton, LinearLayout.LayoutParams(dp(44), dp(48)))
        heading.addView(ui.icon(R.drawable.ic_reader_settings, "Configurações") {
            hideReaderKeyboard(searchField)
            showSettings()
        }, LinearLayout.LayoutParams(dp(44), dp(48)))
        screen.addView(heading, LinearLayout.LayoutParams(-1, dp(61)))
        screen.addView(resultsLabel)
        fun updateSearchHeader() {
            label.visibility = if (librarySearchOpen) View.GONE else View.VISIBLE
            searchButton.visibility = label.visibility
            searchBox.visibility = if (librarySearchOpen) View.VISIBLE else View.GONE
            resultsLabel.visibility = searchBox.visibility
        }
        searchField.setText(libraryQuery)
        searchField.setOnEditorActionListener { _, action, _ ->
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) false else {
                hideReaderKeyboard(searchField)
                true
            }
        }
        updateSearchHeader()
        searchButton.setOnClickListener {
            librarySearchOpen = true
            updateSearchHeader()
            searchField.requestFocus()
            getSystemService(InputMethodManager::class.java).showSoftInput(searchField, InputMethodManager.SHOW_IMPLICIT)
        }
        searchBox.addView(ui.icon(R.drawable.ic_reader_close, "Fechar pesquisa") {
            librarySearchOpen = false
            searchField.text.clear()
            updateSearchHeader()
            hideReaderKeyboard(searchField)
            screen.requestFocus()
        }, LinearLayout.LayoutParams(dp(44), -1))
        val preferences = getPreferences(MODE_PRIVATE)
        val categories = categoryStore.all()
        val savedCategory = preferences.getString("library_category", "default") ?: "default"
        val activeCategory = savedCategory.takeIf { value ->
            value == "default" || categories.any { it.id == value }
        } ?: "default"
        val categoryRow = LinearLayout(this)
        fun addTab(id: String, name: String) {
            val selected = id == activeCategory
            categoryRow.addView(ui.button(name, primary = selected, radius = 22) {
                preferences.edit().putString("library_category", id).apply()
                librarySelections.clear()
                librarySelection = null
                hideReaderKeyboard(searchField)
                showLibrary()
            }.apply { isSelected = selected },
                LinearLayout.LayoutParams(-2, dp(34)).apply { marginEnd = dp(7) })
        }
        addTab("default", "Padrão")
        categories.forEach { addTab(it.id, it.name) }
        categoryRow.addView(ui.button("Nova categoria", R.drawable.ic_reader_add, radius = 22, dashed = true) {
            hideReaderKeyboard(searchField)
            createLibraryCategory()
        }, LinearLayout.LayoutParams(-2, dp(34)))
        screen.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(categoryRow)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6); bottomMargin = dp(10) })
        var gridView = preferences.getBoolean("library_grid", true)
        var sortKey = preferences.getString("library_sort", "name_asc") ?: "name_asc"
        if (sortKey !in librarySortKeys) sortKey = "name_asc"
        lateinit var refreshLibrary: (String) -> Unit
        lateinit var viewButton: Button
        viewButton = ui.button(if (gridView) "Grade" else "Lista", if (gridView) R.drawable.ic_app_grid else R.drawable.ic_app_list) {
            gridView = !gridView
            preferences.edit().putBoolean("library_grid", gridView).apply()
            hideReaderKeyboard(searchField)
            showLibrary()
        }.apply {
            contentDescription = if (gridView) "Alternar para lista" else "Alternar para grade"
        }
        lateinit var sortButton: Button
        fun sortLabel() = "Ordenar: " + if (sortKey == "name_asc") "Nome (A–Z)"
            else if (sortKey == "name_desc") "Nome (Z–A)" else librarySortLabels[librarySortKeys.indexOf(sortKey)]
        sortButton = ui.button(sortLabel(), R.drawable.ic_app_sort) {
            val choices = ui.column()
            librarySortLabels.forEachIndexed { position, label ->
                choices.addView(android.widget.RadioButton(this).apply {
                    text = label
                    isChecked = librarySortKeys[position] == sortKey
                    setTextColor(ui.ink)
                    buttonTintList = ui.choiceTint
                    minHeight = dp(44)
                    setPadding(dp(8), 0, dp(8), 0)
                    background = ui.touch(if (isChecked) ui.raised else ui.background, line = true)
                })
            }
            val dialog = ui.prompt("Ordenar biblioteca", "Escolha a ordem dos PDFs.", content = choices,
                actions = listOf(AppUi.Action("Cancelar")))
            librarySortKeys.indices.forEach { position ->
                choices.getChildAt(position).setOnClickListener {
                    sortKey = librarySortKeys[position]
                    preferences.edit().putString("library_sort", sortKey).apply()
                    sortButton.text = sortLabel()
                    refreshLibrary(searchField.text.toString())
                    dialog.dismiss()
                }
            }
        }.apply {
            textSize = 12f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val count = ui.label("", 12f, ui.muted).apply {
            setPadding(dp(7), dp(4), dp(7), dp(4))
            background = ui.shape(ui.raised, 16)
            maxLines = 1
        }
        screen.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(viewButton, LinearLayout.LayoutParams(-2, dp(36)))
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, .16f))
            addView(sortButton, LinearLayout.LayoutParams(0, dp(36), 1f))
            addView(count, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        val actions = ui.card().apply { visibility = View.GONE }
        ui.append(screen, actions, gap = 0)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(list)
        }
        libraryScroll = scroll
        screen.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        screen.addView(ui.line())
        screen.addView(ui.button("Adicionar PDF", R.drawable.ic_reader_add) {
            hideReaderKeyboard(searchField)
            pendingImportCategory = activeCategory.takeIf { categories.any { category -> category.id == it } }
            choosePdf()
        }, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(10); bottomMargin = dp(10) })
        val books = loadBooks()
        val reading = readingStats.libraryProgress()
        val memberships = if (categories.isEmpty()) emptyMap() else
            books.associate { it.id to categoryStore.membership(it.folder) }
        fun refresh(query: String) {
            list.removeAllViews()
            val visibleBooks = sortBooks(books.filter { book ->
                if (!book.title.contains(query, ignoreCase = true)) return@filter false
                if (categories.isEmpty()) return@filter true
                val membership = memberships[book.id].orEmpty()
                if (activeCategory == "default" || categories.none { it.id == activeCategory }) {
                    membership.isEmpty()
                } else activeCategory in membership
            }, sortKey)
            val total = visibleBooks.size
            count.text = if (total == 1) "1 livro" else "$total livros"
            resultsLabel.text = if (query.isBlank()) "Digite o nome de um livro"
                else "Resultados para ‘$query’ · ${count.text}"
            if (visibleBooks.isEmpty()) {
                list.addView(ui.label("Nenhum PDF encontrado", 14f, ui.muted).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, dp(32), 0, dp(24))
                })
            }
            librarySelections.retainAll(visibleBooks.map { it.id }.toSet())
            val selectedBooks = visibleBooks.filter { it.id in librarySelections }
            val selected = selectedBooks.singleOrNull()
            librarySelection = selected
            actions.visibility = if (selectedBooks.isEmpty()) View.GONE else View.VISIBLE
            actions.removeAllViews()
            if (selectedBooks.isNotEmpty()) {
                val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
                val title = if (selectedBooks.size == 1) "1 PDF selecionado" else "${selectedBooks.size} PDFs selecionados"
                header.addView(ui.label(title, 14f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
                header.addView(ui.icon(R.drawable.ic_reader_close, "Encerrar seleção") {
                    librarySelections.clear()
                    refresh(query)
                }, LinearLayout.LayoutParams(dp(36), dp(34)))
                actions.addView(header)
                val firstRow = LinearLayout(this)
                val secondRow = LinearLayout(this)
                fun action(row: LinearLayout, label: String, icon: Int, weight: Float = 1f,
                           primary: Boolean = false, danger: Boolean = false, run: () -> Unit) {
                    row.addView(ui.button(label, icon, primary = primary, action = run).apply {
                        textSize = 12f
                        maxLines = 2
                        gravity = Gravity.CENTER
                        setPadding(dp(5), 0, dp(5), 0)
                        if (danger) {
                            background = ui.touch(ui.dangerFill, 10, line = true)
                            setTextColor(Color.WHITE)
                        }
                    }, LinearLayout.LayoutParams(0, dp(41), weight).apply { marginEnd = dp(3) })
                }
                if (selected != null) {
                    action(firstRow, "Abrir", R.drawable.ic_reader_page, primary = true) { showBook(selected) }
                    action(firstRow, "Ir para a pasta", R.drawable.ic_reader_folder, 1.25f) { showBookFiles(selected) }
                    action(secondRow, "Renomear", R.drawable.ic_app_edit) { renameBook(selected) }
                    action(secondRow, "Compartilhar", R.drawable.ic_app_share, 1.25f) { shareFile(selected.pdf) }
                    action(secondRow, "Apagar", R.drawable.ic_app_trash, danger = true) { confirmDeleteBook(selected) }
                }
                action(firstRow, "Adicionar categoria", R.drawable.ic_reader_add, 1.45f) {
                    showCategoryPicker(selectedBooks)
                }
                actions.addView(firstRow)
                if (selected != null) ui.append(actions, secondRow, gap = 4)
            }
            fun bindBook(view: View, book: Book) {
                view.setOnClickListener {
                    if (librarySelections.isEmpty()) {
                        hideReaderKeyboard(searchField)
                        showBook(book)
                    }
                    else {
                        if (!librarySelections.add(book.id)) librarySelections.remove(book.id)
                        refresh(searchField.text.toString())
                    }
                }
                view.setOnLongClickListener {
                    if (!librarySelections.add(book.id)) librarySelections.remove(book.id)
                    refresh(searchField.text.toString())
                    true
                }
            }
            if (gridView) {
                for (pair in visibleBooks.chunked(2)) {
                    val gridRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    for (book in pair) {
                        val card = libraryBookCard(ui, book, reading[book.id], book.id in librarySelections, true)
                        bindBook(card, book)
                        gridRow.addView(card, LinearLayout.LayoutParams(0, -1, 1f).apply {
                            setMargins(dp(4), dp(4), dp(4), dp(4))
                        })
                    }
                    if (pair.size == 1) gridRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
                    list.addView(gridRow)
                }
            } else {
                for (book in visibleBooks) {
                    val row = libraryBookCard(ui, book, reading[book.id], book.id in librarySelections, false)
                    bindBook(row, book)
                    list.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
                }
            }
        }
        refreshLibrary = ::refresh
        searchField.watchText {
            libraryQuery = it
            refresh(it.trim())
        }
        list.setOnClickListener {
            if (librarySelections.isNotEmpty()) {
                librarySelection = null
                librarySelections.clear()
                refresh(searchField.text.toString())
            }
        }
        refresh(libraryQuery.trim())
        setContentView(screen)
        screen.requestFocus()
        if (scrollOffset != null) scroll.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(view: View, left: Int, top: Int, right: Int, bottom: Int,
                                        oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int) {
                view.removeOnLayoutChangeListener(this)
                if (libraryScroll === scroll && screenMode == "library") {
                    scroll.scrollTo(0, scrollOffset)
                    pendingLibraryOffset = null
                }
            }
        })
    }

    private fun showSettings() {
        closePanel()
        if (screenMode == "reader" || screenMode == "library") settingsReturn = screenMode
        screenMode = "settings"
        CrashReporter.markScreen(this, "settings")
        val ui = AppUi(this, darkMode())
        val (screen, content) = preferencesScreen(ui, "Configurações", ::leaveSettings)
        fun section(title: String): LinearLayout {
            content.addView(ui.label(title, 14f, ui.muted, bold = true).apply {
                setPadding(0, dp(8), 0, dp(7))
            })
            val card = ui.column().apply { background = ui.shape(ui.surface, 13) }
            content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            return card
        }
        fun row(group: LinearLayout, title: String, description: String, icon: Int,
                trailing: View? = null, action: () -> Unit) {
            if (group.childCount > 0) group.addView(ui.line(), LinearLayout.LayoutParams(-1, dp(1))
                .apply { marginStart = dp(47) })
            group.addView(ui.settingsRow(title, description, icon, trailing, action))
        }
        val audio = section("Áudio e Narração")
        row(audio, "Narração", "Motor, idioma e voz selecionada", R.drawable.ic_reader_voice) { showNarrationSettings() }
        row(audio, "Pronúncia", "Regras de pronúncia na leitura", R.drawable.ic_app_pronunciation) {
            PronunciationDialog.show(this, AppUi(this, darkMode()), library, activeBook?.folder) {
                queueStorageSync()
                queueReverSync(immediate = true)
            }
        }

        val data = section("Aplicativo e Dados")
        row(data, "Dados e Armazenamento", "Cache, PDFs e arquivos de áudio", R.drawable.ic_app_storage) { showDataSettings() }
        row(data, "Estatísticas", "Tempo de leitura e áudio ouvido", R.drawable.ic_app_stats) { showStatistics() }
        val themeSwitch = Switch(this).apply {
            contentDescription = "Modo escuro"
            isChecked = darkMode()
            thumbTintList = ColorStateList.valueOf(ui.ink)
            trackTintList = ColorStateList.valueOf(if (isChecked) ui.accent else ui.outline)
            setOnCheckedChangeListener { _, checked ->
                getPreferences(MODE_PRIVATE).edit().putBoolean("dark_mode", checked).apply()
                applySystemBarTheme()
                applyReaderTheme()
                showSettings()
            }
        }
        row(data, "Modo escuro", if (darkMode()) "Ativado" else "Desativado", R.drawable.ic_app_moon, themeSwitch) {
            themeSwitch.isChecked = !themeSwitch.isChecked
        }
        row(data, "Categorias", "Gerenciar coleções", R.drawable.ic_reader_folder) {
            categoriesReturn = "settings"
            categoryAutoAssignIds.clear()
            showCategories()
        }

        val system = section("Comunicação e Sistema")
        row(system, "Mensagens", "Notificações e avisos", R.drawable.ic_app_messages) { showMessages() }
        row(system, "Relatórios de falha", "Consultar e compartilhar relatórios", R.drawable.ic_app_report) { showCrashReports() }
        if (getPreferences(MODE_PRIVATE).getBoolean("developer_options", false)) {
            row(system, "Opções de desenvolvedor", "Configurações avançadas", R.drawable.ic_app_code) { showDeveloperOptions() }
        }
        row(system, "Sobre", "Versão ${installedVersion()} · Licenças", R.drawable.ic_app_info) { showAbout() }
        setContentView(screen)
    }

    private fun preferencesScreen(ui: AppUi, title: String, back: () -> Unit): Pair<LinearLayout, LinearLayout> {
        val screen = ui.column().apply { setBackgroundColor(ui.background) }
        screen.addView(ui.header(title, back), LinearLayout.LayoutParams(-1, dp(63)))
        screen.addView(ui.line())
        val content = ui.column().apply { setPadding(dp(15), dp(8), dp(15), dp(14)) }
        screen.addView(ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        return screen to content
    }

    @Suppress("DEPRECATION")
    private fun applySystemBarTheme() {
        val dark = darkMode()
        val ui = AppUi(this, dark)
        window.statusBarColor = ui.background
        val light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
        window.decorView.windowInsetsController?.setSystemBarsAppearance(if (dark) 0 else light, light)
    }

    private fun showNarrationSettings() {
        screenMode = "narration_settings"
        val ui = AppUi(this, darkMode())
        val (screen, content) = preferencesScreen(ui, "Narração") { showSettings() }
        content.addView(ui.label("Configurações de áudio e voz", 14f, ui.muted).apply {
            setPadding(0, dp(10), 0, dp(5))
        })
        fun card(title: String, summary: String, icon: Int, trailing: View? = null, action: () -> Unit) {
            content.addView(ui.settingsRow(title, summary, icon, trailing, action).apply {
                background = ui.touch(ui.surface, radius = 13, line = true)
                minimumHeight = dp(72)
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        }
        val online = edgeVoiceSelected()
        card("Motor de narração", if (online) "Edge TTS (online)" else "Android (offline)",
            R.drawable.ic_app_engine) { chooseNarrationEngine() }
        card("Idioma das vozes", languageLabel(currentLanguage()), R.drawable.ic_app_language) { chooseLanguage() }
        val voiceId = currentVoice().removePrefix(EdgeTts.PREFIX)
        val preview = ui.button("Ouvir", R.drawable.ic_reader_play, radius = 18) { previewVoice(online, voiceId) }.apply {
            layoutParams = LinearLayout.LayoutParams(-2, dp(36))
        }
        card("Voz da narração", voiceId, R.drawable.ic_reader_voice, preview) { chooseVoice() }

        val tuning = ui.column().apply {
            background = ui.shape(ui.surface, radius = 13, line = true)
            setPadding(dp(13), dp(10), dp(13), dp(10))
        }
        fun valueForSpeed(position: Int) = if (position <= 10) .5f + position * .05f
            else 1f + (position - 10) * .1f
        val speedPosition = if (playbackSpeed <= 1f) ((playbackSpeed - .5f) * 20).roundToInt()
            else 10 + ((playbackSpeed - 1f) * 10).roundToInt()
        narrationSlider(ui, tuning, "Velocidade da voz", speedPosition, "Desacelerar", "Acelerar",
            ::valueForSpeed, { setPlaybackTuning(speed = it) })
        narrationSlider(ui, tuning, "Tom da voz", ((playbackPitch - .5f) * 20).roundToInt(),
            "Grave", "Agudo", { .5f + it * .05f }, { setPlaybackTuning(pitch = it) })
        content.addView(tuning, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12); bottomMargin = dp(12) })
        if (!online) content.addView(ui.button("Instalar mais vozes no Android", R.drawable.ic_app_download) {
            try {
                startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))
            } catch (_: Exception) {
                AlertDialog.Builder(this).setTitle("Instalar vozes")
                    .setMessage("Abra as Configurações do celular, depois Acessibilidade → Conversão de texto em voz → Instalar dados de voz. Escolha o idioma e instale as vozes desejadas.")
                    .setPositiveButton("Entendi", null).show()
            }
        }.apply { setTextColor(ui.accentInk) }, LinearLayout.LayoutParams(-1, dp(45)))
        setContentView(screen)
    }

    private fun narrationSlider(ui: AppUi, parent: LinearLayout, name: String, initial: Int,
                                low: String, high: String, toValue: (Int) -> Float, onChange: (Float) -> Unit) {
        fun title(value: Float) = "$name (${String.format(Locale.forLanguageTag("pt-BR"), "%.2f", value)}×)"
        val label = ui.label(title(toValue(initial.coerceIn(0, 20))), 16f).apply {
            setPadding(0, dp(5), 0, 0)
        }
        parent.addView(label)
        parent.addView(SeekBar(this).apply {
            max = 20
            progress = initial.coerceIn(0, max)
            contentDescription = name
            progressTintList = ColorStateList.valueOf(ui.accent)
            progressBackgroundTintList = ColorStateList.valueOf(ui.outline)
            thumbTintList = ColorStateList.valueOf(ui.accent)
            setPadding(dp(6), 0, dp(6), 0)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val value = toValue(progress)
                    label.text = title(value)
                    onChange(value)
                }
            })
        }, LinearLayout.LayoutParams(-1, dp(40)))
        parent.addView(LinearLayout(this).apply {
            addView(ui.label(low, 12f, ui.muted), LinearLayout.LayoutParams(0, -2, 1f))
            addView(ui.label(high, 12f, ui.muted))
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(5) })
    }

    private fun chooseNarrationEngine() {
        val online = edgeVoiceSelected()
        AppUi(this, darkMode()).showChoices("Motor de narração", "Selecione o sintetizador de voz para leitura",
            listOf(AppUi.Choice("Android · offline", "Usa as vozes instaladas no dispositivo.", "Offline"),
                AppUi.Choice("Edge TTS · requer internet", "Envia os trechos ao serviço de voz do Microsoft Edge.", "Online")),
            if (online) 1 else 0) { index ->
            val edge = index == 1
            if (edge != online) {
                getPreferences(MODE_PRIVATE).edit().putString("tts_engine", if (edge) "edge" else "android").apply()
                applyVoiceSelection()
            }
        }
    }

    private fun applyVoiceSelection() {
        clearVoicePreview()
        mediaController?.pause()
        mediaController?.clearMediaItems()
        reloadTimelineForVoice()
        showNarrationSettings()
    }

    private fun durationLabel(millis: Long): String {
        val minutes = millis / 60_000
        return when {
            minutes >= 60 -> "${minutes / 60}h ${minutes % 60}min"
            minutes > 0 -> "${minutes}min"
            else -> "${millis / 1000}s"
        }
    }

    private fun showStatistics() {
        flushReadingTime()
        screenMode = "statistics"
        val books = loadBooks()
        val history = readingStats.snapshot(books.map { it.id }.toSet())
        val ui = AppUi(this, darkMode())
        val (screen, content) = preferencesScreen(ui, "Estatísticas") { showSettings() }
        val numbers = java.text.NumberFormat.getIntegerInstance(Locale.forLanguageTag("pt-BR"))
        fun cell(value: String, caption: String, resource: Int, compact: Boolean): View = ui.card().apply {
            val icon = ImageView(this@MainActivity).apply {
                setImageResource(resource)
                setColorFilter(ui.accentInk)
            }
            val valueLabel = ui.label(value, 23f, bold = true)
            if (compact) {
                addView(LinearLayout(this@MainActivity).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(icon, LinearLayout.LayoutParams(dp(21), dp(21)).apply { marginEnd = dp(8) })
                    addView(valueLabel)
                })
            } else {
                addView(icon, LinearLayout.LayoutParams(dp(24), dp(24)))
                ui.append(this, valueLabel, gap = 6)
            }
            addView(ui.label(caption, 13f, ui.muted))
        }
        fun pair(left: View, right: View) {
            ui.append(content, LinearLayout(this).apply {
                addView(left, LinearLayout.LayoutParams(0, -1, 1f).apply { marginEnd = dp(10) })
                addView(right, LinearLayout.LayoutParams(0, -1, 1f))
            })
        }
        ui.append(content, ui.heading("Visão geral"))
        pair(cell(numbers.format(books.size), "Na biblioteca", R.drawable.ic_reader_library, false),
            cell(durationLabel(history.readingMs), "Duração total de leitura", R.drawable.ic_app_clock, false))
        pair(cell(durationLabel(history.narrationMs), "Duração de narração", R.drawable.ic_reader_voice, false),
            cell(numbers.format(history.completed), "Itens completos", R.drawable.ic_app_trophy, false))
        ui.append(content, ui.heading("Itens"), gap = 20)
        val exports = books.count { book ->
            File(book.folder, "exports").listFiles()?.any { it.extension.equals("mp3", true) } == true
        }
        pair(cell(numbers.format(history.started), "Iniciados", R.drawable.ic_reader_library, true),
            cell(numbers.format(exports), "Narração local", R.drawable.ic_reader_voice, true))
        pair(cell(numbers.format(books.sumOf { it.pageCount }), "Páginas", R.drawable.ic_reader_page, true),
            cell(numbers.format(history.pagesRead), "Páginas lidas", R.drawable.ic_app_check, true))
        val booksById = books.associateBy { it.id }
        ui.append(content, ui.card().apply {
            addView(ui.heading("Atividade dos últimos 7 dias"))
            val total = history.activityDays.sumOf { it.totalMs }
            addView(ui.label(if (total > 0) "Neste aparelho · ${durationLabel(total)} de leitura e narração"
                else "Neste aparelho", 13f, ui.muted))
            val peak = (history.activityDays.maxOfOrNull { it.totalMs } ?: 0L).coerceAtLeast(1L)
            ui.append(this, LinearLayout(this@MainActivity).apply {
                for (day in history.activityDays) {
                    val label = day.date.format(DateTimeFormatter.ofPattern("dd/MM"))
                    addView(ui.column().apply {
                        gravity = Gravity.CENTER
                        minimumHeight = dp(58)
                        background = ui.touch()
                        contentDescription = "$label · ${day.books.size} obras · ${durationLabel(day.totalMs)}"
                        isFocusable = true
                        setOnClickListener { showActivityDay(ui, day, booksById) }
                        addView(FrameLayout(this@MainActivity).apply {
                            background = ui.shape(ui.raised, 6)
                            if (day.books.isNotEmpty()) {
                                val height = (day.totalMs.toDouble() / peak * 33).toInt().coerceAtLeast(3)
                                addView(View(this@MainActivity).apply {
                                    background = ui.shape(ui.accent, 6)
                                }, FrameLayout.LayoutParams(-1, dp(height), Gravity.BOTTOM))
                            }
                        }, LinearLayout.LayoutParams(dp(13), dp(33)))
                        addView(ui.label(label, 10f, ui.muted))
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                }
            })
        }, gap = 17)
        setContentView(screen)
    }

    private fun showActivityDay(ui: AppUi, day: ReadingStats.ActivityDay, booksById: Map<String, Book>) {
        screenMode = "statistics_day"
        val (screen, body) = preferencesScreen(ui, "Atividade do dia", ::showStatistics)
        val date = day.date.format(DateTimeFormatter.ofPattern("dd 'de' MMMM 'de' yyyy", Locale.forLanguageTag("pt-BR")))
        ui.append(body, ui.label(date, 23f, bold = true))
        fun times(reading: Long, narration: Long) =
            "Leitura: ${durationLabel(reading)} · Narração: ${durationLabel(narration)}"
        if (day.books.isEmpty()) {
            ui.append(body, ui.label("Nenhuma atividade registrada neste dia.", 14f, ui.muted))
        } else {
            ui.append(body, ui.label(times(day.readingMs, day.narrationMs), 14f, ui.muted))
        }
        val entries = day.books.sortedByDescending { it.readingMs + it.narrationMs }
        val narrationProgress = mutableListOf<Triple<Book, ReadingStats.DailyBook, TextView>>()
        for (entry in entries) {
            val book = booksById[entry.bookId] ?: continue
            val progress = ui.label("", 13f, ui.accentInk, bold = true)
            displayDailyProgress(progress, entry, book, 0L)
            if (entry.narrationMediaMs > 0) narrationProgress.add(Triple(book, entry, progress))
            ui.append(body, ui.card().apply {
                addView(LinearLayout(this@MainActivity).apply {
                    gravity = Gravity.TOP
                    addView(bookCover(ui, book), LinearLayout.LayoutParams(dp(60), dp(84)).apply { marginEnd = dp(12) })
                    addView(ui.column().apply {
                        addView(ui.label(book.title, 16f, bold = true))
                        ui.append(this, ui.label(times(entry.readingMs, entry.narrationMs), 13f, ui.muted), gap = 5)
                        entry.pagesRead?.let { count ->
                            ui.append(this, ui.label("$count / ${book.pageCount} páginas lidas", 13f, ui.muted), gap = 3)
                        }
                        ui.append(this, progress, gap = 5)
                        if (entry.startedThatDay || entry.completedThatDay) {
                            val tags = LinearLayout(this@MainActivity)
                            fun tag(label: String) {
                                tags.addView(ui.label(label, 12f, ui.accentInk, bold = true).apply {
                                    background = ui.shape(ui.raised, 12)
                                    setPadding(dp(8), dp(4), dp(8), dp(4))
                                }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(5) })
                            }
                            if (entry.startedThatDay) tag("Iniciado")
                            if (entry.completedThatDay) tag("Completo")
                            ui.append(this, tags, gap = 6)
                        }
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                })
            })
        }
        setContentView(screen)
        if (narrationProgress.isNotEmpty()) io.execute {
            val estimates = narrationProgress.map { (book, _, _) -> DurationTimeline.cachedTotalMs(book.folder) }
            runOnUiThread {
                if (!screen.isAttachedToWindow) return@runOnUiThread
                narrationProgress.forEachIndexed { index, (book, entry, progress) ->
                    displayDailyProgress(progress, entry, book, estimates[index])
                }
            }
        }
    }

    private fun displayDailyProgress(view: TextView, activity: ReadingStats.DailyBook, book: Book, totalMs: Long) {
        val progress = activity.progress(book.pageCount, totalMs)
        view.text = if (progress == null) "Progresso do dia indisponível neste registro."
            else if (progress.byNarration) "${progress.percent}% no dia pela narração · ~${durationLabel(totalMs)} no total"
            else "${progress.percent}% no dia pela leitura"
    }

    private fun formatBytes(bytes: Long): String {
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var amount = bytes.coerceAtLeast(0).toDouble()
        var unit = 0
        while (amount >= 1024 && unit < units.lastIndex) { amount /= 1024; unit++ }
        return if (unit == 0) "${amount.toLong()} B" else String.format(Locale.getDefault(), "%.1f %s", amount, units[unit])
    }

    private fun lastBackupDescription(): String {
        val at = backup.lastBackupAt()
        if (at == 0L) return "Nenhum backup criado ainda"
        val elapsed = (System.currentTimeMillis() - at).coerceAtLeast(0L)
        if (elapsed >= 24 * 60 * 60 * 1000L) return "Último backup: " +
            DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm", Locale.getDefault())
                .format(Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()))
        val seconds = elapsed / 1000
        return "Último backup há " + when {
            seconds < 60 -> "$seconds segundos"
            seconds < 3600 -> "${seconds / 60} minutos"
            else -> "${seconds / 3600} horas e ${(seconds % 3600) / 60} minutos"
        }
    }

    private fun showDataSettings() {
        screenMode = "data_settings"
        val ui = AppUi(this, darkMode())
        val (screen, content) = preferencesScreen(ui, "Dados e Armazenamento") { showSettings() }
        val locationCard = ui.card()
        locationCard.addView(ui.heading("Local de armazenamento", R.drawable.ic_reader_folder))
        val path = location.label()
        ui.append(locationCard, LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = ui.shape(ui.background, 8, line = true)
            addView(ui.label(path, 12f).apply {
                typeface = android.graphics.Typeface.MONOSPACE
                setPadding(dp(10), dp(6), 0, dp(6))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(ui.icon(R.drawable.ic_app_copy, "Copiar local de armazenamento") { copyText("Local de armazenamento", path) },
                LinearLayout.LayoutParams(dp(43), dp(43)))
        })
        ui.append(locationCard, ui.button("Alterar pasta de armazenamento", line = false) {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }, chooseStorageRequest)
        }.apply { setTextColor(ui.accentInk); gravity = Gravity.START or Gravity.CENTER_VERTICAL }, 40, 4)
        ui.append(content, locationCard)

        val backupCard = ui.card()
        backupCard.addView(ui.heading("Backup"))
        ui.append(backupCard, LinearLayout(this).apply {
            addView(ui.button("Criar backup", R.drawable.ic_app_download) {
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/zip"
                    putExtra(Intent.EXTRA_TITLE, "Rever-backup-${System.currentTimeMillis()}.zip")
                }, createBackupRequest)
            }, LinearLayout.LayoutParams(0, dp(47), 1f).apply { marginEnd = dp(8) })
            addView(ui.button("Restaurar backup", R.drawable.ic_app_refresh) {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/zip"
                }, restoreBackupRequest)
            }, LinearLayout.LayoutParams(0, dp(47), 1f))
        })
        val frequencies = listOf(0L to "Desligado", 6L to "A cada 6h", 12L to "A cada 12h",
            24L to "Diariamente", 48L to "A cada 2 dias", 168L to "Semanalmente")
        val selected = frequencies.indexOfFirst { it.first == backup.frequencyHours() }.takeIf { it >= 0 } ?: 2
        ui.append(backupCard, ui.settingsRow("Frequência de backup automático", frequencies[selected].second,
            R.drawable.ic_app_clock) {
            ui.showChoices("Frequência de backup automático", "",
                frequencies.map { (hours, label) ->
                    AppUi.Choice(label, if (hours == 0L) "Não fazer backup automático" else "")
                }, selected, centered = true) { index ->
                if (index != selected) backup.setFrequency(frequencies[index].first)
                showDataSettings()
            }
        }.apply { background = ui.touch(ui.surface, line = true) })
        ui.append(backupCard, ui.label(lastBackupDescription() + " · Downloads/Rever/Backups", 12f, ui.muted))
        ui.append(content, backupCard, gap = 13)

        val usage = ui.card()
        usage.addView(ui.settingsRow("Uso de armazenamento", "Ver espaço ocupado por PDF", R.drawable.ic_app_storage) {
            showStorageUsage()
        })
        val bar = LinearLayout(this).apply {
            background = ui.shape(ui.raised, 12)
            clipToOutline = true
        }
        ui.append(usage, bar, 15)
        val legend = ui.column()
        ui.append(usage, legend)
        ui.append(content, usage, gap = 13)

        val cache = ui.card()
        cache.addView(ui.heading("Cache"))
        ui.append(cache, ui.button("Limpar o cache dos PDFs", R.drawable.ic_app_trash) {
            ui.confirm("Limpar o cache dos PDFs?",
                "Os arquivos temporários serão removidos e poderão ser recriados quando necessário.", "Limpar cache", R.drawable.ic_app_trash) {
                io.execute {
                    val removed = pdfCacheFiles().map { it.deleteRecursively() }.all { it }
                    runOnUiThread {
                        viewer.clearRenderCache()
                        Toast.makeText(this, if (removed) "Cache limpo." else "Parte do cache não pôde ser limpa.",
                            Toast.LENGTH_LONG).show()
                        if (screenMode == "data_settings") showDataSettings()
                    }
                }
            }
        }, 44)
        val cacheSize = ui.label("Calculando cache…", 12f, ui.muted)
        ui.append(cache, cacheSize)
        ui.append(content, cache, gap = 13)
        setContentView(screen)
        io.execute {
            val stat = StatFs(Environment.getDataDirectory().path)
            val total = stat.totalBytes.coerceAtLeast(1L)
            val available = stat.availableBytes.coerceIn(0L, total)
            val external = try { location.primaryDeviceBytes() } catch (_: Exception) { 0L }
            val own = (directorySize(filesDir) + directorySize(cacheDir) + external).coerceIn(0L, total - available)
            val cacheBytes = pdfCacheFiles().sumOf(::directorySize)
            runOnUiThread {
                if (!screen.isAttachedToWindow) return@runOnUiThread
                cacheSize.text = "Em cache: ${formatBytes(cacheBytes)}"
                val parts = listOf(Triple(own, "Rever", ui.accent),
                    Triple(total - available - own, "Outros dados", 0xFF526170.toInt()),
                    Triple(available, "Disponível", 0xFF31C39A.toInt()))
                for ((bytes, label, color) in parts) {
                    if (bytes > 0) bar.addView(View(this).apply { setBackgroundColor(color) },
                        LinearLayout.LayoutParams(0, -1, bytes.toFloat()))
                    legend.addView(LinearLayout(this).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        addView(View(this@MainActivity).apply { background = ui.shape(color, 8) },
                            LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(8) })
                        addView(ui.label("$label · ${formatBytes(bytes)}", 13f))
                    }, LinearLayout.LayoutParams(-1, dp(25)))
                }
            }
        }
    }

    private fun copyText(label: String, value: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, value))
    }

    private data class BookStorage(
        val book: Book, val pdf: Long, val offline: Long, val exports: Long, val other: Long, val copy: Long
    ) {
        val total: Long get() = pdf + offline + exports + other + copy
    }

    private fun showStorageUsage() {
        screenMode = "storage_usage"
        val ui = AppUi(this, darkMode())
        val (screen, content) = preferencesScreen(ui, "Uso de armazenamento", ::showDataSettings)
        val summary = ui.label("Calculando espaço ocupado…", 14f, ui.muted)
        ui.append(content, summary)
        setContentView(screen)
        io.execute {
            val books = loadBooks()
            val copies = runCatching { location.libraryCopyBytes() }
            val sizes = books.map { book ->
                val pdf = book.pdf.length()
                val offline = directorySize(File(book.folder, "audio"))
                val exports = directorySize(File(book.folder, "exports"))
                val other = (directorySize(book.folder) - pdf - offline - exports).coerceAtLeast(0)
                BookStorage(book, pdf, offline, exports, other, copies.getOrNull()?.get(book.folder.name) ?: 0)
            }.sortedByDescending { it.total }
            runOnUiThread {
                if (!screen.isAttachedToWindow) return@runOnUiThread
                summary.text = if (sizes.isEmpty()) "Sua biblioteca está vazia."
                    else "${sizes.size} PDFs · ${formatBytes(sizes.sumOf { it.total })} no total"
                if (copies.isFailure) ui.append(content, ui.label(
                    "A cópia na pasta selecionada está indisponível. Os valores mostram os arquivos locais.",
                    13f, ui.muted), gap = 6)
                for (item in sizes) {
                    val detail = listOf(
                        "PDF" to item.pdf, "Narração offline" to item.offline, "MP3 exportados" to item.exports,
                        "Outros arquivos" to item.other, "Cópia na pasta selecionada" to item.copy
                    ).filter { it.second > 0 }.joinToString("\n") { (label, bytes) -> "$label · ${formatBytes(bytes)}" }
                    val card = ui.card()
                    card.addView(LinearLayout(this).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        addView(bookCover(ui, item.book), LinearLayout.LayoutParams(dp(48), dp(64)).apply {
                            marginEnd = dp(12)
                        })
                        addView(ui.column().apply {
                            addView(ui.label(item.book.title, 16f, bold = true))
                            ui.append(this, ui.label(formatBytes(item.total), 16f, ui.accentInk, bold = true), gap = 3)
                            if (detail.isNotEmpty()) ui.append(this, ui.label(detail, 13f, ui.muted), gap = 5)
                        }, LinearLayout.LayoutParams(0, -2, 1f))
                    })
                    ui.append(content, card, gap = 10)
                }
            }
        }
    }

    private fun directorySize(file: File): Long = if (file.isFile) file.length()
        else file.listFiles()?.sumOf(::directorySize) ?: 0L

    private fun pdfCacheFiles(): List<File> = cacheDir.listFiles()?.filter {
        it.name != "updates" && !it.name.startsWith("restore-")
    } ?: emptyList()

    private fun showCategoryPicker(books: List<Book>) {
        val categories = categoryStore.all()
        if (categories.isEmpty()) {
            categoriesReturn = "library"
            categoryAutoAssignIds.clear()
            categoryAutoAssignIds.addAll(books.map { it.id })
            showCategories()
            return
        }
        val memberships = books.map { categoryStore.membership(it.folder) }
        val checked = BooleanArray(categories.size) { index ->
            memberships.all { categories[index].id in it }
        }
        val changed = BooleanArray(categories.size)
        val ui = AppUi(this, darkMode())
        val choices = ui.column()
        categories.forEachIndexed { index, category ->
            ui.append(choices, ui.check(category.name, checked[index]).apply {
                setOnCheckedChangeListener { _, enabled ->
                    checked[index] = enabled
                    changed[index] = true
                }
            }, gap = 4)
        }
        val title = books.singleOrNull()?.title ?: "${books.size} PDFs selecionados"
        ui.prompt("Adicionar categoria", title, content = choices,
            actions = listOf(AppUi.Action("Cancelar"), AppUi.Action("Salvar", primary = true) { dialog ->
                try {
                    books.forEach { book ->
                        val ids = categoryStore.membership(book.folder).toMutableSet()
                        categories.indices.filter { changed[it] }.forEach { index ->
                            if (checked[index]) ids.add(categories[index].id)
                            else ids.remove(categories[index].id)
                        }
                        categoryStore.assign(book.folder, ids)
                    }
                    librarySelections.clear()
                    librarySelection = null
                    val firstAdded = categories.indices.firstOrNull { changed[it] && checked[it] }
                    if (firstAdded != null) {
                        getPreferences(MODE_PRIVATE).edit()
                            .putString("library_category", categories[firstAdded].id).apply()
                    }
                    dialog.dismiss()
                    showLibrary()
                } catch (error: Exception) {
                    Toast.makeText(this, error.message ?: "Falha ao salvar categorias", Toast.LENGTH_LONG).show()
                }
            }))
    }

    private fun showCategories() {
        queueStorageSync()
        screenMode = "categories"
        val ui = AppUi(this, darkMode())
        val (screen, content) = preferencesScreen(ui, "Editar categorias", ::leaveCategories)
        ui.append(content, ui.label("Gerencie e reordene as categorias da biblioteca", 14f, ui.muted))
        val categories = categoryStore.all()
        val counts = mutableMapOf<String, Int>()
        for (book in loadBooks()) {
            categoryStore.membership(book.folder).forEach { id -> counts[id] = counts.getOrDefault(id, 0) + 1 }
        }
        fun move(category: BookCategory, destination: Int) {
            val current = categoryStore.all().indexOfFirst { it.id == category.id }
            if (current < 0 || current == destination) return
            categoryStore.move(category.id, destination - current)
            showCategories()
        }
        categories.forEachIndexed { index, category ->
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(8), dp(6), dp(8))
                background = ui.shape(ui.surface, 12, line = true)
            }
            val drag = ui.icon(R.drawable.ic_app_drag, "Arrastar ${category.name}") {}
            drag.setOnLongClickListener {
                categories.size > 1 && it.startDragAndDrop(null, View.DragShadowBuilder(row), category, 0)
            }
            row.addView(drag, LinearLayout.LayoutParams(dp(38), dp(44)))
            row.addView(ui.column().apply {
                addView(ui.label(category.name, 15f))
                val count = counts[category.id] ?: 0
                addView(ui.label(if (count == 1) "1 livro" else "$count livros", 12f, ui.muted))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            fun action(icon: Int, description: String, color: Int, enabled: Boolean = true, click: () -> Unit) {
                row.addView(ui.icon(icon, description, click).apply {
                    isEnabled = enabled
                    alpha = if (enabled) 1f else .4f
                    setColorFilter(color)
                    background = ui.touch(ui.raised, 7, line = true)
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }, LinearLayout.LayoutParams(dp(37), dp(42)).apply { marginStart = dp(3) })
            }
            action(R.drawable.ic_app_edit, "Editar ${category.name}", ui.accentInk) { showCategoryDialog(category) }
            action(R.drawable.ic_app_trash, "Excluir ${category.name}", 0xFFED7379.toInt()) {
                ui.confirm("Excluir ${category.name}?",
                    "Os PDFs dessa categoria voltarão para Padrão se não pertencerem a outra categoria.", "Excluir categoria", R.drawable.ic_app_trash) {
                    try {
                        categoryStore.delete(category.id)
                        showCategories()
                    } catch (error: Exception) {
                        Toast.makeText(this, error.message ?: "Falha ao excluir categoria", Toast.LENGTH_LONG).show()
                    }
                }
            }
            action(R.drawable.ic_reader_up, "Mover ${category.name} para cima", ui.ink, index > 0) { move(category, index - 1) }
            action(R.drawable.ic_reader_down, "Mover ${category.name} para baixo", ui.ink, index < categories.lastIndex) {
                move(category, index + 1)
            }
            row.setOnDragListener { _, event ->
                val source = event.localState as? BookCategory ?: return@setOnDragListener false
                when (event.action) {
                    DragEvent.ACTION_DRAG_ENTERED -> row.background = ui.shape(ui.raised, 12, line = true)
                    DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED ->
                        row.background = ui.shape(ui.surface, 12, line = true)
                    DragEvent.ACTION_DROP -> move(source, index)
                }
                true
            }
            ui.append(content, row, gap = 13)
        }
        if (categories.size > 1) ui.append(content, ui.label("Segure a alça e arraste ou use as setas para reordenar.", 13f, ui.muted))
        ui.append(content, ui.button("Nova categoria", R.drawable.ic_reader_add, dashed = true) {
            showCategoryDialog(null)
        }, 48, 14)
        val footer = LinearLayout(this).apply {
            gravity = Gravity.END
            setPadding(dp(14), dp(8), dp(14), dp(14))
            addView(ui.button("Adicionar", R.drawable.ic_reader_add, primary = true) { showCategoryDialog(null) },
                LinearLayout.LayoutParams(-2, dp(46)))
        }
        screen.addView(footer)
        setContentView(screen)
    }

    private fun showCategoryDialog(existing: BookCategory?) {
        val ui = AppUi(this, darkMode())
        val input = ui.field(hint = "Ex.: Leituras de estudo", value = existing?.name.orEmpty())
        val title = if (existing == null) "Nova categoria" else "Editar categoria"
        val icon = if (existing == null) R.drawable.ic_reader_add else R.drawable.ic_app_edit
        val action = if (existing == null) "Adicionar" else "Salvar"
        ui.prompt(title, icon = icon, centered = true, content = ui.labeledField("Nome da categoria", input),
            actions = listOf(AppUi.Action("Cancelar"), AppUi.Action(action, primary = true) { dialog ->
                try {
                    if (existing == null) {
                        val added = categoryStore.add(input.text.toString())
                        for (id in categoryAutoAssignIds) {
                            val folder = File(library, id)
                            if (File(folder, "book.json").isFile) {
                                categoryStore.assign(folder, categoryStore.membership(folder) + added.id)
                            }
                        }
                        if (categoryAutoAssignIds.isNotEmpty()) getPreferences(MODE_PRIVATE).edit()
                            .putString("library_category", added.id).apply()
                    } else categoryStore.rename(existing.id, input.text.toString())
                    dialog.dismiss()
                    showCategories()
                } catch (error: Exception) {
                    input.error = error.message ?: "Nome inválido"
                }
            }))
    }

    private fun leaveCategories() {
        categoryAutoAssignIds.clear()
        if (categoriesReturn == "settings") {
            screenMode = "settings"
            showSettings()
        } else showLibrary()
    }

    private fun leaveSettings() {
        if (settingsReturn == "reader" && activeBook != null) {
            screenMode = "reader"
            CrashReporter.markScreen(this, "reader", activeBook?.id, currentPage)
            setContentView(root)
            showPageControls()
        } else showLibrary()
    }

    private fun applyReaderTheme() {
        viewer.setDarkMode(darkMode())
    }

    private fun showAbout() {
        screenMode = "about"
        val ui = AppUi(this, darkMode())
        val (screen, content) = preferencesScreen(ui, "Sobre") { showSettings() }
        val identity = ui.column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(16), 0, dp(8))
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.rever)
                contentDescription = "Ícone do Rever"
            }, LinearLayout.LayoutParams(dp(104), dp(104)))
            addView(ui.label("Rever", 24f, bold = true), LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
        }
        content.addView(identity)
        ui.append(content, ui.line(), height = 1, gap = 6)
        val version = installedVersion()
        val releaseDate = assets.open("release-date.txt").bufferedReader().use { it.readText().trim() }
        val date = java.time.LocalDate.parse(releaseDate).format(DateTimeFormatter.ofPattern("dd/MM/yyyy"))
        content.addView(ui.label("Versão", 14f, ui.muted).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(9), 0, dp(3))
        }, LinearLayout.LayoutParams(-1, -2))
        content.addView(ui.label("stable $version ($date)", 16f).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        }, LinearLayout.LayoutParams(-1, -2))
        fun link(title: String, detail: String, icon: Int, action: () -> Unit): View =
            ui.settingsRow(title, detail, icon, action = action).apply {
                background = ui.touch(ui.surface, line = true)
                ui.append(content, this)
            }
        link("Procurar atualizações", "Verificar se há nova versão disponível", R.drawable.ic_app_refresh) {
            checkForUpdates(manual = true)
        }
        link("O que há de novo", "Notas de versão e melhorias", R.drawable.ic_app_star, ::showChangelog)
        link("Ir para repositório", "Código-fonte e documentação", R.drawable.ic_app_code) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(updateManager.repositoryUrl)))
        }
        val aboutRever = link("Sobre o Rever", "Informações sobre o aplicativo", R.drawable.ic_app_info) {
            if (!developerUnlocked) showReadme()
            developerUnlocked = false
        }
        val unlockDeveloper = Runnable {
            if (!getPreferences(MODE_PRIVATE).getBoolean("developer_options", false)) {
                getPreferences(MODE_PRIVATE).edit().putBoolean("developer_options", true).apply()
                Toast.makeText(this, "Opções de desenvolvedor habilitadas em Configurações.", Toast.LENGTH_LONG).show()
            }
            developerUnlocked = true
        }
        aboutRever.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    developerUnlocked = false
                    developerHandler.postDelayed(unlockDeveloper, 15_000)
                }
                MotionEvent.ACTION_MOVE -> {
                    val limit = ViewConfiguration.get(this).scaledTouchSlop
                    if (event.x < -limit || event.y < -limit ||
                        event.x > view.width + limit || event.y > view.height + limit)
                        developerHandler.removeCallbacks(unlockDeveloper)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> developerHandler.removeCallbacks(unlockDeveloper)
            }
            false
        }
        setContentView(screen)
        io.execute {
            val release = try { updateManager.current(version) } catch (_: Exception) { null }
            if (release != null && release.notes.isNotBlank()) getPreferences(MODE_PRIVATE).edit()
                .putString("current_changelog_version", version)
                .putString("current_changelog_body", release.notes).apply()
        }
    }

    private fun showReadme() {
        val readme = try { assets.open("README.md").bufferedReader().use { it.readText() } }
            catch (_: Exception) { "Rever — leitor de PDF com narração do Android." }
        val ui = AppUi(this, darkMode())
        ui.prompt("Sobre o Rever", "Leitor de PDFs com narração", content = ui.document(readme))
    }

    private fun showDeveloperOptions() {
        screenMode = "developer_options"
        val ui = AppUi(this, darkMode())
        val (screen, content) = preferencesScreen(ui, "Opções de desenvolvedor") { showSettings() }
        val connection = ui.card()
        connection.addView(ui.heading("Sincronização privada com o Rever do PC via Tailscale Serve"))
        ui.append(connection, ui.label("O PC precisa estar ligado e com o serviço ativo.", 13f, ui.muted), gap = 5)
        val prefs = getPreferences(MODE_PRIVATE)
        fun input(label: String, key: String, inputTypeValue: Int) = EditText(this).apply {
            hint = label
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or inputTypeValue
            setText(prefs.getString(key, ""))
            setTextColor(ui.ink)
            setHintTextColor(ui.muted)
            textSize = 14f
            setPadding(dp(10), 0, dp(8), 0)
        }
        val endpoint = input("https://seu-pc.sua-tailnet.ts.net", "rever_sync_endpoint", InputType.TYPE_TEXT_VARIATION_URI)
        val token = input("Token exibido no PC", "rever_sync_token", InputType.TYPE_TEXT_VARIATION_PASSWORD)
        ui.append(connection, LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = ui.shape(ui.background, 9, line = true)
            addView(endpoint, LinearLayout.LayoutParams(0, dp(44), 1f))
            endpoint.background = null
            addView(ui.icon(R.drawable.ic_app_copy, "Copiar endereço do PC") {
                copyText("Endereço do PC", endpoint.text.toString().trim())
            }, LinearLayout.LayoutParams(dp(43), dp(44)))
        })
        ui.append(connection, token.apply { background = ui.shape(ui.background, 9, line = true) }, 44)
        fun save() {
            prefs.edit().putString("rever_sync_endpoint", endpoint.text.toString().trim())
                .putString("rever_sync_token", token.text.toString().trim()).apply()
        }
        ui.append(connection, ui.button("Salvar conexão", R.drawable.ic_app_check) {
            save()
            Toast.makeText(this, "Conexão salva.", Toast.LENGTH_SHORT).show()
        }, 44)
        val autoSync = Switch(this).apply {
            text = "Sincronização automática"
            setTextColor(ui.ink)
            setPadding(dp(8), 0, dp(7), 0)
            background = ui.shape(ui.surface, 10, line = true)
            isChecked = prefs.getBoolean("rever_sync_enabled", false)
            trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(ui.accent, ui.outline))
            setOnCheckedChangeListener { _, enabled ->
                save()
                prefs.edit().putBoolean("rever_sync_enabled", enabled).apply()
                reverSyncHandler.removeCallbacks(reverSyncPoll)
                if (enabled) {
                    queueReverSync(immediate = true)
                    reverSyncHandler.postDelayed(reverSyncPoll, 60_000)
                } else {
                    reverSyncHandler.removeCallbacks(scheduledReverSync)
                    pendingReverPublish = false
                }
            }
        }
        ui.append(connection, autoSync, 55)
        ui.append(content, connection)
        val scope = ui.card()
        scope.addView(ui.heading("Sincronizar nos dois sentidos"))
        for ((key, label) in listOf("pdfs" to "PDFs", "states" to "Pontos de leitura",
            "stats" to "Estatísticas", "exceptions" to "Exceções de áudio", "pronunciation" to "Pronúncia")) {
            scope.addView(android.widget.CheckBox(this).apply {
                text = label
                setTextColor(ui.ink)
                buttonTintList = ColorStateList.valueOf(ui.accent)
                isChecked = prefs.getBoolean("rever_sync_$key", true)
                setOnCheckedChangeListener { _, checked ->
                    prefs.edit().putBoolean("rever_sync_$key", checked).apply()
                    if (checked) queueReverSync(immediate = true)
                }
            }, LinearLayout.LayoutParams(-1, dp(41)))
        }
        ui.append(scope, ui.button("Sincronizar agora", R.drawable.ic_app_refresh, primary = true) {
            save()
            syncWithPc(true, true)
        }, 45)
        ui.append(content, scope, gap = 13)
        screen.isFocusableInTouchMode = true
        setContentView(screen)
        screen.requestFocus()
    }

    private fun syncWithPc(manual: Boolean, publish: Boolean) {
        if (!reverSyncRunning.compareAndSet(false, true)) {
            if (publish) pendingReverPublish = true
            return
        }
        val prefs = getPreferences(MODE_PRIVATE)
        val endpoint = prefs.getString("rever_sync_endpoint", "").orEmpty()
        val token = prefs.getString("rever_sync_token", "").orEmpty()
        val options = ReverSync.Options(
            prefs.getBoolean("rever_sync_pdfs", true),
            prefs.getBoolean("rever_sync_states", true),
            prefs.getBoolean("rever_sync_stats", true),
            prefs.getBoolean("rever_sync_exceptions", true),
            prefs.getBoolean("rever_sync_pronunciation", true))
        val playingBookId = activeBook?.id?.takeIf { mediaController?.isPlaying == true }
            ?: if (publish) pendingPlayingBookId else null
        val publishGeneration = reverStateGeneration
        if (manual) Toast.makeText(this, "Sincronizando com o PC…", Toast.LENGTH_SHORT).show()
        reverSyncIo.execute {
            var succeeded = false
            try {
                val result = ReverSync(endpoint, token).run(library,
                    { uri, name -> importBook(uri, name, null) }, publish, playingBookId,
                    options, readingStats)
                succeeded = true
                if (publish && publishGeneration == reverStateGeneration)
                    pendingPlayingBookId = null
                runOnUiThread {
                    result.deletedLocally.forEach { readingStats.removeBook(it) }
                    if (activeBook?.id in result.deletedLocally) showLibrary()
                    else if ((result.downloaded > 0 || result.deletedLocally.isNotEmpty()) &&
                        screenMode == "library") showLibrary(keepScroll = true)
                    val openBook = activeBook
                    if (screenMode == "reader" && openBook != null &&
                        openBook.id in result.updatedLocally && mediaController?.isPlaying != true) {
                        showBook(openBook, syncOnOpen = false)
                    } else if (screenMode == "reader" && openBook != null &&
                        openBook.id in result.updatedLocally) {
                        audioExceptions = AudioExceptions(openBook.folder)
                        startService(Intent(this, PlaybackService::class.java).apply {
                            action = PlaybackService.ACTION_REFRESH_EXCEPTIONS
                        })
                        reloadTimelineForVoice()
                    }
                    if (manual) Toast.makeText(this,
                        "Sincronizado: ${result.downloaded} recebido(s), ${result.uploaded} enviado(s), ${result.states} posição(ões).",
                        Toast.LENGTH_LONG).show()
                }
            } catch (error: Exception) {
                android.util.Log.w("ReverSync", "Sincronização indisponível", error)
                if (manual) runOnUiThread { Toast.makeText(this,
                    "Falha na sincronização: ${error.message}", Toast.LENGTH_LONG).show() }
            } finally {
                reverSyncRunning.set(false)
                if (pendingReverPublish || publish && !succeeded) runOnUiThread {
                    queueReverSync(publish = true, immediate = succeeded, delayMs = 60_000)
                }
            }
        }
    }

    private fun installedVersion(): String =
        packageManager.getPackageInfo(packageName, 0).versionName ?: "1.1.2"

    private fun showCrashReports() {
        val reports = CrashReporter.reports(this)
        val ui = AppUi(this, darkMode())
        val dialog = ui.panelDialog()
        val content = ui.card().apply { background = ui.shape(ui.surface, 22) }
        content.addView(ui.heading("Relatórios de falha"))
        ui.append(content, ui.label("Logs recentes do aplicativo", 13f, ui.muted), gap = 4)
        val rows = ui.column()
        if (reports.isEmpty()) rows.addView(ui.label("Nenhuma falha foi registrada neste aparelho.", 14f, ui.muted))
        for (report in reports) {
            rows.addView(ui.line())
            rows.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(6))
                val reportIcon = ImageView(this@MainActivity).apply {
                    setImageResource(R.drawable.ic_app_report)
                    setColorFilter(ui.muted)
                }
                addView(reportIcon, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) })
                addView(ui.column().apply {
                    addView(ui.label(report.name, 13f).apply {
                        setOnClickListener { saveFile(report) }
                        contentDescription = "Salvar ${report.name}"
                    })
                    val whenText = Instant.ofEpochMilli(report.lastModified()).atZone(ZoneId.systemDefault())
                        .format(DateTimeFormatter.ofPattern("dd/MM/yyyy · HH:mm"))
                    addView(ui.label(whenText, 11f, ui.muted))
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(ui.icon(R.drawable.ic_app_share, "Compartilhar ${report.name}") {
                    shareFile(report)
                }, LinearLayout.LayoutParams(dp(44), dp(44)))
                if (report.extension == "log") addView(ui.icon(R.drawable.ic_app_copy, "Copiar ${report.name}") {
                    try {
                        if (report.length() > 256 * 1024) {
                            Toast.makeText(this@MainActivity, "Relatório muito grande para copiar. Toque no nome para salvar.",
                                Toast.LENGTH_LONG).show()
                        } else copyText(report.name, report.readText())
                    } catch (error: Exception) {
                        Toast.makeText(this@MainActivity, error.message ?: "Não foi possível ler o relatório.",
                            Toast.LENGTH_LONG).show()
                    }
                }, LinearLayout.LayoutParams(dp(44), dp(44)))
            })
        }
        val scroll = ScrollView(this).apply { addView(rows) }
        val metrics = resources.displayMetrics
        scroll.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels - dp(28), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((metrics.heightPixels * .61f).toInt(), View.MeasureSpec.AT_MOST))
        content.addView(scroll, LinearLayout.LayoutParams(-1, scroll.measuredHeight).apply { topMargin = dp(12) })
        content.addView(ui.line())
        val footer = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        if (reports.isNotEmpty()) footer.addView(ui.button("Limpar logs", line = false) {
            ui.confirm("Limpar relatórios de falha?",
                "Os relatórios listados serão apagados deste aparelho.", "Limpar relatórios", R.drawable.ic_app_trash) {
                val ok = reports.map { !it.exists() || it.delete() }.all { it }
                dialog.dismiss()
                if (!ok) Toast.makeText(this, "Alguns relatórios não puderam ser apagados.", Toast.LENGTH_LONG).show()
                showCrashReports()
            }
        }.apply { setTextColor(if (darkMode()) 0xFFFF8E93.toInt() else 0xFFB82939.toInt()) },
            LinearLayout.LayoutParams(-2, dp(44)))
        footer.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        footer.addView(ui.button("Fechar", line = false) { dialog.dismiss() }.apply {
            setTextColor(ui.accentInk)
        }, LinearLayout.LayoutParams(-2, dp(44)))
        ui.append(content, footer, gap = 4)
        ui.showPanel(dialog, content)
    }

    private fun showStartupChangelog() {
        val version = installedVersion()
        val code = packageManager.getPackageInfo(packageName, 0).longVersionCode
        val preferences = getPreferences(MODE_PRIVATE)
        if (preferences.getString("seen_changelog_version", null) == version &&
            preferences.getLong("seen_changelog_code", -1L) == code) {
            checkForUpdates(manual = false)
            return
        }
        val pendingText = preferences.getString("pending_changelog_body", null)
            ?.takeIf { preferences.getString("pending_changelog_version", null) == version && it.isNotBlank() }
        val ui = AppUi(this, darkMode())
        ui.prompt("O que há de novo", "Rever $version", icon = R.drawable.ic_app_star,
            content = ui.document(pendingText ?: currentChangelog()),
            actions = listOf(AppUi.Action("Começar", primary = true) { dialog ->
                val edit = preferences.edit().putString("seen_changelog_version", version)
                    .putLong("seen_changelog_code", code)
                    .remove("pending_changelog_version").remove("pending_changelog_body")
                if (pendingText != null) edit.putString("current_changelog_version", version)
                    .putString("current_changelog_body", pendingText)
                else edit.remove("current_changelog_version").remove("current_changelog_body")
                edit.apply()
                dialog.dismiss()
                requestNotificationPermission()
                checkForUpdates(manual = false)
            })).setCancelable(false)
    }

    private fun currentChangelog(): String = try {
        assets.open("CHANGELOG.md").bufferedReader().use { it.readText() }
    } catch (_: Exception) { "Novidades do Rever ${installedVersion()}." }

    private fun showChangelog() {
        val preferences = getPreferences(MODE_PRIVATE)
        val notes = preferences.getString("current_changelog_body", null)
            ?.takeIf { preferences.getString("current_changelog_version", null) == installedVersion() }
            ?: currentChangelog()
        val ui = AppUi(this, darkMode())
        val date = assets.open("release-date.txt").bufferedReader().use { it.readText().trim() }
            .split("-").reversed().joinToString("/")
        ui.prompt("O que há de novo", "Rever ${installedVersion()} · $date", content = ui.document(notes))
    }

    private fun requestNotificationPermission() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1003)
        }
    }

    private fun checkForUpdates(manual: Boolean) {
        if (updateCheckRunning) return
        updateCheckRunning = true
        lastUpdateCheckElapsed = SystemClock.elapsedRealtime()
        io.execute {
            val result = try { Result.success(updateManager.latest()) }
                catch (error: Exception) { Result.failure(error) }
            runOnUiThread {
                updateCheckRunning = false
                result.onSuccess { release ->
                    if (release != null) {
                        latestRelease = release
                        getPreferences(MODE_PRIVATE).edit()
                            .putString("latest_release", release.toJson()).apply()
                    }
                    val newerRelease = release?.takeIf {
                        updateManager.isNewer(it.version, installedVersion())
                    }
                    if (screenMode == "messages") showMessages()
                    when {
                        newerRelease != null -> {
                            val skipped = getPreferences(MODE_PRIVATE)
                                .getString("skipped_update", null) == newerRelease.version
                            if (manual || !skipped) {
                                if (!manual) notifyUpdate(newerRelease)
                                showUpdatePrompt(newerRelease)
                            }
                        }
                        manual -> Toast.makeText(this,
                            if (release == null) "Ainda não há um APK publicado no repositório."
                            else "O Rever já está atualizado.", Toast.LENGTH_LONG).show()
                    }
                }.onFailure { error ->
                    if (manual) Toast.makeText(this,
                        "Não foi possível consultar atualizações: ${error.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showUpdatePrompt(release: ReverRelease) {
        val ui = AppUi(this, darkMode())
        ui.prompt("Atualização disponível", "Rever ${release.version}", icon = R.drawable.ic_app_refresh,
            content = ui.document(release.notes.ifBlank { "Uma nova versão está disponível." }),
            actions = listOf(
                AppUi.Action("Pular versão") { dialog ->
                    dialog.dismiss()
                    getPreferences(MODE_PRIVATE).edit().putString("skipped_update", release.version).apply()
                    getSystemService(NotificationManager::class.java).cancel(1001)
                    if (screenMode == "messages") showMessages()
                },
                AppUi.Action("Mais tarde"),
                AppUi.Action("Atualizar", primary = true, icon = R.drawable.ic_app_download) { dialog ->
                    dialog.dismiss()
                    downloadUpdate(release)
                }
            ))
    }

    private fun notifyUpdate(release: ReverRelease) {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("rever_updates", "Atualizações do Rever",
            NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(this, 1001,
            Intent(this, MainActivity::class.java).apply {
                putExtra("open_messages", true)
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        manager.notify(1001, Notification.Builder(this, "rever_updates")
            .setSmallIcon(R.drawable.rever)
            .setContentTitle("Rever ${release.version} disponível")
            .setContentText("Toque para ver a atualização.")
            .setContentIntent(open).setAutoCancel(true).build())
    }

    private fun showMessages() {
        if (screenMode != "messages") messagesReturn = screenMode
        screenMode = "messages"
        val ui = AppUi(this, darkMode())
        val (screen, content) = preferencesScreen(ui, "Mensagens", ::leaveMessages)
        val release = latestRelease?.takeIf { updateManager.isNewer(it.version, installedVersion()) }
        val status = ui.card().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18), dp(18), dp(18), dp(14))
        }
        status.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_app_bell)
            setColorFilter(ui.accentInk)
            background = ui.shape(ui.raised, 38, line = true)
            setPadding(dp(17), dp(17), dp(17), dp(17))
        }, LinearLayout.LayoutParams(dp(65), dp(65)))
        val skipped = release != null && getPreferences(MODE_PRIVATE)
            .getString("skipped_update", null) == release.version
        val title = when {
            release != null -> "Rever ${release.version} disponível"
            latestRelease != null -> "Nenhuma atualização disponível"
            else -> "Atualizações do Rever"
        }
        val details = when {
            release != null -> release.notes.ifBlank { "Uma nova versão está disponível." } +
                if (skipped) "\nAvisos ignorados para esta versão." else ""
            latestRelease != null -> "Você já está utilizando a versão mais recente do Rever."
            else -> "Consulte o GitHub para verificar se há uma versão nova."
        }
        ui.append(status, ui.label(title, 19f, bold = true).apply { gravity = Gravity.CENTER })
        ui.append(status, ui.label(details, 13f, ui.muted).apply { gravity = Gravity.CENTER })
        if (release != null) {
            ui.append(status, ui.button("Atualizar", R.drawable.ic_app_download, primary = true) {
                downloadUpdate(release)
            }, 44)
            if (!skipped) ui.append(status, ui.button("Pular esta versão") {
                getPreferences(MODE_PRIVATE).edit().putString("skipped_update", release.version).apply()
                getSystemService(NotificationManager::class.java).cancel(1001)
                showMessages()
            }, 42)
        }
        ui.append(status, ui.button("Procurar atualizações", R.drawable.ic_app_refresh, primary = release == null) {
            checkForUpdates(manual = true)
        }, 46, 14)
        ui.append(content, status, gap = 15)
        ui.append(content, ui.heading("Mensagens anteriores"), gap = 20)
        val installed = packageManager.getPackageInfo(packageName, 0)
        fun message(titleText: String, detail: String, millis: Long, icon: Int) {
            val card = ui.card()
            val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            header.addView(ui.heading(titleText, icon), LinearLayout.LayoutParams(0, -2, 1f))
            val day = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("dd 'de' MMM", Locale.forLanguageTag("pt-BR")))
            header.addView(ui.label(day, 12f, ui.muted))
            card.addView(header)
            ui.append(card, ui.label(detail, 13f, ui.muted), gap = 6)
            card.addView(ui.label("Sistema", 11f, ui.muted).apply {
                background = ui.shape(ui.raised, 14)
                setPadding(dp(8), dp(3), dp(8), dp(3))
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(7) })
            ui.append(content, card)
        }
        if (installed.lastUpdateTime > installed.firstInstallTime) message("Atualização bem-sucedida",
            "Versão stable ${installedVersion()} instalada.", installed.lastUpdateTime, R.drawable.ic_app_check)
        message("Boas-vindas ao Rever", "Configure suas preferências de narração e biblioteca.",
            installed.firstInstallTime, R.drawable.ic_app_bell)
        setContentView(screen)
    }

    private fun leaveMessages() {
        when (messagesReturn) {
            "about" -> showAbout()
            "reader" -> {
                screenMode = "reader"
                CrashReporter.markScreen(this, "reader", activeBook?.id, currentPage)
                setContentView(root)
            }
            "settings" -> {
                screenMode = "settings"
                showSettings()
            }
            else -> showLibrary()
        }
    }

    private fun downloadUpdate(release: ReverRelease) {
        val cancelled = AtomicBoolean(false)
        val ui = AppUi(this, darkMode())
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = true
            progressTintList = ColorStateList.valueOf(ui.accent)
            progressBackgroundTintList = ColorStateList.valueOf(ui.outline)
            indeterminateTintList = ColorStateList.valueOf(ui.accent)
        }
        val status = ui.label("Iniciando download…", 14f, ui.muted)
        val body = ui.card().apply {
            addView(status)
            ui.append(this, progress, height = 8, gap = 12)
        }
        val dialog = ui.prompt("Baixando atualização", "Rever ${release.version}", icon = R.drawable.ic_app_download,
            centered = true, content = body, actions = listOf(AppUi.Action("Cancelar") { prompt ->
                cancelled.set(true)
                prompt.dismiss()
            })).apply { setCancelable(false) }
        io.execute {
            try {
                val apk = updateManager.download(release, cancelled::get) { received, total ->
                    runOnUiThread {
                        if (!cancelled.get()) {
                            progress.isIndeterminate = false
                            progress.progress = (received * 100 / total).toInt().coerceIn(0, 100)
                            status.text = "${progress.progress}% · ${formatBytes(received)} de ${formatBytes(total)}"
                        }
                    }
                }
                runOnUiThread {
                    dialog.dismiss()
                    if (!cancelled.get()) {
                        getPreferences(MODE_PRIVATE).edit()
                            .putString("pending_changelog_version", release.version)
                            .putString("pending_changelog_body", release.notes).apply()
                        installUpdate(apk)
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    dialog.dismiss()
                    if (!cancelled.get()) Toast.makeText(this,
                        error.message ?: "Falha ao baixar o APK", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun installUpdate(apk: File) {
        if (!packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apk
            val ui = AppUi(this, darkMode())
            ui.prompt("Permitir instalação", icon = R.drawable.ic_reader_alert, centered = true,
                content = ui.label("Autorize o Rever a instalar aplicativos desta origem. Ao voltar, o instalador do Android será aberto.", 14f, ui.muted),
                actions = listOf(AppUi.Action("Agora não"),
                    AppUi.Action("Abrir configurações", primary = true) { dialog ->
                        dialog.dismiss()
                        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:$packageName")))
                    }))
            return
        }
        pendingInstallApk = null
        val uri = FileProvider.getUriForFile(this, "$packageName.files", apk)
        try {
            startActivity(Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                data = uri
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (error: Exception) {
            Toast.makeText(this, error.message ?: "Não foi possível abrir o instalador.",
                Toast.LENGTH_LONG).show()
        }
    }

    private fun languageLabel(tag: String): String =
        "${Locale.forLanguageTag(tag).getDisplayName(Locale.forLanguageTag("pt-BR"))
            .replaceFirstChar { it.titlecase() }} · $tag"

    private fun loadVoices(onLoaded: (Boolean, List<AndroidTts.InstalledVoice>) -> Unit) {
        val online = edgeVoiceSelected()
        io.execute {
            try {
                val voices = if (online) EdgeTts.voices(this) else AndroidTts.voices(this)
                runOnUiThread {
                    if (screenMode == "narration_settings" && !isDestroyed && online == edgeVoiceSelected())
                        onLoaded(online, voices)
                }
            } catch (error: Exception) {
                runOnUiThread { if (screenMode == "narration_settings") reportNarrationError(error) }
            }
        }
    }

    private fun chooseLanguage() = loadVoices { online, voices ->
        val byLanguage = voices.groupBy { it.language }
        if (byLanguage.isEmpty()) {
            reportNarrationError(IllegalStateException(if (online) "Não foi possível listar os idiomas do Edge TTS."
                else "Instale uma voz offline nas configurações do Android."))
        } else {
            val languages = byLanguage.keys.toList()
            AppUi(this, darkMode()).showChoices("Idioma das vozes",
                if (online) "Idiomas disponíveis no Edge TTS" else "Idiomas das vozes instaladas no Android",
                languages.map { language ->
                    val count = byLanguage.getValue(language).size
                    AppUi.Choice(languageLabel(language), if (count == 1) "1 voz disponível" else "$count vozes disponíveis")
                }, languages.indexOf(currentLanguage())) { index ->
                val language = languages[index]
                if (language != currentLanguage()) {
                    getPreferences(MODE_PRIVATE).edit()
                        .putString(if (online) "tts_edge_language" else "tts_language", language)
                        .putString(if (online) "tts_edge_voice" else "tts_voice", byLanguage.getValue(language).first().id)
                        .apply()
                    applyVoiceSelection()
                }
            }
        }
    }

    private fun chooseVoice() = loadVoices { online, voices ->
        val language = currentLanguage()
        val list = voices.filter { it.language == language }
        if (list.isEmpty()) {
            reportNarrationError(IllegalStateException("Nenhuma voz disponível para ${languageLabel(language)}."))
        } else {
            val current = currentVoice().removePrefix(EdgeTts.PREFIX)
            val choices = if (!online && list.none { it.id == language }) {
                listOf(AndroidTts.InstalledVoice(language, "Voz padrão", language)) + list
            } else list
            AppUi(this, darkMode()).showChoices("Voz da narração", languageLabel(language),
                choices.map { voice ->
                    val title = if (online) voice.label else if (voice.id == language) "Voz padrão do sistema" else voice.id
                    val info = if (online) "Motor Edge TTS" else if (voice.id == language) "Padrão do idioma"
                        else "Voz offline · ${voice.language}"
                    AppUi.Choice(title, info, if (voice.id == current) "Ativa" else null)
                }, choices.indexOfFirst { it.id == current }, confirm = "Usar esta voz",
                preview = { previewVoice(online, choices[it].id) }) { index ->
                val voice = choices[index].id
                if (voice != current) {
                    getPreferences(MODE_PRIVATE).edit()
                        .putString(if (online) "tts_edge_voice" else "tts_voice", voice).apply()
                    applyVoiceSelection()
                }
            }
        }
    }

    private fun previewVoice(online: Boolean, voice: String) {
        val speed = playbackSpeed
        val pitch = playbackPitch
        io.execute {
            try {
                if (online) previewEdgeVoice(voice, speed, pitch)
                else AndroidTts.preview(this, voice, speed, pitch)
            } catch (error: Exception) {
                runOnUiThread { if (screenMode == "narration_settings") reportNarrationError(error) }
            }
        }
    }

    private fun clearVoicePreview() {
        voicePreview?.release()
        voicePreview = null
        voicePreviewFile?.delete()
        voicePreviewFile = null
    }

    private fun previewEdgeVoice(voiceId: String, speed: Float, pitch: Float) {
        val file = File(cacheDir, "edge-voice-preview-${System.nanoTime()}.mp3")
        val sample = Paragraph(0, 0, "Olá! Esta é uma amostra da voz para a leitura dos seus PDFs.", RectF())
        try {
            EdgeTts.generate(this, sample, file, EdgeTts.PREFIX + voiceId)
            runOnUiThread {
                if (screenMode != "narration_settings" || !edgeVoiceSelected() || isDestroyed) {
                    file.delete()
                    return@runOnUiThread
                }
                try {
                    clearVoicePreview()
                    val player = MediaPlayer().apply {
                        setDataSource(file.absolutePath)
                        setOnCompletionListener { clearVoicePreview() }
                        setOnErrorListener { _, _, _ -> clearVoicePreview(); true }
                        prepare()
                    }
                    voicePreview = player
                    voicePreviewFile = file
                    player.start()
                    player.playbackParams = player.playbackParams.setSpeed(speed).setPitch(pitch)
                } catch (error: Exception) {
                    file.delete()
                    reportNarrationError(error)
                }
            }
        } catch (error: Exception) {
            file.delete()
            throw error
        }
    }

    private fun bookCover(ui: AppUi, book: Book): ImageView = ImageView(this).apply {
        val artwork = File(book.folder, "thumbnail.png")
        if (artwork.isFile) setImageBitmap(BitmapFactory.decodeFile(artwork.absolutePath))
        scaleType = ImageView.ScaleType.FIT_CENTER
        background = ui.shape(ui.raised, 5)
        clipToOutline = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun libraryBookCard(ui: AppUi, book: Book, progress: ReadingStats.BookProgress?,
                                selected: Boolean, grid: Boolean): View {
        val percent = readPercent(book, progress)
        val card = LinearLayout(this).apply {
            orientation = if (grid) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (grid) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(8))
            background = ui.touch(if (selected) ui.raised else ui.surface, radius = 12, line = true)
            if (selected) foreground = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), ui.accentInk)
            }
            isSelected = selected
        }
        val cover = bookCover(ui, book)
        card.addView(cover, LinearLayout.LayoutParams(dp(if (grid) 69 else 45), dp(if (grid) 96 else 62))
            .apply { if (grid) bottomMargin = dp(8) else marginEnd = dp(10) })
        val description = ui.column()
        description.addView(ui.label(book.title, 14f).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        description.addView(ui.label("${book.pageCount} páginas" +
            if (percent > 0) " · $percent% lido" else "", 12f, ui.muted))
        description.addView(android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            this.progress = percent
            progressTintList = ColorStateList.valueOf(ui.accent)
            progressBackgroundTintList = ColorStateList.valueOf(ui.outline)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(-1, dp(5)).apply { topMargin = dp(5) })
        card.addView(description, if (grid) LinearLayout.LayoutParams(-1, -2)
            else LinearLayout.LayoutParams(0, -2, 1f))
        if (selected) return FrameLayout(this).apply {
            addView(card, FrameLayout.LayoutParams(-1, -1))
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_app_check)
                setColorFilter(Color.WHITE)
                setPadding(dp(3), dp(3), dp(3), dp(3))
                background = ui.shape(ui.accent, 12)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(dp(21), dp(21), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(5)
                marginEnd = dp(5)
            })
            isSelected = true
        }
        return card
    }

    private fun createLibraryCategory() {
        val ui = AppUi(this, darkMode())
        val input = ui.field(hint = "Ex.: Leituras de estudo")
        ui.prompt("Nova categoria", icon = R.drawable.ic_reader_add, centered = true,
            content = ui.labeledField("Nome da categoria", input),
            actions = listOf(AppUi.Action("Cancelar"), AppUi.Action("Criar", primary = true) { dialog ->
                try {
                    val category = categoryStore.add(input.text.toString())
                    getPreferences(MODE_PRIVATE).edit().putString("library_category", category.id).apply()
                    librarySelections.clear()
                    librarySelection = null
                    dialog.dismiss()
                    showLibrary()
                } catch (error: Exception) {
                    input.error = error.message ?: "Nome inválido"
                }
            }))
    }

    private fun readPercent(book: Book, reading: ReadingStats.BookProgress?): Int = when {
        reading?.completed == true -> 100
        book.pageCount > 0 -> ((reading?.pagesRead ?: 0) * 100L / book.pageCount).toInt().coerceIn(0, 100)
        else -> 0
    }

    private fun closePanel(immediate: Boolean = false) {
        val overlay = panel
        val content = panelContent
        panel = null
        panelContent = null
        refreshChapterPanel = null
        if (overlay == null) return
        (overlay.findFocus() as? EditText)?.let(::hideReaderKeyboard)
        if (immediate || content == null) {
            overlay.animate().cancel()
            content?.animate()?.cancel()
            root.removeView(overlay)
            return
        }
        val distance = content.width.takeIf { it > 0 } ?: dp(330)
        content.animate().translationX(if (panelOnLeft) -distance.toFloat() else distance.toFloat())
            .setDuration(200).start()
        overlay.animate().alpha(0f).setDuration(200).withEndAction {
            if (overlay.parent === root) root.removeView(overlay)
        }.start()
    }

    private fun promptPage() {
        if (activeBook == null) return
        closePanel()
        promptReaderPage(play = false)
    }

    private fun promptPageAudio() {
        promptReaderPage(play = true)
    }

    private fun promptReaderPage(play: Boolean) {
        val book = activeBook ?: return
        val ui = AppUi(this, darkMode())
        val input = ui.field(hint = "1–${book.pageCount}", value = if (play) "" else currentPage.toString(),
            type = android.text.InputType.TYPE_CLASS_NUMBER)
        val action = if (play) "Reproduzir" else "Ir para página"
        ui.prompt(if (play) "Reproduzir a partir da página" else action,
            if (play) "Escolha onde a narração vai começar." else "Escolha uma página entre 1 e ${book.pageCount}.",
            icon = if (play) R.drawable.ic_reader_play else R.drawable.ic_reader_page, centered = true,
            content = ui.labeledField("Número da página", input),
            actions = listOf(AppUi.Action("Cancelar"), AppUi.Action(action, primary = true,
                icon = if (play) R.drawable.ic_reader_play else 0) { dialog ->
                val target = input.text.toString().toIntOrNull()
                if (target == null || target !in 1..book.pageCount) {
                    input.error = "Informe uma página entre 1 e ${book.pageCount}."
                } else {
                    dialog.dismiss()
                    if (play) {
                        val index = paragraphs.indexOfFirst {
                            it.page >= target && NarrationFiles.automaticSpeech(it, ignoredTexts, audioExceptions)
                        }
                        if (index >= 0) startParagraph(index)
                    } else viewer.showPage(target)
                }
            }))
    }

    private fun choosePdf() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/pdf"
        }
        startActivityForResult(intent, importRequest)
    }

    @Deprecated("Framework file picker callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode == RESULT_OK && requestCode == chooseStorageRequest) {
            val uri = data?.data ?: return
            mediaController?.pause()
            Toast.makeText(this, "Transferindo dados para a pasta selecionada…", Toast.LENGTH_LONG).show()
            io.execute {
                try {
                    location.select(uri)
                    runOnUiThread { showDataSettings(); Toast.makeText(this,
                        "Local de armazenamento atualizado.", Toast.LENGTH_LONG).show() }
                } catch (error: Exception) {
                    runOnUiThread { Toast.makeText(this,
                        "Falha ao mudar o local: ${error.message}", Toast.LENGTH_LONG).show() }
                }
            }
            return
        }
        if (resultCode == RESULT_OK && requestCode == createBackupRequest) {
            val uri = data?.data ?: return
            Toast.makeText(this, "Criando backup…", Toast.LENGTH_SHORT).show()
            io.execute {
                try {
                    location.sync()
                    contentResolver.openOutputStream(uri, "w")!!.use(backup::writeTo)
                    runOnUiThread { showDataSettings(); Toast.makeText(this,
                        "Backup criado.", Toast.LENGTH_LONG).show() }
                } catch (error: Exception) {
                    runOnUiThread { Toast.makeText(this,
                        "Falha no backup: ${error.message}", Toast.LENGTH_LONG).show() }
                }
            }
            return
        }
        if (resultCode == RESULT_OK && requestCode == restoreBackupRequest) {
            val uri = data?.data ?: return
            AppUi(this, darkMode()).confirm("Restaurar backup?",
                "Os dados atuais da biblioteca serão substituídos pelos dados do backup selecionado.", "Restaurar", R.drawable.ic_app_refresh, danger = false) {
                showLibrary()
                Toast.makeText(this, "Restaurando backup…", Toast.LENGTH_SHORT).show()
                io.execute {
                    try {
                        contentResolver.openInputStream(uri)!!.use(backup::restoreFrom)
                        val syncError = try { location.replaceRemote(); null }
                            catch (error: Exception) { error }
                        runOnUiThread {
                            showDataSettings()
                            Toast.makeText(this,
                                if (syncError == null) "Backup restaurado."
                                else "Backup restaurado, mas não foi possível sincronizar a pasta: ${syncError.message}",
                                Toast.LENGTH_LONG).show()
                        }
                    } catch (error: Exception) {
                        runOnUiThread { Toast.makeText(this,
                            "Falha na restauração: ${error.message}", Toast.LENGTH_LONG).show() }
                    }
                }
            }
            return
        }
        if (requestCode == saveExportRequest && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            val source = pendingExportSave ?: return
            io.execute {
                try {
                    contentResolver.openOutputStream(uri, "w").use { output ->
                        requireNotNull(output) { "Não foi possível salvar o MP3." }
                        source.inputStream().use { it.copyTo(output) }
                    }
                    runOnUiThread { Toast.makeText(this, "Arquivo salvo.", Toast.LENGTH_LONG).show() }
                } catch (error: Exception) {
                    runOnUiThread { Toast.makeText(this, error.message ?: "Falha ao salvar MP3", Toast.LENGTH_LONG).show() }
                }
            }
            pendingExportSave = null
            return
        }
        if (requestCode != importRequest || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val name = displayName(uri)
        val categoryId = pendingImportCategory
        pendingImportCategory = null
        Toast.makeText(this, "Importando PDF…", Toast.LENGTH_SHORT).show()
        io.execute {
            try {
                val book = importBook(uri, name, categoryId)
                ReverSync.clearDeletion(library, book.id)
                queueReverSync(publish = true, immediate = true)
                runOnUiThread { showBook(book) }
            } catch (error: Exception) {
                runOnUiThread {
                    Toast.makeText(this, error.message ?: "Falha ao importar PDF", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun importBook(uri: Uri, name: String, categoryId: String?): Book {
        val temp = File.createTempFile("rever-import-", ".pdf", cacheDir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "Não foi possível abrir o PDF." }
                temp.outputStream().use { output ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                }
            }
            val id = digest.digest().joinToString("") { "%02x".format(it) }.take(20)
            val folder = File(library, id)
            val existing = File(folder, "book.json")
            if (existing.isFile) {
                if (categoryId != null) categoryStore.assign(folder,
                    categoryStore.membership(folder) + categoryId)
                return parseBook(folder)
            }
            var thumbnail: ByteArray? = null
            val count = ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                PdfRenderer(fd).use { pdf ->
                    if (pdf.pageCount > 0) {
                        pdf.openPage(0).use { page ->
                            val width = 180
                            val height = (width.toLong() * page.height / page.width)
                                .coerceIn(1, 2_000).toInt()
                            val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                            image.eraseColor(Color.WHITE)
                            val matrix = Matrix().apply {
                                postScale(width.toFloat() / page.width, height.toFloat() / page.height)
                            }
                            page.render(image, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val bytes = java.io.ByteArrayOutputStream()
                            image.compress(Bitmap.CompressFormat.PNG, 100, bytes)
                            thumbnail = bytes.toByteArray()
                            image.recycle()
                        }
                    }
                    pdf.pageCount
                }
            }
            require(count > 0) { "O PDF está vazio." }
            folder.mkdirs()
            val extracted = ParagraphExtractor.extractToFiles(this, temp, folder)
            temp.copyTo(File(folder, "document.pdf"), overwrite = true)
            thumbnail?.let { File(folder, "thumbnail.png").writeBytes(it) }
            val title = name.removeSuffix(".pdf").ifBlank { "PDF sem título" }
            val addedAt = System.currentTimeMillis()
            writeTextAtomic(existing, JSONObject().put("id", id).put("title", title)
                .put("page_count", count).put("paragraph_count", extracted.size)
                .put("paragraph_version", ParagraphExtractor.VERSION)
                .put("added_at", addedAt).put("last_read_at", 0L).toString())
            if (categoryId != null) categoryStore.assign(folder, setOf(categoryId))
            val initialTiming = DurationTimeline.load(folder, extracted, currentVoice(),
                NarrationFiles.ignored(folder, extracted), AudioExceptions(folder))
            writeTextAtomic(initialTiming.file, initialTiming.snapshot())
            queueStorageSync()
            return Book(id, title, count, folder, addedAt, 0L)
        } finally {
            temp.delete()
        }
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) return cursor.getString(0)
        }
        return "documento.pdf"
    }

    private fun loadBooks(): List<Book> = library.listFiles()?.mapNotNull { folder ->
        try { if (folder.isDirectory) parseBook(folder) else null } catch (_: Exception) { null }
    }?.sortedWith { a, b -> compareNaturalTitles(a.title, b.title) } ?: emptyList()

    private fun parseBook(folder: File): Book {
        val data = JSONObject(File(folder, "book.json").readText(Charsets.UTF_8))
        val pdf = File(folder, "document.pdf")
        val state = File(folder, "reader_state.json")
        val book = Book(data.getString("id"), data.getString("title"), data.getInt("page_count"), folder,
            data.optLong("added_at", pdf.lastModified()),
            data.optLong("last_read_at", if (state.isFile) state.lastModified() else 0L))
        require(book.pdf.isFile) { "PDF não encontrado." }
        return book
    }

    private fun compareNaturalTitles(a: String, b: String): Int {
        val left = titleParts.findAll(a).map { it.value }.toList()
        val right = titleParts.findAll(b).map { it.value }.toList()
        for (index in 0 until minOf(left.size, right.size)) {
            val x = left[index]
            val y = right[index]
            val numeric = x[0].isDigit() && y[0].isDigit()
            val difference = if (numeric) {
                val nx = x.trimStart('0').ifEmpty { "0" }
                val ny = y.trimStart('0').ifEmpty { "0" }
                compareValues(nx.length, ny.length).takeIf { it != 0 }
                    ?: nx.compareTo(ny).takeIf { it != 0 }
                    ?: compareValues(x.length, y.length)
            } else titleCollator.compare(x, y)
            if (difference != 0) return difference
        }
        return compareValues(left.size, right.size).takeIf { it != 0 } ?: a.compareTo(b)
    }

    private fun sortBooks(books: List<Book>, key: String): List<Book> = books.sortedWith { a, b ->
        val primary = when (key) {
            "name_desc" -> compareNaturalTitles(b.title, a.title)
            "added_desc" -> compareValues(b.addedAt, a.addedAt)
            "added_asc" -> compareValues(a.addedAt, b.addedAt)
            "read_desc" -> compareValues(b.lastReadAt, a.lastReadAt)
            "read_asc" -> compareValues(a.lastReadAt, b.lastReadAt)
            "pages_desc" -> compareValues(b.pageCount, a.pageCount)
            "pages_asc" -> compareValues(a.pageCount, b.pageCount)
            else -> compareNaturalTitles(a.title, b.title)
        }
        if (primary != 0) primary else compareNaturalTitles(a.title, b.title)
    }

    private fun showBook(book: Book, syncOnOpen: Boolean = true) {
        flushReadingTime()
        try {
            val metadata = JSONObject(File(book.folder, "book.json").readText(Charsets.UTF_8))
            metadata.put("last_read_at", System.currentTimeMillis())
            writeTextAtomic(File(book.folder, "book.json"), metadata.toString())
            val paragraphFile = File(book.folder, "paragraphs.json")
            val rebuildParagraphs = metadata.optInt("paragraph_version", 0) < ParagraphExtractor.VERSION ||
                !paragraphFile.isFile || book.pdf.lastModified() > paragraphFile.lastModified() + 2_000
            val state = File(book.folder, "reader_state.json")
            val savedState = if (state.isFile) JSONObject(state.readText(Charsets.UTF_8)) else JSONObject()
            activeStateTimestamp = savedState.optLong("updated_at", if (state.isFile) state.lastModified() else 0L)
            val savedPage = savedState.optInt("page", 1).coerceIn(1, book.pageCount)
            val savedParagraph = if (rebuildParagraphs) null else savedState.optJSONObject("paragraph")
            val loadToken = ++bookLoadToken
            if (activeBook?.id != book.id) {
                mediaController?.pause()
                mediaController?.clearMediaItems()
                if (activeBook != null) startService(Intent(this, PlaybackService::class.java).apply {
                    action = PlaybackService.ACTION_CLEAR
                })
                audioParagraphIndex = -1
            }
            restoringReaderPage = true
            viewer.open(book.pdf)
            activeBook = book
            readingStats.markOpened(book.id)
            paragraphs = emptyList()
            ignoredTexts = emptySet()
            audioExceptions = AudioExceptions(book.folder)
            cancelSearch()
            timeline = null
            renderAudioTime()
            playButton.isEnabled = false
            setPlayIcon(loading = true)
            searchActive = false
            if (searchRow.visibility == View.VISIBLE) setReaderSearchVisible(false)
            loadOutline(book, loadToken)
            selectedParagraph = savedParagraph?.let { reference ->
                val bounds = reference.optJSONArray("bbox")
                val box = if (bounds?.length() == 4) RectF(
                    bounds.getDouble(0).toFloat(), bounds.getDouble(1).toFloat(),
                    bounds.getDouble(2).toFloat(), bounds.getDouble(3).toFloat()
                ) else RectF()
                Paragraph(reference.optInt("page"), reference.optInt("index"), "", box)
            }
            centerSelectionAfterRotation = false
            refreshHighlight()
            title.text = book.title
            currentPage = savedPage
            getPreferences(MODE_PRIVATE).edit().putString("last_book_id", book.id).apply()
            if (screenMode == "library") {
                readerLibraryOffset = pendingLibraryOffset ?: libraryScroll?.scrollY
                pendingLibraryOffset = null
                libraryScroll = null
            }
            screenMode = "reader"
            CrashReporter.markScreen(this, "reader", book.id, savedPage)
            setContentView(root)
            if (syncOnOpen) queueReverSync(immediate = true)
            updatePageLabel()
            showPageControls()
            root.post {
                if (loadToken == bookLoadToken && activeBook?.id == book.id) {
                    val selection = selectedParagraph
                    if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
                        selection != null && !selection.box.isEmpty) followParagraph(selection)
                    else viewer.showPage(savedPage)
                    currentPage = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
                        selection != null && !selection.box.isEmpty) selection.page else savedPage
                    restoringReaderPage = false
                    readingStats.markPage(book.id, currentPage, book.pageCount, mediaController?.isPlaying != true)
                    updatePageLabel()
                }
            }
            if (rebuildParagraphs) {
                Toast.makeText(this, "Atualizando parágrafos em segundo plano…", Toast.LENGTH_SHORT).show()
            }
            io.execute {
                try {
                    val loaded = if (rebuildParagraphs) {
                        val oldParagraphs = try { loadParagraphs(book) } catch (_: Exception) { emptyList() }
                        val extracted = ParagraphExtractor.extractToFiles(this, book.pdf, book.folder)
                        if (oldParagraphs.isNotEmpty())
                            AudioExceptions(book.folder).remap(oldParagraphs, extracted)
                        metadata.put("paragraph_count", extracted.size)
                            .put("paragraph_version", ParagraphExtractor.VERSION)
                        writeTextAtomic(File(book.folder, "book.json"), metadata.toString())
                        extracted
                    } else loadParagraphs(book)
                    val ignored = NarrationFiles.ignored(book.folder, loaded)
                    runOnUiThread {
                        if (loadToken == bookLoadToken && activeBook?.id == book.id) {
                            paragraphs = loaded
                            ignoredTexts = ignored
                            audioExceptions = AudioExceptions(book.folder)
                            selectedParagraph = savedParagraph?.let { reference ->
                                val anchor = reference.optString("text").replace(Regex("\\s+"), " ")
                                    .trim().lowercase()
                                loaded.firstOrNull { it.page == reference.optInt("page") &&
                                    anchor.isNotEmpty() && it.text.replace(Regex("\\s+"), " ")
                                        .trim().lowercase().contains(anchor) }
                                    ?: loaded.firstOrNull { it.page == reference.optInt("page") &&
                                        it.index == reference.optInt("index") }
                            }
                            refreshHighlight()
                            if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
                                !centerSelectionAfterRotation) selectedParagraph?.let(::followParagraph)
                            if (centerSelectionAfterRotation) {
                                selectedParagraph?.let { viewer.centerOn(it.page, it.box) }
                                centerSelectionAfterRotation = false
                            }
                            playButton.isEnabled = loaded.isNotEmpty()
                            setPlayIcon(playing = mediaController?.isPlaying == true)
                        }
                    }
                    val timelineVoice = currentVoice()
                    val loadedTimeline = DurationTimeline.load(book.folder, loaded, timelineVoice,
                        ignored, AudioExceptions(book.folder))
                    writeTextAtomic(loadedTimeline.file, loadedTimeline.snapshot())
                    runOnUiThread {
                        if (loadToken == bookLoadToken && activeBook?.id == book.id) {
                            if (timelineVoice == currentVoice()) timeline = loadedTimeline
                            else reloadTimelineForVoice()
                            refreshChapterPanel?.invoke()
                            renderAudioTime()
                        }
                    }
                } catch (error: Exception) {
                    runOnUiThread {
                        if (loadToken == bookLoadToken) {
                            Toast.makeText(this, "Falha ao carregar parágrafos: ${error.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        } catch (error: Exception) {
            restoringReaderPage = false
            Toast.makeText(this, error.message ?: "Não foi possível abrir o PDF", Toast.LENGTH_LONG).show()
        }
    }

    private fun saveReaderState(playing: Boolean = false) {
        val book = activeBook ?: return
        val stateFile = File(book.folder, "reader_state.json")
        val selected = selectedParagraph
        val oldState = try { JSONObject(stateFile.readText()) } catch (_: Exception) { JSONObject() }
        val oldParagraph = oldState.optJSONObject("paragraph")
        if (oldState.has("paragraph") && oldParagraph?.optInt("page") == selected?.page &&
            oldParagraph?.optInt("index") == selected?.index &&
            (oldParagraph != null) == (selected != null)) return
        val paragraphJson = if (selected == null) JSONObject.NULL else JSONObject()
            .put("page", selected.page).put("index", selected.index)
            .put("text", selected.text.take(512))
            .put("bbox", JSONArray().put(selected.box.left).put(selected.box.top)
                .put(selected.box.right).put(selected.box.bottom))
        activeStateTimestamp = maxOf(System.currentTimeMillis(), activeStateTimestamp + 1,
            oldState.optLong("updated_at") + 1)
        writeTextAtomic(stateFile,
            JSONObject().put("page", currentPage).put("paragraph", paragraphJson)
                .put("updated_at", activeStateTimestamp).toString())
        reverStateGeneration++
        if (playing) pendingPlayingBookId = book.id
        queueReverSync(publish = true, immediate = true)
    }

    private fun writeTextAtomic(file: File, text: String) {
        file.parentFile?.mkdirs()
        val partial = File(file.parentFile, file.name + ".tmp")
        try {
            partial.writeText(text, Charsets.UTF_8)
            check(partial.renameTo(file)) { "Não foi possível salvar ${file.name}." }
            queueStorageSync()
        } finally {
            partial.delete()
        }
    }

    private fun refreshHighlight() {
        val playing = if (mediaController?.isPlaying == true) paragraphs.getOrNull(audioParagraphIndex) else null
        val highlighted = playing ?: if (searchActive) null else selectedParagraph
        viewer.setHighlight(highlighted?.page ?: 0, highlighted?.highlightBoxes().orEmpty())
    }

    private fun followParagraph(paragraph: Paragraph) {
        if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
            !paragraph.box.isEmpty) viewer.centerOn(paragraph.page, paragraph.box)
        else viewer.showPage(paragraph.page)
    }

    private fun loadParagraphs(book: Book): List<Paragraph> {
        val index = File(book.folder, "paragraphs_index.json")
        if (index.isFile) {
            try {
                val data = JSONArray(index.readText(Charsets.UTF_8))
                return (0 until data.length()).map { Paragraph.fromJson(data.getJSONObject(it)) }
            } catch (_: Exception) { /* Rebuild the index from the full file. */ }
        }
        val file = File(book.folder, "paragraphs.json")
        if (!file.isFile) return emptyList()
        val result = mutableListOf<Paragraph>()
        JsonReader(file.reader(Charsets.UTF_8)).use { reader ->
            reader.beginArray()
            while (reader.hasNext()) {
                var page = 0
                var number = 0
                var text = ""
                var box = RectF()
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "page" -> page = reader.nextInt()
                        "index" -> number = reader.nextInt()
                        "text" -> text = reader.nextString()
                        "bbox" -> {
                            reader.beginArray()
                            box = RectF(reader.nextDouble().toFloat(), reader.nextDouble().toFloat(),
                                reader.nextDouble().toFloat(), reader.nextDouble().toFloat())
                            reader.endArray()
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                result.add(Paragraph(page, number, text, box))
            }
            reader.endArray()
        }
        writeParagraphIndex(book.folder, result)
        return result
    }

    private fun writeParagraphIndex(folder: File, values: List<Paragraph>) {
        writeTextAtomic(File(folder, "paragraphs_index.json"), JSONArray().apply {
            values.forEach { paragraph ->
                put(JSONObject().put("page", paragraph.page).put("index", paragraph.index)
                    .put("text", paragraph.text)
                    .put("bbox", JSONArray().put(paragraph.box.left).put(paragraph.box.top)
                        .put(paragraph.box.right).put(paragraph.box.bottom)))
            }
        }.toString())
    }

    private fun cancelSearch() {
        searchToken++
        pendingSearch?.let(searchHandler::removeCallbacks)
        pendingSearch = null
    }

    private fun queueSearch(term: String, onReady: (PdfSearchResult?) -> Unit) {
        val book = activeBook ?: return
        cancelSearch()
        val token = searchToken
        val loadToken = bookLoadToken
        val pageAtStart = currentPage
        val searchFile = File(book.folder, "paragraphs.json")
        val task = Runnable {
            if (!searchWorker.isShutdown) searchWorker.execute {
                CrashReporter.markSearch(this, book.id, pageAtStart, term.length,
                    searchFile.length(), "scanning")
                val result = try {
                    PdfSearch.find(searchFile, term) {
                        token == searchToken && loadToken == bookLoadToken
                    }
                } catch (error: Exception) {
                    CrashReporter.markSearch(this, book.id, pageAtStart, term.length,
                        searchFile.length(), "failed")
                    CrashReporter.recordHandled(this, "pdf_search", error)
                    android.util.Log.e("ReverSearch", "Falha ao pesquisar no PDF", error)
                    null
                }
                if (result != null && token == searchToken) {
                    CrashReporter.markSearch(this, book.id, pageAtStart, term.length,
                        searchFile.length(), "completed", result.matches.size)
                }
                runOnUiThread {
                    if (token == searchToken && loadToken == bookLoadToken && activeBook?.id == book.id) {
                        onReady(result)
                    }
                }
            }
        }
        pendingSearch = task
        searchHandler.postDelayed(task, 250)
    }

    private fun reloadTimelineForVoice() {
        val book = activeBook ?: return
        if (paragraphs.isEmpty()) return
        val voice = currentVoice()
        val loadedParagraphs = paragraphs
        val loadToken = bookLoadToken
        timeline = null
        renderAudioTime()
        io.execute {
            val updated = DurationTimeline.load(book.folder, loadedParagraphs, voice,
                ignoredTexts, AudioExceptions(book.folder))
            writeTextAtomic(updated.file, updated.snapshot())
            runOnUiThread {
                if (loadToken == bookLoadToken && activeBook?.id == book.id && currentVoice() == voice) {
                    timeline = updated
                    renderAudioTime()
                }
            }
        }
    }

    private fun refreshExceptionsAfterChange() {
        val book = activeBook ?: return
        if (mediaController?.currentMediaItem != null) {
            mediaController?.pause()
            mediaController?.clearMediaItems()
            audioParagraphIndex = -1
            setPlayIcon()
            startService(Intent(this, PlaybackService::class.java).apply {
                action = PlaybackService.ACTION_CONFIGURE
                putExtra(PlaybackService.EXTRA_BOOK_ID, book.id)
                putExtra(PlaybackService.EXTRA_VOICE, currentVoice())
            })
        }
        reloadTimelineForVoice()
        queueStorageSync()
        queueReverSync(publish = true, immediate = true)
        refreshHighlight()
    }

    private fun addAudioException() {
        val selected = selectedParagraph
        val exceptions = audioExceptions
        if (selected == null || exceptions == null || paragraphs.isEmpty()) {
            Toast.makeText(this, "Selecione primeiro um parágrafo no PDF.", Toast.LENGTH_LONG).show()
            return
        }
        if (exporting) {
            Toast.makeText(this, "Aguarde ou cancele a exportação atual.", Toast.LENGTH_LONG).show()
            return
        }
        val ui = AppUi(this, darkMode())
        val form = ui.column()
        ui.append(form, ui.card().apply {
            addView(ui.label("Parágrafo selecionado", 12f, ui.accentInk))
            ui.append(this, ui.label(selected.text.take(300), 14f), gap = 5)
        }, gap = 0)
        val byText = ui.check("Aplicar pelo texto · mesma sequência")
        val byPosition = ui.check("Aplicar pela posição · mesma posição nas páginas")
        ui.append(form, byText)
        ui.append(form, byPosition, gap = 4)
        ui.append(form, ui.label("Sem marcar opções, somente o parágrafo selecionado será ignorado.", 13f, ui.muted))
        ui.prompt("Adicionar exceção", "Ignore trechos durante a narração.", content = form,
            actions = listOf(AppUi.Action("Cancelar"), AppUi.Action("Adicionar", primary = true) { dialog ->
                dialog.dismiss()
                val count = exceptions.add(selected, paragraphs, byText.isChecked, byPosition.isChecked)
                refreshExceptionsAfterChange()
                Toast.makeText(this, "$count parágrafo(s) adicionado(s).", Toast.LENGTH_LONG).show()
            }))
    }

    private fun showAudioExceptions() {
        val exceptions = audioExceptions ?: return
        val matches = paragraphs.filter { exceptions.contains(it, ignoredTexts) }
        val ui = AppUi(this, darkMode())
        val list = ui.column()
        fun showEmpty() {
            list.addView(ui.card().apply {
                gravity = Gravity.CENTER
                addView(ui.heading("Nenhuma exceção cadastrada", R.drawable.ic_reader_alert))
                ui.append(this, ui.label("Os parágrafos marcados para pular na narração aparecerão aqui.",
                    13f, ui.muted).apply { gravity = Gravity.CENTER }, gap = 6)
            })
        }
        if (matches.isEmpty()) showEmpty()
        for (paragraph in matches) {
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = ui.shape(ui.background, line = true)
                setPadding(dp(10), dp(4), dp(4), dp(4))
            }
            row.addView(ui.label("Pág. ${paragraph.page}, §${paragraph.index}: ${paragraph.text.take(170)}", 14f),
                LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(ui.icon(R.drawable.ic_app_trash, "Remover exceção") {
                if (exporting) {
                    Toast.makeText(this, "Aguarde ou cancele a exportação atual.", Toast.LENGTH_LONG).show()
                } else {
                    exceptions.remove(paragraph)
                    list.removeView(row)
                    if (list.childCount == 0) showEmpty()
                    refreshExceptionsAfterChange()
                }
            }.apply { setColorFilter(ui.dangerInk) }, LinearLayout.LayoutParams(dp(44), dp(44)))
            ui.append(list, row, gap = 4)
        }
        ui.prompt("Lista de exceções", activeBook?.title.orEmpty(), content = list)
    }

    private enum class AudioOutput { MP3, OFFLINE }

    private fun showFullAudioOptions(book: Book) {
        if (exporting) return
        val ui = AppUi(this, darkMode())
        val options = ui.column()
        lateinit var dialog: android.app.Dialog
        ui.append(options, ui.option("Exportar MP3 completo", R.drawable.ic_app_download,
            "Gera um arquivo único que você pode salvar ou compartilhar.") {
            dialog.dismiss()
            generateAudio(book, 1, book.pageCount, AudioOutput.MP3)
        })
        ui.append(options, ui.option("Salvar narração offline", R.drawable.ic_reader_voice,
            "Guarda os parágrafos da voz selecionada para ouvir no Rever sem internet.") {
            dialog.dismiss()
            generateAudio(book, 1, book.pageCount, AudioOutput.OFFLINE)
        })
        dialog = ui.prompt("Gerar áudio completo", book.title, content = options,
            actions = listOf(AppUi.Action("Cancelar")))
    }

    private fun showExportDialog() {
        val book = activeBook ?: return
        if (exporting) return
        closePanel()
        val ui = AppUi(this, darkMode())
        val form = ui.column()
        val number = android.text.InputType.TYPE_CLASS_NUMBER
        val start = ui.field(value = "1", type = number)
        val end = ui.field(value = book.pageCount.toString(), type = number)
        val count = ui.heading("", R.drawable.ic_reader_page).apply {
            setTextColor(ui.accentInk)
            background = ui.shape(ui.raised, 10)
            setPadding(dp(10), dp(9), dp(10), dp(9))
        }
        val update = {
            val first = start.text.toString().toIntOrNull()
            val last = end.text.toString().toIntOrNull()
            count.text = if (first != null && last != null && first in 1..book.pageCount &&
                last in first..book.pageCount) "${last - first + 1} página(s) selecionada(s)" else "Intervalo inválido"
        }
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { update() }
            override fun afterTextChanged(s: Editable?) {}
        }
        start.addTextChangedListener(watcher)
        end.addTextChangedListener(watcher)
        form.addView(LinearLayout(this).apply {
            addView(ui.labeledField("Página inicial", start), LinearLayout.LayoutParams(0, -2, 1f)
                .apply { marginEnd = dp(8) })
            addView(ui.labeledField("Página final", end), LinearLayout.LayoutParams(0, -2, 1f))
        })
        ui.append(form, count)
        update()
        ui.prompt("Gerar MP3", "Escolha o intervalo de páginas para exportar.", content = form,
            actions = listOf(AppUi.Action("Cancelar"), AppUi.Action("Gerar MP3", primary = true,
                icon = R.drawable.ic_app_download) { dialog ->
                val first = start.text.toString().toIntOrNull()
                val last = end.text.toString().toIntOrNull()
                if (first != null && last != null && first in 1..book.pageCount && last in first..book.pageCount) {
                    dialog.dismiss()
                    generateAudio(book, first, last, AudioOutput.MP3)
                } else {
                    Toast.makeText(this, "Escolha um intervalo válido.", Toast.LENGTH_SHORT).show()
                }
            }))
    }

    private fun generateAudio(book: Book, first: Int, last: Int, mode: AudioOutput) {
        if (exporting) return
        val voice = currentVoice()
        val entries = paragraphs.filter {
            it.page in first..last && NarrationFiles.automaticSpeech(it, ignoredTexts, audioExceptions)
        }
        if (entries.isEmpty()) {
            Toast.makeText(this, "Esse intervalo não contém texto narrável.", Toast.LENGTH_LONG).show()
            return
        }
        exporting = true
        val cancelled = AtomicBoolean(false)
        val deleteCreated = AtomicBoolean(false)
        val started = SystemClock.elapsedRealtime()
        var completed = 0
        val ui = AppUi(this, darkMode())
        val content = ui.card()
        val status = ui.label("", 16f, bold = true)
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = entries.size
            progressTintList = ColorStateList.valueOf(ui.accent)
            progressBackgroundTintList = ColorStateList.valueOf(ui.outline)
        }
        val timing = ui.label("", 14f, ui.muted)
        content.addView(status)
        ui.append(content, progress, 9)
        ui.append(content, timing)
        fun cancelGeneration() {
            if (cancelled.get()) return
            if (mode == AudioOutput.MP3) {
                ui.confirm("Cancelar geração?", "O MP3 em andamento será descartado.",
                    "Cancelar geração", R.drawable.ic_app_trash) { cancelled.set(true) }
            } else {
                val options = ui.column()
                lateinit var confirmation: android.app.Dialog
                options.addView(ui.option("Apagar trechos novos", R.drawable.ic_app_trash,
                    "Preserva as narrações de tentativas anteriores.") {
                    deleteCreated.set(true)
                    cancelled.set(true)
                    confirmation.dismiss()
                })
                ui.append(options, ui.option("Preservar trechos novos", R.drawable.ic_reader_voice,
                    "Mantém o áudio já guardado nesta tentativa.") {
                    cancelled.set(true)
                    confirmation.dismiss()
                })
                confirmation = ui.prompt("Cancelar geração?", content = options,
                    actions = listOf(AppUi.Action("Continuar geração")))
            }
        }
        val title = if (mode == AudioOutput.MP3) "Gerando MP3" else "Salvando narração offline"
        val progressDialog = ui.prompt(title, book.title, icon = R.drawable.ic_reader_voice, content = content,
            actions = listOf(AppUi.Action("Cancelar geração") { cancelGeneration() }))
        progressDialog.setCancelable(false)
        progressDialog.setCanceledOnTouchOutside(false)
        val ticker = object : Runnable {
            override fun run() {
                if (!progressDialog.isShowing) return
                val elapsed = SystemClock.elapsedRealtime() - started
                val eta = if (completed > 0) elapsed * (entries.size - completed) / completed else 0L
                status.text = when {
                    cancelled.get() -> "Cancelando…"
                    mode == AudioOutput.MP3 && completed == entries.size -> "Finalizando arquivo MP3…"
                    else -> "$completed de ${entries.size} parágrafos"
                }
                progress.progress = completed
                timing.text = "Tempo decorrido · ${clock(elapsed)}\n" +
                    "Tempo restante · ${if (completed > 0) clock(eta) else "Calculando…"}"
                status.postDelayed(this, 1000)
            }
        }
        progressDialog.setOnDismissListener { status.removeCallbacks(ticker) }
        ticker.run()
        io.execute {
            val created = mutableListOf<File>()
            var staging: File? = null
            try {
                if (mode == AudioOutput.MP3) {
                    staging = java.nio.file.Files.createTempDirectory(cacheDir.toPath(), "mp3-export-").toFile()
                }
                val paths = entries.mapIndexed { index, paragraph ->
                    if (cancelled.get()) throw ExportCancelled()
                    val offline = NarrationFiles.permanent(book.folder, voice, paragraph)
                    val target = if (offline.isFile && offline.length() > 0) offline else {
                        val missing = if (staging == null) offline else File(staging, "$index.mp3")
                        val reusable = NarrationFiles.temporary(book.folder, voice, paragraph)
                        generateAudioPart(book, paragraph, voice, reusable, missing)
                        if (mode == AudioOutput.OFFLINE) created.add(missing)
                        missing
                    }
                    runOnUiThread { completed = index + 1 }
                    target
                }
                if (cancelled.get()) throw ExportCancelled()
                val output = if (mode == AudioOutput.MP3) {
                    val label = if (first == 1 && last == book.pageCount) "completo" else "paginas-$first-$last"
                    File(book.folder, "exports/$label-$voice.mp3").also { file ->
                        Mp3Joiner.join(paths, file) { cancelled.get() }
                    }
                } else null
                runOnUiThread {
                    progressDialog.dismiss()
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (output != null) {
                        ui.prompt("MP3 gerado", output.name, icon = R.drawable.ic_app_download,
                            actions = listOf(AppUi.Action("Fechar"), AppUi.Action("Salvar MP3", primary = true) {
                                it.dismiss()
                                saveFile(output)
                            }))
                    } else {
                        Toast.makeText(this, "Narração offline salva para a voz selecionada.", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (_: ExportCancelled) {
                if (deleteCreated.get()) created.forEach { it.delete() }
                runOnUiThread { Toast.makeText(this, "Geração cancelada.", Toast.LENGTH_LONG).show() }
            } catch (error: Exception) {
                runOnUiThread {
                    progressDialog.dismiss()
                    if (!isFinishing && !isDestroyed) ui.prompt("Falha na geração de áudio",
                        error.message ?: "Não foi possível gerar o áudio.", icon = R.drawable.ic_reader_alert)
                }
            } finally {
                staging?.deleteRecursively()
                queueStorageSync()
                runOnUiThread { exporting = false; progressDialog.dismiss() }
            }
        }
    }

    private fun generateAudioPart(book: Book, paragraph: Paragraph, voice: String, reusable: File, output: File) {
        output.parentFile?.mkdirs()
        if (reusable.isFile && reusable.length() > 0) {
            val partial = File(output.parentFile, output.name + ".part")
            try {
                if (runCatching { reusable.copyTo(partial, overwrite = true) }.isSuccess &&
                    partial.length() > 0 && partial.renameTo(output)) return
            } finally {
                partial.delete()
            }
        }
        NarrationEngine.generate(this, paragraph, output, voice, book.folder)
    }

    private fun reportNarrationError(error: Exception) {
        val detail = error.message.orEmpty()
        AlertDialog.Builder(this).setTitle("Falha na narração")
            .setMessage(detail.ifBlank { "Não foi possível gerar o áudio." })
            .setPositiveButton("Entendi", null).show()
    }

    private fun showBookFiles(book: Book) {
        val files = book.folder.walkTopDown()
            .onEnter { it != File(book.folder, "temp_audio") }
            .filter { it.isFile && it.extension !in setOf("tmp", "part", "incoming") }
            .sortedBy { it.relativeTo(book.folder).path }.toList()
        val ui = AppUi(this, darkMode())
        val list = ui.column()
        if (files.isEmpty()) list.addView(ui.label("Nenhum arquivo disponível.", 14f, ui.muted))
        lateinit var dialog: android.app.Dialog
        for ((folder, label) in listOf("audio" to "narração offline", "exports" to "MP3 exportados")) {
            val audio = files.filter { audioFolder(book, it) == folder }
            if (audio.isNotEmpty()) ui.append(list, ui.option("Apagar $label", R.drawable.ic_app_trash,
                "${audio.size} arquivos · ${formatBytes(audio.sumOf { it.length() })}") {
                confirmDeleteAudio(book, audio, dialog)
            }, gap = 4)
        }
        for (file in files) {
            val name = file.relativeTo(book.folder).invariantSeparatorsPath
            val folder = audioFolder(book, file)
            val icon = if (folder == null) R.drawable.ic_reader_page else R.drawable.ic_reader_voice
            ui.append(list, ui.option(name, icon, formatBytes(file.length())) {
                dialog.dismiss()
                val choices = ui.column()
                lateinit var options: android.app.Dialog
                choices.addView(ui.option("Salvar fora do Rever", R.drawable.ic_app_download,
                    "Escolher onde salvar uma cópia.") {
                    options.dismiss()
                    saveFile(file)
                })
                ui.append(choices, ui.option("Compartilhar", R.drawable.ic_app_share,
                    "Abrir as opções de compartilhamento.") {
                    options.dismiss()
                    shareFile(file)
                }, gap = 4)
                if (folder != null) ui.append(choices, ui.option("Apagar áudio", R.drawable.ic_app_trash) {
                    confirmDeleteAudio(book, listOf(file), options)
                }, gap = 4)
                options = ui.prompt("Ações do arquivo", file.name, content = choices,
                    actions = listOf(AppUi.Action("Cancelar")))
            }, gap = 4)
        }
        dialog = ui.prompt("Pasta interna", book.title, content = list)
    }

    private fun audioFolder(book: Book, file: File): String? =
        file.relativeTo(book.folder).invariantSeparatorsPath.substringBefore('/')
            .takeIf { it in setOf("audio", "exports") && file.extension.equals("mp3", true) }

    private fun confirmDeleteAudio(book: Book, files: List<File>, source: android.app.Dialog) {
        if (exporting) {
            Toast.makeText(this, "Aguarde ou cancele a geração atual.", Toast.LENGTH_LONG).show()
            return
        }
        val ui = AppUi(this, darkMode())
        ui.confirm("Apagar áudio?", "Serão apagados ${files.size} arquivos de áudio de “${book.title}”.",
            "Apagar", R.drawable.ic_app_trash) {
            source.dismiss()
            if (activeBook?.id == book.id && files.any { audioFolder(book, it) == "audio" }) {
                mediaController?.pause()
                mediaController?.clearMediaItems()
                startService(Intent(this, PlaybackService::class.java).apply { action = PlaybackService.ACTION_CLEAR })
            }
            io.execute {
                val failed = files.count { it.exists() && !it.delete() }
                queueStorageSync()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this, if (failed == 0) "Áudio apagado." else "Não foi possível apagar $failed arquivos.",
                        Toast.LENGTH_LONG).show()
                    showBookFiles(book)
                }
            }
        }
    }

    private fun saveFile(source: File) {
        pendingExportSave = source
        val mime = if (source.extension.equals("pdf", true)) "application/pdf"
            else if (source.extension.equals("mp3", true)) "audio/mpeg"
            else if (source.extension.equals("log", true) || source.extension.equals("trace", true)) "text/plain"
            else "application/octet-stream"
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mime
            putExtra(Intent.EXTRA_TITLE, source.name)
        }, saveExportRequest)
    }

    private fun shareFile(source: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", source)
        val mime = if (source.extension.equals("pdf", true)) "application/pdf"
            else if (source.extension.equals("mp3", true)) "audio/mpeg"
            else if (source.extension.equals("log", true) || source.extension.equals("trace", true)) "text/plain"
            else "application/octet-stream"
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "Compartilhar ${source.name}"))
    }

    private fun renameBook(book: Book) {
        val ui = AppUi(this, darkMode())
        val input = ui.field(value = book.title)
        ui.prompt("Renomear PDF", icon = R.drawable.ic_app_edit, centered = true,
            content = ui.labeledField("Nome do PDF", input),
            actions = listOf(AppUi.Action("Cancelar"), AppUi.Action("Salvar", primary = true) { dialog ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) input.error = "Informe um nome"
                else {
                    val file = File(book.folder, "book.json")
                    val data = JSONObject(file.readText(Charsets.UTF_8)).put("title", name)
                    writeTextAtomic(file, data.toString())
                    dialog.dismiss()
                    librarySelection = null
                    showLibrary()
                }
            }))
    }

    private fun confirmDeleteBook(book: Book) {
        AppUi(this, darkMode()).confirm("Apagar PDF?",
            "O PDF “${book.title}”, os áudios, os parágrafos, o tempo estimado e o ponto de leitura serão apagados do Rever.",
            "Apagar PDF", R.drawable.ic_app_trash) {
                if (book.folder.canonicalFile.parentFile == library.canonicalFile && !io.isShutdown) {
                    io.execute {
                        val deleted = book.folder.deleteRecursively()
                        if (deleted) {
                            ReverSync.recordDeletion(library, book.id)
                            queueReverSync(publish = true, immediate = true)
                            readingStats.removeBook(book.id)
                            queueStorageSync()
                        }
                        runOnUiThread {
                            if (deleted) {
                                if (getPreferences(MODE_PRIVATE).getString("last_book_id", null) == book.id) {
                                    getPreferences(MODE_PRIVATE).edit().remove("last_book_id").apply()
                                }
                                if (pendingExportSave?.path?.startsWith(book.folder.path + File.separator) == true) pendingExportSave = null
                                librarySelection = null
                                showLibrary()
                            } else {
                                Toast.makeText(this, "Não foi possível apagar todos os arquivos do PDF.", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
        }
    }

    private fun updatePageLabel() {
        page.text = activeBook?.let { "$currentPage / ${it.pageCount}" } ?: ""
        val position = activeBook?.let { "Página $currentPage de ${it.pageCount}" }.orEmpty()
        pageFooter.text = position
        val chapter = currentChapter()
        chapterSubtitle.text = if (chapter == null) position else "${chapter.title} · $position"
        val count = activeBook?.pageCount ?: 0
        if (screenMode != "reader" || count == 0) pageControls.visibility = View.GONE
        pageControls.translationY = if (count > 1) {
            (currentPage - 1).toFloat() / (count - 1) * pageControlTravel()
        } else 0f
    }

    private fun showPageControls() {
        if (screenMode != "reader" || activeBook == null || searchRow.visibility == View.VISIBLE) return
        pageControls.removeCallbacks(hidePageControls)
        pageControls.visibility = View.VISIBLE
        pageControls.postDelayed(hidePageControls, 3_000)
    }

    private fun pageControlTravel(): Int =
        (pageFooter.top - maxOf(readerHeader.height, dp(68)) - dp(52)).coerceAtLeast(0)

    private fun button(label: String, click: () -> Unit): Button = Button(this).apply {
        text = label
        setOnClickListener { click() }
        isAllCaps = false
    }

    private fun iconButton(symbol: String, description: String, click: () -> Unit): Button =
        button(symbol, click).apply {
            contentDescription = description
            textSize = 19f
            minWidth = dp(44)
            minHeight = dp(44)
        }

    @Deprecated("Framework back callback")
    override fun onBackPressed() {
        when {
            panel != null -> closePanel()
            screenMode == "reader" && searchRow.visibility == View.VISIBLE -> toggleReaderSearch()
            screenMode == "messages" -> leaveMessages()
            screenMode == "about" -> {
                screenMode = "settings"
                showSettings()
            }
            screenMode == "categories" -> leaveCategories()
            screenMode == "statistics_day" -> showStatistics()
            screenMode == "storage_usage" -> showDataSettings()
            screenMode == "narration_settings" || screenMode == "data_settings" ||
            screenMode == "statistics" || screenMode == "developer_options" -> showSettings()
            screenMode == "settings" -> leaveSettings()
            screenMode == "reader" -> showLibrary()
            screenMode == "library" && librarySearchOpen -> {
                librarySearchOpen = false
                libraryQuery = ""
                showLibrary()
            }
            screenMode == "library" && librarySelections.isNotEmpty() -> {
                librarySelection = null
                librarySelections.clear()
                showLibrary()
            }
            else -> super.onBackPressed()
        }
    }

    private fun dp(value: Int): Int = (value * density + .5f).toInt()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("open_messages", false)) showMessages()
    }

    override fun onStop() {
        wasStopped = true
        queueStorageSync()
        super.onStop()
    }

    override fun onPause() {
        if (mediaController?.isPlaying != true) reverSyncHandler.removeCallbacks(reverSyncPoll)
        inForeground = false
        readingTickAt = 0L
        flushReadingTime()
        statsHandler.removeCallbacks(readingTick)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        queueReverSync(immediate = true)
        reverSyncHandler.removeCallbacks(reverSyncPoll)
        if (getPreferences(MODE_PRIVATE).getBoolean("rever_sync_enabled", false))
            reverSyncHandler.postDelayed(reverSyncPoll, 60_000)
        inForeground = true
        statsHandler.removeCallbacks(readingTick)
        statsHandler.post(readingTick)
        if (wasStopped) {
            wasStopped = false
            val apk = pendingInstallApk
            if (apk != null && apk.isFile && packageManager.canRequestPackageInstalls()) {
                installUpdate(apk)
            } else if (lastUpdateCheckElapsed > 0 &&
                SystemClock.elapsedRealtime() - lastUpdateCheckElapsed > 60_000) {
                checkForUpdates(manual = false)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        val pageBeforeRotation = currentPage
        super.onConfigurationChanged(newConfig)
        updateReaderLayout()
        if (screenMode == "reader" && activeBook != null) {
            val observer = viewer.viewTreeObserver
            observer.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    observer.removeOnGlobalLayoutListener(this)
                    if (screenMode == "reader" && activeBook != null) {
                        val selection = selectedParagraph
                        if (selection != null && !selection.box.isEmpty) {
                            viewer.centerOn(selection.page, selection.box)
                            centerSelectionAfterRotation = false
                        } else {
                            viewer.showPage(pageBeforeRotation)
                            centerSelectionAfterRotation = selection != null
                        }
                        updatePageLabel()
                    }
                }
            })
            viewer.requestLayout()
        }
    }

    override fun onDestroy() {
        inForeground = false
        clearVoicePreview()
        statsHandler.removeCallbacks(readingTick)
        bookLoadToken++
        cancelSearch()
        viewer.closeDocument()
        io.shutdown()
        reverSyncIo.shutdown()
        searchWorker.shutdown()
        outlineTask?.cancel(false)
        outlineWorker.shutdown()
        controllerFuture?.let(MediaController::releaseFuture)
        super.onDestroy()
    }
}
