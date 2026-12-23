package com.kocret.sequencer

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.random.Random

class MainActivity : AppCompatActivity(), KocretAudioListener {

    private lateinit var engine: KocretAudioEngine
    private lateinit var midiManager: KocretMidiManager
    private lateinit var remoteServer: KocretRemoteServer

    private var activeTabIndex = 4 // Start on Groove MIDI or Arrange (switchable anytime)
    private val tabButtons = mutableListOf<TextView>()
    private val tabContainers = mutableListOf<View>()
    private val grooveDockButtons = mutableListOf<TextView>()

    // Top bar & Transport widgets
    private lateinit var songInfoBadge: TextView
    private lateinit var songSpinner: Spinner
    private lateinit var statusBarText: TextView
    private lateinit var vuMeter: KocretVuMeterView
    private lateinit var playBtn: TextView
    private lateinit var recBtn: TextView
    private lateinit var timeReadout: TextView
    private lateinit var clickBtn: TextView
    private lateinit var grooveBtn: TextView
    private lateinit var loopBtn: TextView
    private lateinit var bpmText: TextView
    private lateinit var routingBtn: TextView
    private lateinit var sectionStripContainer: LinearLayout

    // Tab 0: Perform
    private lateinit var performBigTime: TextView
    private lateinit var performSectionTitle: TextView
    private lateinit var performPartsGrid: LinearLayout
    private lateinit var performLyricsText: TextView
    private var performFontSizeSp = 17f

    // Tab 1: Arrange
    private lateinit var timelineView: KocretTimelineView
    private lateinit var snapBtn: TextView

    // Tab 2: Mixer & FX
    private lateinit var mixerChannelsContainer: LinearLayout
    private var showingKitMixer = false

    // Tab 3: Chords
    private lateinit var chordsEditor: EditText
    private lateinit var chordsPreview: TextView
    private lateinit var transposeBadge: TextView

    // Tab 4: Groove MIDI
    private lateinit var patSelectSpinner: Spinner
    private lateinit var patLenSpinner: Spinner
    private lateinit var sabetSpinner: Spinner
    private lateinit var quantSpinner: Spinner
    private lateinit var velLabel: TextView
    private lateinit var swingLabel: TextView
    private lateinit var humLabel: TextView
    private lateinit var recMidiBtn: TextView
    private lateinit var modeMidiBtn: TextView
    private lateinit var midiLearnBtn: TextView
    private lateinit var midiStatusLabel: TextView
    private lateinit var patternGridView: KocretPatternGridView

    // Tab 5: AI & I/O
    private lateinit var ioMidiDevicesText: TextView
    private lateinit var ioRemoteBtn: TextView
    private lateinit var ioRemoteUrlText: TextView
    private lateinit var ioMidiClockBtn: TextView
    private lateinit var ioCueBtn: TextView
    private lateinit var ioRoutingText: TextView

    // Tap tempo timestamps
    private val tapTimes = ArrayDeque<Long>()

