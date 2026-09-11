package com.rimboard.keyboard.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.SparseArray
import android.view.MotionEvent
import com.rimboard.keyboard.Haptics
import android.view.View
import android.view.ViewConfiguration
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.customview.widget.ExploreByTouchHelper
import com.rimboard.keyboard.R
import com.rimboard.keyboard.model.Codes
import com.rimboard.keyboard.model.Key
import com.rimboard.keyboard.model.KeyType
import com.rimboard.keyboard.model.GlideTrail
import com.rimboard.keyboard.model.KeyProximity
import com.rimboard.keyboard.model.PointerGesture
import com.rimboard.keyboard.model.TapArbiter
import com.rimboard.keyboard.model.KeyboardLayout
import com.rimboard.keyboard.model.LayoutKind
import com.rimboard.keyboard.theme.KeyboardTheme
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

@SuppressLint("ViewConstructor")
class KeyboardView(context: Context) : View(context) {

    interface Listener {
        /**
         * [tapDx] and [tapDy] are how far the touch sat from the centre of the
         * key it fired, in key widths and rows, or NaN where the character did
         * not come from a tap on a key (a popup pick, a glide, a repeat). See
         * [com.rimboard.keyboard.model.TouchTrail] for what is done with them.
         */
        fun onKeyPressed(key: Key, tapDx: Float, tapDy: Float)
        fun onKeyRepeated(key: Key)
        fun onPopupKeySelected(key: Key)
        fun onCursorMove(steps: Int)
        /** [x], [y] are in this view's coordinates: where the finger landed,
         *  for anything drawn behind the keys that reacts to it. */
        fun onKeyDownFeedback(key: Key, x: Float, y: Float)
        fun onLanguageSwipe(direction: Int)
        fun onHideKeyboard()
        fun onSpaceLongPress()
        /**
         * A finished swipe.
         *
         * [points] is the path the finger drew, interleaved x,y, already in the
         * key-width/row grid [com.rimboard.keyboard.model.KeyProximity] places
         * letters on -- the view owns that conversion because only it knows how
         * many pixels a key is wide. It is empty when the view has not been
         * given a grid to convert against.
         *
         * [keys] is the letters the finger crossed, and is *not* a second
         * decoding of the swipe: it is what to type when the path decoded to
         * nothing at all, which for a two-key flick means the key it started
         * on.
         */
        fun onGlideComplete(points: FloatArray, keys: String)
        fun onOneHandedChanged(mode: Int)
        fun onBackspaceWord()
        fun onBackspaceWordRestore()
    }

    enum class ShiftState { NONE, AUTO, MANUAL, CAPSLOCK }

    var listener: Listener? = null

    var layout: KeyboardLayout? = null
        set(value) {
            field = value
            shiftedLabelCache.clear()
            // Release animations are only retired while their key is being
            // drawn, so any still in flight for a key the new plane does not
            // contain would sit in the map for the life of the process.
            releaseAnim.clear()
            lastPressed.clear()
            if (width > 0) computeBounds(width)
            requestLayout()
            invalidate()
            refreshA11y()
        }

    private var layoutFadeAt = 0L
    private var layoutSignature: String? = null

    /**
     * Sets the layout, cross-fading the labels only when [signature] shows the
     * keys actually changed.
     *
     * The caller builds a fresh KeyboardLayout every time, so comparing the
     * object identifies nothing: it made the fade fire on every field focus,
     * flickering the labels for a layout that was identical. A plane or
     * language switch changes the signature; refocusing a field does not.
     */
    fun setLayout(lay: KeyboardLayout, signature: String, grid: KeyProximity?) {
        keyGrid = grid
        if (layoutSignature != null && signature != layoutSignature) {
            layoutFadeAt = SystemClock.uptimeMillis()
        }
        layoutSignature = signature
        layout = lay
    }

    /** Uppercased key labels, cached so the draw loop never allocates strings. */
    private val shiftedLabelCache = HashMap<Key, String>()

    var theme: KeyboardTheme? = null
        set(value) {
            field = value
            invalidate()
        }

    var shiftState: ShiftState = ShiftState.NONE
        set(value) {
            field = value
            invalidate()
            // Character keys announce the glyph they would produce, so the
            // spoken names change with shift and the tree must be rebuilt.
            refreshA11y()
        }

    var showDigitHints: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var previewEnabled: Boolean = true

    /**
     * Whether a screen reader may name the character keys.
     *
     * False in a password field with no private audio output; see
     * [com.rimboard.keyboard.model.KeyPreview.maySpeak], which the service asks
     * in the same breath as it decides about the preview bubble.
     */
    var speakCharacters: Boolean = true
    var glideEnabled: Boolean = true

    /**
     * Where the engine believes this layout's letters sit, used to express a
     * swiped path in the engine's own units.
     *
     * Injected rather than derived, for the same reason [tapArbiter] is: the
     * view draws keys and does not know which language it is drawing them for.
     * It arrives through [setLayout] rather than as a setter of its own, so it
     * cannot be left describing the language before last -- a grid out of step
     * with the keys on screen would place a swipe on the wrong letters and be
     * confidently wrong rather than visibly broken.
     */
    private var keyGrid: KeyProximity? = null

    /** Swipe left from backspace to delete whole words. */
    var glideDeleteEnabled: Boolean = true
    var hapticFeedback: Boolean = true
    var repeatInitialMs: Long = 300L
    var repeatIntervalMs: Long = 50L

    var spaceLabel: String = ""
        set(value) {
            field = value
            invalidate()
        }

    /** Language name flashed on the spacebar after a switch, then fading out. */
    private var spaceFlash = ""
    private var spaceFlashAt = 0L

    private companion object {
        /**
         * How far a press must travel before it becomes a swipe, in dp.
         *
         * Less than a key is wide, so a thumb that rolls while pressing can arm
         * one without leaving the key it started on. [finishGlide] has the
         * matching fallback for when that produces no word.
         */
        private const val GLIDE_TRAVEL_DP = 14f

        /**
         * How far past a key's edge a press may stray before it is abandoned.
         *
         * More room vertically because the rows sit closer together than the
         * columns are wide. Measured from the key rather than from the finger,
         * unlike [GLIDE_TRAVEL_DP] -- the two read as a pair and are not one.
         */
        private const val SLIDE_OFF_X_DP = 12f
        private const val SLIDE_OFF_Y_DP = 18f

        /** Full-strength hold before the flashed name starts to fade. */
        const val FLASH_HOLD_MS = 650L
        const val FLASH_FADE_MS = 350f
    }

    /** Shows [text] on the spacebar briefly — Gboard-style switch feedback. */
    fun flashSpaceLabel(text: String) {
        spaceFlash = text
        spaceFlashAt = SystemClock.uptimeMillis()
        invalidate()
    }

    var enterLabel: String = "\u21B5"
        set(value) {
            field = value
            invalidate()
        }

    var incognito: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var keyHeightFactor: Float = 1f
        set(value) {
            field = value
            requestLayout()
        }

    /** 0 = off, 1 = anchored left, 2 = anchored right. Forced off in landscape. */
    var oneHanded: Int = 0
        set(value) {
            field = value
            if (width > 0) computeBounds(width)
            invalidate()
        }

    // ---------- geometry ----------

    private class KeyBounds(val key: Key) {
        var x = 0f
        var y = 0f
        var w = 0f
        var h = 0f
        fun contains(px: Float, py: Float) = px >= x && px < x + w && py >= y && py < y + h
        fun centerX() = x + w / 2f
    }

    private val bounds = ArrayList<KeyBounds>()

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private fun wordTick() {
        if (hapticFeedback) Haptics.tap(this)
    }

    private val gapX = dp(4f)
    private val gapY = dp(5f)
    private val baseSidePad = dp(3f)
    private val topPad = dp(6f)
    private val bottomPad = dp(5f)
    /**
     * Key corner radius, measured off Gboard rather than chosen.
     *
     * Gboard on the same phone (1080x2340, x2.75): keys 95x111px with a 12px
     * gap and a corner radius of about 13px — **4.7dp**. RimBoard drew 11dp,
     * more than twice as round, which is the whole of what made the two look
     * different at a glance; the gaps already matched to within half a dp.
     *
     * This is a dimension, not artwork. Nothing of Gboard's is copied here —
     * the number was read off a screenshot with a pixel walk down a key's left
     * edge, and every shape this view draws is still its own.
     *
     * The design canvas says 11dp, so the canvas and the app now disagree about
     * this one value; see `design-canvas` in the notes.
     */
    private val keyRadius = dp(4.7f)

    /**
     * Popups keep the rounder corner. They are a surface floating over the
     * keyboard rather than a key, and Gboard rounds its popup block much more
     * than its keys too.
     */
    private val popupRadius = dp(11f)

    /**
     * The widest a popup row gets before it wraps.
     *
     * Five, measured against Gboard on the same phone rather than chosen: six
     * alternates there come out three across and two deep. A row wider than
     * this stops being a block the eye takes in at once and becomes a list to
     * read, which is the opposite of what a long-press is for.
     */
    private val ROW_MAX = 5

