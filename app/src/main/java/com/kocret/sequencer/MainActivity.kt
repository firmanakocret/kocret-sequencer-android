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
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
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
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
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
    private lateinit var performMixerContainer: LinearLayout
    private var performFontSizeSp = 17f

    // Tab 1: Arrange (Full DAW Waveform Editing)
    private lateinit var timelineView: KocretTimelineView
    private lateinit var snapBtn: TextView
    private var copiedClip: KocretClip? = null
    private val clipUndoStack = ArrayDeque<Pair<String, List<KocretClip>>>()
    private val clipRedoStack = ArrayDeque<Pair<String, List<KocretClip>>>()

    // Tab 2: Mixer & FX
    private lateinit var mixerChannelsContainer: LinearLayout
    private lateinit var mixerModeBtn: TextView
    private var showingKitMixer = false

    // Tab 3: Chords & Lyrics + Section Markers (100% macOS Parity)
    private lateinit var editTitleField: EditText
    private lateinit var editArtistField: EditText
    private lateinit var editKeyField: EditText
    private lateinit var editMeterSpinner: Spinner
    private lateinit var editBeat1Field: EditText
    private lateinit var chordsEditor: EditText
    private lateinit var transposeBadge: TextView
    private lateinit var sectionEditorContainer: LinearLayout
    private var isUpdatingChordsFields = false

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
    private lateinit var ioCueLeadBtn: TextView
    private lateinit var ioRoutingText: TextView

    // Tap tempo timestamps
    private val tapTimes = ArrayDeque<Long>()

    // File pickers
    private lateinit var aiOfflineStatusText: TextView
    private var pendingOfflineFourStem = false
    private var pendingImportOnnxSpec: KocretOnnxStemSplitter.ModelSpec = KocretOnnxStemSplitter.MODEL_VOCALS

    private val pickOfflineSplitAudio = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = queryDisplayName(uri) ?: "Audio"
            runOfflineSplitFromUri(uri, name, pendingOfflineFourStem)
        }
    }

    private val pickLocalOnnxModel = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val spec = pendingImportOnnxSpec
            setStatus("Mengimpor model ${spec.stemLabel} (.onnx)...")
            Thread {
                val ok = KocretOnnxStemSplitter.importLocalModel(this, uri, spec)
                runOnUiThread {
                    refreshOfflineAiStatus()
                    setStatus(if (ok) "Model ${spec.displayName} berhasil diimpor!" else "Gagal mengimpor file .onnx (pastikan file valid).")
                }
            }.start()
        }
    }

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

    private val pickImportLrc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                val txt = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
                if (txt.isNotBlank()) {
                    engine.currentSong.lyricsText = txt
                    isUpdatingChordsFields = true
                    chordsEditor.setText(txt)
                    isUpdatingChordsFields = false
                    autoSyncLyricsToMarkers()
                    val name = queryDisplayName(uri) ?: "lirik.lrc"
                    setStatus("Import LRC berhasil: $name")
                } else {
                    setStatus("File .lrc/.txt kosong atau tidak bisa dibaca.")
                }
            } catch (_: Throwable) {
                setStatus("Gagal membaca file .lrc/.txt.")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }
        applyImmersiveFullscreen()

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
        selectTab(0)
        refreshAllUI()
        setStatus("Kocret Sequencer siap — 100% Native Android Audio & MIDI • Anti-Sleep Panggung Aktif.")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    private fun applyImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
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

    private fun makeCardBg(bgColor: Int = Color.rgb(20, 24, 34), borderColor: Int = Color.rgb(42, 52, 74)): GradientDrawable {
        return GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dp(8).toFloat()
            setStroke(dp(1), borderColor)
        }
    }

    private fun makeCompactSpinnerAdapter(items: List<String>): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (convertView as? TextView) ?: TextView(this@MainActivity)
                tv.text = getItem(position) ?: ""
                tv.setTextColor(Color.WHITE)
                tv.textSize = 11f
                tv.typeface = Typeface.DEFAULT_BOLD
                tv.isSingleLine = true
                tv.gravity = Gravity.CENTER_VERTICAL
                tv.setPadding(dp(8), dp(2), dp(20), dp(2))
                return tv
            }
            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (convertView as? TextView) ?: TextView(this@MainActivity)
                tv.text = getItem(position) ?: ""
                tv.setTextColor(Color.WHITE)
                tv.setBackgroundColor(Color.rgb(24, 29, 42))
                tv.textSize = 12f
                tv.setPadding(dp(12), dp(10), dp(12), dp(10))
                return tv
            }
        }
    }

    private fun styleCompactSpinner(sp: Spinner) {
        sp.background = GradientDrawable().apply {
            setColor(Color.rgb(30, 36, 50))
            cornerRadius = dp(6).toFloat()
            setStroke(dp(1), Color.rgb(72, 86, 118))
        }
    }

    private fun makeFlexSpacer(minWidthDp: Int = 8): View {
        return View(this).apply {
            minimumWidth = dp(minWidthDp)
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
    }

    private fun buildTopBar(): View {
        val scroll = HorizontalScrollView(this).apply {
            setBackgroundColor(Color.rgb(18, 21, 30))
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }

        val title = TextView(this).apply {
            text = "Kocret Sequencer"
            setTextColor(Color.rgb(255, 190, 64))
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            isSingleLine = true
            setPadding(dp(2), 0, dp(6), 0)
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
            minimumWidth = dp(112)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(4) }
            styleCompactSpinner(this)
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
            setPadding(dp(2), 0, dp(8), 0)
        }
        bar.addView(songInfoBadge)
        bar.addView(makeFlexSpacer(10))

        val tabNames = listOf("Perform", "Arrange", "Mixer & FX", "Chords", "Groove MIDI", "AI & I/O")
        for (i in tabNames.indices) {
            val idx = i
            val b = makePill(tabNames[i]) { selectTab(idx) }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(6) }
            }
            tabButtons.add(b)
            bar.addView(b)
        }

        bar.addView(makePill("?") { showShortcutsDialog() }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(6) }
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

        // LEFT PANEL (macOS Parity): Live Teleprompter Lirik & Chord + Section Jump Bar
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeCardBg()
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.56f).apply { marginEnd = dp(6) }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        performBigTime = TextView(this).apply {
            text = "00:00.0  |  B1.1"
            setTextColor(Color.rgb(255, 200, 64))
            textSize = 18f
            typeface = Typeface.MONOSPACE
        }
        titleCol.addView(performBigTime)

        performSectionTitle = TextView(this).apply {
            text = "PART: INTRO"
            setTextColor(Color.rgb(74, 222, 128))
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
        }
        titleCol.addView(performSectionTitle)
        headerRow.addView(titleCol)

        headerRow.addView(makePill("Tr-") {
            engine.currentSong.transposeSemitones = (engine.currentSong.transposeSemitones - 1).coerceIn(-12, 12)
            updateTransposeLabelAndTeleprompter()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(36), dp(26)).apply { marginEnd = dp(4) } })
        headerRow.addView(makePill("Tr+") {
            engine.currentSong.transposeSemitones = (engine.currentSong.transposeSemitones + 1).coerceIn(-12, 12)
            updateTransposeLabelAndTeleprompter()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(36), dp(26)).apply { marginEnd = dp(6) } })
        headerRow.addView(makePill("A-") {
            performFontSizeSp = max(12f, performFontSizeSp - 2f)
            performLyricsText.textSize = performFontSizeSp
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(34), dp(26)).apply { marginEnd = dp(4) } })
        headerRow.addView(makePill("A+") {
            performFontSizeSp = kotlin.math.min(32f, performFontSizeSp + 2f)
            performLyricsText.textSize = performFontSizeSp
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(34), dp(26)) })
        left.addView(headerRow)

        // Horizontal quick-jump Part buttons right above Lyrics
        val partsHScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) }
        }
        performPartsGrid = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        partsHScroll.addView(performPartsGrid)
        left.addView(partsHScroll)

        // Main Lyrics & Chord Teleprompter
        val lyrScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        performLyricsText = TextView(this).apply {
            setTextColor(Color.rgb(254, 240, 138))
            textSize = performFontSizeSp
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(4), 0, dp(12))
        }
        lyrScroll.addView(performLyricsText)
        left.addView(lyrScroll)
        row.addView(left)

        // RIGHT PANEL (macOS Parity): Live Mixer Track Panel (Master, Groove, Click, Cue & All Audio Tracks)
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeCardBg()
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.44f)
        }
        val mixHdr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(5))
        }
        mixHdr.addView(TextView(this).apply {
            text = "MIXER TRACK LIVE"
            setTextColor(Color.rgb(148, 163, 184))
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        mixHdr.addView(makePill("Mixer Penuh", Color.rgb(34, 40, 56), Color.rgb(74, 96, 140), Color.WHITE, 9.5f) {
            selectTab(2)
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(24)) })
        right.addView(mixHdr)

        val mixScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        performMixerContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        mixScroll.addView(performMixerContainer)
        right.addView(mixScroll)
        row.addView(right)
        return row
    }

    private fun formatPanLabel(p: Int): String {
        val v = p - 100
        return when {
            v < -2 -> "L${-v}"
            v > 2 -> "R$v"
            else -> "C"
        }
    }

    private fun buildPerformMixerRow(
        title: String,
        accent: Int,
        volPct: Int,
        panVal: Float,
        muted: Boolean,
        solo: Boolean,
        onVol: (Int) -> Unit,
        onPan: (Float) -> Unit,
        onMute: (() -> Unit)?,
        onSolo: (() -> Unit)?,
        onFx: (() -> Unit)? = null,
        fxActive: Boolean = false
    ): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(22, 26, 38))
            setPadding(dp(8), dp(5), dp(8), dp(5))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) }
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // Color stripe
        topRow.addView(View(this).apply {
            setBackgroundColor(accent)
            layoutParams = LinearLayout.LayoutParams(dp(4), dp(16)).apply { marginEnd = dp(6) }
        })
        val nameTv = TextView(this).apply {
            text = title.take(15)
            setTextColor(Color.WHITE)
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topRow.addView(nameTv)

        val volTv = TextView(this).apply {
            text = "$volPct%"
            setTextColor(if (muted) Color.rgb(248, 113, 113) else Color.rgb(148, 163, 184))
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setPadding(0, 0, dp(6), 0)
        }
        topRow.addView(volTv)

        if (onMute != null) {
            topRow.addView(makePill("M", if (muted) Color.rgb(185, 28, 28) else Color.rgb(34, 40, 56), Color.rgb(100, 116, 139), Color.WHITE, 9.5f, onMute).apply {
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(22)).apply { marginEnd = dp(3) }
            })
        }
        if (onSolo != null) {
            topRow.addView(makePill("S", if (solo) Color.rgb(202, 138, 4) else Color.rgb(34, 40, 56), Color.rgb(100, 116, 139), Color.WHITE, 9.5f, onSolo).apply {
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(22)).apply { marginEnd = dp(3) }
            })
        }
        if (onFx != null) {
            topRow.addView(makePill("FX", if (fxActive) Color.rgb(124, 58, 237) else Color.rgb(34, 40, 56), Color.rgb(139, 92, 246), Color.WHITE, 9f, onFx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(30), dp(22))
            })
        }
        card.addView(topRow)

        val sb = SeekBar(this).apply {
            max = 120
            progress = volPct.coerceIn(0, 120)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    volTv.text = "$p%"
                    if (fromUser) onVol(p)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        card.addView(sb)

        val panRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val panInt = ((panVal + 1f) * 100f).toInt().coerceIn(0, 200)
        val panLbl = TextView(this).apply {
            text = "Pan: ${formatPanLabel(panInt)}"
            setTextColor(Color.rgb(148, 163, 184))
            textSize = 8.5f
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val panSb = SeekBar(this).apply {
            max = 200
            progress = panInt
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    panLbl.text = "Pan: ${formatPanLabel(p)}"
                    if (fromUser) onPan((p - 100) / 100f)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        panRow.addView(panLbl)
        panRow.addView(panSb)
        card.addView(panRow)
        return card
    }

    private fun rebuildPerformMixerUI() {
        if (!::performMixerContainer.isInitialized) return
        performMixerContainer.removeAllViews()

        // Master
        performMixerContainer.addView(buildPerformMixerRow(
            "MASTER", Color.rgb(245, 158, 11), (engine.masterVolume * 100).toInt(), engine.masterPan, false, false,
            onVol = { engine.masterVolume = it / 100f },
            onPan = { engine.masterPan = it },
            onMute = null, onSolo = null
        ))
        // Groove Bus
        performMixerContainer.addView(buildPerformMixerRow(
            "GROOVE BUS", Color.rgb(251, 191, 36), (engine.grooveVolume * 100).toInt(), engine.groovePan, engine.grooveMuted, engine.grooveSolo,
            onVol = { engine.grooveVolume = it / 100f },
            onPan = { engine.groovePan = it },
            onMute = { engine.grooveMuted = !engine.grooveMuted; rebuildMixerUI() },
            onSolo = { engine.grooveSolo = !engine.grooveSolo; rebuildMixerUI() }
        ))
        // Click (Metronome) — Pan + Mute + Solo
        performMixerContainer.addView(buildPerformMixerRow(
            "CLICK", Color.rgb(56, 189, 248), (engine.clickVolume * 100).toInt(), engine.clickPan, !engine.clickEnabled, engine.clickSolo,
            onVol = { engine.clickVolume = it / 100f },
            onPan = { engine.clickPan = it },
            onMute = { engine.clickEnabled = !engine.clickEnabled; refreshTransport(); rebuildMixerUI() },
            onSolo = { engine.clickSolo = !engine.clickSolo; rebuildMixerUI() }
        ))
        // Cue — Pan + Mute + Solo
        performMixerContainer.addView(buildPerformMixerRow(
            "CUE", Color.rgb(168, 85, 247), (engine.cueVolume * 100).toInt(), engine.cuePan, !engine.cueEnabled, engine.cueSolo,
            onVol = { engine.cueVolume = it / 100f },
            onPan = { engine.cuePan = it },
            onMute = { engine.cueEnabled = !engine.cueEnabled; rebuildMixerUI() },
            onSolo = { engine.cueSolo = !engine.cueSolo; rebuildMixerUI() }
        ))

        // Audio Tracks
        if (engine.currentSong.tracks.isEmpty()) {
            performMixerContainer.addView(TextView(this).apply {
                text = "Belum ada audio track. Tambahkan audio di tab Arrange."
                setTextColor(Color.rgb(130, 145, 170))
                textSize = 10f
                setPadding(dp(4), dp(8), dp(4), dp(4))
            })
        } else {
            for ((idx, tr) in engine.currentSong.tracks.withIndex()) {
                performMixerContainer.addView(buildPerformMixerRow(
                    tr.name, tr.color, (tr.volume * 100).toInt(), tr.pan, tr.muted, tr.solo,
                    onVol = { tr.volume = it / 100f; timelineView.invalidate() },
                    onPan = { tr.pan = it; timelineView.invalidate() },
                    onMute = { tr.muted = !tr.muted; timelineView.invalidate(); rebuildMixerUI() },
                    onSolo = { tr.solo = !tr.solo; timelineView.invalidate(); rebuildMixerUI() },
                    onFx = { showTrackFxDialog(idx) },
                    fxActive = tr.fx.hasActiveFx()
                ))
            }
        }
    }

    // ------------------------------------------------------------------------
    // TAB 1: ARRANGE (Multitrack DAW Timeline)
    // ------------------------------------------------------------------------
    private fun buildArrangeTab(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tbScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; isFillViewport = true; setBackgroundColor(Color.rgb(22, 26, 37)) }
        val tb = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(6), dp(4), dp(6), dp(4)) }

        fun addBtn(label: String, bg: Int = Color.rgb(34, 40, 56), border: Int = Color.rgb(66, 78, 108), action: () -> Unit): TextView {
            val b = makePill(label, bg, border, Color.WHITE, 10.5f, action)
            b.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(6) }
            tb.addView(b)
            return b
        }

        addBtn("+ Audio/Stem", Color.rgb(22, 101, 52), Color.rgb(74, 222, 128)) { pickAudioTrack.launch(arrayOf("audio/*")) }
        addBtn("Split", Color.rgb(78, 52, 18), Color.rgb(245, 174, 52)) {
            val tr = engine.currentSong.tracks.getOrNull(timelineView.selectedTrackIndex)
            if (tr != null) {
                pushClipUndo(tr)
                if (engine.splitTrackAtPlayhead(tr)) {
                    timelineView.selectedClipId = tr.clips.lastOrNull()?.clipId
                    timelineView.invalidate()
                    setStatus("Waveform '${tr.name}' di-split di ${String.format("%.1f", engine.playheadSec)}s.")
                } else {
                    setStatus("Posisikan playhead di tengah clip '${tr.name}' dulu untuk Split.")
                }
            }
        }
        addBtn("Copy Clip", Color.rgb(30, 58, 138), Color.rgb(96, 165, 250)) { copySelectedWaveformClip() }
        addBtn("Paste Clip", Color.rgb(22, 82, 68), Color.rgb(52, 211, 153)) { pasteWaveformClipAtPlayhead() }
        addBtn("Dup Clip") { duplicateSelectedWaveformClip() }
        addBtn("Del Clip", Color.rgb(110, 38, 38), Color.rgb(248, 113, 113)) {
            val tr = engine.currentSong.tracks.getOrNull(timelineView.selectedTrackIndex)
            val cid = timelineView.selectedClipId
            if (tr != null && cid != null) {
                pushClipUndo(tr)
                if (tr.clips.removeAll { it.clipId == cid }) {
                    timelineView.selectedClipId = tr.clips.firstOrNull()?.clipId
                    timelineView.invalidate()
                    setStatus("Clip terpilih dihapus dari '${tr.name}'.")
                }
            } else {
                setStatus("Ketuk dulu salah satu clip waveform yang ingin dihapus.")
            }
        }
        addBtn("Undo") { undoWaveformEdit() }
        addBtn("Redo") { redoWaveformEdit() }
        addBtn("Warp / Edit", Color.rgb(46, 41, 87), Color.rgb(148, 107, 242)) { showEditTrackClipDialog() }
        addBtn("Dup Track") {
            val tr = engine.currentSong.tracks.getOrNull(timelineView.selectedTrackIndex)
            if (tr != null) { engine.duplicateTrack(tr); timelineView.requestLayout(); timelineView.invalidate(); rebuildMixerUI() }
        }
        addBtn("Del Track", Color.rgb(127, 29, 29), Color.rgb(248, 113, 113)) {
            val idx = timelineView.selectedTrackIndex
            if (idx in engine.currentSong.tracks.indices) {
                engine.currentSong.tracks.removeAt(idx)
                timelineView.selectedTrackIndex = max(0, idx - 1)
                timelineView.selectedClipId = engine.currentSong.tracks.getOrNull(timelineView.selectedTrackIndex)?.clips?.firstOrNull()?.clipId
                timelineView.requestLayout(); timelineView.invalidate(); rebuildMixerUI()
            }
        }
        snapBtn = addBtn("Snap: Bar") {
            val vals = SnapMode.values()
            timelineView.snapMode = vals[(timelineView.snapMode.ordinal + 1) % vals.size]
            snapBtn.text = "Snap: ${timelineView.snapMode.label}"
        }
        addBtn("+ Part") { onAddSection() }
        tb.addView(makeFlexSpacer(8))
        addBtn("Zoom -") { timelineView.zoomPxPerSec = max(6f, timelineView.zoomPxPerSec / 1.3f); timelineView.requestLayout(); timelineView.invalidate() }
        addBtn("Zoom +") { timelineView.zoomPxPerSec = kotlin.math.min(120f, timelineView.zoomPxPerSec * 1.3f); timelineView.requestLayout(); timelineView.invalidate() }

        tbScroll.addView(tb)
        col.addView(tbScroll)

        val hScroll = HorizontalScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f) }
        val vScroll = ScrollView(this)
        timelineView = KocretTimelineView(this).apply {
            engine = this@MainActivity.engine
            onSeek = { sec -> this@MainActivity.engine.seekToSec(sec); refreshTransport() }
            onClipModified = { msg -> setStatus(msg) }
            onTrackMixChanged = { rebuildMixerUI() }
            onOpenTrackFx = { idx -> showTrackFxDialog(idx) }
            onAddMarkerRequested = { showQuickAddMarkerAtPlayheadDialog() }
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
        mixerModeBtn = makePill("Mode: Console Mixer") {
            showingKitMixer = !showingKitMixer
            mixerModeBtn.text = if (showingKitMixer) "Mode: Groove Kit Mixer" else "Mode: Console Mixer"
            stylePill(
                mixerModeBtn,
                if (showingKitMixer) Color.rgb(180, 83, 9) else Color.rgb(34, 40, 56),
                if (showingKitMixer) Color.rgb(251, 191, 36) else Color.rgb(66, 78, 108),
                Color.WHITE
            )
            rebuildMixerUI()
        }
        mixerModeBtn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(6) }
        top.addView(mixerModeBtn)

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
        rebuildPerformMixerUI()
        mixerChannelsContainer.removeAllViews()
        if (showingKitMixer) {
            for (kp in engine.kitPieces) {
                mixerChannelsContainer.addView(buildChannelCard(kp.name, kp.color, (kp.volume * 100).toInt(), kp.pan, kp.muted, false,
                    onVol = { kp.volume = it / 100f },
                    onPan = { kp.pan = it },
                    onMute = { kp.muted = !kp.muted; rebuildMixerUI() },
                    onSolo = null,
                    extraInfo = if (kp.midiChannel > 0) "Ch${kp.midiChannel} N${kp.midiNote}" else "N${kp.midiNote}"
                ))
            }
            return
        }

        // Master (Vol + Pan)
        mixerChannelsContainer.addView(buildChannelCard("MASTER", Color.rgb(245, 158, 11), (engine.masterVolume * 100).toInt(), engine.masterPan, false, false,
            onVol = { engine.masterVolume = it / 100f },
            onPan = { engine.masterPan = it },
            onMute = null, onSolo = null, extraInfo = engine.splitRouting.label
        ))

        // Groove Bus + Pan + FX sliders
        mixerChannelsContainer.addView(buildGrooveBusCard())

        // Click (Metronome) — Vol + Pan + Mute + Solo
        mixerChannelsContainer.addView(buildChannelCard("CLICK", Color.rgb(56, 189, 248), (engine.clickVolume * 100).toInt(), engine.clickPan, !engine.clickEnabled, engine.clickSolo,
            onVol = { engine.clickVolume = it / 100f },
            onPan = { engine.clickPan = it },
            onMute = { engine.clickEnabled = !engine.clickEnabled; refreshTransport(); rebuildMixerUI() },
            onSolo = { engine.clickSolo = !engine.clickSolo; rebuildMixerUI() },
            extraInfo = "Metronome"
        ))
        // Cue — Vol + Pan + Mute + Solo
        mixerChannelsContainer.addView(buildChannelCard("CUE", Color.rgb(168, 85, 247), (engine.cueVolume * 100).toInt(), engine.cuePan, !engine.cueEnabled, engine.cueSolo,
            onVol = { engine.cueVolume = it / 100f },
            onPan = { engine.cuePan = it },
            onMute = { engine.cueEnabled = !engine.cueEnabled; rebuildMixerUI() },
            onSolo = { engine.cueSolo = !engine.cueSolo; rebuildMixerUI() },
            extraInfo = "Pre-Cue"
        ))

        // Audio tracks — Vol + Pan + Mute + Solo + FX
        for ((idx, tr) in engine.currentSong.tracks.withIndex()) {
            mixerChannelsContainer.addView(buildChannelCard(tr.name, tr.color, (tr.volume * 100).toInt(), tr.pan, tr.muted, tr.solo,
                onVol = { tr.volume = it / 100f; timelineView.invalidate() },
                onPan = { tr.pan = it; timelineView.invalidate() },
                onMute = { tr.muted = !tr.muted; timelineView.invalidate(); rebuildMixerUI() },
                onSolo = { tr.solo = !tr.solo; timelineView.invalidate(); rebuildMixerUI() },
                extraInfo = if (tr.fx.hasActiveFx()) "FX ON" else if (tr.warpEnabled) "WARP" else "Audio",
                onFx = { showTrackFxDialog(idx) },
                fxActive = tr.fx.hasActiveFx()
            ))
        }
    }

    private fun buildGrooveBusCard(): View {
        val outer = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(24, 29, 42))
            layoutParams = LinearLayout.LayoutParams(dp(152), ViewGroup.LayoutParams.MATCH_PARENT).apply { marginEnd = dp(6) }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        card.addView(TextView(this).apply { text = "GROOVE BUS"; setTextColor(Color.rgb(245, 158, 11)); textSize = 11f; typeface = Typeface.DEFAULT_BOLD })
        card.addView(makeSmallSlider("Vol", (engine.grooveVolume * 100).toInt(), 120, { "$it%" }) { engine.grooveVolume = it / 100f })
        card.addView(makeSmallSlider("Pan", ((engine.groovePan + 1f) * 100f).toInt().coerceIn(0, 200), 200, { formatPanLabel(it) }) { engine.groovePan = (it - 100) / 100f })
        card.addView(makeSmallSlider("EQ Low", (engine.grooveFX.eqLowDb + 12f).toInt(), 24, { val d = it - 12; if (d > 0) "+${d}dB" else "${d}dB" }) { engine.grooveFX.eqLowDb = it - 12f })
        card.addView(makeSmallSlider("EQ Hi", (engine.grooveFX.eqHighDb + 12f).toInt(), 24, { val d = it - 12; if (d > 0) "+${d}dB" else "${d}dB" }) { engine.grooveFX.eqHighDb = it - 12f })
        card.addView(makeSmallSlider("Delay", (engine.grooveFX.delayMix * 100).toInt(), 100, { "$it%" }) { engine.grooveFX.delayMix = it / 100f })

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(4), 0, 0) }
        row.addView(makePill("M", if (engine.grooveMuted) Color.rgb(185, 28, 28) else Color.rgb(34, 40, 56), Color.rgb(100, 116, 139)) {
            engine.grooveMuted = !engine.grooveMuted; rebuildMixerUI()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(36), dp(26)).apply { marginEnd = dp(4) } })
        row.addView(makePill("S", if (engine.grooveSolo) Color.rgb(202, 138, 4) else Color.rgb(34, 40, 56), Color.rgb(100, 116, 139)) {
            engine.grooveSolo = !engine.grooveSolo; rebuildMixerUI()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(36), dp(26)) })
        card.addView(row)
        outer.addView(card)
        return outer
    }

    private fun buildChannelCard(
        title: String,
        accent: Int,
        volPct: Int,
        panVal: Float,
        muted: Boolean,
        solo: Boolean,
        onVol: (Int) -> Unit,
        onPan: (Float) -> Unit,
        onMute: (() -> Unit)?,
        onSolo: (() -> Unit)?,
        extraInfo: String,
        onFx: (() -> Unit)? = null,
        fxActive: Boolean = false
    ): View {
        val outer = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(22, 26, 38))
            layoutParams = LinearLayout.LayoutParams(dp(132), ViewGroup.LayoutParams.MATCH_PARENT).apply { marginEnd = dp(6) }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        card.addView(TextView(this).apply { text = title.take(13); setTextColor(accent); textSize = 11f; typeface = Typeface.DEFAULT_BOLD })
        card.addView(TextView(this).apply { text = extraInfo; setTextColor(Color.rgb(148, 163, 184)); textSize = 9.5f })
        card.addView(makeSmallSlider("Vol", volPct, 120, { "$it%" }, onVol))
        card.addView(makeSmallSlider("Pan", ((panVal + 1f) * 100f).toInt().coerceIn(0, 200), 200, { formatPanLabel(it) }) { onPan((it - 100) / 100f) })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(4), 0, 0) }
        if (onMute != null) {
            row.addView(makePill("M", if (muted) Color.rgb(185, 28, 28) else Color.rgb(34, 40, 56), Color.rgb(100, 116, 139), Color.WHITE, 10.5f, onMute).apply {
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(26)).apply { marginEnd = dp(4) }
            })
        }
        if (onSolo != null) {
            row.addView(makePill("S", if (solo) Color.rgb(202, 138, 4) else Color.rgb(34, 40, 56), Color.rgb(100, 116, 139), Color.WHITE, 10.5f, onSolo).apply {
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(26)).apply { marginEnd = dp(4) }
            })
        }
        if (onFx != null) {
            row.addView(makePill("FX", if (fxActive) Color.rgb(124, 58, 237) else Color.rgb(34, 40, 56), Color.rgb(139, 92, 246), Color.WHITE, 10f, onFx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(26))
            })
        }
        card.addView(row)
        outer.addView(card)
        return outer
    }

    private fun makeSmallSlider(
        label: String,
        cur: Int,
        maxVal: Int,
        formatter: (Int) -> String = { "$it%" },
        onChange: (Int) -> Unit
    ): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(3), 0, dp(2)) }
        val tv = TextView(this).apply { text = "$label: ${formatter(cur)}"; setTextColor(Color.rgb(203, 213, 225)); textSize = 9.5f }
        val sb = SeekBar(this).apply {
            max = maxVal
            progress = cur.coerceIn(0, maxVal)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    tv.text = "$label: ${formatter(p)}"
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
    // TAB 3: CHORDS & LYRICS + SECTION MARKERS & VOICE CUES (100% macOS Parity)
    // ------------------------------------------------------------------------
    private fun makeSmallDarkInput(hintTxt: String, widthDp: Int, inputTypeFlags: Int = InputType.TYPE_CLASS_TEXT): EditText {
        return EditText(this).apply {
            hint = hintTxt
            setHintTextColor(Color.rgb(100, 116, 139))
            setTextColor(Color.WHITE)
            textSize = 11f
            isSingleLine = true
            inputType = inputTypeFlags
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = GradientDrawable().apply {
                setColor(Color.rgb(14, 17, 25))
                cornerRadius = dp(5).toFloat()
                setStroke(dp(1), Color.rgb(58, 70, 98))
            }
            layoutParams = LinearLayout.LayoutParams(dp(widthDp), dp(26)).apply { marginEnd = dp(4) }
        }
    }

    private fun buildChordsTab(): View {
        val split = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(6), dp(5), dp(6), dp(5))
        }

        // LEFT CARD: Song Meta + Timing + Sync Tools + Lyrics & Chord Editor
        val leftCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeCardBg()
            setPadding(dp(7), dp(6), dp(7), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.54f).apply { marginEnd = dp(6) }
        }

        val row1Scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; isFillViewport = true }
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun addLbl(parent: LinearLayout, txt: String) {
            parent.addView(TextView(this).apply {
                text = txt
                setTextColor(Color.rgb(190, 204, 224))
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, 0, dp(3), 0)
            })
        }

        addLbl(row1, "Judul:")
        editTitleField = makeSmallDarkInput("Judul", 94).apply {
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (isUpdatingChordsFields) return
                    val v = s?.toString()?.trim().orEmpty()
                    if (v.isNotEmpty()) {
                        engine.currentSong.title = v
                        updateSongHeaderBadgeOnly()
                    }
                }
            })
        }
        row1.addView(editTitleField)

        addLbl(row1, "Artis:")
        editArtistField = makeSmallDarkInput("Artis", 82).apply {
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (!isUpdatingChordsFields) engine.currentSong.artist = s?.toString() ?: ""
                }
            })
        }
        row1.addView(editArtistField)

        addLbl(row1, "Nada:")
        editKeyField = makeSmallDarkInput("G", 42).apply {
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (isUpdatingChordsFields) return
                    val v = s?.toString()?.trim().orEmpty()
                    if (v.isNotEmpty()) {
                        engine.currentSong.keyName = v
                        updateTransposeLabelAndTeleprompter()
                        updateSongHeaderBadgeOnly()
                    }
                }
            })
        }
        row1.addView(editKeyField)

        row1.addView(makePill("-1", textSizeSp = 10f) {
            engine.currentSong.transposeSemitones--
            updateTransposeLabelAndTeleprompter()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(30), dp(26)).apply { marginEnd = dp(3) } })

        transposeBadge = TextView(this).apply {
            text = "G (0)"
            setTextColor(Color.rgb(255, 200, 64))
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(2), 0, dp(4), 0)
        }
        row1.addView(transposeBadge)

        row1.addView(makePill("+1", textSizeSp = 10f) {
            engine.currentSong.transposeSemitones++
            updateTransposeLabelAndTeleprompter()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(30), dp(26)).apply { marginEnd = dp(3) } })

        row1.addView(makePill("0", textSizeSp = 10f) {
            engine.currentSong.transposeSemitones = 0
            updateTransposeLabelAndTeleprompter()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)) })

        row1Scroll.addView(row1)
        leftCard.addView(row1Scroll)

        // Row 2: Birama, Beat 1 (s), Set Beat 1, Auto-Sync Lirik, Import .LRC, Geser Offset
        val row2Scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) }
        }
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

        addLbl(row2, "Birama:")
        val meters = listOf("4/4", "3/4", "6/8")
        editMeterSpinner = Spinner(this).apply {
            adapter = makeCompactSpinnerAdapter(meters)
            styleCompactSpinner(this)
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(26)).apply { marginEnd = dp(4) }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (isUpdatingChordsFields) return
                    engine.currentSong.meter = when (pos) { 1 -> 3; 2 -> 6; else -> 4 }
                    timelineView.invalidate()
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        row2.addView(editMeterSpinner)

        addLbl(row2, "Beat 1 (s):")
        editBeat1Field = makeSmallDarkInput("0.000", 54, InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL).apply {
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (isUpdatingChordsFields) return
                    val v = s?.toString()?.toDoubleOrNull()
                    if (v != null && v >= 0.0) {
                        engine.currentSong.beat1Sec = v
                        timelineView.invalidate()
                    }
                }
            })
        }
        row2.addView(editBeat1Field)

        row2.addView(makePill("Set Beat 1", Color.rgb(242, 143, 26), Color.rgb(255, 190, 64), Color.BLACK, 10f) {
            engine.currentSong.beat1Sec = engine.playheadSec
            isUpdatingChordsFields = true
            editBeat1Field.setText(String.format("%.3f", engine.currentSong.beat1Sec))
            isUpdatingChordsFields = false
            timelineView.invalidate()
            setStatus(String.format("Beat 1 disetel ke %.3f detik.", engine.currentSong.beat1Sec))
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginEnd = dp(4) } })

        row2.addView(makePill("Auto-Sync Lirik", Color.rgb(26, 88, 66), Color.rgb(56, 224, 148), Color.rgb(204, 255, 230), 10f) {
            autoSyncLyricsToMarkers()
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginEnd = dp(4) } })

        row2.addView(makePill("Import .LRC", Color.rgb(30, 56, 92), Color.rgb(72, 168, 250), Color.rgb(192, 235, 255), 10f) {
            pickImportLrc.launch(arrayOf("text/*", "*/*"))
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginEnd = dp(4) } })

        row2.addView(makePill("Geser Offset", Color.rgb(76, 56, 26), Color.rgb(245, 174, 52), Color.rgb(255, 230, 174), 10f) {
            showShiftAllMarkersOffsetDialog()
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)) })

        row2Scroll.addView(row2)
        leftCard.addView(row2Scroll)

        leftCard.addView(TextView(this).apply {
            text = "Tulis lirik & chord (pakai [Intro], [Verse 1], [Chorus], [Cue: Solo], dst agar otomatis sinkron di Perform):"
            setTextColor(Color.rgb(128, 214, 255))
            textSize = 9.5f
            setPadding(0, dp(4), 0, dp(3))
        })

        chordsEditor = EditText(this).apply {
            setBackgroundColor(Color.rgb(14, 17, 25))
            setTextColor(Color.WHITE)
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (isUpdatingChordsFields) return
                    engine.currentSong.lyricsText = s?.toString() ?: ""
                    updateTransposeLabelAndTeleprompter()
                }
            })
        }
        leftCard.addView(chordsEditor)
        split.addView(leftCard)

        // RIGHT CARD: SECTION MARKERS & VOICE CUES (Exact macOS Parity!)
        val rightCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeCardBg()
            setPadding(dp(7), dp(6), dp(7), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.46f)
        }

        val secHdr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(5))
        }
        secHdr.addView(TextView(this).apply {
            text = "SECTION MARKERS"
            setTextColor(Color.rgb(255, 184, 64))
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        secHdr.addView(makePill("+ Part", Color.rgb(30, 62, 92), Color.rgb(64, 166, 242), Color.rgb(166, 230, 255), 10f) {
            onAddSection()
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginEnd = dp(4) } })

        val addCueBtn = makePill("+ Cue ▾", Color.rgb(78, 52, 18), Color.rgb(245, 174, 52), Color.rgb(255, 232, 168), 10f).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26))
        }
        addCueBtn.setOnClickListener { showAddCuePresetMenu(it) }
        secHdr.addView(addCueBtn)
        rightCard.addView(secHdr)

        val secScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        sectionEditorContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        secScroll.addView(sectionEditorContainer)
        rightCard.addView(secScroll)

        split.addView(rightCard)
        return split
    }

    // ------------------------------------------------------------------------
    // TAB 4: GROOVE MIDI (100% Parity with macOS Groove MIDI!)
    // ------------------------------------------------------------------------
    private fun buildGrooveMidiTab(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Row 1 toolbar
        val r1Scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; isFillViewport = true; setBackgroundColor(Color.rgb(22, 26, 38)) }
        val r1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(6), dp(3), dp(6), dp(3)) }

        patSelectSpinner = Spinner(this).apply {
            adapter = makeCompactSpinnerAdapter(KocretPalette.grooveShortTitles)
            styleCompactSpinner(this)
            layoutParams = LinearLayout.LayoutParams(dp(88), dp(26)).apply { marginEnd = dp(4) }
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
            adapter = makeCompactSpinnerAdapter(listOf("1 Bar (16)", "2 Bar (32)", "4 Bar (64)"))
            styleCompactSpinner(this)
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(26)).apply { marginEnd = dp(4) }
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
            adapter = makeCompactSpinnerAdapter(sabetKeys)
            styleCompactSpinner(this)
            layoutParams = LinearLayout.LayoutParams(dp(58), dp(26)).apply { marginEnd = dp(4) }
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
        val r2Scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; isFillViewport = true; setBackgroundColor(Color.rgb(18, 22, 32)) }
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
            adapter = makeCompactSpinnerAdapter(QuantizeMode.values().map { it.label })
            styleCompactSpinner(this)
            setSelection(QuantizeMode.Q16.ordinal)
            layoutParams = LinearLayout.LayoutParams(dp(66), dp(26)).apply { marginEnd = dp(3) }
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
        val r3Scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; isFillViewport = true; setBackgroundColor(Color.rgb(15, 18, 26)) }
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

        // Card 1: Offline AI Stem Splitter (ONNX On-Demand + RAM Guard) & Online GPU Cloud
        val c1 = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = makeCardBg(); setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f).apply { marginEnd = dp(8) }
        }
        val ramInfo = KocretOnnxStemSplitter.checkRam(this)
        c1.addView(TextView(this).apply {
            text = "OFFLINE AI STEM SPLIT (ONNX)"
            setTextColor(Color.rgb(74, 222, 128)); textSize = 12f; typeface = Typeface.DEFAULT_BOLD
        })
        c1.addView(TextView(this).apply {
            text = if (ramInfo.isRecommended) {
                String.format("RAM HP: %.1f GB — Siap Split Offline HQ (tanpa bocoran)", ramInfo.totalGb)
            } else {
                String.format("RAM HP: %.1f GB — Disarankan AI GPU Online (min. 6 GB untuk Offline)", ramInfo.totalGb)
            }
            setTextColor(if (ramInfo.isRecommended) Color.rgb(134, 239, 172) else Color.rgb(251, 191, 36))
            textSize = 10f
            setPadding(0, dp(3), 0, dp(2))
        })
        aiOfflineStatusText = TextView(this).apply {
            text = KocretOnnxStemSplitter.downloadedModelsSummary(this@MainActivity)
            setTextColor(Color.rgb(165, 180, 205)); textSize = 9.5f; setPadding(0, 0, 0, dp(6))
        }
        c1.addView(aiOfflineStatusText)

        c1.addView(makePill("Split Offline 2-Stem (Vocal + Inst)", Color.rgb(22, 101, 52), Color.rgb(74, 222, 128)) {
            startOfflineStemSplitFlow(fourStem = false)
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(30)).apply { bottomMargin = dp(5) } })

        c1.addView(makePill("Split Offline 4-Stem (Voc/Drum/Bass/Other)", Color.rgb(30, 64, 110), Color.rgb(96, 165, 250)) {
            startOfflineStemSplitFlow(fourStem = true)
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(30)).apply { bottomMargin = dp(5) } })

        val onnxUtilRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(28)).apply { bottomMargin = dp(10) }
        }
        onnxUtilRow.addView(makePill("Import .ONNX", Color.rgb(34, 40, 56), Color.rgb(100, 116, 139), Color.WHITE, 9.5f) {
            showImportLocalOnnxDialog()
        }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = dp(5) } })
        onnxUtilRow.addView(makePill("Hapus Cache AI", Color.rgb(75, 28, 32), Color.rgb(185, 28, 28), Color.WHITE, 9.5f) {
            val n = KocretOnnxStemSplitter.clearDownloadedModels(this)
            refreshOfflineAiStatus()
            setStatus(if (n > 0) "$n model AI ONNX dihapus dari penyimpanan HP." else "Tidak ada cache model AI untuk dihapus.")
        }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f) })
        c1.addView(onnxUtilRow)

        // Online GPU Cloud section (ideal for 3 GB / 4 GB RAM phones)
        c1.addView(TextView(this).apply {
            text = "ONLINE AI GPU (RINGAN — COCOK RAM 3 GB)"
            setTextColor(Color.rgb(255, 190, 64)); textSize = 11f; typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(2), 0, dp(4))
        })
        c1.addView(makePill("VocalRemover AI — 4 Stem Gratis (Tanpa Login)", Color.rgb(36, 66, 56), Color.rgb(64, 199, 140)) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://vocalremover.org/splitter-ai")))
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(28)).apply { bottomMargin = dp(4) } })
        c1.addView(makePill("BTR AI — 4 & 6 Stem WAV (Tanpa Login)", Color.rgb(30, 62, 92), Color.rgb(64, 166, 242)) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://beatstorapon.com/ai-stem-splitter")))
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(28)).apply { bottomMargin = dp(4) } })
        c1.addView(makePill("AudioCleaner AI — Stem Splitter Gratis", Color.rgb(46, 41, 87), Color.rgb(148, 107, 242)) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://audiocleaner.ai/ai-stem-splitter")))
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(28)).apply { bottomMargin = dp(4) } })
        c1.addView(makePill("Fadr Stems — 4 Stem + BPM/Chord Gratis", Color.rgb(74, 42, 72), Color.rgb(244, 114, 182)) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://fadr.com/stems")))
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(28)).apply { bottomMargin = dp(5) } })
        c1.addView(makePill("Muat Hasil Stem ke Arrange", Color.rgb(242, 143, 26), Color.rgb(255, 190, 64), Color.BLACK) {
            selectTab(1); pickAudioTrack.launch(arrayOf("audio/*"))
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(30)) })
        row.addView(c1)

        // Card 2: Audio Routing & Voice Cue
        val c2 = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = makeCardBg(); setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        }
        c2.addView(TextView(this).apply { text = "AUDIO ROUTING & VOICE CUE"; setTextColor(Color.rgb(56, 189, 248)); textSize = 12f; typeface = Typeface.DEFAULT_BOLD })
        ioRoutingText = TextView(this).apply {
            text = "Mode Output: ${engine.splitRouting.label}"
            setTextColor(Color.WHITE); textSize = 11.5f; setPadding(0, dp(6), 0, dp(6))
        }
        c2.addView(ioRoutingText)
        c2.addView(makePill("Ganti Routing (Stereo / Split L/R)") {
            cycleRouting()
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(30)).apply { bottomMargin = dp(6) } })
        ioCueBtn = makePill("Voice Cue: ON", Color.rgb(22, 101, 52), Color.rgb(74, 222, 128)) {
            engine.cueEnabled = !engine.cueEnabled
            ioCueBtn.text = if (engine.cueEnabled) "Voice Cue: ON" else "Voice Cue: OFF"
            stylePill(ioCueBtn, if (engine.cueEnabled) Color.rgb(22, 101, 52) else Color.rgb(34, 40, 56), if (engine.cueEnabled) Color.rgb(74, 222, 128) else Color.rgb(66, 78, 108), Color.WHITE)
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(30)).apply { bottomMargin = dp(5) } }
        c2.addView(ioCueBtn)

        val cueRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        ioCueLeadBtn = makePill("Pre-Cue: ${engine.cueLeadInBeats} Beat") {
            engine.cueLeadInBeats = when (engine.cueLeadInBeats) { 1 -> 2; 2 -> 4; else -> 1 }
            ioCueLeadBtn.text = "Pre-Cue: ${engine.cueLeadInBeats} Beat"
            setStatus("Pre-Cue Voice diatur ke ${engine.cueLeadInBeats} beat sebelum Part/Cue.")
        }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(30), 1.1f).apply { marginEnd = dp(4) } }
        cueRow.addView(ioCueLeadBtn)
        cueRow.addView(makePill("Test Cue", Color.rgb(78, 52, 18), Color.rgb(245, 174, 52)) {
            engine.testVoiceCue()
        }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(30), 0.9f) })
        c2.addView(cueRow)
        row.addView(c2)

        // Card 3: USB/BLE MIDI & Remote Wi-Fi
        val c3 = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = makeCardBg(); setPadding(dp(10), dp(10), dp(10), dp(10))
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
            isFillViewport = true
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
            val b = makePill(title, textSizeSp = 10f) { triggerGrooveKey(key, title) }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginEnd = dp(6) }
            }
            grooveDockButtons.add(b)
            row.addView(b)
        }

        row.addView(makeFlexSpacer(10))

        row.addView(makePill("+ Kit WAV", Color.rgb(22, 101, 52), Color.rgb(74, 222, 128), Color.WHITE, 10f) {
            pickCustomKitWav.launch(arrayOf("audio/*"))
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginEnd = dp(6) } })

        val dockSynthBtn = makePill("+ Synth Kit ▾", Color.rgb(30, 58, 138), Color.rgb(96, 165, 250), Color.WHITE, 10f).apply {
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
            isFillViewport = true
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
        val scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; isFillViewport = true }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(5), dp(10), dp(4))
        }

        row.addView(makePill("⏮", Color.rgb(34, 40, 56), Color.rgb(96, 118, 160), Color.WHITE, 12f) {
            engine.seekToSec(0.0)
            refreshTransport()
            onPlayheadUpdate(0.0, engine.isPlaying)
            timelineView.invalidate()
            setStatus("Kembali ke awal lagu (00:00.0 | B1.1).")
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(36), dp(30)).apply { marginEnd = dp(6) } })

        playBtn = makePill("▶ Play", Color.rgb(22, 101, 52), Color.rgb(74, 222, 128)) {
            engine.togglePlay(); refreshTransport()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(68), dp(30)).apply { marginEnd = dp(6) } }
        row.addView(playBtn)

        row.addView(makePill("■ Stop") {
            engine.stopAndRewind(); refreshTransport()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(58), dp(30)).apply { marginEnd = dp(6) } })

        recBtn = makePill("● Rec", Color.rgb(90, 22, 22), Color.rgb(248, 113, 113)) {
            if (engine.isRecording) engine.stopRecording() else requestMicAndRecord()
            refreshTransport()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(58), dp(30)).apply { marginEnd = dp(10) } }
        row.addView(recBtn)

        timeReadout = TextView(this).apply {
            text = "00:00.0 | B1.1"
            setTextColor(Color.rgb(125, 211, 252))
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setPadding(dp(4), 0, dp(10), 0)
        }
        row.addView(timeReadout)

        clickBtn = makePill("Click: ON") { engine.clickEnabled = !engine.clickEnabled; refreshTransport() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply { marginEnd = dp(6) }
        }
        row.addView(clickBtn)

        grooveBtn = makePill("Groove: OFF") { engine.toggleGroove(); refreshTransport() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply { marginEnd = dp(6) }
        }
        row.addView(grooveBtn)

        loopBtn = makePill("Loop: OFF") { engine.loopEnabled = !engine.loopEnabled; refreshTransport() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply { marginEnd = dp(10) }
        }
        row.addView(loopBtn)

        row.addView(makePill("-") {
            engine.currentSong.bpm = max(40.0, engine.currentSong.bpm - 1.0); refreshTransport()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(4) } })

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
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(6) } })

        row.addView(makePill("Tap") { onTapTempo() }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(28)).apply { marginEnd = dp(8) }
        })

        row.addView(makeFlexSpacer(12))

        routingBtn = makePill(engine.splitRouting.label) { cycleRouting() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(8) }
        }
        row.addView(routingBtn)

        vuMeter = KocretVuMeterView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(116), dp(26))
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
        if (index == 0 || index == 2) rebuildMixerUI()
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

    private fun updateSongHeaderBadgeOnly() {
        val s = engine.currentSong
        songInfoBadge.text = "[${engine.activeSongIndex + 1}/${engine.songs.size}] ${s.keyName} • ${s.bpm.toInt()} BPM"
    }

    private fun refreshAllUI() {
        updateSongHeaderBadgeOnly()
        songSpinner.adapter = makeCompactSpinnerAdapter(engine.songs.map { it.title })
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
        if (::ioCueLeadBtn.isInitialized) ioCueLeadBtn.text = "Pre-Cue: ${engine.cueLeadInBeats} Beat"
        if (::ioCueBtn.isInitialized) {
            ioCueBtn.text = if (engine.cueEnabled) "Voice Cue: ON" else "Voice Cue: OFF"
            stylePill(ioCueBtn, if (engine.cueEnabled) Color.rgb(22, 101, 52) else Color.rgb(34, 40, 56), if (engine.cueEnabled) Color.rgb(74, 222, 128) else Color.rgb(66, 78, 108), Color.WHITE)
        }
    }

    private fun refreshSectionsUI() {
        sectionStripContainer.removeAllViews()
        performPartsGrid.removeAllViews()
        val secs = engine.currentSong.sections
        var partNum = 0
        for (i in secs.indices) {
            val sec = secs[i]
            val repTxt = if (sec.repeatCount == 0) "∞" else "${sec.repeatCount}x"
            val stripLabel = if (sec.isCueOnly) "CUE: ${sec.name} ${String.format("%.1f", sec.startSec)}s" else "${sec.name} ${sec.startSec.toInt()}s ($repTxt)"
            sectionStripContainer.addView(makePill(stripLabel, sec.color, Color.WHITE, Color.BLACK, 10f) {
                engine.seekToSec(sec.startSec)
                refreshTransport()
            }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(24)).apply { marginEnd = dp(4) } })

            if (!sec.isCueOnly) {
                partNum++
                performPartsGrid.addView(makePill("$partNum. ${sec.name} [$repTxt]", sec.color, Color.WHITE, Color.BLACK, 10.5f) {
                    engine.seekToSec(sec.startSec)
                    performSectionTitle.text = "PART: ${sec.name.uppercase()}"
                }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginEnd = dp(5) } })
            }
        }
        rebuildSectionEditorList()
    }

    private fun rebuildSectionEditorList() {
        if (!::sectionEditorContainer.isInitialized) return
        sectionEditorContainer.removeAllViews()
        val secs = engine.currentSong.sections
        for (i in secs.indices) {
            val idx = i
            val sec = secs[i]
            val rowScroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                isFillViewport = true
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(Color.rgb(28, 33, 46))
                setPadding(dp(4), dp(4), dp(4), dp(4))
            }

            // 1. Editable Section / Cue Name
            val nameEd = makeSmallDarkInput("Part", 86).apply {
                setText(sec.name)
                if (sec.isCueOnly) setTextColor(Color.rgb(255, 200, 76))
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                    override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        val v = s?.toString() ?: ""
                        if (idx in engine.currentSong.sections.indices) {
                            engine.currentSong.sections[idx].name = v
                            timelineView.invalidate()
                        }
                    }
                })
            }
            row.addView(nameEd)

            // 2. Editable Start Time (sec)
            val timeEd = makeSmallDarkInput("0.0", 48, InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL).apply {
                setText(String.format("%.1f", sec.startSec))
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                    override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        val v = s?.toString()?.toDoubleOrNull()
                        if (v != null && v >= 0.0 && idx in engine.currentSong.sections.indices) {
                            engine.currentSong.sections[idx].startSec = v
                            timelineView.invalidate()
                        }
                    }
                })
            }
            row.addView(timeEd)

            // 3. Repeat Cycle (1x -> 2x -> 3x -> 4x -> ∞ -> 1x)
            val repTxt = if (sec.repeatCount == 0) "∞" else "${sec.repeatCount}x"
            val repBg = if (sec.repeatCount != 1) Color.rgb(61, 36, 108) else Color.rgb(36, 41, 56)
            row.addView(makePill(repTxt, repBg, Color.rgb(148, 102, 242), Color.WHITE, 9.5f) {
                onSectionCycleRepeat(idx)
            }.apply { layoutParams = LinearLayout.LayoutParams(dp(32), dp(26)).apply { marginEnd = dp(3) } })

            // 4. Set Now
            row.addView(makePill("Now", Color.rgb(34, 40, 56), Color.rgb(80, 96, 128), Color.WHITE, 9.5f) {
                if (idx in engine.currentSong.sections.indices) {
                    engine.currentSong.sections[idx].startSec = (engine.playheadSec * 10.0).roundToInt() / 10.0
                    refreshSectionsUI()
                    timelineView.invalidate()
                    setStatus("Waktu '${engine.currentSong.sections[idx].name}' disetel ke ${String.format("%.1f", engine.currentSong.sections[idx].startSec)}s.")
                }
            }.apply { layoutParams = LinearLayout.LayoutParams(dp(38), dp(26)).apply { marginEnd = dp(3) } })

            // 5. Move Up ▲
            row.addView(makePill("▲", textSizeSp = 9.5f) { onSectionMoveUp(idx) }.apply {
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(26)).apply { marginEnd = dp(2) }
            })

            // 6. Move Down ▼
            row.addView(makePill("▼", textSizeSp = 9.5f) { onSectionMoveDown(idx) }.apply {
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(26)).apply { marginEnd = dp(2) }
            })

            // 7. Jump ▶
            row.addView(makePill("▶", Color.rgb(22, 82, 52), Color.rgb(74, 222, 128), Color.WHITE, 9.5f) {
                if (idx in engine.currentSong.sections.indices) {
                    val target = engine.currentSong.sections[idx]
                    engine.seekToSec(target.startSec)
                    performSectionTitle.text = "PART: ${target.name.uppercase()}"
                    refreshTransport()
                }
            }.apply { layoutParams = LinearLayout.LayoutParams(dp(24), dp(26)).apply { marginEnd = dp(2) } })

            // 8. Remove ✕
            row.addView(makePill("✕", Color.rgb(110, 26, 26), Color.rgb(248, 113, 113), Color.WHITE, 9.5f) {
                if (idx in engine.currentSong.sections.indices) {
                    engine.currentSong.sections.removeAt(idx)
                    refreshSectionsUI()
                    timelineView.invalidate()
                }
            }.apply { layoutParams = LinearLayout.LayoutParams(dp(24), dp(26)) })

            rowScroll.addView(row)
            sectionEditorContainer.addView(rowScroll)
        }
    }

    private fun onAddSection() {
        val song = engine.currentSong
        val ph = engine.playheadSec
        val start = if (ph < 0.05 && song.sections.isNotEmpty()) {
            (song.sections.maxOfOrNull { it.startSec } ?: 0.0) + 16.0
        } else {
            (ph * 10.0).roundToInt() / 10.0
        }
        val color = KocretPalette.sectionColors[song.sections.size % KocretPalette.sectionColors.size]
        song.sections.add(KocretSection("Part ${song.sections.size + 1}", start, 1, false, color))
        song.sections.sortBy { it.startSec }
        refreshSectionsUI()
        timelineView.invalidate()
        setStatus("Part baru ditambahkan di ${String.format("%.1f", start)}s.")
    }

    private fun addCueMarkerNamed(cueName: String) {
        val trimmed = cueName.trim()
        if (trimmed.isEmpty()) return
        val song = engine.currentSong
        val start = (engine.playheadSec * 10.0).roundToInt() / 10.0
        song.sections.add(KocretSection(trimmed, start, 1, true, Color.rgb(245, 166, 40)))
        song.sections.sortBy { it.startSec }
        refreshSectionsUI()
        timelineView.invalidate()
        setStatus("Voice Cue '$trimmed' ditambahkan di ${String.format("%.1f", start)}s (bunyi ${engine.cueLeadInBeats} beat sebelumnya).")
    }

    private fun showAddCuePresetMenu(anchor: View) {
        val builtIn = listOf(
            "Drum In", "Intro", "All In", "Verse", "Pre-Chorus", "Chorus",
            "Bridge", "Interlude", "Solo Guitar", "Solo Piano", "Solo Bass",
            "Drum Fill", "Break", "Build Up", "Acapella", "Last Chorus", "Ending"
        )
        val prefs = getSharedPreferences("kocret_prefs", MODE_PRIVATE)
        val customCsv = prefs.getString("custom_voice_cues", "") ?: ""
        val customList = customCsv.split("|").map { it.trim() }.filter { it.isNotEmpty() }
        val menu = PopupMenu(this, anchor)
        var idCounter = 1
        val itemMap = HashMap<Int, String>()
        for (c in builtIn) {
            menu.menu.add(0, idCounter, idCounter, c)
            itemMap[idCounter++] = c
        }
        for (cc in customList) {
            menu.menu.add(1, idCounter, idCounter, "★ $cc")
            itemMap[idCounter++] = cc
        }
        val customId = idCounter
        menu.menu.add(2, customId, customId, "Custom Cue...")
        menu.setOnMenuItemClickListener { item ->
            if (item.itemId == customId) {
                val input = EditText(this).apply { hint = "Contoh: Solo Guitar" }
                AlertDialog.Builder(this)
                    .setTitle("Tambah Custom Voice Cue")
                    .setMessage("Ketik aba-aba panggung bebas (misal: Solo Guitar, Drum In, All In, Break, Modulasi):")
                    .setView(input)
                    .setPositiveButton("Tambah") { _, _ ->
                        val v = input.text.toString().trim()
                        if (v.isNotEmpty()) {
                            if (builtIn.none { it.equals(v, true) } && customList.none { it.equals(v, true) }) {
                                val next = (customList + v).joinToString("|")
                                prefs.edit().putString("custom_voice_cues", next).apply()
                            }
                            addCueMarkerNamed(v)
                        }
                    }
                    .setNegativeButton("Batal", null)
                    .show()
            } else {
                itemMap[item.itemId]?.let { addCueMarkerNamed(it) }
            }
            true
        }
        menu.show()
    }

    private fun onSectionCycleRepeat(idx: Int) {
        val secs = engine.currentSong.sections
        if (idx !in secs.indices) return
        val sec = secs[idx]
        sec.repeatCount = when (sec.repeatCount) {
            1 -> 2
            2 -> 3
            3 -> 4
            4 -> 0
            else -> 1
        }
        refreshSectionsUI()
        timelineView.invalidate()
        val msg = when (sec.repeatCount) {
            1 -> "Part '${sec.name}': Normal (1x, tidak diulang)."
            0 -> "Part '${sec.name}': Loop Terus (∞) — ketuk badge ∞ lagi ke 1x kalau selesai!"
            else -> "Part '${sec.name}': Diulang ${sec.repeatCount}x otomatis."
        }
        setStatus(msg)
    }

    private fun onSectionMoveUp(idx: Int) {
        val secs = engine.currentSong.sections
        if (idx <= 0 || idx >= secs.size) return
        val tA = secs[idx - 1].startSec
        val tB = secs[idx].startSec
        val tmp = secs[idx - 1]
        secs[idx - 1] = secs[idx]
        secs[idx] = tmp
        secs[idx - 1].startSec = tA
        secs[idx].startSec = tB
        refreshSectionsUI()
        timelineView.invalidate()
        setStatus("Part '${secs[idx - 1].name}' dipindah ke atas.")
    }

    private fun onSectionMoveDown(idx: Int) {
        val secs = engine.currentSong.sections
        if (idx < 0 || idx >= secs.size - 1) return
        val tA = secs[idx].startSec
        val tB = secs[idx + 1].startSec
        val tmp = secs[idx]
        secs[idx] = secs[idx + 1]
        secs[idx + 1] = tmp
        secs[idx].startSec = tA
        secs[idx + 1].startSec = tB
        refreshSectionsUI()
        timelineView.invalidate()
        setStatus("Part '${secs[idx + 1].name}' dipindah ke bawah.")
    }

    private fun parseTimestampLine(line: String): Pair<Double, String>? {
        val m = Regex("^\\s*\\[(\\d{1,2}):(\\d{2}(?:\\.\\d+)?)\\]\\s*(.*)$").find(line) ?: return null
        val mins = m.groupValues[1].toDoubleOrNull() ?: return null
        val secs = m.groupValues[2].toDoubleOrNull() ?: return null
        return (mins * 60.0 + secs) to m.groupValues[3]
    }

    private fun autoSyncLyricsToMarkers() {
        val song = engine.currentSong
        val raw = chordsEditor.text?.toString() ?: song.lyricsText
        song.lyricsText = raw
        val lines = raw.lines()
        val found = ArrayList<KocretSection>()
        var partCount = 0
        var cueCount = 0
        for (line in lines) {
            val ts = parseTimestampLine(line)
            val work = (ts?.second ?: line).trim()
            if (work.startsWith("[") && work.endsWith("]") && work.length > 2) {
                val inner = work.substring(1, work.length - 1).trim()
                if (inner.isEmpty()) continue
                val startSec = if (ts != null) (max(0.0, ts.first) * 10.0).roundToInt() / 10.0 else found.size * 16.0
                if (inner.lowercase().startsWith("cue:")) {
                    val cueName = inner.substring(4).trim()
                    found.add(KocretSection(cueName, startSec, 1, true, Color.rgb(245, 166, 40)))
                    cueCount++
                } else {
                    val col = KocretPalette.sectionColors[partCount % KocretPalette.sectionColors.size]
                    found.add(KocretSection(inner, startSec, 1, false, col))
                    partCount++
                }
            }
        }
        if (found.isEmpty()) {
            setStatus("Tidak ditemukan tanda [Intro], [Verse 1], [Cue: ...], dst di kotak Lirik & Chord.")
            return
        }
        found.sortBy { it.startSec }
        song.sections.clear()
        song.sections.addAll(found)
        refreshSectionsUI()
        timelineView.invalidate()
        setStatus("Auto-Sync selesai: $partCount Part & $cueCount Cue otomatis dibuat dari Lirik!")
    }

    private fun showShiftAllMarkersOffsetDialog() {
        val song = engine.currentSong
        val suggested = song.tracks.firstOrNull()?.clips?.firstOrNull()?.startOffsetSec ?: 0.0
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(String.format("%.1f", suggested))
        }
        AlertDialog.Builder(this)
            .setTitle("Geser Semua Waktu Part, Cue & Lirik")
            .setMessage("Masukkan detik geser (misal 2.4 untuk maju, atau -2.4 untuk mundur):")
            .setView(input)
            .setPositiveButton("Geser Semua") { _, _ ->
                val delta = input.text.toString().toDoubleOrNull() ?: return@setPositiveButton
                if (kotlin.math.abs(delta) < 0.001) return@setPositiveButton
                for (sec in song.sections) {
                    sec.startSec = (max(0.0, sec.startSec + delta) * 10.0).roundToInt() / 10.0
                }
                song.sections.sortBy { it.startSec }
                val outLines = song.lyricsText.lines().map { line ->
                    val ts = parseTimestampLine(line)
                    if (ts != null) {
                        val ns = max(0.0, ts.first + delta)
                        val mins = (ns / 60.0).toInt()
                        val rem = ns - mins * 60.0
                        String.format("[%02d:%04.1f] %s", mins, rem, ts.second)
                    } else line
                }
                song.lyricsText = outLines.joinToString("\n")
                refreshChordsUI()
                refreshSectionsUI()
                timelineView.invalidate()
                setStatus(String.format("Semua Part, Cue & Timestamp lirik digeser %+.1f detik.", delta))
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun updateTransposeLabelAndTeleprompter() {
        val s = engine.currentSong
        val keyShown = KocretChordTransposer.transposeNote(s.keyName, s.transposeSemitones)
        val sign = if (s.transposeSemitones > 0) "+${s.transposeSemitones}" else "${s.transposeSemitones}"
        transposeBadge.text = "$keyShown ($sign)"
        performLyricsText.text = KocretChordTransposer.transposeLyrics(s.lyricsText, s.transposeSemitones)
    }

    private fun refreshChordsUI() {
        val s = engine.currentSong
        isUpdatingChordsFields = true
        if (::editTitleField.isInitialized && editTitleField.text.toString() != s.title) editTitleField.setText(s.title)
        if (::editArtistField.isInitialized && editArtistField.text.toString() != s.artist) editArtistField.setText(s.artist)
        if (::editKeyField.isInitialized && editKeyField.text.toString() != s.keyName) editKeyField.setText(s.keyName)
        if (::editBeat1Field.isInitialized) editBeat1Field.setText(String.format("%.3f", s.beat1Sec))
        if (::editMeterSpinner.isInitialized) {
            val mIdx = when (s.meter) { 3 -> 1; 6 -> 2; else -> 0 }
            editMeterSpinner.setSelection(mIdx, false)
        }
        if (chordsEditor.text.toString() != s.lyricsText) chordsEditor.setText(s.lyricsText)
        isUpdatingChordsFields = false
        updateTransposeLabelAndTeleprompter()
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

    private fun pushClipUndo(tr: KocretTrack) {
        val snap = tr.clips.map { it.copy() }
        clipUndoStack.addLast(tr.trackId to snap)
        if (clipUndoStack.size > 30) clipUndoStack.removeFirst()
        clipRedoStack.clear()
    }

    private fun snapPlayheadForPaste(): Double {
        val song = engine.currentSong
        val raw = engine.playheadSec
        val beatSec = 60.0 / max(40.0, song.bpm)
        val barSec = beatSec * max(1, song.meter)
        return when (timelineView.snapMode) {
            SnapMode.BAR -> max(0.0, song.beat1Sec + ((raw - song.beat1Sec) / barSec).roundToInt() * barSec)
            SnapMode.BEAT -> max(0.0, song.beat1Sec + ((raw - song.beat1Sec) / beatSec).roundToInt() * beatSec)
            SnapMode.FREE -> max(0.0, raw)
        }
    }

    private fun copySelectedWaveformClip() {
        val tr = engine.currentSong.tracks.getOrNull(timelineView.selectedTrackIndex)
        val cl = tr?.clips?.firstOrNull { it.clipId == timelineView.selectedClipId } ?: tr?.clips?.firstOrNull()
        if (cl == null) {
            setStatus("Ketuk dulu clip waveform yang ingin disalin.")
            return
        }
        copiedClip = cl.copy()
        setStatus("Clip '${cl.name}' (${String.format("%.1f", cl.clipDurationSec)}s) disalin — arahkan playhead ke bar tujuan lalu tekan 'Paste Clip'.")
    }

    private fun pasteWaveformClipAtPlayhead() {
        val srcClip = copiedClip
        if (srcClip == null) {
            setStatus("Belum ada clip yang disalin. Pilih clip lalu tekan 'Copy Clip' dulu.")
            return
        }
        val tr = engine.currentSong.tracks.getOrNull(timelineView.selectedTrackIndex)
        if (tr == null) {
            setStatus("Pilih track tujuan dulu di tab Arrange.")
            return
        }
        pushClipUndo(tr)
        val destSec = snapPlayheadForPaste()
        val pasted = srcClip.copy(
            clipId = UUID.randomUUID().toString(),
            startOffsetSec = destSec
        )
        tr.clips.add(pasted)
        tr.clips.sortBy { it.startOffsetSec }
        timelineView.selectedClipId = pasted.clipId
        val endSec = pasted.startOffsetSec + pasted.clipDurationSec
        if (endSec + 10.0 > engine.currentSong.durationSec) engine.currentSong.durationSec = endSec + 10.0
        timelineView.requestLayout()
        timelineView.invalidate()
        setStatus("Clip '${pasted.name}' di-paste ke ${String.format("%.1f", destSec)}s pada track '${tr.name}'.")
    }

    private fun duplicateSelectedWaveformClip() {
        val tr = engine.currentSong.tracks.getOrNull(timelineView.selectedTrackIndex)
        val cl = tr?.clips?.firstOrNull { it.clipId == timelineView.selectedClipId } ?: tr?.clips?.firstOrNull()
        if (tr == null || cl == null) {
            setStatus("Ketuk dulu clip waveform yang ingin diduplikasi.")
            return
        }
        pushClipUndo(tr)
        val dup = cl.copy(
            clipId = UUID.randomUUID().toString(),
            startOffsetSec = cl.startOffsetSec + cl.clipDurationSec
        )
        tr.clips.add(dup)
        tr.clips.sortBy { it.startOffsetSec }
        timelineView.selectedClipId = dup.clipId
        val endSec = dup.startOffsetSec + dup.clipDurationSec
        if (endSec + 10.0 > engine.currentSong.durationSec) engine.currentSong.durationSec = endSec + 10.0
        timelineView.requestLayout()
        timelineView.invalidate()
        setStatus("Clip '${dup.name}' diduplikasi langsung di ${String.format("%.1f", dup.startOffsetSec)}s.")
    }

    private fun undoWaveformEdit() {
        if (clipUndoStack.isEmpty()) {
            setStatus("Tidak ada riwayat edit waveform untuk di-Undo.")
            return
        }
        val (tid, prevClips) = clipUndoStack.removeLast()
        val tr = engine.currentSong.tracks.firstOrNull { it.trackId == tid } ?: return
        clipRedoStack.addLast(tid to tr.clips.map { it.copy() })
        tr.clips.clear()
        tr.clips.addAll(prevClips.map { it.copy() })
        timelineView.selectedClipId = tr.clips.firstOrNull()?.clipId
        timelineView.requestLayout()
        timelineView.invalidate()
        setStatus("Undo edit waveform pada '${tr.name}'.")
    }

    private fun redoWaveformEdit() {
        if (clipRedoStack.isEmpty()) {
            setStatus("Tidak ada riwayat edit waveform untuk di-Redo.")
            return
        }
        val (tid, nextClips) = clipRedoStack.removeLast()
        val tr = engine.currentSong.tracks.firstOrNull { it.trackId == tid } ?: return
        clipUndoStack.addLast(tid to tr.clips.map { it.copy() })
        tr.clips.clear()
        tr.clips.addAll(nextClips.map { it.copy() })
        timelineView.selectedClipId = tr.clips.firstOrNull()?.clipId
        timelineView.requestLayout()
        timelineView.invalidate()
        setStatus("Redo edit waveform pada '${tr.name}'.")
    }

    private fun refreshOfflineAiStatus() {
        if (::aiOfflineStatusText.isInitialized) {
            aiOfflineStatusText.text = KocretOnnxStemSplitter.downloadedModelsSummary(this)
        }
    }

    private fun showImportLocalOnnxDialog() {
        val specs = KocretOnnxStemSplitter.ALL_MODELS
        val labels = specs.map { "${it.stemLabel} — ${it.fileName}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Pilih Slot Model .ONNX Lokal")
            .setItems(labels) { _, which ->
                pendingImportOnnxSpec = specs[which]
                pickLocalOnnxModel.launch(arrayOf("*/*"))
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun startOfflineStemSplitFlow(fourStem: Boolean) {
        val ram = KocretOnnxStemSplitter.checkRam(this)
        if (!ram.isRecommended) {
            AlertDialog.Builder(this)
                .setTitle("Peringatan Pengaman RAM")
                .setMessage(
                    String.format(
                        "HP ini terdeteksi memiliki RAM %.1f GB (tersedia %.1f GB). " +
                        "Split Offline AI ONNX membutuhkan RAM minimal 6 GB agar hasil bersih tanpa force close.\n\n" +
                        "Saran: gunakan tombol VocalRemover AI / BTR AI 6-Stem / AudioCleaner AI / Fadr Stems di bawah, atau split di HP teman band lalu muat file WAV stem-nya di sini.",
                        ram.totalGb, ram.availGb
                    )
                )
                .setPositiveButton("Pakai AI GPU Online") { _, _ ->
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://vocalremover.org/splitter-ai")))
                }
                .setNeutralButton("Tetap Coba") { _, _ ->
                    proceedOfflineSplitSourceChoice(fourStem)
                }
                .setNegativeButton("Batal", null)
                .show()
        } else {
            proceedOfflineSplitSourceChoice(fourStem)
        }
    }

    private fun proceedOfflineSplitSourceChoice(fourStem: Boolean) {
        val needed = if (fourStem) KocretOnnxStemSplitter.ALL_MODELS else listOf(KocretOnnxStemSplitter.MODEL_VOCALS)
        val missing = needed.filter { !KocretOnnxStemSplitter.isModelReady(this, it) }
        if (missing.isNotEmpty()) {
            val totalMb = missing.sumOf { it.approxMb }
            val names = missing.joinToString("\n") { "• ${it.displayName} (~${it.approxMb} MB)" }
            AlertDialog.Builder(this)
                .setTitle("Unduh Model AI Sekali (~$totalMb MB)")
                .setMessage("Model AI MDX-Net ONNX perlu diunduh sekali ke penyimpanan HP agar bisa split 100% offline tanpa bocoran:\n\n$names\n\nLanjut unduh sekarang?")
                .setPositiveButton("Unduh Sekarang") { _, _ ->
                    downloadMissingModelsThenSplit(missing, fourStem)
                }
                .setNegativeButton("Batal", null)
                .show()
        } else {
            chooseAudioSourceForOfflineSplit(fourStem)
        }
    }

    private fun downloadMissingModelsThenSplit(missing: List<KocretOnnxStemSplitter.ModelSpec>, fourStem: Boolean) {
        val cancelFlag = AtomicBoolean(false)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(14), dp(18), dp(8)) }
        val statusTv = TextView(this).apply { text = "Menyiapkan unduhan model AI..."; textSize = 12f }
        val progBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; progress = 0 }
        box.addView(statusTv)
        box.addView(progBar)

        val dlg = AlertDialog.Builder(this)
            .setTitle("Unduh Model AI ONNX")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("Batal") { _, _ -> cancelFlag.set(true) }
            .create()
        dlg.show()

        Thread {
            var allOk = true
            for ((idx, spec) in missing.withIndex()) {
                if (cancelFlag.get()) { allOk = false; break }
                val ok = KocretOnnxStemSplitter.downloadModel(this, spec, cancelFlag) { pct, msg ->
                    runOnUiThread {
                        progBar.progress = pct
                        statusTv.text = "[${idx + 1}/${missing.size}] $msg"
                    }
                }
                if (!ok) { allOk = false; break }
            }
            runOnUiThread {
                dlg.dismiss()
                refreshOfflineAiStatus()
                if (allOk) {
                    setStatus("Model AI ONNX siap offline!")
                    chooseAudioSourceForOfflineSplit(fourStem)
                } else if (cancelFlag.get()) {
                    setStatus("Unduhan model AI dibatalkan.")
                } else {
                    setStatus("Unduhan model AI gagal. Cek koneksi internet atau gunakan tombol 'Import .ONNX'.")
                }
            }
        }.start()
    }

    private fun chooseAudioSourceForOfflineSplit(fourStem: Boolean) {
        val selTr = engine.currentSong.tracks.getOrNull(timelineView.selectedTrackIndex)
        if (selTr?.pcmStereo != null) {
            AlertDialog.Builder(this)
                .setTitle(if (fourStem) "Split Offline 4-Stem" else "Split Offline 2-Stem")
                .setItems(arrayOf(
                    "Split Track Aktif: ${selTr.name}",
                    "Pilih File Audio (MP3/WAV/M4A) dari HP..."
                )) { _, which ->
                    if (which == 0) {
                        runOfflineSplitFromPcm(selTr.name, selTr.pcmStereo!!, fourStem)
                    } else {
                        pendingOfflineFourStem = fourStem
                        pickOfflineSplitAudio.launch(arrayOf("audio/*"))
                    }
                }
                .setNegativeButton("Batal", null)
                .show()
        } else {
            pendingOfflineFourStem = fourStem
            pickOfflineSplitAudio.launch(arrayOf("audio/*"))
        }
    }

    private fun runOfflineSplitFromUri(uri: Uri, displayName: String, fourStem: Boolean) {
        val cancelFlag = AtomicBoolean(false)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(14), dp(18), dp(8)) }
        val statusTv = TextView(this).apply { text = "Mendekode audio '$displayName'..."; textSize = 12f }
        val progBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; progress = 5 }
        box.addView(statusTv)
        box.addView(progBar)

        val dlg = AlertDialog.Builder(this)
            .setTitle(if (fourStem) "AI Split Offline 4-Stem" else "AI Split Offline 2-Stem")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("Batal") { _, _ -> cancelFlag.set(true) }
            .create()
        dlg.show()

        Thread {
            try {
                val pcm = engine.decodeAudioUriToStereoFloat(uri)
                if (pcm == null || pcm.isEmpty()) {
                    runOnUiThread {
                        dlg.dismiss()
                        setStatus("Gagal membaca file audio '$displayName'.")
                    }
                    return@Thread
                }
                val stems = KocretOnnxStemSplitter.splitAudioOffline(
                    context = this,
                    baseName = displayName.substringBeforeLast('.'),
                    mixStereo = pcm,
                    fourStem = fourStem,
                    cancelFlag = cancelFlag
                ) { pct, msg ->
                    runOnUiThread {
                        progBar.progress = pct
                        statusTv.text = msg
                    }
                }
                runOnUiThread {
                    dlg.dismiss()
                    if (!cancelFlag.get() && stems.isNotEmpty()) {
                        for (st in stems) {
                            engine.addAudioTrackFromPcm(st.name, st.pcmStereo, st.wavFile.absolutePath, st.color)
                        }
                        timelineView.requestLayout()
                        timelineView.invalidate()
                        rebuildMixerUI()
                        selectTab(1)
                        setStatus("Split offline berhasil! ${stems.size} stem masuk ke Arrange & tersimpan di folder stems.")
                    } else if (cancelFlag.get()) {
                        setStatus("Split offline dibatalkan.")
                    }
                }
            } catch (oom: OutOfMemoryError) {
                System.gc()
                runOnUiThread {
                    dlg.dismiss()
                    setStatus("Memori HP penuh saat split offline. Gunakan AI GPU Online di tab AI & I/O.")
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    dlg.dismiss()
                    setStatus("Split offline gagal: ${e.message ?: "error"}")
                }
            }
        }.start()
    }

    private fun runOfflineSplitFromPcm(baseName: String, pcm: FloatArray, fourStem: Boolean) {
        val cancelFlag = AtomicBoolean(false)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(14), dp(18), dp(8)) }
        val statusTv = TextView(this).apply { text = "Memulai pemisahan AI untuk '$baseName'..."; textSize = 12f }
        val progBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; progress = 2 }
        box.addView(statusTv)
        box.addView(progBar)

        val dlg = AlertDialog.Builder(this)
            .setTitle(if (fourStem) "AI Split Offline 4-Stem" else "AI Split Offline 2-Stem")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("Batal") { _, _ -> cancelFlag.set(true) }
            .create()
        dlg.show()

        Thread {
            try {
                val stems = KocretOnnxStemSplitter.splitAudioOffline(
                    context = this,
                    baseName = baseName,
                    mixStereo = pcm,
                    fourStem = fourStem,
                    cancelFlag = cancelFlag
                ) { pct, msg ->
                    runOnUiThread {
                        progBar.progress = pct
                        statusTv.text = msg
                    }
                }
                runOnUiThread {
                    dlg.dismiss()
                    if (!cancelFlag.get() && stems.isNotEmpty()) {
                        for (st in stems) {
                            engine.addAudioTrackFromPcm(st.name, st.pcmStereo, st.wavFile.absolutePath, st.color)
                        }
                        timelineView.requestLayout()
                        timelineView.invalidate()
                        rebuildMixerUI()
                        selectTab(1)
                        setStatus("Split offline selesai! ${stems.size} stem masuk ke Arrange.")
                    } else if (cancelFlag.get()) {
                        setStatus("Split offline dibatalkan.")
                    }
                }
            } catch (oom: OutOfMemoryError) {
                System.gc()
                runOnUiThread {
                    dlg.dismiss()
                    setStatus("Memori HP penuh saat split offline. Gunakan AI GPU Online di tab AI & I/O.")
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    dlg.dismiss()
                    setStatus("Split offline gagal: ${e.message ?: "error"}")
                }
            }
        }.start()
    }

    private fun showQuickAddMarkerAtPlayheadDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(6))
        }
        val nameInput = EditText(this).apply {
            hint = "Nama Marker (mis: Intro, Reff, Interlude)"
            setText("Part ${engine.currentSong.sections.size + 1}")
        }
        val isCueCb = CheckBox(this).apply {
            text = "Jadikan Voice Cue saja (bukan Part)"
            isChecked = false
        }
        box.addView(nameInput)
        box.addView(isCueCb)
        val curSec = engine.playheadSec
        AlertDialog.Builder(this)
            .setTitle(String.format("Tambah Marker di %.1fs", curSec))
            .setView(box)
            .setPositiveButton("Tambah") { _, _ ->
                val nm = nameInput.text.toString().trim().ifEmpty { "Marker" }
                val cueOnly = isCueCb.isChecked
                val col = if (cueOnly) Color.rgb(168, 85, 247) else KocretPalette.sectionColors[engine.currentSong.sections.size % KocretPalette.sectionColors.size]
                engine.currentSong.sections.add(KocretSection(nm, curSec, 1, cueOnly, col))
                engine.currentSong.sections.sortBy { it.startSec }
                refreshSectionsUI()
                timelineView.invalidate()
                setStatus("Marker '$nm' ditambahkan di ${String.format("%.1f", curSec)}s.")
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun showTrackFxDialog(trackIdx: Int) {
        val tr = engine.currentSong.tracks.getOrNull(trackIdx) ?: return
        timelineView.selectedTrackIndex = trackIdx
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setBackgroundColor(Color.rgb(20, 24, 34))
        }

        // Quick DAW strip buttons: Mute, Solo, WARP, Edit Clip
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        lateinit var mBtn: TextView
        lateinit var sBtn: TextView
        lateinit var wBtn: TextView
        fun refreshQuickBtns() {
            stylePill(mBtn, if (tr.muted) Color.rgb(185, 28, 28) else Color.rgb(34, 40, 56), Color.rgb(100, 116, 139), Color.WHITE)
            stylePill(sBtn, if (tr.solo) Color.rgb(202, 138, 4) else Color.rgb(34, 40, 56), Color.rgb(100, 116, 139), Color.WHITE)
            stylePill(wBtn, if (tr.warpEnabled) Color.rgb(21, 128, 61) else Color.rgb(34, 40, 56), Color.rgb(74, 222, 128), Color.WHITE)
        }
        mBtn = makePill("MUTE") {
            tr.muted = !tr.muted
            refreshQuickBtns()
            timelineView.invalidate()
            rebuildMixerUI()
        }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(30), 1f).apply { marginEnd = dp(5) } }
        sBtn = makePill("SOLO") {
            tr.solo = !tr.solo
            refreshQuickBtns()
            timelineView.invalidate()
            rebuildMixerUI()
        }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(30), 1f).apply { marginEnd = dp(5) } }
        wBtn = makePill("WARP") {
            tr.warpEnabled = !tr.warpEnabled
            refreshQuickBtns()
            timelineView.invalidate()
            rebuildMixerUI()
        }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(30), 1f).apply { marginEnd = dp(5) } }
        refreshQuickBtns()
        topRow.addView(mBtn)
        topRow.addView(sBtn)
        topRow.addView(wBtn)
        box.addView(topRow)

        val fmtDb: (Int) -> String = { p ->
            val d = p - 12
            if (d > 0) "+${d} dB" else "$d dB"
        }
        val fmtPan: (Int) -> String = { p ->
            val v = p - 100
            when {
                v < -2 -> "L${-v}"
                v > 2 -> "R$v"
                else -> "Center"
            }
        }

        box.addView(makeSmallSlider("Volume", (tr.volume * 100).toInt(), 120, { "$it%" }) {
            tr.volume = it / 100f
            timelineView.invalidate()
            rebuildMixerUI()
        })
        box.addView(makeSmallSlider("Pan", ((tr.pan + 1f) * 100f).toInt(), 200, fmtPan) {
            tr.pan = (it - 100) / 100f
            timelineView.invalidate()
        })
        box.addView(makeSmallSlider("EQ Low", (tr.fx.eqLowDb + 12f).toInt(), 24, fmtDb) {
            tr.fx.eqLowDb = it - 12f
            timelineView.invalidate()
        })
        box.addView(makeSmallSlider("EQ Mid", (tr.fx.eqMidDb + 12f).toInt(), 24, fmtDb) {
            tr.fx.eqMidDb = it - 12f
            timelineView.invalidate()
        })
        box.addView(makeSmallSlider("EQ High", (tr.fx.eqHighDb + 12f).toInt(), 24, fmtDb) {
            tr.fx.eqHighDb = it - 12f
            timelineView.invalidate()
        })
        box.addView(makeSmallSlider("Compressor", (tr.fx.compAmount * 100).toInt(), 100, { "$it%" }) {
            tr.fx.compAmount = it / 100f
            timelineView.invalidate()
        })
        box.addView(makeSmallSlider("Reverb", (tr.fx.reverbMix * 100).toInt(), 100, { "$it%" }) {
            tr.fx.reverbMix = it / 100f
            timelineView.invalidate()
        })
        box.addView(makeSmallSlider("Delay Mix", (tr.fx.delayMix * 100).toInt(), 100, { "$it%" }) {
            tr.fx.delayMix = it / 100f
            timelineView.invalidate()
        })
        box.addView(makeSmallSlider("Delay Time", (tr.fx.delayTimeMs - 80f).toInt().coerceIn(0, 670), 670, { "${it + 80} ms" }) {
            tr.fx.delayTimeMs = (it + 80).toFloat()
        })

        scroll.addView(box)
        AlertDialog.Builder(this)
            .setTitle("Track FX & Mix — ${tr.name}")
            .setView(scroll)
            .setNeutralButton("Reset FX") { _, _ ->
                tr.fx.reset()
                tr.pan = 0f
                timelineView.invalidate()
                rebuildMixerUI()
                setStatus("FX track '${tr.name}' di-reset ke flat.")
            }
            .setNegativeButton("Warp / Pitch") { _, _ ->
                showEditTrackClipDialog()
            }
            .setPositiveButton("Selesai") { _, _ ->
                timelineView.invalidate()
                rebuildMixerUI()
            }
            .show()
    }

    private fun showEditTrackClipDialog() {
        val tr = engine.currentSong.tracks.getOrNull(timelineView.selectedTrackIndex)
        if (tr == null) {
            setStatus("Belum ada track audio yang dipilih.")
            return
        }
        val cl = tr.clips.firstOrNull { it.clipId == timelineView.selectedClipId } ?: tr.clips.firstOrNull()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(6))
        }
        fun addField(label: String, initial: String, numeric: Boolean = false): EditText {
            box.addView(TextView(this).apply { text = label; textSize = 11.5f; setPadding(0, dp(4), 0, dp(2)) })
            val ed = EditText(this).apply {
                setText(initial)
                if (numeric) inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            }
            box.addView(ed)
            return ed
        }
        val nameEd = addField("Nama Track:", tr.name)
        val warpChk = android.widget.CheckBox(this).apply {
            text = "Aktifkan WARP (Ikuti BPM Proyek)"
            isChecked = tr.warpEnabled
        }
        box.addView(warpChk)
        val origBpmEd = addField("BPM Asli Track (untuk WARP):", String.format("%.1f", tr.origBpm), true)
        val pitchEd = addField("Pitch Semitones (-12 .. +12):", String.format("%.1f", tr.pitchSemitones), true)
        val startEd = if (cl != null) addField("Posisi Clip Mulai (detik):", String.format("%.2f", cl.startOffsetSec), true) else null
        val trimEd = if (cl != null) addField("Trim Awal Clip (detik):", String.format("%.2f", cl.trimStartSec), true) else null
        val durEd = if (cl != null) addField("Durasi Clip (detik):", String.format("%.2f", cl.clipDurationSec), true) else null

        AlertDialog.Builder(this)
            .setTitle("Edit Track & Clip Waveform")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Terapkan") { _, _ ->
                tr.name = nameEd.text.toString().trim().ifEmpty { tr.name }
                tr.warpEnabled = warpChk.isChecked
                tr.origBpm = (origBpmEd.text.toString().toDoubleOrNull() ?: tr.origBpm).coerceIn(40.0, 260.0)
                tr.pitchSemitones = (pitchEd.text.toString().toFloatOrNull() ?: tr.pitchSemitones).coerceIn(-12f, 12f)
                if (cl != null && startEd != null && trimEd != null && durEd != null) {
                    cl.startOffsetSec = max(0.0, startEd.text.toString().toDoubleOrNull() ?: cl.startOffsetSec)
                    cl.trimStartSec = (trimEd.text.toString().toDoubleOrNull() ?: cl.trimStartSec).coerceIn(0.0, max(0.0, tr.durationSec - 0.25))
                    cl.clipDurationSec = (durEd.text.toString().toDoubleOrNull() ?: cl.clipDurationSec).coerceIn(0.25, max(0.25, tr.durationSec - cl.trimStartSec))
                }
                timelineView.requestLayout()
                timelineView.invalidate()
                rebuildMixerUI()
                setStatus("Track '${tr.name}' diperbarui.")
            }
            .setNegativeButton("Batal", null)
            .show()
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
            .setTitle("Panduan Kocret Sequencer Android")
            .setMessage(
                "GROOVE GRID (LAYAR SENTUH):\n" +
                    "• Ketuk sel kosong = tambah not | Ketuk not = hapus\n" +
                    "• Geser not Kiri/Kanan = Micro-Timing Off-Grid (-48%..+48%)\n" +
                    "• Geser not Atas/Bawah = Atur Velocity\n" +
                    "• Geser nama sample (kolom kiri ⋮) Atas/Bawah = Pindah urutan sample\n\n" +
                    "CHORDS, PART & VOICE CUE:\n" +
                    "• Tab Chords: atur Judul, Artis, Nada, Birama, Beat 1, Auto-Sync Lirik, Import .LRC, Geser Offset\n" +
                    "• Panel kanan: tambah +Part / +Cue, atur waktu (detik), ulangan (1x-4x/∞), Set Now, pindah & lompat Part\n\n" +
                    "USB OTG & BLE MIDI:\n" +
                    "• Nyalakan MIDI Learn di tab Groove MIDI → ketuk sample → tekan pad/tuts controller (channel otomatis terkunci)."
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
        var activePartName: String? = null
        for (i in s.sections.indices.reversed()) {
            val sc = s.sections[i]
            if (!sc.isCueOnly && sec >= sc.startSec - 0.05) {
                activePartName = sc.name
                break
            }
        }
        if (activePartName != null) {
            val targetTitle = "PART: ${activePartName.uppercase()}"
            if (performSectionTitle.text.toString() != targetTitle) performSectionTitle.text = targetTitle
        }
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