    // File pickers
    private val pickAudioTrack = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = queryDisplayName(uri) ?: "Audio.wav"
            engine.addAudioTrackFromUri(uri, name)
            timelineView.requestLayout()
            timelineView.invalidate()
            rebuildMixerUI()
        }
    }

    private val pickCustomKitWav = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (!uris.isNullOrEmpty()) {
            for (u in uris) {
                val name = queryDisplayName(u) ?: "Sample.wav"
                engine.addCustomKitFromUri(u, name)
            }
            patternGridView.reloadGridLayout()
            autoSaveGrooveSession()
        }
    }

    private val pickLoadProject = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val tmp = File(cacheDir, "import_project.kocret")
            copyUriToFile(uri, tmp)
            if (engine.loadProjectFromFile(tmp)) {
                refreshAllUI()
                setStatus("Proyek berhasil dimuat!")
            }
        }
    }

    private val pickSaveProject = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            val tmp = File(cacheDir, "export_project.kocret")
            if (engine.saveProjectToFile(tmp)) {
                copyFileToUri(tmp, uri)
                setStatus("Proyek .kocret tersimpan!")
            }
        }
    }

    private val pickLoadKit = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val tmp = File(cacheDir, "import.kocretkit")
            copyUriToFile(uri, tmp)
            if (engine.loadKitFromFile(tmp)) {
                patternGridView.reloadGridLayout()
                autoSaveGrooveSession()
                setStatus("Kit '${engine.currentKitName}' dimuat!")
            }
        }
    }

    private val pickSaveKit = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            val tmp = File(cacheDir, "export.kocretkit")
            if (engine.saveKitToFile(tmp, preserveName = false)) {
                copyFileToUri(tmp, uri)
                setStatus("Kit tersimpan!")
            }
        }
    }

    private val pickLoadPattern = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val tmp = File(cacheDir, "import.kocretbank")
            copyUriToFile(uri, tmp)
            if (engine.loadPatternOrBankFromFile(tmp)) {
                syncPatternControls()
                patternGridView.reloadGridLayout()
                autoSaveGrooveSession()
                setStatus("Pattern berhasil dimuat!")
            }
        }
    }

    private val pickSavePatternBank = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            val tmp = File(cacheDir, "export.kocretbank")
            if (engine.saveAllPatternsBankToFile(tmp)) {
                copyFileToUri(tmp, uri)
                setStatus("Semua 11 Pattern Bank tersimpan!")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        engine = KocretAudioEngine(this)
        engine.listener = this

        remoteServer = KocretRemoteServer(engine) {
            runOnUiThread { refreshAllUI() }
        }
        val prefs = getSharedPreferences("kocret_prefs", MODE_PRIVATE)
        remoteServer.pinCode = prefs.getString("remote_pin", "1234") ?: "1234"

        midiManager = KocretMidiManager(this, engine) { devices ->
            runOnUiThread {
                if (::ioMidiDevicesText.isInitialized) {
                    ioMidiDevicesText.text = if (devices.isEmpty()) "Belum ada controller MIDI terhubung (colok USB OTG atau klik Pair BLE MIDI)." else devices.joinToString("\n")
                }
            }
        }

        setContentView(buildRootLayout())
        autoLoadGrooveSession()
        midiManager.start()
        selectTab(4)
        refreshAllUI()
        setStatus("Kocret Sequencer siap — 100% Native Android Audio & MIDI • Anti-Sleep Panggung Aktif.")
    }

    override fun onPause() {
        super.onPause()
        autoSaveGrooveSession()
    }

    override fun onDestroy() {
        autoSaveGrooveSession()
        remoteServer.stop()
        midiManager.stop()
        engine.release()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        AlertDialog.Builder(this)
            .setTitle(if (engine.isPlaying || engine.isRecording) "Musik sedang berjalan — Yakin ingin keluar?" else "Keluar dari Kocret Sequencer?")
            .setMessage("Kit & Pattern Groove terakhir akan otomatis tersimpan dan dimuat ulang saat aplikasi dibuka kembali.")
            .setPositiveButton("Simpan & Keluar") { _, _ ->
                autoSaveGrooveSession()
                finish()
            }
            .setNeutralButton("Batal", null)
            .setNegativeButton("Keluar Langsung") { _, _ ->
                autoSaveGrooveSession()
                finish()
            }
            .show()
    }

    // External Hardware Keyboard Shortcuts (Q + A-' + Space + Enter + Esc)
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (currentFocus is EditText) return super.onKeyDown(keyCode, event)
        val shift = event.isShiftPressed
        when (keyCode) {
            KeyEvent.KEYCODE_SPACE -> { engine.togglePlay(); refreshTransport(); return true }
            KeyEvent.KEYCODE_ENTER -> { engine.stopAndRewind(); refreshTransport(); return true }
            KeyEvent.KEYCODE_ESCAPE -> { engine.panicStopAll(); refreshAllUI(); return true }
            KeyEvent.KEYCODE_Q -> if (!shift) { engine.toggleGroove(); refreshTransport(); return true }
            KeyEvent.KEYCODE_A -> if (!shift) { triggerGrooveKey("intro", "INTRO"); return true }
            KeyEvent.KEYCODE_S -> if (!shift) { triggerGrooveKey("varA", "VAR A"); return true }
            KeyEvent.KEYCODE_D -> if (!shift) { triggerGrooveKey("varB", "VAR B"); return true }
            KeyEvent.KEYCODE_F -> if (!shift) { triggerGrooveKey("varC", "VAR C"); return true }
            KeyEvent.KEYCODE_G -> if (!shift) { triggerGrooveKey("varD", "VAR D"); return true }
            KeyEvent.KEYCODE_H -> if (!shift) { triggerGrooveKey("fill1", "FILL 1"); return true }
            KeyEvent.KEYCODE_J -> if (!shift) { triggerGrooveKey("fill2", "FILL 2"); return true }
            KeyEvent.KEYCODE_K -> if (shift) { engine.toggleGroove(); refreshTransport(); return true } else { triggerGrooveKey("fill3", "FILL 3"); return true }
            KeyEvent.KEYCODE_L -> if (shift) { engine.loopEnabled = !engine.loopEnabled; refreshTransport(); return true } else { triggerGrooveKey("fill4", "FILL 4"); return true }
            KeyEvent.KEYCODE_SEMICOLON -> if (!shift) { triggerGrooveKey("break", "BREAK"); return true }
            KeyEvent.KEYCODE_APOSTROPHE -> if (!shift) { triggerGrooveKey("ending", "ENDING"); return true }
            KeyEvent.KEYCODE_C -> if (!shift) { engine.clickEnabled = !engine.clickEnabled; refreshTransport(); return true }
            KeyEvent.KEYCODE_T -> if (!shift) { onTapTempo(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    // ------------------------------------------------------------------------
    // Auto-Save / Auto-Load Session (Kit + 11 Patterns + Last Song State)
    // ------------------------------------------------------------------------
    private fun autoSessionDir(): File = File(filesDir, "AutoSession").apply { mkdirs() }

    private fun autoSaveGrooveSession() {
        val dir = autoSessionDir()
        engine.saveKitToFile(File(dir, "last_kit.kocretkit"), preserveName = true)
        engine.saveAllPatternsBankToFile(File(dir, "last_patterns.kocretbank"))
        engine.saveProjectToFile(File(dir, "last_project.kocret"))
        getSharedPreferences("kocret_prefs", MODE_PRIVATE).edit()
            .putString("last_edit_pat", engine.editingPatKey)
            .putString("last_act_var", engine.activeVarKey)
            .putString("last_kit_name", engine.currentKitName)
            .apply()
    }

    private fun autoSavePatternsOnly() {
        val dir = autoSessionDir()
        engine.saveAllPatternsBankToFile(File(dir, "last_patterns.kocretbank"))
    }

    private fun autoLoadGrooveSession() {
        val dir = autoSessionDir()
        val prefs = getSharedPreferences("kocret_prefs", MODE_PRIVATE)
        val projFile = File(dir, "last_project.kocret")
        if (projFile.exists()) engine.loadProjectFromFile(projFile)
        val kitFile = File(dir, "last_kit.kocretkit")
        if (kitFile.exists()) {
            engine.loadKitFromFile(kitFile)
            prefs.getString("last_kit_name", null)?.let { engine.currentKitName = it }
        }
        val patFile = File(dir, "last_patterns.kocretbank")
        if (patFile.exists()) engine.loadPatternOrBankFromFile(patFile)
        val lastEdit = prefs.getString("last_edit_pat", "varA") ?: "varA"
        val lastAct = prefs.getString("last_act_var", "varA") ?: "varA"
        if (engine.patterns.containsKey(lastEdit)) engine.editingPatKey = lastEdit
        if (engine.patterns.containsKey(lastAct)) engine.activeVarKey = lastAct
    }

    // ------------------------------------------------------------------------
    // Root Layout Builder (100% Native Android Views)
    // ------------------------------------------------------------------------
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun makePill(
        text: String,
        bgColor: Int = Color.rgb(34, 40, 56),
        borderColor: Int = Color.rgb(66, 78, 108),
        textColor: Int = Color.WHITE,
        textSizeSp: Float = 11f,
        onClick: (() -> Unit)? = null
    ): TextView {
        return TextView(this).apply {
            this.text = text
            setTextColor(textColor)
            textSize = textSizeSp
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(6).toFloat()
                setStroke(dp(1), borderColor)
            }
            if (onClick != null) setOnClickListener { onClick() }
        }
    }

    private fun stylePill(btn: TextView, bgColor: Int, borderColor: Int, textColor: Int) {
        btn.setTextColor(textColor)
        btn.background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dp(6).toFloat()
            setStroke(dp(1), borderColor)
        }
    }

    private fun buildRootLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(15, 17, 23))
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        // 1. TOP BAR
        root.addView(buildTopBar())

        // 2. MAIN CONTENT STACK (6 TABS)
        val contentHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val t0 = buildPerformTab()
        val t1 = buildArrangeTab()
        val t2 = buildMixerTab()
        val t3 = buildChordsTab()
        val t4 = buildGrooveMidiTab()
        val t5 = buildAiIoTab()
        tabContainers.addAll(listOf(t0, t1, t2, t3, t4, t5))
        for (v in tabContainers) contentHost.addView(v)
        root.addView(contentHost)

        // 3. ALWAYS-VISIBLE GROOVE DOCK BAR (11 BUTTONS + KIT WAV + SYNTH KIT)
        root.addView(buildGrooveDockBar())

        // 4. ALWAYS-VISIBLE SECTION STRIP
        root.addView(buildSectionStripBar())

        // 5. ALWAYS-VISIBLE TRANSPORT DOCK + STATUS
        root.addView(buildTransportDock())

        return root
    }

    private fun buildTopBar(): View {
        val scroll = HorizontalScrollView(this).apply {
            setBackgroundColor(Color.rgb(18, 21, 30))
            isHorizontalScrollBarEnabled = false
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }

        val title = TextView(this).apply {
            text = "Kocret Sequencer"
            setTextColor(Color.rgb(255, 190, 64))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), 0, dp(8), 0)
        }
        bar.addView(title)

        bar.addView(makePill("+Lagu", Color.rgb(30, 58, 138), Color.rgb(96, 165, 250)) {
            val input = EditText(this)
            input.hint = "Judul Lagu"
            AlertDialog.Builder(this).setTitle("Tambah Lagu Setlist").setView(input)
                .setPositiveButton("Tambah") { _, _ ->
                    engine.addNewSong(input.text.toString())
                    refreshAllUI()
                }.setNegativeButton("Batal", null).show()
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(4) } })

        songSpinner = Spinner(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(28)).apply { marginEnd = dp(4) }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (pos != engine.activeSongIndex) {
                        engine.selectSong(pos)
                        refreshAllUI()
                    }
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        bar.addView(songSpinner)

        bar.addView(makePill("Save", Color.rgb(22, 101, 52), Color.rgb(74, 222, 128)) {
            pickSaveProject.launch("${engine.currentSong.title.replace(" ", "_")}.kocret")
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(4) } })

        bar.addView(makePill("Load") {
            pickLoadProject.launch(arrayOf("*/*"))
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(6) } })

        songInfoBadge = TextView(this).apply {
            setTextColor(Color.rgb(203, 213, 225))
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, dp(8), 0)
        }
        bar.addView(songInfoBadge)

        val tabNames = listOf("Perform", "Arrange", "Mixer & FX", "Chords", "Groove MIDI", "AI & I/O")
        for (i in tabNames.indices) {
            val idx = i
            val b = makePill(tabNames[i]) { selectTab(idx) }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(4) }
            }
            tabButtons.add(b)
            bar.addView(b)
        }

        bar.addView(makePill("?") { showShortcutsDialog() }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(4) }
        })

        bar.addView(makePill("PANIC", Color.rgb(153, 27, 27), Color.rgb(248, 113, 113), Color.WHITE) {
            engine.panicStopAll()
            refreshAllUI()
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)) })

        scroll.addView(bar)
        return scroll
    }

    // ------------------------------------------------------------------------
    // TAB 0: PERFORM
    // ------------------------------------------------------------------------
    private fun buildPerformTab(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        // Left cockpit
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.46f).apply { marginEnd = dp(8) }
        }
        performBigTime = TextView(this).apply {
            text = "00:00.0  |  B1.1"
            setTextColor(Color.rgb(255, 200, 64))
            textSize = 24f
            typeface = Typeface.MONOSPACE
        }
        left.addView(performBigTime)

        performSectionTitle = TextView(this).apply {
            text = "PART: INTRO"
            setTextColor(Color.rgb(74, 222, 128))
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(2), 0, dp(6))
        }
        left.addView(performSectionTitle)

        val partsScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        performPartsGrid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        partsScroll.addView(performPartsGrid)
        left.addView(partsScroll)
        row.addView(left)

        // Right teleprompter
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(20, 24, 34))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.54f)
        }
        val lyrBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        lyrBar.addView(TextView(this).apply {
            text = "TELEPROMPTER LIRIK & CHORD"
            setTextColor(Color.rgb(148, 163, 184))
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        lyrBar.addView(makePill("A-") { performFontSizeSp = max(12f, performFontSizeSp - 2f); performLyricsText.textSize = performFontSizeSp }.apply { layoutParams = LinearLayout.LayoutParams(dp(34), dp(26)).apply { marginEnd = dp(4) } })
        lyrBar.addView(makePill("A+") { performFontSizeSp = kotlin.math.min(32f, performFontSizeSp + 2f); performLyricsText.textSize = performFontSizeSp }.apply { layoutParams = LinearLayout.LayoutParams(dp(34), dp(26)) })
        right.addView(lyrBar)

        val lyrScroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f) }
        performLyricsText = TextView(this).apply {
            setTextColor(Color.rgb(254, 240, 138))
            textSize = performFontSizeSp
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(6), 0, dp(12))
        }
        lyrScroll.addView(performLyricsText)
        right.addView(lyrScroll)
        row.addView(right)
        return row
    }

    // ------------------------------------------------------------------------
    // TAB 1: ARRANGE (Multitrack DAW Timeline)
    // ------------------------------------------------------------------------
    private fun buildArrangeTab(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tbScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; setBackgroundColor(Color.rgb(22, 26, 37)) }
        val tb = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(6), dp(4), dp(6), dp(4)) }

        fun addBtn(label: String, bg: Int = Color.rgb(34, 40, 56), border: Int = Color.rgb(66, 78, 108), action: () -> Unit): TextView {
            val b = makePill(label, bg, border, Color.WHITE, 10.5f, action)
            b.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(4) }
            tb.addView(b)
            return b
        }

        addBtn("+ Audio/Stem", Color.rgb(22, 101, 52), Color.rgb(74, 222, 128)) { pickAudioTrack.launch(arrayOf("audio/*")) }
        addBtn("Split") {
            val tr = engine.currentSong.tracks.getOrNull(timelineView.selectedTrackIndex)
            if (tr != null && engine.splitTrackAtPlayhead(tr)) timelineView.invalidate()
        }
        addBtn("Duplicate") {
            val tr = engine.currentSong.tracks.getOrNull(timelineView.selectedTrackIndex)
            if (tr != null) { engine.duplicateTrack(tr); timelineView.requestLayout(); timelineView.invalidate(); rebuildMixerUI() }
        }
        addBtn("Delete Track", Color.rgb(127, 29, 29), Color.rgb(248, 113, 113)) {
            val idx = timelineView.selectedTrackIndex
            if (idx in engine.currentSong.tracks.indices) {
                engine.currentSong.tracks.removeAt(idx)
                timelineView.selectedTrackIndex = max(0, idx - 1)
                timelineView.requestLayout(); timelineView.invalidate(); rebuildMixerUI()
            }
        }
        snapBtn = addBtn("Snap: Bar") {
            val vals = SnapMode.values()
            timelineView.snapMode = vals[(timelineView.snapMode.ordinal + 1) % vals.size]
            snapBtn.text = "Snap: ${timelineView.snapMode.label}"
        }
        addBtn("+ Part") {
            val s = engine.currentSong
            s.sections.add(KocretSection("Part ${s.sections.size + 1}", engine.playheadSec, 1, false, KocretPalette.sectionColors[s.sections.size % KocretPalette.sectionColors.size]))
            s.sections.sortBy { it.startSec }
            refreshAllUI()
        }
        addBtn("Zoom -") { timelineView.zoomPxPerSec = max(8f, timelineView.zoomPxPerSec / 1.3f); timelineView.requestLayout() }
        addBtn("Zoom +") { timelineView.zoomPxPerSec = kotlin.math.min(90f, timelineView.zoomPxPerSec * 1.3f); timelineView.requestLayout() }

        tbScroll.addView(tb)
        col.addView(tbScroll)

        val hScroll = HorizontalScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f) }
        val vScroll = ScrollView(this)
        timelineView = KocretTimelineView(this).apply {
            engine = this@MainActivity.engine
            onSeek = { sec -> this@MainActivity.engine.seekToSec(sec); refreshTransport() }
        }
        vScroll.addView(timelineView)
        hScroll.addView(vScroll)
        col.addView(hScroll)
        return col
    }

    // ------------------------------------------------------------------------
    // TAB 2: MIXER & FX (Audio Tracks + Groove Bus + Click + Cue + Master + Kit Mixer)
    // ------------------------------------------------------------------------
    private fun buildMixerTab(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(6), dp(4), dp(6), dp(4)) }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val modeBtn = makePill("Mode: Console Mixer") {
            showingKitMixer = !showingKitMixer
            rebuildMixerUI()
        }
        modeBtn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(6) }
        top.addView(modeBtn)

        val limBtn = makePill("LIM", Color.rgb(22, 101, 52), Color.rgb(74, 222, 128)) {}
        limBtn.setOnClickListener {
            engine.limiterEnabled = !engine.limiterEnabled
            stylePill(limBtn, if (engine.limiterEnabled) Color.rgb(22, 101, 52) else Color.rgb(34, 40, 56), if (engine.limiterEnabled) Color.rgb(74, 222, 128) else Color.rgb(66, 78, 108), Color.WHITE)
        }
        limBtn.layoutParams = LinearLayout.LayoutParams(dp(48), dp(28)).apply { marginEnd = dp(8) }
        top.addView(limBtn)

        top.addView(TextView(this).apply {
            text = "Groove FX: EQ Low / High & Delay tersedia di strip Groove Bus"
            setTextColor(Color.rgb(148, 163, 184))
            textSize = 10.5f
        })
        col.addView(top)

        val hScroll = HorizontalScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f) }
        mixerChannelsContainer = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(6), 0, dp(4)) }
        hScroll.addView(mixerChannelsContainer)
        col.addView(hScroll)
        return col
    }

    private fun rebuildMixerUI() {
        mixerChannelsContainer.removeAllViews()
        if (showingKitMixer) {
            for (kp in engine.kitPieces) {
                mixerChannelsContainer.addView(buildChannelCard(kp.name, kp.color, (kp.volume * 100).toInt(), kp.muted, false,
                    onVol = { kp.volume = it / 100f },
                    onMute = { kp.muted = !kp.muted; rebuildMixerUI() },
                    onSolo = null,
                    extraInfo = if (kp.midiChannel > 0) "Ch${kp.midiChannel} N${kp.midiNote}" else "N${kp.midiNote}"
                ))
            }
            return
        }

        // Master
        mixerChannelsContainer.addView(buildChannelCard("MASTER", Color.rgb(245, 158, 11), (engine.masterVolume * 100).toInt(), false, false,
            onVol = { engine.masterVolume = it / 100f }, onMute = null, onSolo = null, extraInfo = engine.splitRouting.label
        ))

        // Groove Bus + FX sliders
        mixerChannelsContainer.addView(buildGrooveBusCard())

        // Click & Cue
        mixerChannelsContainer.addView(buildChannelCard("CLICK", Color.rgb(56, 189, 248), (engine.clickVolume * 100).toInt(), !engine.clickEnabled, false,
            onVol = { engine.clickVolume = it / 100f },
            onMute = { engine.clickEnabled = !engine.clickEnabled; refreshTransport(); rebuildMixerUI() },
            onSolo = null, extraInfo = "Metronome"
        ))
        mixerChannelsContainer.addView(buildChannelCard("CUE", Color.rgb(168, 85, 247), (engine.cueVolume * 100).toInt(), !engine.cueEnabled, false,
            onVol = { engine.cueVolume = it / 100f },
            onMute = { engine.cueEnabled = !engine.cueEnabled; rebuildMixerUI() },
            onSolo = null, extraInfo = "Pre-Cue"
        ))

        // Audio tracks
        for (tr in engine.currentSong.tracks) {
            mixerChannelsContainer.addView(buildChannelCard(tr.name, tr.color, (tr.volume * 100).toInt(), tr.muted, tr.solo,
                onVol = { tr.volume = it / 100f },
                onMute = { tr.muted = !tr.muted; rebuildMixerUI() },
                onSolo = { tr.solo = !tr.solo; rebuildMixerUI() },
                extraInfo = if (tr.warpEnabled) "WARP" else "Audio"
            ))
        }
    }

    private fun buildGrooveBusCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(24, 29, 42))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(dp(146), ViewGroup.LayoutParams.MATCH_PARENT).apply { marginEnd = dp(6) }
        }
        card.addView(TextView(this).apply { text = "GROOVE BUS"; setTextColor(Color.rgb(245, 158, 11)); textSize = 11f; typeface = Typeface.DEFAULT_BOLD })
        card.addView(makeSmallSlider("Vol", (engine.grooveVolume * 100).toInt(), 120) { engine.grooveVolume = it / 100f })
        card.addView(makeSmallSlider("EQ Low", (engine.grooveFX.eqLowDb + 12f).toInt(), 24) { engine.grooveFX.eqLowDb = it - 12f })
        card.addView(makeSmallSlider("EQ Hi", (engine.grooveFX.eqHighDb + 12f).toInt(), 24) { engine.grooveFX.eqHighDb = it - 12f })
        card.addView(makeSmallSlider("Delay", (engine.grooveFX.delayMix * 100).toInt(), 100) { engine.grooveFX.delayMix = it / 100f })

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(4), 0, 0) }
        row.addView(makePill("M", if (engine.grooveMuted) Color.rgb(185, 28, 28) else Color.rgb(34, 40, 56), Color.rgb(100, 116, 139)) {
            engine.grooveMuted = !engine.grooveMuted; rebuildMixerUI()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(36), dp(26)).apply { marginEnd = dp(4) } })
        row.addView(makePill("S", if (engine.grooveSolo) Color.rgb(202, 138, 4) else Color.rgb(34, 40, 56), Color.rgb(100, 116, 139)) {
            engine.grooveSolo = !engine.grooveSolo; rebuildMixerUI()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(36), dp(26)) })
        card.addView(row)
        return card
    }

    private fun buildChannelCard(
        title: String,
        accent: Int,
        volPct: Int,
        muted: Boolean,
        solo: Boolean,
        onVol: (Int) -> Unit,
        onMute: (() -> Unit)?,
        onSolo: (() -> Unit)?,
        extraInfo: String
    ): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(22, 26, 38))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(dp(118), ViewGroup.LayoutParams.MATCH_PARENT).apply { marginEnd = dp(6) }
        }
        card.addView(TextView(this).apply { text = title.take(12); setTextColor(accent); textSize = 11f; typeface = Typeface.DEFAULT_BOLD })
        card.addView(TextView(this).apply { text = extraInfo; setTextColor(Color.rgb(148, 163, 184)); textSize = 9.5f })
        card.addView(makeSmallSlider("Vol", volPct, 120, onVol))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(4), 0, 0) }
        if (onMute != null) {
            row.addView(makePill("M", if (muted) Color.rgb(185, 28, 28) else Color.rgb(34, 40, 56), Color.rgb(100, 116, 139), Color.WHITE, 10.5f, onMute).apply {
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(26)).apply { marginEnd = dp(4) }
            })
        }
        if (onSolo != null) {
            row.addView(makePill("S", if (solo) Color.rgb(202, 138, 4) else Color.rgb(34, 40, 56), Color.rgb(100, 116, 139), Color.WHITE, 10.5f, onSolo).apply {
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(26))
            })
        }
        card.addView(row)
        return card
    }

    private fun makeSmallSlider(label: String, cur: Int, maxVal: Int, onChange: (Int) -> Unit): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(3), 0, dp(2)) }
        val tv = TextView(this).apply { text = "$label: $cur"; setTextColor(Color.rgb(203, 213, 225)); textSize = 9.5f }
        val sb = SeekBar(this).apply {
            max = maxVal
            progress = cur.coerceIn(0, maxVal)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    tv.text = "$label: $p"
                    if (fromUser) onChange(p)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        box.addView(tv)
        box.addView(sb)
        return box
    }

    // ------------------------------------------------------------------------
    // TAB 3: CHORDS & LYRICS
    // ------------------------------------------------------------------------
    private fun buildChordsTab(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(6), dp(8), dp(6)) }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        bar.addView(makePill("Transpose -1") {
            engine.currentSong.transposeSemitones--
            refreshChordsUI()
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(4) } })
        transposeBadge = TextView(this).apply {
            text = "Key: G (0)"
            setTextColor(Color.rgb(255, 200, 64))
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(6), 0, dp(6), 0)
        }
        bar.addView(transposeBadge)
        bar.addView(makePill("Transpose +1") {
            engine.currentSong.transposeSemitones++
            refreshChordsUI()
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(6) } })
        bar.addView(makePill("Reset Key") {
            engine.currentSong.transposeSemitones = 0
            refreshChordsUI()
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)) })
        col.addView(bar)

        val split = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(6) }
        }
        chordsEditor = EditText(this).apply {
            setBackgroundColor(Color.rgb(22, 26, 38))
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = dp(6) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    engine.currentSong.lyricsText = s?.toString() ?: ""
                    val tr = KocretChordTransposer.transposeLyrics(engine.currentSong.lyricsText, engine.currentSong.transposeSemitones)
                    chordsPreview.text = tr
                    performLyricsText.text = tr
                }
            })
        }
        val prevScroll = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(18, 22, 32))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }
        chordsPreview = TextView(this).apply {
            setTextColor(Color.rgb(254, 240, 138))
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        prevScroll.addView(chordsPreview)
        split.addView(chordsEditor)
        split.addView(prevScroll)
        col.addView(split)
        return col
    }

    // ------------------------------------------------------------------------
    // TAB 4: GROOVE MIDI (100% Parity with macOS Groove MIDI!)
    // ------------------------------------------------------------------------
    private fun buildGrooveMidiTab(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Row 1 toolbar
        val r1Scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; setBackgroundColor(Color.rgb(22, 26, 38)) }
        val r1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(6), dp(3), dp(6), dp(3)) }

        patSelectSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, KocretPalette.grooveShortTitles)
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(28)).apply { marginEnd = dp(4) }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    val key = KocretPalette.grooveKeys.getOrElse(pos) { "varA" }
                    if (engine.editingPatKey != key) {
                        engine.editingPatKey = key
                        syncPatternControls()
                        patternGridView.reloadGridLayout()
                        updateGrooveDockHighlights()
                    }
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        r1.addView(patSelectSpinner)

        patLenSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("1 Bar (16)", "2 Bar (32)", "4 Bar (64)"))
            layoutParams = LinearLayout.LayoutParams(dp(106), dp(28)).apply { marginEnd = dp(4) }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    val steps = when (pos) { 1 -> 32; 2 -> 64; else -> 16 }
                    engine.setEditingPatternSteps(steps)
                    patternGridView.reloadGridLayout()
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        r1.addView(patLenSpinner)

        val sabetKeys = listOf("C", "Cs", "D", "F", "G", "A", "B")
        sabetSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, sabetKeys)
            layoutParams = LinearLayout.LayoutParams(dp(66), dp(28)).apply { marginEnd = dp(4) }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    engine.updateSabetKey(sabetKeys[pos])
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        r1.addView(sabetSpinner)

        fun addR1(lbl: String, bg: Int = Color.rgb(34, 40, 56), br: Int = Color.rgb(66, 78, 108), fn: () -> Unit) {
            r1.addView(makePill(lbl, bg, br, Color.WHITE, 10f, fn).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginEnd = dp(3) }
            })
        }

        val fillBg = Color.rgb(61, 36, 92); val fillBr = Color.rgb(168, 85, 247)
        addR1("Fill 1", fillBg, fillBr) { triggerGrooveKey("fill1", "FILL 1") }
        addR1("Fill 2", fillBg, fillBr) { triggerGrooveKey("fill2", "FILL 2") }
        addR1("Fill 3", fillBg, fillBr) { triggerGrooveKey("fill3", "FILL 3") }
        addR1("Fill 4", fillBg, fillBr) { triggerGrooveKey("fill4", "FILL 4") }
        addR1("Break") { triggerGrooveKey("break", "BREAK") }
        addR1("+ Kit WAV", Color.rgb(22, 101, 52), Color.rgb(74, 222, 128)) { pickCustomKitWav.launch(arrayOf("audio/*")) }
        addR1("Copy") { engine.copyEditingPattern() }
        addR1("Paste") { if (engine.pasteToEditingPattern()) { patternGridView.reloadGridLayout(); autoSavePatternsOnly() } }
        addR1("2x Bar", Color.rgb(30, 58, 138), Color.rgb(96, 165, 250)) { if (engine.doubleEditingPattern()) { syncPatternControls(); patternGridView.reloadGridLayout(); autoSavePatternsOnly() } }

        r1Scroll.addView(r1)
        col.addView(r1Scroll)

        // Row 2 toolbar (Vel, Quant, Swing, Hum, Shift, Vel-/+, Undo, Redo, Delete All)
        val r2Scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; setBackgroundColor(Color.rgb(18, 22, 32)) }
        val r2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(6), dp(3), dp(6), dp(3)) }

        velLabel = TextView(this).apply { text = "Vel:112"; setTextColor(Color.rgb(255, 200, 64)); textSize = 10f; typeface = Typeface.DEFAULT_BOLD }
        r2.addView(velLabel)
        r2.addView(SeekBar(this).apply {
            max = 112; progress = 97
            layoutParams = LinearLayout.LayoutParams(dp(76), dp(24))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) { engine.drawVelocity = p + 15; velLabel.text = "Vel:${engine.drawVelocity}" }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })

        quantSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, QuantizeMode.values().map { it.label })
            setSelection(QuantizeMode.Q16.ordinal)
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(26)).apply { marginEnd = dp(3) }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { engine.quantizeMode = QuantizeMode.values()[pos] }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        r2.addView(quantSpinner)

        fun addR2(lbl: String, bg: Int = Color.rgb(34, 40, 56), br: Int = Color.rgb(66, 78, 108), fn: () -> Unit): TextView {
            val b = makePill(lbl, bg, br, Color.WHITE, 10f, fn).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginEnd = dp(3) }
            }
            r2.addView(b)
            return b
        }

        addR2("Apply Q") { engine.quantizeEditingPattern(); patternGridView.invalidate(); autoSavePatternsOnly() }

        swingLabel = TextView(this).apply { text = "Swg:0%"; setTextColor(Color.rgb(203, 213, 225)); textSize = 9.5f }
        r2.addView(swingLabel)
        r2.addView(SeekBar(this).apply {
            max = 45; progress = 0; layoutParams = LinearLayout.LayoutParams(dp(64), dp(24))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) { engine.swingPct = p; swingLabel.text = "Swg:$p%" }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })

        humLabel = TextView(this).apply { text = "Hum:25%"; setTextColor(Color.rgb(203, 213, 225)); textSize = 9.5f }
        r2.addView(humLabel)
        r2.addView(SeekBar(this).apply {
            max = 100; progress = 25; layoutParams = LinearLayout.LayoutParams(dp(64), dp(24))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) { engine.humanizePct = p; humLabel.text = "Hum:$p%" }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })

        addR2("◀ Shift") { engine.shiftEditingPatternBy(-1); patternGridView.invalidate(); autoSavePatternsOnly() }
        addR2("Shift ▶") { engine.shiftEditingPatternBy(1); patternGridView.invalidate(); autoSavePatternsOnly() }
        addR2("Vel-") { engine.scaleEditingPatternVelocityBy(-12); patternGridView.invalidate(); autoSavePatternsOnly() }
        addR2("Vel+") { engine.scaleEditingPatternVelocityBy(12); patternGridView.invalidate(); autoSavePatternsOnly() }
        addR2("Undo") { if (engine.undoPattern()) { syncPatternControls(); patternGridView.reloadGridLayout(); autoSavePatternsOnly() } }
        addR2("Redo") { if (engine.redoPattern()) { syncPatternControls(); patternGridView.reloadGridLayout(); autoSavePatternsOnly() } }
        addR2("Delete All", Color.rgb(127, 29, 29), Color.rgb(248, 113, 113)) { engine.clearEditingPattern(); patternGridView.invalidate(); autoSavePatternsOnly() }

        r2Scroll.addView(r2)
        col.addView(r2Scroll)

        // Row 3 toolbar (REC MIDI, Overdub/Replace, MIDI Learn, Reset, Synth Kit, Kit menu, Pattern menu, BLE MIDI, MIDI Status)
        val r3Scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; setBackgroundColor(Color.rgb(15, 18, 26)) }
        val r3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(6), dp(3), dp(6), dp(3)) }

        recMidiBtn = makePill("REC MIDI: OFF") {
            engine.midiRecEnabled = !engine.midiRecEnabled
            recMidiBtn.text = if (engine.midiRecEnabled) "REC MIDI: ON" else "REC MIDI: OFF"
            stylePill(recMidiBtn, if (engine.midiRecEnabled) Color.rgb(185, 28, 28) else Color.rgb(34, 40, 56), if (engine.midiRecEnabled) Color.rgb(248, 113, 113) else Color.rgb(66, 78, 108), Color.WHITE)
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginEnd = dp(3) } }
        r3.addView(recMidiBtn)

        modeMidiBtn = makePill("Mode: Overdub") {
            engine.midiReplaceMode = !engine.midiReplaceMode
            modeMidiBtn.text = if (engine.midiReplaceMode) "Mode: Replace" else "Mode: Overdub"
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginEnd = dp(3) } }
        r3.addView(modeMidiBtn)

        midiLearnBtn = makePill("MIDI Learn: OFF") {
            engine.midiLearnMode = !engine.midiLearnMode
            if (!engine.midiLearnMode) engine.midiLearningLaneId = null
            midiLearnBtn.text = if (engine.midiLearnMode) "MIDI Learn: ON" else "MIDI Learn: OFF"
            stylePill(midiLearnBtn, if (engine.midiLearnMode) Color.rgb(180, 83, 9) else Color.rgb(34, 40, 56), if (engine.midiLearnMode) Color.rgb(251, 191, 36) else Color.rgb(66, 78, 108), Color.WHITE)
            patternGridView.invalidate()
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginEnd = dp(3) } }
        r3.addView(midiLearnBtn)

        r3.addView(makePill("Reset") { engine.resetEditingPattern(); patternGridView.reloadGridLayout(); autoSavePatternsOnly() }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginEnd = dp(3) } })
        val synthBtnR3 = makePill("+ Synth Kit ▾", Color.rgb(30, 58, 138), Color.rgb(96, 165, 250)).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginEnd = dp(3) } }; synthBtnR3.setOnClickListener { showSynthKitMenu(it) }; r3.addView(synthBtnR3)
        val kitMenuBtn = makePill("Kit ▾").apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginEnd = dp(3) } }; kitMenuBtn.setOnClickListener { showKitMenu(it) }; r3.addView(kitMenuBtn)
        val patMenuBtn = makePill("Pattern ▾").apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginEnd = dp(3) } }; patMenuBtn.setOnClickListener { showPatternMenu(it) }; r3.addView(patMenuBtn)
        r3.addView(makePill("BLE MIDI", Color.rgb(30, 58, 138), Color.rgb(56, 189, 248)) { openBleMidiDialog() }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginEnd = dp(6) } })

        midiStatusLabel = TextView(this).apply {
            text = "MIDI IN: Siap (USB OTG / BLE)"
            setTextColor(Color.rgb(147, 197, 253))
            textSize = 10f
            typeface = Typeface.MONOSPACE
        }
        r3.addView(midiStatusLabel)

        r3Scroll.addView(r3)
        col.addView(r3Scroll)

        // Pattern Grid Canvas
        val hScroll = HorizontalScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f) }
        val vScroll = ScrollView(this)
        patternGridView = KocretPatternGridView(this).apply {
            engine = this@MainActivity.engine
            onPatternModified = { autoSavePatternsOnly() }
            onKitPieceClicked = { kp ->
                if (this@MainActivity.engine.midiLearnMode) {
                    midiStatusLabel.text = "MIDI LEARN: Tekan pad/tuts MIDI untuk '${kp.name}'..."
                }
            }
        }
        vScroll.addView(patternGridView)
        hScroll.addView(vScroll)
        col.addView(hScroll)
        return col
    }

    // ------------------------------------------------------------------------
    // TAB 5: AI & I/O (Routing, USB/BLE MIDI, Wi-Fi Remote + PIN, Online AI Stem)
    // ------------------------------------------------------------------------
    private fun buildAiIoTab(): View {
        val scroll = ScrollView(this)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(8), dp(8), dp(8), dp(8)) }

        // Card 1: Online AI Stem Splitter
        val c1 = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(22, 26, 38)); setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        }
        c1.addView(TextView(this).apply { text = "ONLINE AI STEM SPLIT"; setTextColor(Color.rgb(255, 190, 64)); textSize = 12f; typeface = Typeface.DEFAULT_BOLD })
        c1.addView(TextView(this).apply {
            text = "Pisahkan Vocal, Drum, Bass & Instrumen cepat lewat cloud gratis, lalu muat hasilnya lewat '+ Audio/Stem' di tab Arrange."
            setTextColor(Color.rgb(180, 192, 215)); textSize = 11f; setPadding(0, dp(4), 0, dp(8))
        })
        c1.addView(makePill("Buka VocalRemover AI", Color.rgb(30, 58, 138), Color.rgb(96, 165, 250)) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://vocalremover.org/splitter-ai")))
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32)).apply { bottomMargin = dp(6) } })
        c1.addView(makePill("Muat Hasil Stem ke Arrange", Color.rgb(22, 101, 52), Color.rgb(74, 222, 128)) {
            selectTab(1); pickAudioTrack.launch(arrayOf("audio/*"))
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32)) })
        row.addView(c1)

        // Card 2: Audio Routing & Cue
        val c2 = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(22, 26, 38)); setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        }
        c2.addView(TextView(this).apply { text = "AUDIO ROUTING & PRE-CUE"; setTextColor(Color.rgb(56, 189, 248)); textSize = 12f; typeface = Typeface.DEFAULT_BOLD })
        ioRoutingText = TextView(this).apply {
            text = "Mode Output: ${engine.splitRouting.label}"
            setTextColor(Color.WHITE); textSize = 11.5f; setPadding(0, dp(6), 0, dp(6))
        }
        c2.addView(ioRoutingText)
        c2.addView(makePill("Ganti Routing (Stereo / Split L/R)") {
            cycleRouting()
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32)).apply { bottomMargin = dp(6) } })
        ioCueBtn = makePill("Pre-Cue Part: ON", Color.rgb(22, 101, 52), Color.rgb(74, 222, 128)) {
            engine.cueEnabled = !engine.cueEnabled
            ioCueBtn.text = if (engine.cueEnabled) "Pre-Cue Part: ON" else "Pre-Cue Part: OFF"
            stylePill(ioCueBtn, if (engine.cueEnabled) Color.rgb(22, 101, 52) else Color.rgb(34, 40, 56), if (engine.cueEnabled) Color.rgb(74, 222, 128) else Color.rgb(66, 78, 108), Color.WHITE)
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32)) }
        c2.addView(ioCueBtn)
        row.addView(c2)

        // Card 3: USB/BLE MIDI & Remote Wi-Fi
        val c3 = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(22, 26, 38)); setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f)
        }
        c3.addView(TextView(this).apply { text = "USB/BLE MIDI & REMOTE WI-FI"; setTextColor(Color.rgb(74, 222, 128)); textSize = 12f; typeface = Typeface.DEFAULT_BOLD })
        val midiBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(6), 0, dp(6)) }
        midiBtns.addView(makePill("Pair BLE MIDI", Color.rgb(30, 58, 138), Color.rgb(56, 189, 248)) { openBleMidiDialog() }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(30), 1f).apply { marginEnd = dp(4) } })
        ioMidiClockBtn = makePill("MIDI Clock: OFF") {
            engine.midiClockOutEnabled = !engine.midiClockOutEnabled
            ioMidiClockBtn.text = if (engine.midiClockOutEnabled) "MIDI Clock: ON" else "MIDI Clock: OFF"
            stylePill(ioMidiClockBtn, if (engine.midiClockOutEnabled) Color.rgb(22, 101, 52) else Color.rgb(34, 40, 56), Color.rgb(74, 222, 128), Color.WHITE)
        }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(30), 1f) }
        midiBtns.addView(ioMidiClockBtn)
        c3.addView(midiBtns)

        val remRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 0, 0, dp(4)) }
        ioRemoteBtn = makePill("Remote Web (Wi-Fi): OFF") { toggleRemoteServer() }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(30), 1.4f).apply { marginEnd = dp(4) } }
        remRow.addView(ioRemoteBtn)
        remRow.addView(makePill("Ganti PIN") { showChangePinDialog() }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(30), 0.7f) })
        c3.addView(remRow)

        ioRemoteUrlText = TextView(this).apply {
            text = "PIN: ${remoteServer.pinCode} • Remote belum aktif."
            setTextColor(Color.rgb(254, 240, 138)); textSize = 10.5f; setPadding(0, dp(2), 0, dp(6))
        }
        c3.addView(ioRemoteUrlText)

        ioMidiDevicesText = TextView(this).apply {
            text = "Belum ada controller MIDI terhubung."
            setTextColor(Color.rgb(180, 192, 215)); textSize = 10.5f
        }
        c3.addView(ioMidiDevicesText)
        row.addView(c3)

        scroll.addView(row)
        return scroll
    }

    // ------------------------------------------------------------------------
    // ALWAYS-VISIBLE GROOVE DOCK, SECTION STRIP & TRANSPORT DOCK
    // ------------------------------------------------------------------------
    private fun buildGrooveDockBar(): View {
        val scroll = HorizontalScrollView(this).apply {
            setBackgroundColor(Color.rgb(18, 21, 30))
            isHorizontalScrollBarEnabled = false
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(3), dp(6), dp(3))
        }
        row.addView(TextView(this).apply {
            text = "GROOVE:"
            setTextColor(Color.rgb(255, 184, 64))
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, dp(6), 0)
        })

        for (i in KocretPalette.grooveKeys.indices) {
            val key = KocretPalette.grooveKeys[i]
            val title = KocretPalette.grooveTitles[i]
            val b = makePill(title, textSizeSp = 9.5f) { triggerGrooveKey(key, title) }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginEnd = dp(4) }
            }
            grooveDockButtons.add(b)
            row.addView(b)
        }

        row.addView(makePill("+ Kit WAV", Color.rgb(22, 101, 52), Color.rgb(74, 222, 128), Color.WHITE, 9.5f) {
            pickCustomKitWav.launch(arrayOf("audio/*"))
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginStart = dp(4); marginEnd = dp(4) } })

        val dockSynthBtn = makePill("+ Synth Kit ▾", Color.rgb(30, 58, 138), Color.rgb(96, 165, 250), Color.WHITE, 9.5f).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26))
        }
        dockSynthBtn.setOnClickListener { showSynthKitMenu(it) }
        row.addView(dockSynthBtn)

        scroll.addView(row)
        return scroll
    }

    private fun buildSectionStripBar(): View {
        val scroll = HorizontalScrollView(this).apply {
            setBackgroundColor(Color.rgb(14, 17, 24))
            isHorizontalScrollBarEnabled = false
        }
        sectionStripContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        scroll.addView(sectionStripContainer)
        return scroll
    }

    private fun buildTransportDock(): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(12, 14, 20))
        }
        val scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }

        playBtn = makePill("▶ Play", Color.rgb(22, 101, 52), Color.rgb(74, 222, 128)) {
            engine.togglePlay(); refreshTransport()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(66), dp(30)).apply { marginEnd = dp(4) } }
        row.addView(playBtn)

        row.addView(makePill("■ Stop") {
            engine.stopAndRewind(); refreshTransport()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(58), dp(30)).apply { marginEnd = dp(4) } })

        recBtn = makePill("● Rec", Color.rgb(90, 22, 22), Color.rgb(248, 113, 113)) {
            if (engine.isRecording) engine.stopRecording() else requestMicAndRecord()
            refreshTransport()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(56), dp(30)).apply { marginEnd = dp(6) } }
        row.addView(recBtn)

        timeReadout = TextView(this).apply {
            text = "00:00.0 | B1.1"
            setTextColor(Color.rgb(125, 211, 252))
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setPadding(dp(4), 0, dp(8), 0)
        }
        row.addView(timeReadout)

        clickBtn = makePill("Click: ON") { engine.clickEnabled = !engine.clickEnabled; refreshTransport() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply { marginEnd = dp(4) }
        }
        row.addView(clickBtn)

        grooveBtn = makePill("Groove: OFF") { engine.toggleGroove(); refreshTransport() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply { marginEnd = dp(4) }
        }
        row.addView(grooveBtn)

        loopBtn = makePill("Loop: OFF") { engine.loopEnabled = !engine.loopEnabled; refreshTransport() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply { marginEnd = dp(6) }
        }
        row.addView(loopBtn)

        row.addView(makePill("-") {
            engine.currentSong.bpm = max(40.0, engine.currentSong.bpm - 1.0); refreshTransport()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(2) } })

        bpmText = TextView(this).apply {
            text = "120 BPM"
            setTextColor(Color.rgb(255, 200, 64))
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), 0, dp(4), 0)
            setOnClickListener { showBpmEditDialog() }
        }
        row.addView(bpmText)

        row.addView(makePill("+") {
            engine.currentSong.bpm = kotlin.math.min(260.0, engine.currentSong.bpm + 1.0); refreshTransport()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(4) } })

        row.addView(makePill("Tap") { onTapTempo() }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(28)).apply { marginEnd = dp(6) }
        })

        routingBtn = makePill(engine.splitRouting.label) { cycleRouting() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(6) }
        }
        row.addView(routingBtn)

        vuMeter = KocretVuMeterView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(84), dp(24))
        }
        row.addView(vuMeter)

        scroll.addView(row)
        wrap.addView(scroll)

        statusBarText = TextView(this).apply {
            setTextColor(Color.rgb(148, 163, 184))
            textSize = 9.5f
            setPadding(dp(8), 0, dp(8), dp(3))
        }
        wrap.addView(statusBarText)
        return wrap
    }

    // ------------------------------------------------------------------------
    // Actions & Helpers
    // ------------------------------------------------------------------------
    private fun selectTab(index: Int) {
        activeTabIndex = index
        for (i in tabContainers.indices) {
            tabContainers[i].visibility = if (i == index) View.VISIBLE else View.GONE
            val sel = (i == index)
            stylePill(tabButtons[i], if (sel) Color.rgb(245, 158, 11) else Color.rgb(34, 40, 56), if (sel) Color.rgb(253, 224, 71) else Color.rgb(66, 78, 108), if (sel) Color.BLACK else Color.WHITE)
        }
        if (index == 2) rebuildMixerUI()
        if (index == 4) patternGridView.reloadGridLayout()
    }

    private fun triggerGrooveKey(key: String, label: String) {
        val idx = KocretPalette.grooveKeys.indexOf(key)
        if (idx < 0) return
        engine.editingPatKey = key
        patSelectSpinner.setSelection(idx, false)
        if (KocretPalette.isFillKey(key)) {
            if (engine.isGrooveRunning || engine.isPlaying) {
                engine.queueFill(key)
                setStatus("Groove: $label di-queue!")
            } else {
                setStatus("Mengedit $label (nyalakan Groove untuk dengar).")
            }
        } else {
            engine.activeVarKey = key
            if (!engine.isGrooveRunning && !engine.isPlaying) {
                engine.startGroove()
                refreshTransport()
            }
            setStatus("Groove aktif: $label")
        }
        syncPatternControls()
        updateGrooveDockHighlights()
        patternGridView.reloadGridLayout()
    }

    private fun syncPatternControls() {
        val idx = KocretPalette.grooveKeys.indexOf(engine.editingPatKey)
        if (idx >= 0) patSelectSpinner.setSelection(idx, false)
        val pat = engine.patterns[engine.editingPatKey]
        if (pat != null) {
            val lenIdx = when (pat.steps) { 32 -> 1; 64 -> 2; else -> 0 }
            patLenSpinner.setSelection(lenIdx, false)
        }
    }

    private fun updateGrooveDockHighlights() {
        val act = engine.activeVarKey
        val edit = engine.editingPatKey
        for (i in grooveDockButtons.indices) {
            val k = KocretPalette.grooveKeys[i]
            val b = grooveDockButtons[i]
            val isAct = (k == act)
            val isEdit = (k == edit)
            val isFill = KocretPalette.isFillKey(k)
            when {
                isAct -> stylePill(b, Color.rgb(245, 158, 11), Color.rgb(254, 240, 138), Color.BLACK)
                isFill -> stylePill(b, Color.rgb(61, 36, 92), if (isEdit) Color.rgb(240, 171, 252) else Color.rgb(147, 51, 234), Color.WHITE)
                k == "intro" || k == "ending" -> stylePill(b, Color.rgb(22, 60, 76), if (isEdit) Color.rgb(103, 232, 249) else Color.rgb(56, 189, 248), Color.WHITE)
                else -> stylePill(b, Color.rgb(34, 40, 56), if (isEdit) Color.rgb(245, 158, 11) else Color.rgb(66, 78, 108), Color.WHITE)
            }
        }
    }

    private fun refreshAllUI() {
        val s = engine.currentSong
        songInfoBadge.text = "[${engine.activeSongIndex + 1}/${engine.songs.size}] ${s.title} • ${s.keyName} • ${s.bpm.toInt()} BPM"
        songSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, engine.songs.map { it.title })
        songSpinner.setSelection(engine.activeSongIndex, false)
        refreshTransport()
        refreshSectionsUI()
        refreshChordsUI()
        syncPatternControls()
        updateGrooveDockHighlights()
        rebuildMixerUI()
        timelineView.requestLayout()
        timelineView.invalidate()
        patternGridView.reloadGridLayout()
    }

    private fun refreshTransport() {
        val s = engine.currentSong
        playBtn.text = if (engine.isPlaying) "⏸ Pause" else "▶ Play"
        stylePill(playBtn, if (engine.isPlaying) Color.rgb(245, 158, 11) else Color.rgb(22, 101, 52), if (engine.isPlaying) Color.rgb(253, 224, 71) else Color.rgb(74, 222, 128), if (engine.isPlaying) Color.BLACK else Color.WHITE)
        recBtn.text = if (engine.isRecording) "■ Stop Rec" else "● Rec"
        clickBtn.text = if (engine.clickEnabled) "Click: ON" else "Click: OFF"
        stylePill(clickBtn, if (engine.clickEnabled) Color.rgb(202, 138, 4) else Color.rgb(34, 40, 56), if (engine.clickEnabled) Color.rgb(253, 224, 71) else Color.rgb(66, 78, 108), if (engine.clickEnabled) Color.BLACK else Color.WHITE)
        grooveBtn.text = if (engine.isGrooveRunning) "Groove: ON" else "Groove: OFF"
        stylePill(grooveBtn, if (engine.isGrooveRunning) Color.rgb(22, 101, 52) else Color.rgb(34, 40, 56), if (engine.isGrooveRunning) Color.rgb(74, 222, 128) else Color.rgb(66, 78, 108), Color.WHITE)
        loopBtn.text = if (engine.loopEnabled) "Loop: ON" else "Loop: OFF"
        stylePill(loopBtn, if (engine.loopEnabled) Color.rgb(30, 58, 138) else Color.rgb(34, 40, 56), if (engine.loopEnabled) Color.rgb(96, 165, 250) else Color.rgb(66, 78, 108), Color.WHITE)
        bpmText.text = "${s.bpm.toInt()} BPM"
        routingBtn.text = engine.splitRouting.label
        if (::ioRoutingText.isInitialized) ioRoutingText.text = "Mode Output: ${engine.splitRouting.label}"
    }

    private fun refreshSectionsUI() {
        sectionStripContainer.removeAllViews()
        performPartsGrid.removeAllViews()
        val secs = engine.currentSong.sections
        for (i in secs.indices) {
            val sec = secs[i]
            val repTxt = if (sec.repeatCount == 0) "∞" else "${sec.repeatCount}x"
            sectionStripContainer.addView(makePill("${sec.name} ${sec.startSec.toInt()}s ($repTxt)", sec.color, Color.WHITE, Color.BLACK, 10f) {
                engine.seekToSec(sec.startSec)
                refreshTransport()
            }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(24)).apply { marginEnd = dp(4) } })

            performPartsGrid.addView(makePill("${i + 1}. ${sec.name}  •  ${sec.startSec.toInt()}s  [$repTxt]", sec.color, Color.WHITE, Color.BLACK, 12f) {
                engine.seekToSec(sec.startSec)
                performSectionTitle.text = "PART: ${sec.name.uppercase()}"
            }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)).apply { bottomMargin = dp(5) } })
        }
    }

    private fun refreshChordsUI() {
        val s = engine.currentSong
        val keyShown = KocretChordTransposer.transposeNote(s.keyName, s.transposeSemitones)
        val sign = if (s.transposeSemitones > 0) "+${s.transposeSemitones}" else "${s.transposeSemitones}"
        transposeBadge.text = "Key: $keyShown ($sign)"
        if (chordsEditor.text.toString() != s.lyricsText) chordsEditor.setText(s.lyricsText)
        val transposed = KocretChordTransposer.transposeLyrics(s.lyricsText, s.transposeSemitones)
        chordsPreview.text = transposed
        performLyricsText.text = transposed
    }

    private fun cycleRouting() {
        val vals = SplitRoutingMode.values()
        engine.splitRouting = vals[(engine.splitRouting.ordinal + 1) % vals.size]
        refreshTransport()
        setStatus("Audio Routing: ${engine.splitRouting.label}")
    }

    private fun onTapTempo() {
        val now = System.currentTimeMillis()
        if (tapTimes.isNotEmpty() && now - tapTimes.last() > 2200L) tapTimes.clear()
        tapTimes.addLast(now)
        while (tapTimes.size > 6) tapTimes.removeFirst()
        if (tapTimes.size >= 2) {
            val avgMs = (tapTimes.last() - tapTimes.first()).toDouble() / (tapTimes.size - 1)
            val bpm = (60000.0 / avgMs).coerceIn(40.0, 260.0)
            engine.currentSong.bpm = bpm.roundToInt().toDouble()
            refreshTransport()
        }
    }

    private fun showBpmEditDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(engine.currentSong.bpm.toInt().toString())
        }
        AlertDialog.Builder(this).setTitle("Atur BPM (40–260)").setView(input)
            .setPositiveButton("Terapkan") { _, _ ->
                engine.currentSong.bpm = (input.text.toString().toDoubleOrNull() ?: engine.currentSong.bpm).coerceIn(40.0, 260.0)
                refreshAllUI()
            }.setNegativeButton("Batal", null).show()
    }

    private fun showSynthKitMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        val kits = listOf("Kick Punch", "Snare Tight", "Hi-Hat Closed", "Hi-Hat Open", "Clap Studio", "Shaker", "Cowbell", "Rimshot")
        kits.forEachIndexed { idx, k -> menu.menu.add(0, idx, idx, k) }
        menu.setOnMenuItemClickListener { item ->
            engine.addSynthKitPiece(kits[item.itemId])
            patternGridView.reloadGridLayout()
            autoSaveGrooveSession()
            true
        }
        menu.show()
    }

    private fun showKitMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, 1, 1, "Simpan Kit (.kocretkit)")
        menu.menu.add(0, 2, 2, "Muat Kit (.kocretkit)")
        menu.menu.add(0, 3, 3, "Reset Kit Bawaan")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> pickSaveKit.launch("${engine.currentKitName.replace(" ", "_")}.kocretkit")
                2 -> pickLoadKit.launch(arrayOf("*/*"))
                3 -> { engine.resetDefaultKit(); patternGridView.reloadGridLayout(); autoSaveGrooveSession() }
            }
            true
        }
        menu.show()
    }

    private fun showPatternMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, 1, 1, "Simpan Semua 11 Pattern (.kocretbank)")
        menu.menu.add(0, 2, 2, "Muat Pattern / Bank")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> pickSavePatternBank.launch("GrooveBank.kocretbank")
                2 -> pickLoadPattern.launch(arrayOf("*/*"))
            }
            true
        }
        menu.show()
    }

    private fun toggleRemoteServer() {
        if (remoteServer.isRunning) {
            remoteServer.stop()
            ioRemoteBtn.text = "Remote Web (Wi-Fi): OFF"
            stylePill(ioRemoteBtn, Color.rgb(34, 40, 56), Color.rgb(66, 78, 108), Color.WHITE)
            ioRemoteUrlText.text = "PIN: ${remoteServer.pinCode} • Remote dimatikan."
        } else {
            if (remoteServer.start()) {
                val url = "http://${remoteServer.getLocalIpAddress()}:${remoteServer.port}"
                ioRemoteBtn.text = "Remote Web (Wi-Fi): ON"
                stylePill(ioRemoteBtn, Color.rgb(22, 101, 52), Color.rgb(74, 222, 128), Color.WHITE)
                ioRemoteUrlText.text = "Buka di HP/Browser: $url  |  PIN: ${remoteServer.pinCode}"
            } else {
                setStatus("Gagal membuka server port 8088.")
            }
        }
    }

    private fun showChangePinDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(remoteServer.pinCode)
        }
        AlertDialog.Builder(this).setTitle("Ganti PIN Remote Wi-Fi (4 Digit)").setView(input)
            .setPositiveButton("Simpan") { _, _ ->
                val p = input.text.toString().filter { it.isDigit() }.take(4).padStart(4, '0')
                remoteServer.pinCode = p
                getSharedPreferences("kocret_prefs", MODE_PRIVATE).edit().putString("remote_pin", p).apply()
                ioRemoteUrlText.text = "PIN diperbarui: $p"
            }
            .setNeutralButton("Acak") { _, _ ->
                val p = String.format("%04d", Random.nextInt(1000, 9999))
                remoteServer.pinCode = p
                getSharedPreferences("kocret_prefs", MODE_PRIVATE).edit().putString("remote_pin", p).apply()
                ioRemoteUrlText.text = "PIN acak baru: $p"
            }
            .setNegativeButton("Batal", null).show()
    }

    private fun openBleMidiDialog() {
        if (Build.VERSION.SDK_INT >= 31) {
            val need = mutableListOf<String>()
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.BLUETOOTH_SCAN)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.BLUETOOTH_CONNECT)
            if (need.isNotEmpty()) {
                ActivityCompat.requestPermissions(this, need.toTypedArray(), 202)
                return
            }
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 202)
            return
        }

        val found = mutableListOf<Pair<android.bluetooth.BluetoothDevice, String>>()
        val adapter = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1)
        val dlg = AlertDialog.Builder(this)
            .setTitle("Cari Perangkat BLE MIDI...")
            .setAdapter(adapter) { _, which ->
                val (dev, label) = found[which]
                midiManager.connectBleMidiDevice(dev, label)
            }
            .setNegativeButton("Tutup") { _, _ -> midiManager.stopBleScan() }
            .create()
        dlg.show()

        midiManager.scanBleMidiDevices(
            onFound = { dev, label ->
                found.add(dev to label)
                adapter.add(label)
                adapter.notifyDataSetChanged()
            },
            onError = { err ->
                Toast.makeText(this, err, Toast.LENGTH_LONG).show()
            }
        )
    }

    private fun requestMicAndRecord() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 201)
            return
        }
        engine.startRecording()
    }

    private fun showShortcutsDialog() {
        AlertDialog.Builder(this)
            .setTitle("Panduan & Shortcut Kocret Sequencer")
            .setMessage(
                "GROOVE GRID (SENTUH):\n" +
                    "• Ketuk sel kosong = tambah not | Ketuk not = hapus\n" +
                    "• Geser not Kiri/Kanan = Micro-Timing Off-Grid (-48%..+48%)\n" +
                    "• Geser not Atas/Bawah = Atur Velocity\n" +
                    "• Geser nama sample (kolom kiri ⋮) Atas/Bawah = Pindah urutan sample\n\n" +
                    "KEYBOARD EKSTERNAL (USB/BT):\n" +
                    "• Space = Play/Pause | Enter = Stop | Esc = PANIC\n" +
                    "• Q (atau Shift+K) = Groove ON/OFF\n" +
                    "• A=Intro, S=Var A, D=Var B, F=Var C, G=Var D\n" +
                    "• H=Fill 1, J=Fill 2, K=Fill 3, L=Fill 4, ;=Break, '=Ending"
            )
            .setPositiveButton("Tutup", null)
            .show()
    }

    private fun setStatus(msg: String) {
        statusBarText.text = msg
    }

    // ------------------------------------------------------------------------
    // KocretAudioListener Callbacks
    // ------------------------------------------------------------------------
    override fun onMeterUpdate(left: Float, right: Float) {
        vuMeter.updateLevels(left, right)
    }

    override fun onPatternStepUpdate(step: Int, patternKey: String) {
        val same = (patternKey == engine.editingPatKey)
        patternGridView.currentStep = if (same) step else -1
        patternGridView.invalidate()
    }

    override fun onMidiNoteReceived(note: Int, velocity: Int, channel: Int, mappedLaneId: String?) {
        midiStatusLabel.text = "MIDI IN: Ch$channel N$note | Vel $velocity | Lane: ${mappedLaneId ?: "(unmapped)"}"
        patternGridView.flashLaneId(mappedLaneId, note, velocity)
        if (showingKitMixer) rebuildMixerUI()
    }

    override fun onStatusMessage(message: String) {
        setStatus(message)
        refreshTransport()
    }

    override fun onPlayheadUpdate(sec: Double, isPlaying: Boolean) {
        val s = engine.currentSong
        val mins = (sec / 60.0).toInt()
        val rem = sec - mins * 60.0
        val beatSec = 60.0 / max(40.0, s.bpm)
        val totalBeats = max(0.0, (sec - s.beat1Sec) / beatSec)
        val bar = (floor(totalBeats / max(1, s.meter)).toInt()) + 1
        val beat = (floor(totalBeats).toInt() % max(1, s.meter)) + 1
        val txt = String.format("%02d:%04.1f | B%d.%d", mins, rem, bar, beat)
        timeReadout.text = txt
        performBigTime.text = txt
        if (activeTabIndex == 1) timelineView.invalidate()
    }

    override fun onRecordingUpdate(peak: Float, elapsedSec: Double) {
        setStatus(String.format("● MEREKAM %.1f dtk — Ketuk '■ Stop Rec' jika selesai.", elapsedSec))
    }

    override fun onRecordingFinished(track: KocretTrack) {
        refreshAllUI()
        setStatus("Rekaman masuk ke '${track.name}' (${String.format("%.1f", track.durationSec)}s).")
    }

    // ------------------------------------------------------------------------
    // URI / File Helpers
    // ------------------------------------------------------------------------
    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun copyUriToFile(uri: Uri, dest: File) {
        try {
            contentResolver.openInputStream(uri)?.use { ins ->
                dest.outputStream().use { outs -> ins.copyTo(outs) }
            }
        } catch (_: Throwable) {
        }
    }

    private fun copyFileToUri(src: File, uri: Uri) {
        try {
            contentResolver.openOutputStream(uri)?.use { outs ->
                src.inputStream().use { ins -> ins.copyTo(outs) }
            }
        } catch (_: Throwable) {
        }
    }
}