    /**
     * How far above its own top edge this view may draw a popup, in pixels.
     *
     * A long-press on the second row needs two rows of grid above it and the
     * keyboard is not that tall, so the popup used to be clamped to the top
     * edge or dropped below the key. Gboard does neither: measured on the same
     * phone, its popup for `E` reaches about 180px above the toolbar row, over
     * the app.
     *
     * Set by whoever owns the layout to the height of what sits above the keys
     * — the suggestion strip — and only has any effect if those parents have
     * `clipChildren = false`. Zero by default, so a `KeyboardView` dropped into
     * a container that does clip behaves exactly as it did before.
     */
    var popupHeadroom = 0f
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x26000000 }
    private val shadowRect = RectF()
    private val bgPaint = Paint()
    private var bgShaderH = 0
    private var bgShaderColor = 1
    private var bgShaderRaised: Boolean? = null
    private val lastPressed = HashSet<Key>()
    private val nowPressed = HashSet<Key>()
    private val releaseAnim = HashMap<Key, Long>()

    private var bgProbeVersion = -1
    private var bgFilePresent = false

    /**
     * Whether a background image is set. Cached against [BgImageState.version]
     * because this was a File.exists() on every frame — a syscall per frame
     * for the whole length of any animation.
     */
    /**
     * Whether `PhotoBackdrop` is drawing something behind this view -- a photo,
     * or a live background -- so an opaque fill here would blot it out.
     *
     * Supplied by the service rather than worked out here, and that is the
     * point. This is one rule with three consumers (the backdrop that draws,
     * this view, and the suggestion strip), it was written out separately in
     * each, and the live half was missing from two of them -- so "Night sky"
     * and "Particles" drew a sky that was painted over before anyone saw it.
     * [com.rimboard.keyboard.model.Backdrop] owns the rule now and the service
     * hands down the answer.
     *
     * The cost of skipping the fill is the faint gradient
     * [updateBackgroundPaint] adds when key borders are on, which the
     * backdrop's flat colour does not reproduce. A photo has always cost that;
     * a live background now costs it too.
     */
    var backdropDrawn = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private fun backgroundImagePresent(): Boolean {
        if (bgProbeVersion != BgImageState.version) {
            bgProbeVersion = BgImageState.version
            bgFilePresent = try {
                java.io.File(
                    com.rimboard.keyboard.engine.UserData.dataDir(context), "bg_image.jpg"
                ).exists()
            } catch (_: Exception) {
                false
            }
        }
        return bgFilePresent
    }

    private fun mixColor(a: Int, b: Int, f: Float): Int {
        if (f <= 0f) return a
        if (f >= 1f) return b
        fun ch(s: Int) = (((a shr s and 0xFF) * (1 - f)) + ((b shr s and 0xFF) * f)).toInt()
        // The alpha channel interpolates too. Forcing it opaque was fine while
        // every theme was opaque, but the photo-background theme's key caps
        // are translucent scrims, and an opaque press-mix made each key flash
        // solid for the length of the press animation.
        return (ch(24) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.RIGHT }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val rectF = RectF()

    // ---------- touch state ----------

    private class PointerState(val kb: KeyBounds, val downX: Float, val downY: Float) {
        val downTime = SystemClock.uptimeMillis()
        var cancelled = false
        var cursorMode = false
        var langSwiped = false
        var cursorLastX = 0f
        var popupOpen = false
        var popupIndex = 0
        var longPress: Runnable? = null
        var repeat: Runnable? = null
        var handledOnDown = false
        var glide = false
        var wordDelete = false
        var wordDeleteLastX = 0f
        var wordsDeleted = 0
        val trail = GlideTrail()
        val glideSeq = StringBuilder()
    }

    private val pointers = SparseArray<PointerState>()
    private val uiHandler = Handler(Looper.getMainLooper())
    var longPressTimeoutMs =
        minOf(ViewConfiguration.getLongPressTimeout(), 350).toLong()
    var labelScale = 1f
    var showTrail = true
    var keyBorders = false
    var narrowGaps = false
    var splitFraction = 0f
    var sidePadPct = 0
    var bottomPadPct = 0
    var customTypeface: Typeface? = null
    var spaceSwipeH = 1      // 0 none, 1 cursor, 2 language
    var spaceSwipeV = 0      // 0 none, 1 hide keyboard
    var spaceLongPressMode = 1 // 0 none, 1 handled by listener
    var numpadOnSymbolsLongPress = false
    var tldPopups = false

    /**
     * Optional probabilistic arbiter for taps that land near a letter-key
     * boundary (adaptive touch targeting). Receives the candidate letters and
     * their spatial log-likelihoods (Gaussian around each key centre); returns
     * the index of the chosen candidate, or -1 to keep the primary key. Only
     * consulted when a touch falls inside more than one letter key's slightly
     * expanded bounds, so a tap comfortably inside a key can never be diverted.
     */
    var tapArbiter: ((candidates: CharArray, spatialLogP: DoubleArray) -> Int)? = null

    private var popupOwner: PointerState? = null
    private var popupKeys: List<Key> = emptyList()
    private val popupRect = RectF()

    /**
     * Columns in the popup grid, and the height of one of its rows.
     *
     * The popup used to be a single row that shrank its cells until the whole
     * alphabet of alternates fitted the screen width — nine cells across a
     * phone makes each one narrower than a finger. It wraps now: full-size
     * cells, as many per row as fit, rows stacked *upward* from the key.
     *
     * **Index 0 is the bottom-left cell**, so the entry the ordering was
     * designed around — the digit, on a letter key — stays under the finger
     * that opened the popup, exactly where it was before. A key whose
     * alternates already fitted one row is laid out identically to before;
     * only the overflow case changed.
     */
    private var popupCols = 1
    private var popupRowH = 0f

    /**
     * Whether the grid stacks upward from the key, or downward from it.
     *
     * There is no room above the number row — it *is* the top row — so its
     * popups used to be clamped to the top edge and drawn over the very key
     * that opened them. They fall below now. Rows always stack *away* from the
     * key, so whichever way the popup opens, index 0 is the row against the
     * key and the finger is already on it.
     */
    private var popupUpward = true
    private var popupCell = 0f
    private var popupShownAt = 0L
    private var previewKb: KeyBounds? = null
        set(value) {
            val old = field
            if (value !== old) {
                if (value != null) {
                    previewShownAt = SystemClock.uptimeMillis()
                    // Replaced rather than dismissed: during fast typing the next
                    // key is already down, and fading the old bubble out beneath
                    // the new one would just look like clutter.
                    previewOutKb = null
                } else if (old != null) {
                    previewOutKb = old
                    previewOutAt = SystemClock.uptimeMillis()
                }
            }
            field = value
        }
    private var previewShownAt = 0L

    /** The bubble left behind when a key is released, shrinking away. */
    private var previewOutKb: KeyBounds? = null
    private var previewOutAt = 0L
    private val switchBtn = RectF()
    private val expandBtn = RectF()

    private fun effectiveOneHanded(): Int {
        val landscape =
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        return if (landscape) 0 else oneHanded
    }

    // ---------- measurement ----------

    private fun rowHeightPx(): Float {
        val landscape =
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val base = dp(54f) * keyHeightFactor
        return if (landscape) base * 0.78f else base
    }

    fun measureKeyboardHeight(): Int {
        val rows = layout?.rows?.size ?: 4
        return (((rows * rowHeightPx() + (rows - 1) * gapY + topPad + bottomPad).toInt()) + dp(4f) * bottomPadPct).toInt()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, measureKeyboardHeight())
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeBounds(w)
        refreshA11y()
    }

    /**
     * Cancels every pending timer when the view leaves its window.
     *
     * These were only cancelled on ACTION_CANCEL, which is not delivered when
     * the input view is simply replaced — a rotation or settings change while
     * backspace is held left the old view's repeat runnable firing into a
     * service that is still alive, deleting text from a keyboard that no
     * longer exists.
     */
    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelAll()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Re-read each time the keyboard is shown: the setting can change while
        // the process is alive, and a keyboard process is long-lived.
        Anim.durationScale = try {
            android.provider.Settings.Global.getFloat(
                context.contentResolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            )
        } catch (_: Exception) {
            1f // setting unavailable: animate normally
        }
    }

    private fun computeBounds(w: Int) {
        bounds.clear()
        switchBtn.setEmpty()
        expandBtn.setEmpty()
        val lay = layout ?: return
        val mode = effectiveOneHanded()
        val sidePad = baseSidePad + w * sidePadPct / 100f
        val contentW = if (mode == 0) w.toFloat() else w * 0.82f
        val offsetX = if (mode == 2) w - contentW else 0f
        val rowH = rowHeightPx()
        val innerW = contentW - 2 * sidePad
        val unit = innerW / lay.unitsPerRow
        var y = topPad
        for ((rowIndex, row) in lay.rows.withIndex()) {
            var rowUnits = 0f
            for (key in row.keys) rowUnits += key.width
            val splitting = splitFraction > 0f && rowIndex < lay.rows.size - 1
            val s = if (splitting) 1f - splitFraction else 1f
            val gapPx = if (splitting) innerW * splitFraction else 0f
            var x = offsetX + sidePad + (innerW - rowUnits * unit * s - gapPx) / 2f
            var acc = 0f
            var gapInserted = false
            for (key in row.keys) {
                if (splitting && !gapInserted && acc >= rowUnits / 2f - 0.01f) {
                    x += gapPx
                    gapInserted = true
                }
                val kb = KeyBounds(key)
                kb.x = x
                kb.y = y
                kb.w = key.width * unit * s
                kb.h = rowH
                bounds.add(kb)
                x += kb.w
                acc += key.width
            }
            y += rowH + gapY
        }
        if (mode != 0) {
            val bottom = y - gapY
            val gLeft = if (mode == 2) dp(6f) else contentW + dp(6f)
            val gRight = if (mode == 2) w - contentW - dp(6f) else w - dp(6f)
            val mid = topPad + (bottom - topPad) / 2f
            switchBtn.set(gLeft, topPad + dp(8f), gRight, mid - dp(6f))
            expandBtn.set(gLeft, mid + dp(6f), gRight, bottom - dp(8f))
        }
    }

    // ---------- drawing ----------

    /**
     * Rebuilds the background paint, and only when something it depends on has
     * changed: a resize, a theme, or the key style. Depth belongs to the raised
     * style — flat uses a uniform field — so the gradient is part of what the
     * style switch changes.
     *
     * It lives outside onDraw because the gradient allocation looks like a
     * per-frame allocation there and lint reported it as one. The guard is what
     * makes it not one, and a suppression on a 190-line onDraw would have
     * covered every future allocation in it too.
     */
    private fun updateBackgroundPaint(t: KeyboardTheme) {
        if (bgShaderH == height && bgShaderColor == t.background &&
            bgShaderRaised == keyBorders
        ) return
        bgShaderColor = t.background
        bgShaderH = height
        bgShaderRaised = keyBorders
        bgPaint.color = t.background
        bgPaint.shader = if (keyBorders) {
            val bottom =
                mixColor(t.background, 0xFF000000.toInt(), if (t.isDark) 0.20f else 0.07f)
            LinearGradient(
                0f, 0f, 0f, height.toFloat(), t.background, bottom, Shader.TileMode.CLAMP
            )
        } else {
            null
        }
    }

    override fun onDraw(canvas: Canvas) {
        val t = theme ?: return
        val lay = layout ?: return
        // Whether this view may paint its own background is not the same
        // question as whether a *photo* is set, and conflating them is what
        // made the live backgrounds invisible. [backdropDrawn] answers the
        // first; [photo] below still answers the second, because the key
        // styling really does depend on a picture being there and not on the
        // sky, which leaves the theme alone.
        val photo = backgroundImagePresent()
        if (!backdropDrawn) {
            updateBackgroundPaint(t)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        }
        val tf = customTypeface ?: Typeface.DEFAULT
        if (textPaint.typeface !== tf) {
            textPaint.typeface = tf
            hintPaint.typeface = tf
        }
        nowPressed.clear()
        val now = SystemClock.uptimeMillis()
        var needsAnimFrame = false

        // Label cross-fade after a plane switch. Key caps stay put; only what
        // is written on them changes, so only the writing fades.
        val lf = Anim.progress(now, layoutFadeAt, Anim.LAYOUT_FADE_MS)
        val labelAlpha = (255f * Anim.easeOut(lf)).toInt()
        if (lf < 1f) needsAnimFrame = true

        // A photo background leaves bare letters sitting straight on the image
        // with only the dim overlay between them, so the flat style falls back
        // to drawing caps whenever one is set. Over a photo the caps are
        // translucent scrims (see Themes.overPhoto) and cast no shadow — a
        // drop shadow under a see-through surface just reads as dirt on the
        // picture.
        val flat = !keyBorders && !photo

        for (kb in bounds) {
            val key = kb.key
            val pressed = isPressedKb(kb)

            if (pressed) nowPressed.add(key)
            var press = if (pressed) 1f else 0f
            if (!pressed) {
                val rel = releaseAnim[key]
                if (rel != null) {
                    val p = Anim.progress(now, rel, Anim.PRESS_RELEASE_MS)
                    if (p < 1f) {
                        // Runs the accelerating curve backwards, so the key
                        // springs back quickly and then settles.
                        press = Anim.easeIn(1f - p)
                    } else releaseAnim.remove(key)
                }
            }
            // Two visual styles. Raised keeps the shadowed caps RimBoard shipped
            // with. Flat is the convention every current keyboard settled on:
            // letters are bare glyphs on the background, only the keys that are
            // not letters carry a cap, and nothing casts a shadow.
            val isLetter = key.type == KeyType.CHARACTER
            val bgColor = when {
                key.type == KeyType.ENTER -> t.accent
                key.code == Codes.SHIFT && shiftState == ShiftState.CAPSLOCK -> t.accent
                key.type == KeyType.FUNCTION -> mixColor(t.keyBgFunc, t.keyBgPressed, press)
                else -> mixColor(t.keyBg, t.keyBgPressed, press)
            }
            val gap = if (narrowGaps) gapX * 0.45f else gapX
            rectF.set(kb.x + gap / 2f, kb.y, kb.x + kb.w - gap / 2f, kb.y + kb.h)
            if (press > 0f) {
                rectF.inset(rectF.width() * 0.018f * press, rectF.height() * 0.018f * press)
            }
            val radius = if (key.type == KeyType.ENTER) rectF.height() / 2f else keyRadius
            val bareLetter = flat && isLetter
            if (!bareLetter || press > 0f) {
                if (!flat && !photo) {
                    shadowRect.set(rectF)
                    shadowRect.offset(0f, dp(1.4f))
                    canvas.drawRoundRect(shadowRect, radius, radius, shadowPaint)
                }
                keyPaint.color = if (bareLetter) {
                    // Fade the cap in and out with the press rather than mixing
                    // toward a resting colour that is never drawn — otherwise
                    // the release ends by snapping a visible fill to nothing.
                    (((255f * press).toInt().coerceIn(0, 255)) shl 24) or
                        (t.keyBgPressed and 0x00FFFFFF)
                } else {
                    bgColor
                }
                canvas.drawRoundRect(rectF, radius, radius, keyPaint)
            }
            if (press > 0f && (key.type == KeyType.ENTER ||
                    (key.code == Codes.SHIFT && shiftState == ShiftState.CAPSLOCK))
            ) {
                keyPaint.color = ((0x33 * press).toInt() shl 24)
                canvas.drawRoundRect(rectF, radius, radius, keyPaint)
            }

            // Radial press highlight: a soft circle grows from the touch point
            // for the first ~160 ms of a press (Telegram-style micro-feedback).
            if (pressed) {
                val ps = pressedPointer(kb)
                if (ps != null && !ps.glide && !ps.cursorMode) {
                    val rp = Anim.progress(now, ps.downTime, Anim.RIPPLE_MS)
                    if (rp < 1f) {
                        val ease = Anim.easeOut(rp)
                        val maxR = if (kb.w > kb.h) kb.w else kb.h
                        val alpha = (0x2A * (1f - 0.6f * ease)).toInt()
                        keyPaint.color = (alpha shl 24) or
                            (if (t.isDark) 0xFFFFFF else 0x000000)
                        canvas.save()
                        canvas.clipRect(rectF)
                        canvas.drawCircle(
                            ps.downX, ps.downY, maxR * (0.30f + 0.65f * ease), keyPaint
                        )
                        canvas.restore()
                        needsAnimFrame = true
                    }
                }
            }

            var label = displayLabel(key, lay.locale)
            // Freshly switched language: its name rides the spacebar, holds,
            // then fades back into the ordinary label.
            var flashAlpha = -1
            if (key.type == KeyType.SPACE && spaceFlash.isNotEmpty() && !incognito) {
                val fp = Anim.progress(now, spaceFlashAt + FLASH_HOLD_MS, FLASH_FADE_MS)
                if (fp < 1f) {
                    label = spaceFlash
                    flashAlpha = (255f * (1f - Anim.easeIn(fp))).toInt()
                    needsAnimFrame = true
                } else spaceFlash = ""
            }
            if (label.isNotEmpty()) {
                textPaint.color = when {
                    key.type == KeyType.ENTER -> t.onAccent
                    key.code == Codes.SHIFT && shiftState == ShiftState.CAPSLOCK -> t.onAccent
                    key.code == Codes.SHIFT && shiftState != ShiftState.NONE -> t.accent
                    key.type == KeyType.SPACE -> t.keyHint
                    else -> t.keyText
                }
                val keyIcon = Icons.forCode(key.code) ?: Icons.forLabel(label)
                if (keyIcon != null) {
                    val ic = (labelAlpha shl 24) or (textPaint.color and 0x00FFFFFF)
                    Icons.draw(canvas, context, keyIcon, rectF.centerX(),
                        rectF.centerY(), kb.h * 0.42f, ic)
                } else {
                textPaint.alpha = labelAlpha
                if (flashAlpha >= 0) {
                    // The flashed name reads at full text colour, not hint grey.
                    textPaint.color = t.keyText
                    textPaint.alpha = minOf(labelAlpha, flashAlpha)
                }
                textPaint.textSize = labelScale * when {
                    key.type == KeyType.SPACE ->
                        if (incognito) kb.h * 0.38f
                        else if (flashAlpha >= 0) kb.h * 0.34f
                        else kb.h * 0.26f
                    key.type == KeyType.ENTER -> kb.h * 0.38f
                    key.type == KeyType.CHARACTER -> kb.h * 0.42f
                    label.length > 2 -> kb.h * 0.28f
                    else -> kb.h * 0.40f
                }
                val cy = rectF.centerY() - (textPaint.ascent() + textPaint.descent()) / 2f
                canvas.drawText(label, rectF.centerX(), cy, textPaint)
                textPaint.alpha = 255
                }
            }

            val hint = key.hint
            if (hint != null && showDigitHints && key.type == KeyType.CHARACTER) {
                hintPaint.color = t.keyHint
                hintPaint.alpha = hintPaint.alpha * labelAlpha / 255
                hintPaint.textSize = kb.h * 0.22f
                canvas.drawText(hint, rectF.right - dp(5f), rectF.top + kb.h * 0.30f, hintPaint)
                hintPaint.alpha = 255
            }
        }

        for (k in lastPressed) if (k !in nowPressed) releaseAnim[k] = now
        lastPressed.clear()
        lastPressed.addAll(nowPressed)
        if (releaseAnim.isNotEmpty() || needsAnimFrame) postInvalidateOnAnimation()

        drawOneHandedControls(canvas, t)
        drawTrails(canvas, t)
        drawPopup(canvas, t)
        drawPreview(canvas, t)
    }

    private fun drawOneHandedControls(canvas: Canvas, t: KeyboardTheme) {
        if (switchBtn.isEmpty) return
        keyPaint.color = t.keyBgFunc
        canvas.drawRoundRect(switchBtn, keyRadius, keyRadius, keyPaint)
        canvas.drawRoundRect(expandBtn, keyRadius, keyRadius, keyPaint)
        textPaint.color = t.keyText
        textPaint.textSize = dp(18f)
        val arrow = if (effectiveOneHanded() == 1) "\u25B6" else "\u25C0"
        var cy = switchBtn.centerY() - (textPaint.ascent() + textPaint.descent()) / 2f
        canvas.drawText(arrow, switchBtn.centerX(), cy, textPaint)
        cy = expandBtn.centerY() - (textPaint.ascent() + textPaint.descent()) / 2f
        canvas.drawText("\u21D4", expandBtn.centerX(), cy, textPaint)
    }

    private fun drawTrails(canvas: Canvas, t: KeyboardTheme) {
        for (p in 0 until pointers.size()) {
            val ps = pointers.valueAt(p)
            if (!showTrail || !ps.glide || ps.trail.size < 4) continue
            trailPaint.color = t.accent
            trailPaint.strokeWidth = dp(5f)
            trailPaint.strokeCap = Paint.Cap.ROUND
            val n = ps.trail.size / 2
            var px = ps.trail[0]
            var py = ps.trail[1]
            for (j in 1 until n) {
                val x = ps.trail[j * 2]
                val y = ps.trail[j * 2 + 1]
                trailPaint.alpha = 40 + (180 * j) / n
                canvas.drawLine(px, py, x, y, trailPaint)
                px = x
                py = y
            }
        }
    }

    private fun displayLabel(key: Key, locale: Locale): String {
        return when (key.code) {
            Codes.SPACE -> if (incognito) "\uD83D\uDD76" else spaceLabel
            Codes.ENTER -> enterLabel
            Codes.SHIFT -> "\u21E7"
            else -> {
                if (key.type == KeyType.CHARACTER && key.label.length == 1 &&
                    key.label[0].isLetter() && shiftState != ShiftState.NONE
                ) shiftedLabelCache.getOrPut(key) { key.label.uppercase(locale) }
                else key.label
            }
        }
    }

    private fun popupDisplayLabel(k: Key): String {
        val loc = layout?.locale ?: Locale.getDefault()
        return if (k.code > 0 && k.label.length == 1 && k.label[0].isLetter() &&
            shiftState != ShiftState.NONE
        ) k.label.uppercase(loc) else k.label
    }

    private fun drawPopup(canvas: Canvas, t: KeyboardTheme) {
        val now = SystemClock.uptimeMillis()

        // A popup that was just dismissed shrinks back into its key instead of
        // vanishing between frames, mirroring how it arrived.
        if (popupOutKeys.isNotEmpty()) {
            val p = Anim.progress(now, popupOutAt, Anim.POPUP_OUT_MS)
            if (p >= 1f) {
                popupOutKeys = emptyList()
            } else {
                val e = Anim.easeIn(p)
                val layer = canvas.saveLayerAlpha(
                    popupOutRect.left - dp(8f), popupOutRect.top - dp(8f),
                    popupOutRect.right + dp(8f), popupOutRect.bottom + dp(10f),
                    (255f * (1f - e)).toInt()
                )
                canvas.scale(
                    1f - 0.14f * e, 1f - 0.14f * e,
                    popupOutRect.centerX(), popupOutRect.bottom
                )
                drawPopupBody(
                    canvas, t, popupOutRect, popupOutKeys, popupOutIndex,
                    popupOutCell, popupOutCols, popupOutUpward
                )
                canvas.restoreToCount(layer)
                postInvalidateOnAnimation()
            }
        }

        val owner = popupOwner ?: return
        if (!owner.popupOpen || popupKeys.isEmpty()) return
        // Entrance: scale up from the key with a slight overshoot, Telegram-style.
        val et = Anim.progress(now, popupShownAt, Anim.POPUP_IN_MS)
        val scale = 0.82f + 0.18f * Anim.overshoot(et)
        val restore = canvas.save()
        canvas.scale(scale, scale, popupRect.centerX(), popupRect.bottom)
        if (et < 1f) postInvalidateOnAnimation()
        drawPopupBody(
            canvas, t, popupRect, popupKeys, owner.popupIndex, popupCell,
            popupCols, popupUpward
        )
        canvas.restoreToCount(restore)
    }

    /** Renders one popup: shared by the live popup and its exit animation. */
    private fun drawPopupBody(
        canvas: Canvas, t: KeyboardTheme,
        rect: RectF, keys: List<Key>, selected: Int, cell: Float, cols: Int,
        upward: Boolean
    ) {
        shadowRect.set(rect)
        shadowRect.offset(0f, dp(2f))
        if (keys.size == 1) {
            canvas.drawCircle(
                shadowRect.centerX(), shadowRect.centerY(),
                minOf(shadowRect.width(), shadowRect.height()) / 2f, shadowPaint
            )
        } else {
            canvas.drawRoundRect(shadowRect, popupRadius, popupRadius, shadowPaint)
        }
        keyPaint.color = t.previewBg
        if (keys.size == 1) {
            // One alternate is a bubble. A rounded rectangle the width of a key
            // reads as a row with the rest of it missing.
            canvas.drawCircle(
                rect.centerX(), rect.centerY(),
                minOf(rect.width(), rect.height()) / 2f, keyPaint
            )
        } else {
            canvas.drawRoundRect(rect, popupRadius, popupRadius, keyPaint)
        }
        // Derived from the rect rather than taken as a parameter, so the exit
        // animation -- which draws the same grid into a shrinking rect -- keeps
        // its rows in proportion instead of overflowing the box it is given.
        val rows = ((keys.size + cols - 1) / cols).coerceAtLeast(1)
        val rowH = rect.height() / rows
        textPaint.textSize = rowH * 0.42f
        for (i in keys.indices) {
            popupCellBounds(i, rect, cell, cols, rowH, upward, popupCellRect)
            if (i == selected) {
                keyPaint.color = t.accent
                rectF.set(
                    popupCellRect.left + dp(2f), popupCellRect.top + dp(2f),
                    popupCellRect.right - dp(2f), popupCellRect.bottom - dp(2f)
                )
                if (keys.size == 1) {
                    canvas.drawCircle(
                        rectF.centerX(), rectF.centerY(),
                        minOf(rectF.width(), rectF.height()) / 2f, keyPaint
                    )
                } else {
                    canvas.drawRoundRect(rectF, keyRadius * 0.75f, keyRadius * 0.75f, keyPaint)
                }
            }
            textPaint.color = if (i == selected) t.onAccent else t.keyText
            val pIcon = Icons.forCode(keys[i].code) ?: Icons.forLabel(keys[i].label)
            val cx = popupCellRect.centerX()
            if (pIcon != null) {
                Icons.draw(canvas, context, pIcon, cx, popupCellRect.centerY(),
                    rowH * 0.46f, textPaint.color)
            } else {
                val cy = popupCellRect.centerY() -
                    (textPaint.ascent() + textPaint.descent()) / 2f
                canvas.drawText(popupDisplayLabel(keys[i]), cx, cy, textPaint)
            }
        }
    }

    /** Snapshot of a dismissed popup, drawn shrinking away. */
    /**
     * The bounds of popup cell [i]. The one place that knows the grid's shape.
     *
     * Drawing, hit-testing and the accessibility tree each used to work this
     * out for themselves, which was survivable while the answer was
     * `left + i * cell` and is not once there are rows: three copies of a
     * two-dimensional layout is three chances for the cell a finger lands on
     * and the cell that lights up to disagree.
     */
    private fun popupCellBounds(
        i: Int, rect: RectF, cell: Float, cols: Int, rowH: Float,
        upward: Boolean, out: RectF
    ) {
        val slot = popupCellOf.getOrElse(i) { i }
        val col = slot % cols
        val row = slot / cols
        val left = rect.left + col * cell
        if (upward) {
            val bottom = rect.bottom - row * rowH
            out.set(left, bottom - rowH, left + cell, bottom)
        } else {
            val top = rect.top + row * rowH
            out.set(left, top, left + cell, top + rowH)
        }
    }

    /** Which entry [x],[y] is over, clamped into the grid. */
    private fun popupIndexAt(x: Float, y: Float, n: Int): Int {
        if (popupCols <= 0 || popupCell <= 0f || popupRowH <= 0f) return 0
        val col = ((x - popupRect.left) / popupCell).toInt()
            .coerceIn(0, popupCols - 1)
        val rows = ((n + popupCols - 1) / popupCols).coerceAtLeast(1)
        val row = (if (popupUpward) ((popupRect.bottom - y) / popupRowH).toInt()
        else ((y - popupRect.top) / popupRowH).toInt()).coerceIn(0, rows - 1)
        val slot = row * popupCols + col
        popupItemOf.getOrElse(slot) { -1 }.let { if (it >= 0) return it }
        // The last row of a grid that does not divide evenly has empty cells.
        // A finger there belongs to the nearest filled one on the same row
        // rather than to nothing: an inert strip inside the popup reads as the
        // popup having stopped responding.
        for (d in 1 until popupCols) {
            popupItemOf.getOrElse(slot - d) { -1 }.let { if (it >= 0) return it }
            popupItemOf.getOrElse(slot + d) { -1 }.let { if (it >= 0) return it }
        }
        return 0
    }

    /**
     * Where each entry sits in the grid, and what sits in each cell.
     *
     * Filled in [openPopup] rather than derived, because the arrangement is not
     * a plain reading order. The **row against the key is laid out from the
     * middle outwards** — first entry under the finger, second to its right,
     * third to its left — so the item the ordering was designed around is the
     * one the thumb is already on, and its neighbours are a flick away in
     * either direction. Rows further from the key fill left to right, because
     * by then there is no anchor worth preserving.
     *
     * Two arrays rather than one so that hit-testing is a lookup instead of a
     * search: [popupCellOf] answers drawing, [popupItemOf] answers touch, and
     * they are built together so they cannot disagree.
     */
    private var popupCellOf = IntArray(0)
    private var popupItemOf = IntArray(0)

    /** Builds that pair for [n] entries anchored at [anchorCol]. */
    private fun layOutPopupCells(n: Int, cols: Int, rows: Int, anchorCol: Int) {
        popupCellOf = IntArray(n)
        popupItemOf = IntArray(rows * cols) { -1 }
        var i = 0
        var step = 0
        // The row against the key, outward from the anchor.
        while (i < n && step < cols * 2 + 2) {
            val col = if (step % 2 == 0) anchorCol + step / 2 else anchorCol - (step + 1) / 2
            step++
            if (col < 0 || col >= cols) continue
            popupCellOf[i] = col
            popupItemOf[col] = i
            i++
        }
        // Everything above it, in reading order.
        var slot = cols
        while (i < n && slot < rows * cols) {
            popupCellOf[i] = slot
            popupItemOf[slot] = i
            i++
            slot++
        }
    }

    private val popupCellRect = RectF()
    private val popupOutRect = RectF()
    private var popupOutKeys: List<Key> = emptyList()
    private var popupOutIndex = -1
    private var popupOutCell = 0f
    // The snapshot has to remember the grid it was, or a popup dismissed from
    // two rows redraws itself as one on the way out.
    private var popupOutCols = 1
    private var popupOutUpward = true
    private var popupOutAt = 0L

    private fun snapshotPopupOut() {
        if (popupKeys.isEmpty()) return
        popupOutRect.set(popupRect)
        popupOutKeys = popupKeys
        popupOutIndex = popupOwner?.popupIndex ?: -1
        popupOutCell = popupCell
        popupOutCols = popupCols
        popupOutUpward = popupUpward
        popupOutAt = SystemClock.uptimeMillis()
    }

    private fun drawPreview(canvas: Canvas, t: KeyboardTheme) {
        if (popupOwner?.popupOpen == true) return
        val now = SystemClock.uptimeMillis()

        // The bubble being dismissed draws first, so a new one always sits on
        // top of it in the rare frame where both are visible.
        val out = previewOutKb
        if (out != null) {
            val p = Anim.progress(now, previewOutAt, Anim.PREVIEW_OUT_MS)
            if (p >= 1f) {
                previewOutKb = null
            } else {
                // Mirrors the entrance in reverse: shrinks back toward the key
                // while fading, instead of blinking out of existence.
                val e = Anim.easeIn(p)
                drawPreviewBubble(canvas, t, out, 1f - 0.15f * e, 1f - e)
                postInvalidateOnAnimation()
            }
        }

        val kb = previewKb ?: return
        val et = Anim.progress(now, previewShownAt, Anim.PREVIEW_IN_MS)
        drawPreviewBubble(canvas, t, kb, 0.85f + 0.15f * Anim.easeOut(et), 1f)
        if (et < 1f) postInvalidateOnAnimation()
    }

    /** Draws [kb]'s preview bubble at [scale], faded to [alpha] (0..1). */
    private fun drawPreviewBubble(
        canvas: Canvas, t: KeyboardTheme, kb: KeyBounds, scale: Float, alpha: Float
    ) {
        if (Icons.forCode(kb.key.code) != null || Icons.forLabel(kb.key.label) != null) return
        val w = max(kb.w * 1.15f, dp(46f))
        val h = kb.h * 1.05f
        var left = kb.centerX() - w / 2f
        val maxLeft = width - w - dp(2f)
        left = if (maxLeft < dp(2f)) dp(2f) else left.coerceIn(dp(2f), maxLeft)
        var top = kb.y - h - dp(8f)
        if (top < dp(2f)) top = dp(2f)
        rectF.set(left, top, left + w, top + h)
        val a = (alpha.coerceIn(0f, 1f) * 255f).toInt()
        val restore = canvas.save()
        canvas.scale(scale, scale, rectF.centerX(), rectF.bottom)
        shadowRect.set(rectF)
        shadowRect.offset(0f, dp(2f))
        // These paints are shared across the whole frame, so every alpha
        // touched here is put back before returning.
        val shadowAlpha = shadowPaint.alpha
        shadowPaint.alpha = shadowAlpha * a / 255
        canvas.drawRoundRect(shadowRect, keyRadius, keyRadius, shadowPaint)
        shadowPaint.alpha = shadowAlpha
        keyPaint.color = t.previewBg
        keyPaint.alpha = a
        canvas.drawRoundRect(rectF, keyRadius, keyRadius, keyPaint)
        keyPaint.alpha = 255
        textPaint.color = t.keyText
        textPaint.alpha = a
        textPaint.textSize = h * 0.5f
        val cy = rectF.centerY() - (textPaint.ascent() + textPaint.descent()) / 2f
        canvas.drawText(displayLabel(kb.key, layout?.locale ?: Locale.getDefault()),
            rectF.centerX(), cy, textPaint)
        textPaint.alpha = 255
        canvas.restoreToCount(restore)
    }

    private fun isPressedKb(kb: KeyBounds): Boolean {
        for (i in 0 until pointers.size()) {
            val ps = pointers.valueAt(i)
            if (ps.kb === kb && !ps.cancelled) return true
        }
        return false
    }

    private fun pressedPointer(kb: KeyBounds): PointerState? {
        for (i in 0 until pointers.size()) {
            val ps = pointers.valueAt(i)
            if (ps.kb === kb && !ps.cancelled) return ps
        }
        return null
    }

    // ---------- touch ----------

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                onPointerDown(event.getPointerId(idx), event.getX(idx), event.getY(idx))
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    onPointerMove(event.getPointerId(i), event.getX(i), event.getY(i))
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                onPointerUp(event.getPointerId(idx))
            }
            MotionEvent.ACTION_CANCEL -> cancelAll()
        }
        return true
    }

    private fun onPointerDown(pid: Int, x: Float, y: Float) {
        if (handleGutterTap(x, y)) return
        // Rollover typing: when a new finger lands, flush every still-held key
        // so keys commit in press order, not release order (GBoard behavior).
        //
        // Snapshot before flushing: each branch below runs arbitrary listener
        // code, and a held key that rebuilds the input view — floating mode, or
        // settings hiding the keyboard — detaches this view, whose
        // onDetachedFromWindow calls cancelAll and empties `pointers` mid-loop.
        // The range fixes its bound up front, so valueAt would then index past
        // the end: SparseArray throws ArrayIndexOutOfBounds for that on API 31+.
        val stillHeld = ArrayList<PointerState>(pointers.size())
        for (i in 0 until pointers.size()) stillHeld.add(pointers.valueAt(i))
        for (held in stillHeld) {
            if (held.cancelled || held.cursorMode) continue
            if (held.popupOpen) {
                commitPopup(held)
            } else if (held.glide) {
                finishGlide(held)
            } else if (held.handledOnDown) {
                cancelTimers(held) // stop backspace auto-repeat
            } else {
                cancelTimers(held)
                held.handledOnDown = true
                if (previewKb === held.kb) previewKb = null
                listener?.onKeyPressed(held.kb.key, tapDx(held), tapDy(held))
            }
        }
        pointers.get(pid)?.let { cancelTimers(it) } // safety: recycled pointer id
        val kb = arbitrate(keyAt(x, y) ?: return, x, y)
        val ps = PointerState(kb, x, y)
        pointers.put(pid, ps)
        listener?.onKeyDownFeedback(kb.key, x, y)
        if (previewEnabled && kb.key.type == KeyType.CHARACTER) previewKb = kb

        if (kb.key.repeatable) {
            // Never a letter, so there is nothing for a trail to hold.
            listener?.onKeyPressed(kb.key, Float.NaN, Float.NaN)
            ps.handledOnDown = true
            val r = object : Runnable {
                override fun run() {
                    listener?.onKeyRepeated(kb.key)
                    uiHandler.postDelayed(this, repeatIntervalMs)
                }
            }
            ps.repeat = r
            uiHandler.postDelayed(r, repeatInitialMs)
        } else if (kb.key.popup.isNotEmpty()) {
            val lp = Runnable { openPopup(ps) }
            ps.longPress = lp
            uiHandler.postDelayed(lp, longPressTimeoutMs)
        }
        invalidate()
    }

    private fun onPointerMove(pid: Int, x: Float, y: Float) {
        val ps = pointers.get(pid) ?: return
        if (ps.cancelled) return

        if (ps.kb.key.code == Codes.SPACE && !ps.cursorMode && !ps.cancelled) {
            if (spaceSwipeH == 2 && !ps.langSwiped &&
                abs(x - ps.downX) > ps.kb.w * 0.3f
            ) {
                ps.langSwiped = true
                ps.cancelled = true
                cancelTimers(ps)
                if (previewKb === ps.kb) previewKb = null
                listener?.onLanguageSwipe(if (x > ps.downX) 1 else -1)
                invalidate()
                return
            }
            if (spaceSwipeV == 1 && (y - ps.downY) > ps.kb.h * 0.9f) {
                ps.cancelled = true
                cancelTimers(ps)
                if (previewKb === ps.kb) previewKb = null
                listener?.onHideKeyboard()
                invalidate()
                return
            }
        }
        if (ps.kb.key.code == Codes.SPACE && spaceSwipeH == 1) {
            if (!ps.cursorMode && abs(x - ps.downX) > dp(20f)) {
                ps.cursorMode = true
                ps.cursorLastX = x
                cancelTimers(ps)
                if (previewKb === ps.kb) previewKb = null
                invalidate()
            }
            if (ps.cursorMode) {
                val step = dp(14f)
                var steps = 0
                var last = ps.cursorLastX
                while (x - last > step) { steps++; last += step }
                while (last - x > step) { steps--; last -= step }
                if (steps != 0) {
                    ps.cursorLastX = last
                    listener?.onCursorMove(steps)
                }
                return
            }
        }

        // Swipe left on backspace: delete whole words (one per step of travel)
        if (ps.kb.key.code == Codes.BACKSPACE && glideDeleteEnabled) {
            if (!ps.wordDelete && x - ps.downX < -dp(30f)) {
                ps.wordDelete = true
                cancelTimers(ps)
                ps.wordDeleteLastX = x
                ps.wordsDeleted = 1
                wordTick()
                listener?.onBackspaceWord()
            }
            if (ps.wordDelete) {
                val step = dp(40f)
                while (ps.wordDeleteLastX - x > step) {
                    ps.wordDeleteLastX -= step
                    ps.wordsDeleted++
                    wordTick()
                    listener?.onBackspaceWord()
                }
                // Slide back to the right to restore deleted words.
                while (x - ps.wordDeleteLastX > step && ps.wordsDeleted > 0) {
                    ps.wordDeleteLastX += step
                    ps.wordsDeleted--
                    wordTick()
                    listener?.onBackspaceWordRestore()
                }
                return
            }
        }

        if (ps.popupOpen) {
            val n = popupKeys.size
            if (n > 0) {
                val i = popupIndexAt(x, y, n)
                if (i != ps.popupIndex) {
                    ps.popupIndex = i
                    invalidate()
                }
            }
            return
        }

        // glide typing: a letter-key press that travels becomes a swipe
        val glideCapable = glideEnabled && layout?.kind == LayoutKind.MAIN &&
            isGlideKey(ps.kb.key) && !ps.handledOnDown
        if (glideCapable && !ps.glide &&
            PointerGesture.armsGlide(x, y, ps.downX, ps.downY, dp(GLIDE_TRAVEL_DP))
        ) {
            ps.glide = true
            cancelTimers(ps)
            if (previewKb === ps.kb) previewKb = null
            ps.glideSeq.append(ps.kb.key.label)
            ps.trail.add(ps.downX, ps.downY)
        }
        if (ps.glide) {
            // Thinning when it fills, rather than dropping the front of it,
            // is [GlideTrail]'s own business now and is tested there.
            ps.trail.add(x, y)
            val kb = keyAt(x, y)
            if (kb != null && isGlideKey(kb.key)) {
                val ch = kb.key.label[0]
                if (ps.glideSeq.isEmpty() || ps.glideSeq[ps.glideSeq.length - 1] != ch) {
                    ps.glideSeq.append(ch)
                }
            }
            invalidate()
            return
        }

        // slide far off the key => cancel it (glide-capable keys never cancel)
        // Only for a key that cannot glide. A swipe crosses the whole
        // keyboard, so asking this of a glide-capable key would abandon the
        // press three keys in -- see PointerGestureTest, where that composition
        // is the rule rather than either half of it.
        if (!glideCapable &&
            PointerGesture.slidesOff(
                x, y, ps.kb.x, ps.kb.y, ps.kb.w, ps.kb.h,
                dp(SLIDE_OFF_X_DP), dp(SLIDE_OFF_Y_DP)
            )
        ) {
            ps.cancelled = true
            cancelTimers(ps)
            if (previewKb === ps.kb) previewKb = null
            invalidate()
        }
    }

    private fun onPointerUp(pid: Int) {
        val ps = pointers.get(pid) ?: return
        pointers.remove(pid)
        cancelTimers(ps)
        if (previewKb === ps.kb) previewKb = null
        when (
            PointerGesture.releaseAction(
                ps.cancelled, ps.glide, ps.popupOpen, ps.cursorMode, ps.handledOnDown
            )
        ) {
            PointerGesture.Release.NOTHING -> {}
            PointerGesture.Release.GLIDE -> finishGlide(ps)
            PointerGesture.Release.POPUP -> commitPopup(ps)
            PointerGesture.Release.CURSOR -> {}
            PointerGesture.Release.ALREADY_DONE -> {}
            PointerGesture.Release.TAP ->
                listener?.onKeyPressed(ps.kb.key, tapDx(ps), tapDy(ps))
        }
        if (popupOwner === ps) {
            snapshotPopupOut()
            popupOwner = null
            popupKeys = emptyList()
        }
        invalidate()
    }

    private fun handleGutterTap(x: Float, y: Float): Boolean {
        val mode = effectiveOneHanded()
        if (mode == 0) return false
        if (switchBtn.contains(x, y)) {
            oneHanded = if (mode == 1) 2 else 1
            listener?.onOneHandedChanged(oneHanded)
            return true
        }
        if (expandBtn.contains(x, y)) {
            oneHanded = 0
            listener?.onOneHandedChanged(0)
            return true
        }
        // dead gutter space: swallow the touch instead of snapping to a key
        val contentW = width * 0.82f
        return if (mode == 2) x < width - contentW else x > contentW
    }

    /**
     * The letter keys as the flat geometry [GlideTrail.toGrid] converts
     * against.
     *
     * Built once when a swipe finishes rather than held, because the layout
     * changes under it -- a language switch, one-handed mode, a rotation -- and
     * a cached copy would place a path against the keys of whatever was drawn
     * before.
     */
    private fun letterBoxes(): Array<Any> {
        val keys = bounds.filter { isLetterKey(it.key) }
        return arrayOf(
            CharArray(keys.size) { keys[it].key.label[0] },
            FloatArray(keys.size) { keys[it].x + keys[it].w / 2f },
            FloatArray(keys.size) { keys[it].y + keys[it].h / 2f },
            FloatArray(keys.size) { keys[it].w },
            FloatArray(keys.size) { keys[it].h }
        )
    }

    private fun isGlideKey(key: Key): Boolean =
        key.type == KeyType.CHARACTER && key.label.length == 1 && key.label[0].isLetter()

    private fun finishGlide(ps: PointerState) {
        if (ps.glide) {
            if (ps.glideSeq.length >= 2) {
                val prox = keyGrid
                val pts = if (prox == null) FloatArray(0) else {
                    val b = letterBoxes()
                    @Suppress("UNCHECKED_CAST")
                    ps.trail.toGrid(
                        b[0] as CharArray, b[1] as FloatArray, b[2] as FloatArray,
                        b[3] as FloatArray, b[4] as FloatArray, prox
                    )
                }
                listener?.onGlideComplete(pts, ps.glideSeq.toString())
            } else {
                // A drag that never left the key it began on is a tap, not a
                // glide, and it has to type its letter.
                //
                // Gliding arms at 14dp of travel, but a letter key is wider
                // than that in both axes — roughly 36dp by 48dp on an ordinary
                // phone — so a thumb that slides while pressing can pass the
                // threshold and still be over the same key. Nothing further is
                // appended, because the sequence only grows when the key under
                // the finger changes; the sequence stays one character long,
                // which is not a word, so it went nowhere. The character was
                // simply lost, and glide is on by default. [onGlideComplete]
                // already has the matching fallback for a flick that matched no
                // word, but it is never reached from here.
                listener?.onKeyPressed(ps.kb.key, tapDx(ps), tapDy(ps))
            }
        }
        ps.glide = false
        ps.handledOnDown = true
        ps.trail.clear()
        invalidate()
    }

    private fun commitPopup(ps: PointerState) {
        if (ps.popupOpen && popupKeys.isNotEmpty()) {
            val i = ps.popupIndex.coerceIn(0, popupKeys.size - 1)
            listener?.onPopupKeySelected(popupKeys[i])
        }
        ps.popupOpen = false
        ps.cancelled = true
        if (popupOwner === ps) {
            snapshotPopupOut()
            popupOwner = null
            popupKeys = emptyList()
        }
        invalidate()
    }

    private val tldKeys = listOf(
        ".com", ".net", ".org", ".io", ".co", ".app", ".dev", ".tr", ".edu", ".gov"
    ).map { Key(0, it, type = KeyType.CHARACTER) }

    private fun openPopup(ps: PointerState) {
        if (ps.cancelled || ps.cursorMode || ps.glide) return
        if (ps.kb.key.code == Codes.SPACE) {
            if (spaceLongPressMode != 0) {
                ps.cancelled = true
                if (previewKb === ps.kb) previewKb = null
                listener?.onSpaceLongPress()
                invalidate()
            }
            return
        }
        if (numpadOnSymbolsLongPress && ps.kb.key.code == Codes.MODE_SYM) {
            ps.cancelled = true
            if (previewKb === ps.kb) previewKb = null
            listener?.onKeyPressed(
                Key(Codes.NUMPAD, "123#", type = KeyType.FUNCTION), Float.NaN, Float.NaN
            )
            invalidate()
            return
        }
        val baseKeys = ps.kb.key.popup
        val keys = if (tldPopups && ps.kb.key.label == ".") tldKeys else baseKeys
        if (keys.isEmpty()) return
        popupOwner = ps
        popupKeys = keys
        ps.popupOpen = true
        popupShownAt = SystemClock.uptimeMillis()
        previewKb = null
        val kb = ps.kb
        val cellW = max(kb.w, dp(44f))
        val maxW = width - dp(8f)
        val n = keys.size
        // A single alternate is a bubble, and a bubble is as tall as it is
        // wide. Drawn a full key-row tall it did not fit the headroom above the
        // number row -- which is the topmost row, so every digit's long-press
        // dropped below and covered the letter under it.
        var rowH = kb.h * 1.1f
        if (n == 1) rowH = minOf(rowH, cellW)

        // A compact block rather than a long row. Measured against Gboard on
        // the same phone: six alternates come out three across and two deep,
        // not six across. Five to a row is the widest that still reads as a
        // block; beyond that the eye has to scan rather than see.
        var rows = ((n + ROW_MAX - 1) / ROW_MAX).coerceAtLeast(1)
        var cols = ((n + rows - 1) / rows).coerceAtMost(n)
        val fitCols = max(1, (maxW / cellW).toInt())
        if (cols > fitCols) {
            cols = fitCols
            rows = (n + cols - 1) / cols
        }
        // Rows stack upward into the space above the key, and there is only so
        // much of it. Widening the grid is the lesser harm: it shrinks the
        // cells, which is what this always used to do, rather than covering the
        // key that opened the popup.
        val roomAbove = kb.y + popupHeadroom - dp(10f)
        while (rows * rowH > roomAbove && cols < n) {
            cols++
            rows = (n + cols - 1) / cols
        }
        val cell = minOf(cellW, maxW / cols)
        val total = cell * cols

        // Centred on the key, not grown rightward from it. The first entry
        // still lands under the finger — that is [layOutPopupCells]' job now,
        // and it does it by placing the entry rather than by displacing the
        // whole block, so a popup near either edge no longer leans away from
        // the key that opened it.
        var left = kb.centerX() - total / 2f
        val maxLeft = width - total - dp(4f)
        left = if (maxLeft < dp(4f)) dp(4f) else left.coerceIn(dp(4f), maxLeft)
        val gridH = rows * rowH
        var top = kb.y - gridH - dp(8f)
        var upward = true
        // Negative is allowed up to [popupHeadroom]: the strip above the keys
        // is part of the same window, and covering it for the length of a
        // long-press costs nothing that is being read at the time.
        val minTop = dp(2f) - popupHeadroom
        if (top < minTop) {
            // The gap above the key is a nicety; the headroom is not. Give up
            // the gap first and sit the block hard against the top of the
            // window, and only drop below the key when even that will not hold
            // it -- a popup under the finger covers the keys you are about to
            // reach for, so it is the last resort rather than the first.
            if (gridH <= kb.y - minTop) {
                top = minTop
            } else {
                val below = kb.y + kb.h + dp(8f)
                if (below + gridH <= height - dp(2f)) {
                    top = below
                    upward = false
                } else {
                    top = minTop
                }
            }
        }
        popupRect.set(left, top, left + total, top + gridH)
        popupCell = cell
        popupCols = cols
        popupRowH = rowH
        popupUpward = upward
        // The column the key's own centre falls in: the first entry goes there,
        // so it opens under the finger however the block had to be clamped.
        val anchorCol = ((kb.centerX() - left) / cell).toInt().coerceIn(0, cols - 1)
        layOutPopupCells(n, cols, rows, anchorCol)
        ps.popupIndex = 0
        if (hapticFeedback) Haptics.longPress(this)
        invalidate()
    }

    private fun cancelTimers(ps: PointerState) {
        ps.longPress?.let { uiHandler.removeCallbacks(it) }
        ps.repeat?.let { uiHandler.removeCallbacks(it) }
        ps.longPress = null
        ps.repeat = null
    }

    private fun cancelAll() {
        for (i in 0 until pointers.size()) cancelTimers(pointers.valueAt(i))
        pointers.clear()
        // No exit animation here — the whole keyboard is going away — and any
        // snapshot mid-flight is dropped so it cannot ghost on the next show.
        popupOutKeys = emptyList()
        popupOwner = null
        popupKeys = emptyList()
        previewKb = null
        invalidate()
    }

    /**
     * How far this pointer's touch sat inside the key it fired, in key widths
     * and rows, or NaN before the key has been measured.
     *
     * Relative to the key that actually fired, which after [arbitrate] may not
     * be the geometrically nearest one — and that is the point. A tap the
     * arbiter moved to a neighbour on the strength of the language prior is
     * precisely a tap worth recording as marginal.
     */
    private fun tapDx(ps: PointerState): Float =
        if (ps.kb.w <= 0f) Float.NaN else (ps.downX - (ps.kb.x + ps.kb.w / 2f)) / ps.kb.w

    private fun tapDy(ps: PointerState): Float =
        if (ps.kb.h <= 0f) Float.NaN else (ps.downY - (ps.kb.y + ps.kb.h / 2f)) / ps.kb.h

    private fun isLetterKey(k: Key): Boolean =
        k.type == KeyType.CHARACTER && k.label.length == 1 && k.label[0].isLetter()

    /**
     * Adaptive touch targeting: when a tap lands where the slightly expanded
     * bounds of two or more letter keys overlap, let [tapArbiter] pick the
     * intended letter from spatial likelihood + language model instead of
     * blindly taking the bounding box.
     */
    private fun arbitrate(primary: KeyBounds, x: Float, y: Float): KeyBounds {
        val arb = tapArbiter ?: return primary
        if (layout?.kind != LayoutKind.MAIN || !isLetterKey(primary.key)) return primary
        var cands: ArrayList<KeyBounds>? = null
        for (kb in bounds) {
            if (!isLetterKey(kb.key)) continue
            if (TapArbiter.contends(x, y, kb.x, kb.y, kb.w, kb.h)) {
                (cands ?: ArrayList<KeyBounds>(4).also { cands = it }).add(kb)
            }
        }
        val list = cands ?: return primary
        if (list.size < 2 || primary !in list) return primary
        val chars = CharArray(list.size)
        val logp = DoubleArray(list.size)
        for (i in list.indices) {
            val kb = list[i]
            chars[i] = kb.key.label[0]
            logp[i] = TapArbiter.spatialLogP(x, y, kb.x, kb.y, kb.w, kb.h)
        }
        val idx = arb(chars, logp)
        return if (idx in list.indices) list[idx] else primary
    }

    // ---- accessibility ----

    /**
     * Spoken name for [key]. Character keys announce the glyph they would
     * actually produce, so shift state is reflected rather than described.
     */
    private fun spokenLabel(key: Key): String {
        val loc = layout?.locale ?: Locale.getDefault()
        return when (key.code) {
            Codes.SHIFT ->
                context.getString(
                    if (shiftState == ShiftState.CAPSLOCK) R.string.a11y_key_caps
                    else R.string.a11y_key_shift
                )
            Codes.BACKSPACE -> context.getString(R.string.a11y_key_backspace)
            Codes.ENTER -> context.getString(R.string.a11y_key_enter)
            Codes.SPACE -> context.getString(R.string.a11y_key_space)
            Codes.MODE_SYM -> context.getString(R.string.a11y_key_symbols)
            Codes.MODE_ABC -> context.getString(R.string.a11y_key_letters)
            Codes.MODE_SYM2 -> context.getString(R.string.a11y_key_more_symbols)
            Codes.LANG -> context.getString(R.string.tb_language)
            Codes.EMOJI -> context.getString(R.string.tb_emoji)
            Codes.SETTINGS -> context.getString(R.string.tb_settings)
            Codes.CLIPBOARD -> context.getString(R.string.tb_clipboard)
            Codes.NUMPAD -> context.getString(R.string.tb_numpad)
            Codes.HIDE_KB -> context.getString(R.string.tb_hide)
            Codes.IME_PICKER -> context.getString(R.string.tb_settings)
            // The character itself, unless saying it aloud would be reading a
            // password to the room. Only this branch is withheld: every key
            // above is named whatever the field, because a keyboard whose
            // delete key has no name is not usable by the people this whole
            // path exists for.
            else ->
                if (!speakCharacters && key.type == KeyType.CHARACTER)
                    context.getString(R.string.a11y_key_hidden)
                else displayLabel(key, loc)
        }
    }

    /**
     * The keyboard is one custom-drawn surface, so a screen reader saw a single
     * unlabelled rectangle — every key silent and unreachable. Each key is a
     * virtual view here, named and activatable.
     *
     * Hover events only arrive while a touch-exploration service is running, so
     * ordinary typing never enters this path.
     */
    private inner class KeyA11y : ExploreByTouchHelper(this@KeyboardView) {

        override fun getVirtualViewAt(x: Float, y: Float): Int {
            for (i in bounds.indices) if (bounds[i].contains(x, y)) return i
            return HOST_ID
        }

        override fun getVisibleVirtualViews(ids: MutableList<Int>) {
            for (i in bounds.indices) ids.add(i)
            // While a popup is open its alternatives are the only thing worth
            // exploring, but they are drawn by this view rather than being
            // children of it, so nothing would announce them without this.
            // Without them the long-press action below opens a popup that a
            // screen-reader user cannot then reach into.
            if (popupOwner != null) {
                for (i in popupKeys.indices) ids.add(POPUP_ID_BASE + i)
            }
        }

        override fun onPopulateNodeForVirtualView(id: Int, node: AccessibilityNodeInfoCompat) {
            if (id >= POPUP_ID_BASE) {
                populatePopupNode(id - POPUP_ID_BASE, node)
                return
            }
            val kb = bounds.getOrNull(id)
            if (kb == null) {
                // A node with empty bounds throws, so never leave one bare.
                node.contentDescription = ""
                node.setBoundsInParent(Rect(0, 0, 1, 1))
                return
            }
            node.contentDescription = spokenLabel(kb.key)
            node.className = "android.inputmethodservice.Keyboard\$Key"
            node.isEnabled = true
            node.isFocusable = true
            node.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK)
            if (kb.key.popup.isNotEmpty()) {
                node.addAction(AccessibilityNodeInfoCompat.ACTION_LONG_CLICK)
                node.hintText = context.getString(R.string.a11y_key_alternatives)
            }
            node.setBoundsInParent(
                Rect(
                    kb.x.toInt(), kb.y.toInt(),
                    (kb.x + kb.w).toInt(), (kb.y + kb.h).toInt()
                )
            )
        }

        override fun onPerformActionForVirtualView(
            id: Int, action: Int, arguments: Bundle?
        ): Boolean {
            if (id >= POPUP_ID_BASE) {
                val key = popupKeys.getOrNull(id - POPUP_ID_BASE) ?: return false
                if (action != AccessibilityNodeInfoCompat.ACTION_CLICK) return false
                listener?.onPopupKeySelected(key)
                closeA11yPopup()
                return true
            }
            val kb = bounds.getOrNull(id) ?: return false
            return when (action) {
                AccessibilityNodeInfoCompat.ACTION_CLICK -> {
                    // A screen reader activating a key is not a touch anywhere
                    // in particular, so there is no offset to report.
                    listener?.onKeyPressed(kb.key, Float.NaN, Float.NaN)
                    true
                }
                // Advertised on every key that has alternatives, and until now
                // not implemented: the node offered the action, the hint said
                // what it was for, and performing it did nothing at all.
                AccessibilityNodeInfoCompat.ACTION_LONG_CLICK -> openA11yPopup(kb)
                else -> false
            }
        }

        private fun populatePopupNode(index: Int, node: AccessibilityNodeInfoCompat) {
            val key = popupKeys.getOrNull(index)
            if (key == null || popupCell <= 0f) {
                node.contentDescription = ""
                node.setBoundsInParent(Rect(0, 0, 1, 1))
                return
            }
            node.contentDescription = spokenLabel(key)
            node.isEnabled = true
            node.isFocusable = true
            node.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK)
            popupCellBounds(
                index, popupRect, popupCell, popupCols, popupRowH, popupUpward,
                popupCellRect
            )
            node.setBoundsInParent(
                Rect(
                    popupCellRect.left.toInt(), popupCellRect.top.toInt(),
                    popupCellRect.right.toInt(), popupCellRect.bottom.toInt()
                )
            )
        }
    }

    /**
     * Opens a key's alternatives for a screen reader, with no finger involved.
     *
     * The popup is owned by a [PointerState] because every other way of opening
     * one begins with a touch. There is no touch here, so one is made that
     * stands where the key is — and it is deliberately not put in `pointers`,
     * since nothing will ever deliver an UP for it and it would then be flushed
     * into the next keystroke by the rollover logic.
     */
    private fun openA11yPopup(kb: KeyBounds): Boolean {
        if (kb.key.popup.isEmpty()) return false
        val ps = PointerState(kb, kb.centerX(), kb.y + kb.h / 2f)
        openPopup(ps)
        keyA11y.invalidateRoot()
        return true
    }

    private fun closeA11yPopup() {
        popupOwner?.let { commitPopupSilently(it) }
        keyA11y.invalidateRoot()
    }

    /** Closes a popup without committing its selection; the caller has already
     *  reported the key it chose. */
    private fun commitPopupSilently(ps: PointerState) {
        ps.popupOpen = false
        ps.cancelled = true
        if (popupOwner === ps) {
            snapshotPopupOut()
            popupOwner = null
            popupKeys = emptyList()
        }
        invalidate()
    }

    /** Virtual-view ids at or above this address a popup alternative rather
     *  than a key on the board. */
    private val POPUP_ID_BASE = 100000

    private val keyA11y = KeyA11y().also { ViewCompat.setAccessibilityDelegate(this, it) }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean =
        keyA11y.dispatchHoverEvent(event) || super.dispatchHoverEvent(event)

    /**
     * Rebuilds the virtual tree after the keys or their names change. Null-safe
     * because layout and shift can both be assigned before this view's own
     * property initialisers have run.
     */
    private fun refreshA11y() {
        @Suppress("SENSELESS_COMPARISON")
        if (keyA11y != null) keyA11y.invalidateRoot()
    }

    private fun keyAt(x: Float, y: Float): KeyBounds? {
        var best: KeyBounds? = null
        var bestD = Float.MAX_VALUE
        for (kb in bounds) {
            if (kb.contains(x, y)) return kb
            val dx = when {
                x < kb.x -> kb.x - x
                x > kb.x + kb.w -> x - (kb.x + kb.w)
                else -> 0f
            }
            val dy = when {
                y < kb.y -> kb.y - y
                y > kb.y + kb.h -> y - (kb.y + kb.h)
                else -> 0f
            }
            val d = dx * dx + dy * dy * 4f // vertical misses count 2x
            if (d < bestD) {
                bestD = d
                best = kb
            }
        }
        return best
    }
}

/** Bumped whenever the background image file changes, so the view reloads it. */
object BgImageState {
    @Volatile
    var version = 0
}
