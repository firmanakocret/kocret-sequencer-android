package com.kocret.sequencer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class KocretPatternGridView(context: Context) : View(context) {

    var engine: KocretAudioEngine? = null
    var onPatternModified: (() -> Unit)? = null
    var onKitPieceClicked: ((KocretKitPiece) -> Unit)? = null

    var currentStep: Int = -1
    var stepZoom: Float = 1f

    private val density = resources.displayMetrics.density
    private val headerH = 26f * density
    private val rowH = 34f * density
    private val labelW = 144f * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rectF = RectF()

    // Drag / reorder state
    private var reorderFromRow = -1
    private var reorderToRow = -1
    private var reorderDidMove = false
    private var dragLaneId: String? = null
    private var dragStep = -1
    private var dragWasExisting = false
    private var dragMoved = false
    private var dragAxis = 0 // 0=none, 1=vel(Y), 2=microTiming(X)
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragStartVel = 100
    private var dragStartOffset = 0f

    // Live MIDI note flash
    private val flashUntilByLane = HashMap<String, Long>()
    private var lastPressedMidiNote = -1
    private var lastPressedMidiUntil = 0L

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            stepZoom = (stepZoom * detector.scaleFactor).coerceIn(0.6f, 2.6f)
            requestLayout()
            invalidate()
            return true
        }
    })

    fun flashLaneId(laneId: String?, midiNote: Int, velocity: Int) {
        val now = SystemClock.uptimeMillis()
        if (midiNote >= 0) {
            lastPressedMidiNote = midiNote
            lastPressedMidiUntil = now + 550L
        }
        if (!laneId.isNullOrEmpty()) {
            flashUntilByLane[laneId] = now + 280L
        }
        invalidate()
        postDelayed({ invalidate() }, 300L)
    }

    private fun activePattern(): KocretPattern? {
        val eng = engine ?: return null
        return eng.patterns[eng.editingPatKey] ?: eng.patterns["varA"]
    }

    private fun stepWidthForSteps(steps: Int): Float {
        val z = if (stepZoom > 0.35f) stepZoom else 1f
        val baseDp = when {
            steps <= 16 -> 40f
            steps <= 32 -> 28f
            else -> 22f
        }
        val basePx = baseDp * density * z
        val avail = (width - labelW - 12f * density).coerceAtLeast(160f)
        val fitPx = avail / max(1, steps)
        return max(18f * density, if (z <= 1.01f) max(basePx, fitPx) else basePx)
    }

    fun reloadGridLayout() {
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val eng = engine
        val pat = activePattern()
        val steps = pat?.steps ?: 16
        val rows = eng?.kitPieces?.size ?: 7
        val minW = MeasureSpec.getSize(widthMeasureSpec)
        val stepW = max(24f * density, ((minW - labelW - 12f * density) / max(1, steps))) * stepZoom
        val desiredW = max(minW, (labelW + steps * stepW + 16f * density).toInt())
        val desiredH = max(MeasureSpec.getSize(heightMeasureSpec), (headerH + rows * rowH + 16f * density).toInt())
        setMeasuredDimension(desiredW, desiredH)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(20, 23, 31))

        val eng = engine ?: return
        val pat = activePattern() ?: return
        val steps = pat.steps
        val stepW = stepWidthForSteps(steps)
        val kit = eng.kitPieces
        val now = SystemClock.uptimeMillis()

        // Header bar
        bgPaint.color = Color.rgb(30, 34, 46)
        canvas.drawRect(0f, 0f, width.toFloat(), headerH, bgPaint)

        val hdrTitle = if (lastPressedMidiNote >= 0 && now < lastPressedMidiUntil) {
            "KIT • MIDI N$lastPressedMidiNote"
        } else {
            "KIT (${kit.size})"
        }
        textPaint.color = if (lastPressedMidiNote >= 0 && now < lastPressedMidiUntil) Color.rgb(255, 224, 102) else Color.rgb(185, 195, 215)
        textPaint.textSize = 10.5f * density
        textPaint.isFakeBoldText = true
        canvas.drawText(hdrTitle, 8f * density, headerH * 0.68f, textPaint)

        // Step numbers
        textPaint.textSize = 9.5f * density
        for (s in 0 until steps) {
            val x = labelW + s * stepW
            val isBar = (s % 4 == 0)
            textPaint.color = if (s == currentStep) Color.rgb(255, 196, 64) else if (isBar) Color.WHITE else Color.rgb(140, 152, 175)
            val lbl = if (isBar) "${(s / 16) + 1}.${((s % 16) / 4) + 1}" else "${s + 1}"
            canvas.drawText(lbl, x + 4f * density, headerH * 0.68f, textPaint)
        }

        // Rows
        for (r in kit.indices) {
            val kp = kit[r]
            val y = headerH + r * rowH
            val isLearning = eng.midiLearnMode && eng.midiLearningLaneId == kp.pieceId
            val isFlashing = (flashUntilByLane[kp.pieceId] ?: 0L) > now

            // Label cell background
            bgPaint.color = when {
                isLearning -> Color.rgb(120, 74, 16)
                isFlashing -> Color.rgb(54, 66, 98)
                r % 2 == 0 -> Color.rgb(26, 30, 42)
                else -> Color.rgb(22, 26, 36)
            }
            canvas.drawRect(0f, y, labelW - 2f * density, y + rowH - 1f, bgPaint)

            // Subtle row flash highlight across grid
            if (isFlashing) {
                bgPaint.color = Color.argb(38, Color.red(kp.color), Color.green(kp.color), Color.blue(kp.color))
                canvas.drawRect(labelW, y, width.toFloat(), y + rowH - 1f, bgPaint)
            }

            // Reorder grip ⋮ + color dot
            bgPaint.color = kp.color
            canvas.drawRect(2f * density, y + 3f * density, 6f * density, y + rowH - 3f * density, bgPaint)
            textPaint.color = Color.rgb(150, 160, 180)
            textPaint.textSize = 11f * density
            canvas.drawText("⋮", 8f * density, y + rowH * 0.64f, textPaint)

            // Sample name
            textPaint.color = if (kp.muted) Color.rgb(120, 128, 145) else Color.WHITE
            textPaint.textSize = 10.5f * density
            textPaint.isFakeBoldText = isFlashing || isLearning
            val shortName = if (kp.name.length > 11) kp.name.take(11) else kp.name
            canvas.drawText(shortName, 18f * density, y + rowH * 0.64f, textPaint)

            // MIDI tag (LEARN / C10:36 / N36 / --)
            val midiTag = when {
                isLearning -> "LEARN"
                kp.midiNote < 0 -> "--"
                kp.midiChannel > 0 -> "C${kp.midiChannel}:${kp.midiNote}"
                else -> "N${kp.midiNote}"
            }
            textPaint.color = if (isLearning || isFlashing) Color.rgb(255, 232, 115) else Color.rgb(148, 198, 255)
            textPaint.textSize = 8.5f * density
            textPaint.isFakeBoldText = true
            canvas.drawText(midiTag, labelW - 42f * density, y + rowH * 0.64f, textPaint)

            // Step cells
            val lane = pat.lanes[kp.pieceId]
            val offLane = pat.offsets[kp.pieceId]
            for (s in 0 until steps) {
                val x = labelW + s * stepW
                val cellL = x + 1.5f * density
                val cellT = y + 2.5f * density
                val cellR = x + stepW - 1.5f * density
                val cellB = y + rowH - 2.5f * density
                val altBeat = ((s / 4) % 2 == 1)

                bgPaint.color = if (altBeat) Color.rgb(34, 40, 56) else Color.rgb(28, 33, 46)
                rectF.set(cellL, cellT, cellR, cellB)
                canvas.drawRoundRect(rectF, 3f * density, 3f * density, bgPaint)

                val vel = if (lane != null && s < lane.size) lane[s] else 0
                if (vel > 0) {
                    val offFrac = if (offLane != null && s < offLane.size) offLane[s].coerceIn(-0.48f, 0.48f) else 0f
                    val shiftX = offFrac * stepW
                    val frac = (vel / 127f).coerceIn(0.20f, 1f)
                    val barH = (cellB - cellT) * frac
                    val alpha = when {
                        vel >= 105 -> 245
                        vel >= 65 -> 200
                        else -> 145
                    }
                    bgPaint.color = Color.argb(alpha, Color.red(kp.color), Color.green(kp.color), Color.blue(kp.color))
                    rectF.set(cellL + shiftX, cellB - barH, cellR + shiftX, cellB)
                    canvas.drawRoundRect(rectF, 3f * density, 3f * density, bgPaint)

                    if (abs(offFrac) >= 0.03f) {
                        strokePaint.color = Color.rgb(255, 220, 82)
                        strokePaint.strokeWidth = 1.4f * density
                        canvas.drawRoundRect(rectF, 3f * density, 3f * density, strokePaint)
                    }

                    if (stepW >= 22f * density) {
                        val vs = if (abs(offFrac) >= 0.03f) "${if (offFrac > 0) "+" else ""}${(offFrac * 100f).roundToInt()}%" else "$vel"
                        textPaint.color = if (abs(offFrac) >= 0.03f) Color.rgb(255, 232, 108) else Color.WHITE
                        textPaint.textSize = 7.5f * density
                        canvas.drawText(vs, rectF.left + 2f * density, cellT + 10f * density, textPaint)
                    }
                }

                if (s == currentStep) {
                    strokePaint.color = Color.rgb(255, 192, 64)
                    strokePaint.strokeWidth = 1.8f * density
                    rectF.set(cellL, cellT, cellR, cellB)
                    canvas.drawRoundRect(rectF, 3.5f * density, 3.5f * density, strokePaint)
                }
            }
        }

        // Gold insertion line when dragging sample row to reorder
        if (reorderDidMove && reorderFromRow >= 0 && reorderToRow >= 0) {
            val insY = headerH + reorderToRow * rowH
            bgPaint.color = Color.rgb(255, 194, 51)
            canvas.drawRect(2f * density, insY - 1.8f * density, width - 4f * density, insY + 1.8f * density, bgPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (scaleDetector.isInProgress || event.pointerCount > 1) {
            parent?.requestDisallowInterceptTouchEvent(true)
            dragLaneId = null
            dragStep = -1
            reorderFromRow = -1
            return true
        }
        val eng = engine ?: return false
        val pat = activePattern() ?: return false
        val x = event.x
        val y = event.y

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val row = floor((y - headerH) / rowH).toInt()
                if (row !in eng.kitPieces.indices) return false
                val kp = eng.kitPieces[row]

                // Left label column: Audition / MIDI Learn / Vertical Reorder
                if (x < labelW) {
                    reorderFromRow = row
                    reorderToRow = row
                    reorderDidMove = false
                    dragStartY = y
                    if (eng.midiLearnMode) {
                        eng.midiLearningLaneId = kp.pieceId
                    }
                    eng.triggerKitPieceId(kp.pieceId, eng.drawVelocity / 127f, false)
                    flashLaneId(kp.pieceId, kp.midiNote, eng.drawVelocity)
                    onKitPieceClicked?.invoke(kp)
                    invalidate()
                    return true
                }

                val stepW = stepWidthForSteps(pat.steps)
                var step = floor((x - labelW) / stepW).toInt()
                if (step !in 0 until pat.steps) return false

                // Hit-test visually shifted off-grid notes across neighbor cells
                val checkLane = pat.lanes[kp.pieceId]
                val checkOff = pat.offsets[kp.pieceId]
                if (checkLane != null) {
                    val cands = intArrayOf(step, step - 1, step + 1)
                    for (cs in cands) {
                        if (cs !in 0 until pat.steps || cs >= checkLane.size) continue
                        if (checkLane[cs] <= 0) continue
                        val offF = if (checkOff != null && cs < checkOff.size) checkOff[cs].coerceIn(-0.48f, 0.48f) else 0f
                        val x0 = labelW + cs * stepW + 1.5f * density + offF * stepW
                        val x1 = x0 + (stepW - 3f * density)
                        if (x in x0..x1) {
                            step = cs
                            break
                        }
                    }
                }

                val lane = pat.ensureLane(kp.pieceId)
                val offLane = pat.ensureOffsets(kp.pieceId)
                eng.pushPatternUndo()
                val cur = lane[step]
                dragWasExisting = cur > 0
                dragMoved = false
                dragAxis = 0
                dragLaneId = kp.pieceId
                dragStep = step
                dragStartX = x
                dragStartY = y
                dragStartOffset = offLane[step]

                if (cur == 0) {
                    val nv = eng.drawVelocity.coerceIn(15, 127)
                    lane[step] = nv
                    offLane[step] = 0f
                    dragStartVel = nv
                    dragStartOffset = 0f
                    eng.triggerKitPieceId(kp.pieceId, nv / 127f, false)
                    invalidate()
                    onPatternModified?.invoke()
                } else {
                    dragStartVel = cur
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (reorderFromRow >= 0) {
                    if (abs(y - dragStartY) > 8f * density) reorderDidMove = true
                    if (reorderDidMove) {
                        val target = floor((y - headerH) / rowH + 0.5f).toInt().coerceIn(0, eng.kitPieces.size)
                        if (target != reorderToRow) {
                            reorderToRow = target
                            invalidate()
                        }
                    }
                    return true
                }
                val lid = dragLaneId ?: return false
                if (dragStep < 0) return false
                val dx = x - dragStartX
                val dy = dragStartY - y
                if (dragAxis == 0) {
                    if (abs(dx) < 7f * density && abs(dy) < 7f * density) return true
                    dragAxis = if (abs(dx) > abs(dy)) 2 else 1
                    dragMoved = true
                }
                if (dragAxis == 2) {
                    val stepW = stepWidthForSteps(pat.steps)
                    var newOff = (dragStartOffset + dx / max(18f * density, stepW)).coerceIn(-0.48f, 0.48f)
                    if (abs(newOff) < 0.025f) newOff = 0f
                    val offLane = pat.ensureOffsets(lid)
                    offLane[dragStep] = newOff
                    invalidate()
                } else {
                    val nv = (dragStartVel + (dy / density * 1.4f).toInt()).coerceIn(15, 127)
                    val lane = pat.ensureLane(lid)
                    lane[dragStep] = nv
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (reorderFromRow >= 0 && reorderDidMove) {
                    val count = eng.kitPieces.size
                    val fromIdx = reorderFromRow
                    val insertIdx = reorderToRow
                    if (fromIdx in 0 until count && insertIdx in 0..count) {
                        val destIdx = if (insertIdx > fromIdx) insertIdx - 1 else insertIdx
                        if (destIdx != fromIdx && destIdx in 0 until count) {
                            val moved = eng.kitPieces.removeAt(fromIdx)
                            eng.kitPieces.add(destIdx, moved)
                            onPatternModified?.invoke()
                        }
                    }
                    reloadGridLayout()
                }
                reorderFromRow = -1
                reorderToRow = -1
                reorderDidMove = false

                val lid = dragLaneId
                if (lid != null && dragStep >= 0) {
                    if (dragWasExisting && !dragMoved) {
                        val lane = pat.ensureLane(lid)
                        val offLane = pat.ensureOffsets(lid)
                        lane[dragStep] = 0
                        offLane[dragStep] = 0f
                        invalidate()
                        onPatternModified?.invoke()
                    } else if (dragMoved) {
                        onPatternModified?.invoke()
                    }
                }
                dragLaneId = null
                dragStep = -1
                dragWasExisting = false
                dragMoved = false
                dragAxis = 0
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}

class KocretTimelineView(context: Context) : View(context) {

    var engine: KocretAudioEngine? = null
    var snapMode: SnapMode = SnapMode.BAR
    var zoomPxPerSec: Float = 24f
    var selectedTrackIndex: Int = 0
    var selectedClipId: String? = null
    var onSeek: ((Double) -> Unit)? = null
    var onTrackSelected: ((Int) -> Unit)? = null
    var onClipModified: ((String) -> Unit)? = null
    var onTrackMixChanged: (() -> Unit)? = null
    var onOpenTrackFx: ((Int) -> Unit)? = null
    var onAddMarkerRequested: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val timeRulerH = 24f * density
    private val markerLaneH = 22f * density
    private val rulerH = timeRulerH + markerLaneH
    private val trackH = 74f * density
    private val headerW = 162f * density
    private val handleHitPx = 18f * density

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rectF = RectF()

    // Interactive waveform clip editing state
    // 0 = none, 1 = move clip, 2 = trim left edge, 3 = trim right edge, 4 = scrub ruler
    private var dragMode = 0
    private var dragTrackIdx = -1
    private var dragClip: KocretClip? = null
    private var dragStartX = 0f
    private var dragOrigStartOffset = 0.0
    private var dragOrigTrimStart = 0.0
    private var dragOrigClipDur = 0.0
    private var dragDidMove = false

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomPxPerSec = (zoomPxPerSec * detector.scaleFactor).coerceIn(6f, 120f)
            requestLayout()
            invalidate()
            return true
        }
    })

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val song = engine?.currentSong
        val dur = song?.durationSec ?: 180.0
        val tracks = max(2, song?.tracks?.size ?: 0)
        val minW = MeasureSpec.getSize(widthMeasureSpec)
        val desiredW = max(minW, (headerW + dur * zoomPxPerSec * density * 0.5f + 80f * density).toInt())
        val desiredH = max(MeasureSpec.getSize(heightMeasureSpec), (rulerH + tracks * trackH + 24f * density).toInt())
        setMeasuredDimension(desiredW, desiredH)
    }

    private fun pxPerSec(): Float = zoomPxPerSec * density * 0.5f
    private fun xForSec(sec: Double): Float = headerW + (sec * pxPerSec()).toFloat()
    private fun secForX(x: Float): Double = max(0.0, ((x - headerW) / pxPerSec()).toDouble())

    private fun snapSec(rawSec: Double): Double {
        val song = engine?.currentSong ?: return max(0.0, rawSec)
        val beatSec = 60.0 / max(40.0, song.bpm)
        val barSec = beatSec * max(1, song.meter)
        return when (snapMode) {
            SnapMode.BAR -> max(0.0, song.beat1Sec + ((rawSec - song.beat1Sec) / barSec).roundToInt() * barSec)
            SnapMode.BEAT -> max(0.0, song.beat1Sec + ((rawSec - song.beat1Sec) / beatSec).roundToInt() * beatSec)
            SnapMode.FREE -> max(0.0, rawSec)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(16, 19, 27))
        val eng = engine ?: return
        val song = eng.currentSong
        val beatSec = 60.0 / max(40.0, song.bpm)
        val barSec = beatSec * max(1, song.meter)

        // Row A: Time & Bar Ruler (top 24dp)
        paint.color = Color.rgb(22, 27, 39)
        canvas.drawRect(0f, 0f, width.toFloat(), timeRulerH, paint)
        // Row B: Dedicated Marker / Section / Cue Lane (next 22dp)
        paint.color = Color.rgb(18, 22, 33)
        canvas.drawRect(0f, timeRulerH, width.toFloat(), rulerH, paint)
        paint.color = Color.rgb(44, 52, 74)
        paint.strokeWidth = 1f * density
        canvas.drawLine(0f, timeRulerH, width.toFloat(), timeRulerH, paint)
        canvas.drawLine(0f, rulerH, width.toFloat(), rulerH, paint)

        // Left corner labels for Time Ruler & Marker Lane
        paint.color = Color.rgb(26, 31, 44)
        canvas.drawRect(0f, 0f, headerW - 2f * density, rulerH, paint)
        paint.color = Color.rgb(44, 52, 74)
        canvas.drawLine(0f, timeRulerH, headerW - 2f * density, timeRulerH, paint)
        canvas.drawLine(headerW - 2f * density, 0f, headerW - 2f * density, height.toFloat(), paint)

        textPaint.color = Color.rgb(148, 163, 184)
        textPaint.textSize = 8.5f * density
        textPaint.isFakeBoldText = true
        canvas.drawText("BAR / TIME", 8f * density, timeRulerH * 0.66f, textPaint)
        textPaint.color = Color.rgb(96, 165, 250)
        canvas.drawText("+ MARKERS", 8f * density, timeRulerH + markerLaneH * 0.66f, textPaint)

        // Bar grid lines, Beat sub-ticks & Time Ruler stamps (00:00, 00:05, ...)
        val pps = pxPerSec()
        val minLabelGapPx = 42f * density
        var lastBarLblX = -999f
        var barIdx = 0
        var t = song.beat1Sec
        val meter = max(1, song.meter)
        while (t < song.durationSec) {
            val x = xForSec(t)
            if (x > width) break
            if (x >= headerW) {
                // Full bar line down through tracks
                paint.color = Color.rgb(38, 46, 64)
                paint.strokeWidth = 1f * density
                canvas.drawLine(x, timeRulerH, x, height.toFloat(), paint)
                // Top ruler tick
                paint.color = Color.rgb(100, 116, 148)
                canvas.drawLine(x, 0f, x, timeRulerH, paint)

                // Draw Bar number + mm:ss timestamp cleanly without overlap
                if (x - lastBarLblX >= minLabelGapPx) {
                    textPaint.color = Color.rgb(226, 232, 240)
                    textPaint.textSize = 8.5f * density
                    textPaint.isFakeBoldText = true
                    canvas.drawText("B${barIdx + 1}", x + 3f * density, 10.5f * density, textPaint)

                    val secInt = max(0, t.toInt())
                    val mm = secInt / 60
                    val ss = secInt % 60
                    textPaint.color = Color.rgb(130, 148, 178)
                    textPaint.textSize = 7.5f * density
                    textPaint.isFakeBoldText = false
                    canvas.drawText(String.format("%d:%02d", mm, ss), x + 3f * density, 20.5f * density, textPaint)
                    lastBarLblX = x
                }
            }

            // Beat sub-ticks inside bar when zoomed in enough
            if (beatSec * pps >= 10f * density) {
                for (b in 1 until meter) {
                    val bx = xForSec(t + b * beatSec)
                    if (bx >= headerW && bx <= width) {
                        paint.color = Color.rgb(66, 78, 104)
                        paint.strokeWidth = 1f * density
                        canvas.drawLine(bx, timeRulerH - 6f * density, bx, timeRulerH, paint)
                        paint.color = Color.argb(55, 56, 68, 94)
                        canvas.drawLine(bx, rulerH, bx, height.toFloat(), paint)
                    }
                }
            }

            t += barSec
            barIdx++
        }

        // Loop range bracket highlight across Time Ruler + Marker Lane
        if (eng.loopEnabled && eng.loopEndSec > eng.loopStartSec) {
            val lx0 = max(headerW, xForSec(eng.loopStartSec))
            val lx1 = xForSec(eng.loopEndSec)
            paint.color = Color.argb(55, 245, 158, 11)
            canvas.drawRect(lx0, 0f, lx1, rulerH, paint)
            paint.color = Color.rgb(245, 158, 11)
            canvas.drawRect(lx0, 0f, lx1, 3f * density, paint)
        }

        // Dedicated Marker Lane: Section Markers & Voice Cues + Vertical Guide Lines
        for (sec in song.sections) {
            val sx = xForSec(sec.startSec)
            if (sx < headerW - 80f * density || sx > width) continue
            // Vertical subtle marker guide line through all tracks
            if (sx >= headerW) {
                paint.color = Color.argb(75, Color.red(sec.color), Color.green(sec.color), Color.blue(sec.color))
                paint.strokeWidth = 1.2f * density
                canvas.drawLine(sx, timeRulerH, sx, height.toFloat(), paint)
            }
            // Marker flag pill inside Marker Lane
            val lbl = if (sec.isCueOnly) "CUE:${sec.name.take(8)}" else sec.name.take(11)
            textPaint.textSize = 8.5f * density
            textPaint.isFakeBoldText = true
            val pillW = max(46f * density, textPaint.measureText(lbl) + 12f * density)
            val pillL = max(headerW, sx)
            paint.color = sec.color
            rectF.set(pillL, timeRulerH + 2.5f * density, pillL + pillW, rulerH - 2.5f * density)
            canvas.drawRoundRect(rectF, 4f * density, 4f * density, paint)
            textPaint.color = Color.BLACK
            canvas.drawText(lbl, pillL + 5f * density, rulerH - 6.5f * density, textPaint)
        }

        // Audio tracks
        if (song.tracks.isEmpty()) {
            textPaint.color = Color.rgb(130, 145, 170)
            textPaint.textSize = 12f * density
            textPaint.isFakeBoldText = false
            canvas.drawText("Ketuk '+ Audio/Stem' atau '● Rec' untuk menambahkan track audio.", headerW + 16f * density, rulerH + 36f * density, textPaint)
        } else {
            for (i in song.tracks.indices) {
                val tr = song.tracks[i]
                val y = rulerH + i * trackH
                val selected = (i == selectedTrackIndex)

                // Track lane separator
                paint.color = Color.rgb(26, 31, 44)
                paint.strokeWidth = 1f * density
                canvas.drawLine(0f, y + trackH - 1f, width.toFloat(), y + trackH - 1f, paint)

                // DAW Track Header (Name + Vol/Pan + M / S / FX / W buttons + Interactive Volume Fader)
                paint.color = if (selected) Color.rgb(36, 45, 66) else Color.rgb(22, 26, 36)
                canvas.drawRect(0f, y, headerW - 2f * density, y + trackH - 2f, paint)
                paint.color = tr.color
                canvas.drawRect(0f, y, 4f * density, y + trackH - 2f, paint)

                // Row 1: Track name + live Vol% / Pan badge
                textPaint.color = Color.WHITE
                textPaint.textSize = 10f * density
                textPaint.isFakeBoldText = true
                canvas.drawText(tr.name.take(13), 8f * density, y + 15f * density, textPaint)

                val volTxt = "${(tr.volume * 100).toInt()}%"
                val panTxt = when {
                    tr.pan < -0.04f -> " L${(-tr.pan * 100).toInt()}"
                    tr.pan > 0.04f -> " R${(tr.pan * 100).toInt()}"
                    else -> ""
                }
                val rightLbl = volTxt + panTxt
                textPaint.color = if (tr.muted) Color.rgb(248, 113, 113) else Color.rgb(148, 163, 184)
                textPaint.textSize = 8.5f * density
                textPaint.isFakeBoldText = false
                val rw = textPaint.measureText(rightLbl)
                canvas.drawText(rightLbl, headerW - 8f * density - rw, y + 15f * density, textPaint)

                // Row 2: 4 DAW pill buttons (M, S, FX, W) — color-only ON/OFF (no checkmarks)
                val btnTop = y + 21f * density
                val btnBot = y + 43f * density
                val btnStartX = 8f * density
                val btnGap = 4f * density
                val btnW = (headerW - 16f * density - btnGap * 3f) / 4f
                val fxActive = tr.fx.hasActiveFx() || abs(tr.pan) > 0.04f || abs(tr.pitchSemitones) > 0.05f

                val btnSpecs = arrayOf(
                    Triple("M", tr.muted, Color.rgb(185, 28, 28)),
                    Triple("S", tr.solo, Color.rgb(202, 138, 4)),
                    Triple("FX", fxActive, Color.rgb(124, 58, 237)),
                    Triple("W", tr.warpEnabled, Color.rgb(21, 128, 61))
                )
                textPaint.textSize = 9f * density
                textPaint.isFakeBoldText = true
                for (bIdx in 0 until 4) {
                    val (bLbl, bOn, bOnColor) = btnSpecs[bIdx]
                    val bl = btnStartX + bIdx * (btnW + btnGap)
                    val br = bl + btnW
                    paint.color = if (bOn) bOnColor else Color.rgb(34, 40, 56)
                    rectF.set(bl, btnTop, br, btnBot)
                    canvas.drawRoundRect(rectF, 4f * density, 4f * density, paint)
                    strokePaint.color = if (bOn) Color.argb(210, 255, 255, 255) else Color.rgb(66, 78, 108)
                    strokePaint.strokeWidth = 1f * density
                    canvas.drawRoundRect(rectF, 4f * density, 4f * density, strokePaint)
                    textPaint.color = Color.WHITE
                    val tw = textPaint.measureText(bLbl)
                    canvas.drawText(bLbl, bl + (btnW - tw) * 0.5f, btnBot - 7f * density, textPaint)
                }

                // Row 3: Interactive Horizontal Volume Fader (0% .. 120%)
                val faderL = 8f * density
                val faderR = headerW - 10f * density
                val faderCy = y + 58f * density
                val railH = 5f * density
                val faderFrac = (tr.volume / 1.2f).coerceIn(0f, 1f)
                val fillX = faderL + (faderR - faderL) * faderFrac

                // Fader rail background
                paint.color = Color.rgb(14, 18, 26)
                rectF.set(faderL, faderCy - railH * 0.5f, faderR, faderCy + railH * 0.5f)
                canvas.drawRoundRect(rectF, 3f * density, 3f * density, paint)

                // Unity 100% tick mark
                val unityX = faderL + (faderR - faderL) * (1.0f / 1.2f)
                paint.color = Color.rgb(90, 104, 132)
                paint.strokeWidth = 1f * density
                canvas.drawLine(unityX, faderCy - 5f * density, unityX, faderCy + 5f * density, paint)

                // Fader active fill
                paint.color = if (tr.muted) Color.rgb(100, 110, 128) else tr.color
                rectF.set(faderL, faderCy - railH * 0.5f, fillX, faderCy + railH * 0.5f)
                canvas.drawRoundRect(rectF, 3f * density, 3f * density, paint)

                // Fader thumb knob
                paint.color = Color.WHITE
                canvas.drawCircle(fillX, faderCy, 5.5f * density, paint)
                strokePaint.color = Color.rgb(20, 24, 34)
                strokePaint.strokeWidth = 1.2f * density
                canvas.drawCircle(fillX, faderCy, 5.5f * density, strokePaint)

                // Clips & accurately sliced waveform peaks
                for (cl in tr.clips) {
                    val x0 = xForSec(cl.startOffsetSec)
                    val x1 = max(x0 + 18f * density, xForSec(cl.startOffsetSec + cl.clipDurationSec))
                    val isClipSel = (cl.clipId == selectedClipId)
                    paint.color = Color.argb(if (isClipSel) 95 else 58, Color.red(tr.color), Color.green(tr.color), Color.blue(tr.color))
                    rectF.set(x0, y + 4f * density, x1, y + trackH - 6f * density)
                    canvas.drawRoundRect(rectF, 5f * density, 5f * density, paint)

                    // Waveform peaks sliced strictly to [trimStartSec .. trimStartSec + clipDurationSec]
                    val peaks = tr.peaks
                    val srcDur = max(0.01, tr.durationSec)
                    if (peaks.isNotEmpty() && rectF.width() > 6f) {
                        paint.color = tr.color
                        paint.strokeWidth = 1.2f * density
                        val midY = (rectF.top + rectF.bottom) * 0.5f
                        val halfH = (rectF.bottom - rectF.top) * 0.42f
                        val w = rectF.width()
                        val startFrac = (cl.trimStartSec / srcDur).coerceIn(0.0, 1.0)
                        val endFrac = ((cl.trimStartSec + cl.clipDurationSec) / srcDur).coerceIn(startFrac, 1.0)
                        val pStart = (startFrac * (peaks.size - 1)).toInt().coerceIn(0, peaks.size - 1)
                        val pEnd = (endFrac * (peaks.size - 1)).toInt().coerceIn(pStart, peaks.size - 1)
                        val span = max(1, pEnd - pStart)
                        val samplesToDraw = min(span + 1, max(12, (w / (1.8f * density)).toInt()))
                        for (k in 0 until samplesToDraw) {
                            val frac = if (samplesToDraw <= 1) 0f else k.toFloat() / (samplesToDraw - 1)
                            val pi = (pStart + (frac * span).toInt()).coerceIn(0, peaks.size - 1)
                            val px = rectF.left + 2f * density + frac * max(1f, w - 4f * density)
                            val h = peaks[pi] * halfH
                            canvas.drawLine(px, midY - h, px, midY + h, paint)
                        }
                    }

                    // Clip border & Left/Right trim handles when selected
                    strokePaint.color = if (isClipSel) Color.rgb(255, 210, 64) else Color.argb(140, Color.red(tr.color), Color.green(tr.color), Color.blue(tr.color))
                    strokePaint.strokeWidth = if (isClipSel) 2f * density else 1f * density
                    canvas.drawRoundRect(rectF, 5f * density, 5f * density, strokePaint)

                    if (isClipSel) {
                        // Left & Right visible trim grip bars
                        paint.color = Color.rgb(255, 210, 64)
                        canvas.drawRect(rectF.left, rectF.top + 3f * density, rectF.left + 5f * density, rectF.bottom - 3f * density, paint)
                        canvas.drawRect(rectF.right - 5f * density, rectF.top + 3f * density, rectF.right, rectF.bottom - 3f * density, paint)
                    }

                    // Clip name badge
                    textPaint.color = if (isClipSel) Color.rgb(255, 240, 170) else Color.WHITE
                    textPaint.textSize = 8.5f * density
                    textPaint.isFakeBoldText = true
                    canvas.drawText(cl.name.take(14), rectF.left + 7f * density, rectF.top + 11f * density, textPaint)
                }
            }
        }

        // Playhead handle triangle + vertical line
        val phX = max(headerW, xForSec(eng.playheadSec))
        paint.color = Color.rgb(255, 180, 32)
        paint.strokeWidth = 2f * density
        canvas.drawLine(phX, 0f, phX, height.toFloat(), paint)
        val triPath = Path().apply {
            moveTo(phX - 6f * density, 0f)
            lineTo(phX + 6f * density, 0f)
            lineTo(phX, 10f * density)
            close()
        }
        canvas.drawPath(triPath, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (scaleDetector.isInProgress || event.pointerCount > 1) {
            parent?.requestDisallowInterceptTouchEvent(true)
            dragMode = 0
            dragClip = null
            return true
        }
        val eng = engine ?: return false
        val x = event.x
        val y = event.y

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragMode = 0
                dragClip = null
                dragTrackIdx = -1
                dragDidMove = false
                dragStartX = x

                // 0. Tap on "+ MARKERS" corner header -> add marker at playhead
                if (x < headerW && y >= timeRulerH && y < rulerH) {
                    onAddMarkerRequested?.invoke()
                    return true
                }

                // 1. Track header tap -> M / S / FX / W buttons, Volume Fader drag, or select track
                if (x < headerW) {
                    if (y < rulerH) return true
                    val idx = floor((y - rulerH) / trackH).toInt()
                    if (idx in eng.currentSong.tracks.indices) {
                        selectedTrackIndex = idx
                        val tr = eng.currentSong.tracks[idx]
                        selectedClipId = tr.clips.firstOrNull()?.clipId
                        onTrackSelected?.invoke(idx)

                        val trackTop = rulerH + idx * trackH
                        val relY = y - trackTop
                        val btnStartX = 8f * density
                        val btnGap = 4f * density
                        val btnW = (headerW - 16f * density - btnGap * 3f) / 4f

                        when {
                            relY in (19f * density)..(46f * density) -> {
                                // Hit-test M / S / FX / W pills
                                for (bIdx in 0 until 4) {
                                    val bl = btnStartX + bIdx * (btnW + btnGap)
                                    val br = bl + btnW
                                    if (x in bl..br) {
                                        when (bIdx) {
                                            0 -> {
                                                tr.muted = !tr.muted
                                                onTrackMixChanged?.invoke()
                                            }
                                            1 -> {
                                                tr.solo = !tr.solo
                                                onTrackMixChanged?.invoke()
                                            }
                                            2 -> {
                                                onOpenTrackFx?.invoke(idx)
                                            }
                                            3 -> {
                                                tr.warpEnabled = !tr.warpEnabled
                                                onTrackMixChanged?.invoke()
                                            }
                                        }
                                        invalidate()
                                        return true
                                    }
                                }
                            }
                            relY >= 46f * density -> {
                                // Interactive horizontal Volume Fader drag
                                parent?.requestDisallowInterceptTouchEvent(true)
                                dragMode = 5
                                dragTrackIdx = idx
                                val faderL = 8f * density
                                val faderR = headerW - 10f * density
                                val frac = ((x - faderL) / max(1f, faderR - faderL)).coerceIn(0f, 1f)
                                tr.volume = frac * 1.2f
                                invalidate()
                                return true
                            }
                        }
                        invalidate()
                    }
                    return true
                }

                // 2. Marker Lane tap -> jump to tapped marker; Time Ruler tap -> scrub playhead
                if (y < rulerH) {
                    if (y >= timeRulerH) {
                        // Check if user tapped a marker flag in Marker Lane
                        for (sec in eng.currentSong.sections) {
                            val sx = max(headerW, xForSec(sec.startSec))
                            if (x >= sx - 4f * density && x <= sx + 74f * density) {
                                onSeek?.invoke(sec.startSec)
                                invalidate()
                                return true
                            }
                        }
                    }
                    parent?.requestDisallowInterceptTouchEvent(true)
                    dragMode = 4
                    onSeek?.invoke(snapSec(secForX(x)))
                    invalidate()
                    return true
                }

                // 3. Track lane tap -> check clip hit (Left trim / Right trim / Move)
                val tIdx = floor((y - rulerH) / trackH).toInt()
                if (tIdx in eng.currentSong.tracks.indices) {
                    selectedTrackIndex = tIdx
                    onTrackSelected?.invoke(tIdx)
                    val tr = eng.currentSong.tracks[tIdx]
                    var hitClip: KocretClip? = null
                    var hitMode = 0
                    for (cl in tr.clips) {
                        val x0 = xForSec(cl.startOffsetSec)
                        val x1 = max(x0 + 18f * density, xForSec(cl.startOffsetSec + cl.clipDurationSec))
                        if (x >= x0 - 6f * density && x <= x1 + 6f * density) {
                            hitClip = cl
                            hitMode = when {
                                abs(x - x0) <= handleHitPx && (x1 - x0) >= handleHitPx * 2.2f -> 2 // trim left
                                abs(x - x1) <= handleHitPx && (x1 - x0) >= handleHitPx * 2.2f -> 3 // trim right
                                else -> 1 // move clip
                            }
                            break
                        }
                    }
                    if (hitClip != null) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        selectedClipId = hitClip.clipId
                        dragClip = hitClip
                        dragTrackIdx = tIdx
                        dragMode = hitMode
                        dragOrigStartOffset = hitClip.startOffsetSec
                        dragOrigTrimStart = hitClip.trimStartSec
                        dragOrigClipDur = hitClip.clipDurationSec
                        invalidate()
                        return true
                    }
                }

                // 4. Empty lane tap -> seek playhead
                onSeek?.invoke(snapSec(secForX(x)))
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragMode == 5) {
                    val tr = eng.currentSong.tracks.getOrNull(dragTrackIdx) ?: return true
                    val faderL = 8f * density
                    val faderR = headerW - 10f * density
                    val frac = ((x - faderL) / max(1f, faderR - faderL)).coerceIn(0f, 1f)
                    tr.volume = frac * 1.2f
                    invalidate()
                    return true
                }
                if (dragMode == 4) {
                    onSeek?.invoke(snapSec(secForX(x)))
                    invalidate()
                    return true
                }
                val cl = dragClip ?: return false
                val tr = eng.currentSong.tracks.getOrNull(dragTrackIdx) ?: return false
                val dxPx = x - dragStartX
                if (abs(dxPx) > 4f * density) dragDidMove = true
                if (!dragDidMove) return true

                val dtSec = (dxPx / pxPerSec()).toDouble()
                val minDur = 0.25
                when (dragMode) {
                    1 -> {
                        // Move clip left/right with snap
                        cl.startOffsetSec = snapSec(max(0.0, dragOrigStartOffset + dtSec))
                    }
                    2 -> {
                        // Trim left edge (shifts startOffset + trimStart, reduces duration)
                        val maxDelta = dragOrigClipDur - minDur
                        val minDelta = -dragOrigTrimStart
                        val clampedDt = dtSec.coerceIn(minDelta, maxDelta)
                        val targetStart = snapSec(max(0.0, dragOrigStartOffset + clampedDt))
                        val actualDt = (targetStart - dragOrigStartOffset).coerceIn(minDelta, maxDelta)
                        cl.startOffsetSec = max(0.0, dragOrigStartOffset + actualDt)
                        cl.trimStartSec = max(0.0, dragOrigTrimStart + actualDt)
                        cl.clipDurationSec = max(minDur, dragOrigClipDur - actualDt)
                    }
                    3 -> {
                        // Trim right edge (changes duration)
                        val maxDur = max(minDur, tr.durationSec - cl.trimStartSec)
                        val targetEnd = snapSec(max(cl.startOffsetSec + minDur, dragOrigStartOffset + dragOrigClipDur + dtSec))
                        cl.clipDurationSec = (targetEnd - cl.startOffsetSec).coerceIn(minDur, maxDur)
                    }
                }
                val endSec = cl.startOffsetSec + cl.clipDurationSec
                if (endSec + 10.0 > eng.currentSong.durationSec) {
                    eng.currentSong.durationSec = endSec + 10.0
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (dragMode == 5) {
                    onTrackMixChanged?.invoke()
                }
                val cl = dragClip
                if (cl != null && dragDidMove) {
                    val msg = when (dragMode) {
                        1 -> "Clip '${cl.name}' digeser ke ${String.format("%.1f", cl.startOffsetSec)}s."
                        2 -> "Trim kiri '${cl.name}': mulai ${String.format("%.1f", cl.startOffsetSec)}s (durasi ${String.format("%.1f", cl.clipDurationSec)}s)."
                        3 -> "Trim kanan '${cl.name}': durasi ${String.format("%.1f", cl.clipDurationSec)}s."
                        else -> ""
                    }
                    if (msg.isNotEmpty()) onClipModified?.invoke(msg)
                }
                dragMode = 0
                dragClip = null
                dragTrackIdx = -1
                dragDidMove = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}

class KocretVuMeterView(context: Context) : View(context) {
    private var leftLevel = 0f
    private var rightLevel = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rectF = RectF()

    fun updateLevels(left: Float, right: Float) {
        leftLevel = max(left, leftLevel * 0.82f).coerceIn(0f, 1f)
        rightLevel = max(right, rightLevel * 0.82f).coerceIn(0f, 1f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val barH = (h - 6f) * 0.5f
        drawBar(canvas, 0f, 2f, w, 2f + barH, leftLevel)
        drawBar(canvas, 0f, 4f + barH, w, 4f + barH * 2f, rightLevel)
    }

    private fun drawBar(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, lvl: Float) {
        paint.color = Color.rgb(28, 32, 44)
        rectF.set(l, t, r, b)
        canvas.drawRoundRect(rectF, 3f, 3f, paint)
        val fillW = (r - l) * lvl
        if (fillW > 1f) {
            paint.color = when {
                lvl > 0.88f -> Color.rgb(239, 68, 68)
                lvl > 0.65f -> Color.rgb(245, 158, 11)
                else -> Color.rgb(34, 197, 94)
            }
            rectF.set(l, t, l + fillW, b)
            canvas.drawRoundRect(rectF, 3f, 3f, paint)
        }
    }
}
