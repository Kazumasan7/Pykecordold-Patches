package app.venus.media

import android.content.Context
import android.app.DownloadManager
import android.graphics.Color
import android.net.Uri
import android.os.Environment
import android.view.HapticFeedbackConstants
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.io.File

/**
 * Playback speed and skip buttons for voice messages and audio files. Discord plays them with an ExoPlayer inside
 * AudioPlayerManager.mediaPlayer.exoPlayer; the speed goes to it through setPlaybackParameters(speed, pitch 1), so the
 * pitch stays. Everything here uses reflection and is wrapped in try/catch: when Discord changes, the pill just does not
 * appear and the player keeps working as it was.
 */
object VoiceSpeed {
    private const val PREFS = "venus-patches.json"
    private const val MAX_PREFS = 4 * 1024 * 1024
    private const val AUDIO_MANAGER = "com.discord.chat.presentation.message.view.voicemessages.AudioPlayerManager"
    private const val TAG = 0x7e5a5001
    private val STEPS = floatArrayOf(0.5f, 1f, 1.25f, 1.5f, 1.75f, 2f)

    @Volatile private var appContext: Context? = null
    private val main = Handler(Looper.getMainLooper())

    // The speed in use. With "remember" off it falls back to the default for every new message.
    private var speed = 1f
    private var speedFor: Any? = null
    private var cache: JSONObject? = null
    private var cacheStamp = -1L
    private var cacheSize = -1L

    @JvmStatic
    fun init(context: Context?) {
        appContext = context?.applicationContext ?: context
    }

    // ----------------------------------------------------------------- settings

    private fun prefs(): JSONObject? = try {
        val context = appContext
        val file = if (context == null) null else File(context.filesDir, PREFS)
        if (file == null || !file.isFile || file.length() > MAX_PREFS) null
        else if (file.lastModified() == cacheStamp && file.length() == cacheSize) cache
        else {
            val text = String(java.nio.file.Files.readAllBytes(file.toPath()), java.nio.charset.StandardCharsets.UTF_8)
            val json = JSONObject(text)
            val result = if (json.optBoolean("voiceSpeed", false)) json else null
            cache = result; cacheStamp = file.lastModified(); cacheSize = file.length()
            result
        }
    } catch (_: Throwable) { null }

    private fun cleanSpeed(value: Double, fallback: Float): Float {
        var i = 0
        while (i < STEPS.size) { if (Math.abs(STEPS[i] - value) < 0.001) return STEPS[i]; i++ }
        return fallback
    }

    private fun defaultSpeed(p: JSONObject) = cleanSpeed(p.optDouble("voiceSpeedDefault", 1.0), 1f)

    private fun skipSeconds(p: JSONObject): Int {
        val s = p.optInt("voiceSpeedSkip", 10)
        return if (s == 5 || s == 15) s else 10
    }

    // ----------------------------------------------------------------- reflection

    private fun classOf(name: String): Class<*>? = try { Class.forName(name, false, VoiceSpeed::class.java.classLoader) } catch (_: Throwable) { null }

    private fun staticField(className: String, name: String): Any? = try {
        val field = classOf(className)!!.getDeclaredField(name)
        field.isAccessible = true
        field.get(null)
    } catch (_: Throwable) { null }

    private fun fieldOf(target: Any?, name: String): Any? {
        var type: Class<*>? = target?.javaClass
        while (type != null) {
            try {
                val field = type.getDeclaredField(name)
                field.isAccessible = true
                return field.get(target)
            } catch (_: NoSuchFieldException) {
                type = type.superclass
            } catch (_: Throwable) { return null }
        }
        return null
    }

    private fun call(target: Any?, name: String, vararg args: Any?): Any? {
        if (target == null) return null
        var type: Class<*>? = target.javaClass
        while (type != null) {
            val methods = type.declaredMethods
            var i = 0
            while (i < methods.size) {
                val method = methods[i]
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN", "CAST_NEVER_SUCCEEDS")
                val methodName = method.name as java.lang.String
                if (method.parameterTypes.size == args.size && (methodName.equals(name) || methodName.startsWith("$name-"))) {
                    return try {
                        method.isAccessible = true
                        method.invoke(target, *args)
                    } catch (_: Throwable) { null }
                }
                i++
            }
            type = type.superclass
        }
        return null
    }

    private fun player(): Any? = staticField(AUDIO_MANAGER, "mediaPlayer")
    private fun manager(): Any? = staticField(AUDIO_MANAGER, "INSTANCE")
    private fun longOf(value: Any?) = if (value is Long) value else 0L

    /** Whether the view's message is the one the shared player holds right now. */
    private fun isCurrent(view: View): Boolean = try {
        val state = fieldOf(view, "state")
        val mine = call(state, "getAudioSource")
        val now = call(manager(), "getCurrentPlayerSource")
        mine != null && now != null && mine == now
    } catch (_: Throwable) { false }

    private fun durationOf(view: View): Long {
        val own = fieldOf(view, "durationMs")
        if (own is Long && own > 0) return own
        if (isCurrent(view)) {
            val d = longOf(call(player(), "durationMs"))
            if (d > 0L && d < 86400000L) return d
        }
        return 0L
    }

    // ----------------------------------------------------------------- speed

    private fun applySpeed(value: Float) {
        try {
            val exo = fieldOf(player(), "exoPlayer") ?: return
            val paramsClass = classOf("com.google.android.exoplayer2.PlaybackParameters") ?: return
            val params = paramsClass.getConstructor(java.lang.Float.TYPE, java.lang.Float.TYPE).newInstance(value, 1f)
            // Discord's build renames ExoPlayer's methods (setPlaybackParameters is "e0"), so the setter is found by its
            // signature: public, returns nothing, takes one PlaybackParameters.
            val methods = exo.javaClass.methods
            var i = 0
            while (i < methods.size) {
                val m = methods[i]
                val types = m.parameterTypes
                if (types.size == 1 && types[0] == paramsClass && m.returnType == Void.TYPE && !java.lang.reflect.Modifier.isStatic(m.modifiers)) {
                    m.invoke(exo, params)
                    return
                }
                i++
            }
            var type: Class<*>? = exo.javaClass
            while (type != null) {
                val declared = type.declaredMethods
                var j = 0
                while (j < declared.size) {
                    val m = declared[j]
                    val types = m.parameterTypes
                    if (types.size == 1 && types[0] == paramsClass && m.returnType == Void.TYPE && !java.lang.reflect.Modifier.isStatic(m.modifiers)) {
                        m.isAccessible = true
                        m.invoke(exo, params)
                        return
                    }
                    j++
                }
                type = type.superclass
            }
        } catch (_: Throwable) { }
    }

    private fun label(value: Float): String {
        val whole = value == Math.floor(value.toDouble()).toFloat()
        return (if (whole) value.toInt().toString() else value.toString()) + "x"
    }

    private fun nextSpeed(current: Float): Float {
        var i = 0
        while (i < STEPS.size) { if (Math.abs(STEPS[i] - current) < 0.001) return STEPS[(i + 1) % STEPS.size]; i++ }
        return 1f
    }

    // ----------------------------------------------------------------- seeking

    private fun seekBy(view: View, deltaMs: Long) {
        try {
            if (!isCurrent(view)) return
            val p = player() ?: return
            val dur = longOf(call(p, "durationMs"))
            val pos = longOf(call(p, "currentPositionMs"))
            var target = pos + deltaMs
            if (target < 0) target = 0
            if (dur > 0 && target > dur) target = dur
            call(p, "seekTo", target)
        } catch (_: Throwable) { }
    }

    // ----------------------------------------------------------------- the view

    private const val TAG_PAD = 0x7e5a5002

    private fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    /** Light chat background or dark: the first opaque color behind the view, else the phone's own night mode. */
    private fun isLight(view: View): Boolean {
        try {
            var parent: Any? = view.parent
            var depth = 0
            while (parent is View && depth < 12) {
                val bg = parent.background
                if (bg is ColorDrawable && Color.alpha(bg.color) > 200) {
                    val c = bg.color
                    return (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000 > 140
                }
                parent = parent.parent
                depth++
            }
        } catch (_: Throwable) { }
        return (view.resources.configuration.uiMode and 0x30) != 0x20
    }

    private fun style(view: TextView, light: Boolean, round: Boolean) {
        val bg = GradientDrawable()
        bg.cornerRadius = dp(view.context, 14).toFloat()
        if (round) bg.shape = GradientDrawable.OVAL
        bg.setColor(if (light) Color.argb(34, 60, 64, 72) else Color.argb(48, 255, 255, 255))
        view.background = bg
        view.setTextColor(if (light) Color.rgb(49, 51, 56) else Color.rgb(219, 222, 225))
    }

    private fun chip(context: Context, text: String, size: Float, bold: Boolean): TextView {
        val t = TextView(context)
        t.text = text
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        if (bold) t.setTypeface(t.typeface, android.graphics.Typeface.BOLD)
        t.gravity = Gravity.CENTER
        t.isSingleLine = true
        t.includeFontPadding = false
        t.setPadding(0, 0, 0, 0)
        t.isClickable = true
        return t
    }

    private const val TAG_DL = 0x7e5a5003
    private const val TAG_BESIDE = 0x7e5a5004
    private const val TAG_WATCH = 0x7e5a5005
    private const val PAD_DP = 36

    /**
     * Called at the start of AudioPlayerView.setState: puts the control row under the message and the download arrow
     * next to it once, then refreshes them. Never throws; with the plugin off it removes whatever it added.
     */
    @JvmStatic
    fun attach(view: View?) {
        try {
            if (view !is FrameLayout) return
            if (appContext == null) appContext = view.context?.applicationContext
            val p = prefs()
            var row = view.getTag(TAG) as? LinearLayout
            val dl = view.getTag(TAG_DL) as? TextView
            if (p == null) {
                if (row != null) row.visibility = View.GONE
                if (dl != null) dl.visibility = View.GONE
                if (row != null) padFor(view, false)
                return
            }
            if (row == null) {
                row = build(view) ?: return
                view.setTag(TAG, row)
            }
            refresh(view, row, p)
        } catch (_: Throwable) { }
    }

    /** Room for the row under the bubble, only while something shows there. The original bottom padding is remembered. */
    private fun padFor(view: FrameLayout, show: Boolean) {
        val context = view.context ?: return
        var original = view.getTag(TAG_PAD) as? Int
        if (original == null) { original = view.paddingBottom; view.setTag(TAG_PAD, original) }
        val wanted = original + (if (show) dp(context, PAD_DP) else 0)
        if (view.paddingBottom != wanted) view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, wanted)
    }

    private fun bubbleOf(view: View): View? = fieldOf(fieldOf(view, "binding"), "playerContainer") as? View

    private fun offset(view: View, child: View, horizontal: Boolean): Int {
        var total = 0
        var node: View? = child
        var depth = 0
        while (node != null && node !== view && depth < 8) {
            total += if (horizontal) node.left else node.top
            val up = node.parent
            node = if (up is View) up else null
            depth++
        }
        return if (node === view) total else -1
    }

    /**
     * The arrow goes right after the bubble, so it hugs a short message and a long one alike. When the bubble already
     * fills the width there is no room beside it: the arrow then sits at the right end of the row under it.
     * Returns whether it sits beside the bubble.
     */
    private fun placeArrow(view: FrameLayout, dl: TextView): Boolean {
        val context = view.context
        val size = dp(context, 30)
        val gap = dp(context, 8)
        val bubble = bubbleOf(view)
        val width = view.width
        var beside = true
        var left = 0
        var top = 0
        if (bubble != null && bubble.width > 0 && width > 0) {
            val x = offset(view, bubble, true)
            val y = offset(view, bubble, false)
            if (x >= 0 && y >= 0) {
                left = x + bubble.width + gap
                top = y + (bubble.height - size) / 2
                beside = left + size <= width - view.paddingRight
            }
        }
        val lp = dl.layoutParams as FrameLayout.LayoutParams
        if (beside) {
            if (lp.gravity != (Gravity.TOP or Gravity.LEFT) || lp.leftMargin != left || lp.topMargin != top || lp.bottomMargin != 0) {
                lp.gravity = Gravity.TOP or Gravity.LEFT
                lp.leftMargin = left; lp.topMargin = top; lp.bottomMargin = 0; lp.rightMargin = 0
                dl.layoutParams = lp
            }
        } else {
            val bottom = -dp(context, PAD_DP - 3)
            if (lp.gravity != (Gravity.BOTTOM or Gravity.RIGHT) || lp.bottomMargin != bottom) {
                lp.gravity = Gravity.BOTTOM or Gravity.RIGHT
                lp.leftMargin = 0; lp.topMargin = 0; lp.bottomMargin = bottom; lp.rightMargin = dp(context, 4)
                dl.layoutParams = lp
            }
        }
        return beside
    }

    /** Runs when the bubble or the view gets its size: moves the arrow and the room under the message to match. */
    private fun relayout(view: FrameLayout) {
        try {
            val row = view.getTag(TAG) as? LinearLayout ?: return
            val dl = view.getTag(TAG_DL) as? TextView ?: return
            val showDownload = dl.visibility == View.VISIBLE
            val beside = if (showDownload) placeArrow(view, dl) else true
            padFor(view, row.visibility == View.VISIBLE || (showDownload && !beside))
        } catch (_: Throwable) { }
    }

    private fun build(view: FrameLayout): LinearLayout? {
        val context = view.context ?: return null
        val light = isLight(view)
        // The row and the arrow sit in the bottom padding, which a ViewGroup clips its children to by default: that hid them.
        view.clipToPadding = false
        view.clipChildren = false
        var up = view.parent
        var levels = 0
        while (up is ViewGroup && levels < 3) { up.clipChildren = false; up = up.parent; levels++ }
        val row = LinearLayout(context)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.layoutDirection = View.LAYOUT_DIRECTION_LTR
        val back = chip(context, "-10s", 12f, false)
        val pill = chip(context, "1x", 12f, true)
        val forward = chip(context, "+10s", 12f, false)
        back.tag = "back"; pill.tag = "pill"; forward.tag = "forward"
        style(back, light, false); style(pill, light, false); style(forward, light, false)
        val height = dp(context, 28)
        val gap = dp(context, 6)
        // Fixed sizes: Discord's chat layout does not measure this row again when a label changes, so a label that grows
        // ("1x" to "1.25x") would stay cut at the first width.
        row.addView(back, LinearLayout.LayoutParams(dp(context, 46), height))
        val pillLp = LinearLayout.LayoutParams(dp(context, 52), height)
        pillLp.leftMargin = gap; pillLp.rightMargin = gap
        row.addView(pill, pillLp)
        row.addView(forward, LinearLayout.LayoutParams(dp(context, 46), height))

        pill.setOnClickListener {
            val p = prefs() ?: return@setOnClickListener
            speed = nextSpeed(speed)
            speedFor = call(fieldOf(view, "state"), "getAudioSource")
            applySpeed(speed)
            refresh(view, row, p)
        }
        pill.setOnLongClickListener {
            val p = prefs() ?: return@setOnLongClickListener true
            speed = 1f
            speedFor = call(fieldOf(view, "state"), "getAudioSource")
            applySpeed(speed)
            refresh(view, row, p)
            true
        }
        back.setOnClickListener { val p = prefs(); if (p != null) seekBy(view, -skipSeconds(p) * 1000L) }
        forward.setOnClickListener { val p = prefs(); if (p != null) seekBy(view, skipSeconds(p) * 1000L) }

        // Under the bubble: bottom of the view's content area, moved down by the room added as bottom padding.
        val rowLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, height, Gravity.BOTTOM or Gravity.LEFT)
        rowLp.bottomMargin = -dp(context, PAD_DP - 4)
        view.addView(row, rowLp)

        val dl = chip(context, "\u2193", 17f, true)
        style(dl, light, true)
        dl.setOnClickListener { saveAudio(view, dl) }
        view.setTag(TAG_DL, dl)
        view.addView(dl, FrameLayout.LayoutParams(dp(context, 30), dp(context, 30), Gravity.TOP or Gravity.LEFT))

        // The bubble's size is known only after layout, and changes when the message loads.
        val watcher = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> relayout(view) }
        view.addOnLayoutChangeListener(watcher)
        bubbleOf(view)?.addOnLayoutChangeListener(watcher)
        return row
    }

    /** Saves the original file to Downloads with Android's own downloader, which shows its notification. */
    private fun saveAudio(view: View, button: TextView) {
        try {
            val url = call(fieldOf(view, "state"), "getSourceUrl") as? String ?: return
            val uri = Uri.parse(url)
            if (uri.scheme != "https") return
            var name = uri.lastPathSegment ?: "voice-message.ogg"
            @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN", "CAST_NEVER_SUCCEEDS")
            if ((name as java.lang.String).indexOf(46) < 0) name = name + ".ogg"
            val request = DownloadManager.Request(uri)
            request.setTitle(name)
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            val manager = view.context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return
            manager.enqueue(request)
            button.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            button.text = "\u2713"
            main.postDelayed({ button.text = "\u2193" }, 1500L)
        } catch (_: Throwable) { }
    }

    private fun refresh(view: FrameLayout, row: LinearLayout, p: JSONObject) {
        val current = isCurrent(view)
        val source = call(fieldOf(view, "state"), "getAudioSource")
        // The speed belongs to the message that was set; with "remember" off a new message starts at the default.
        if (current && source != null && speedFor != source) {
            speed = if (p.optBoolean("voiceSpeedRemember", true)) (if (speedFor == null) defaultSpeed(p) else speed) else defaultSpeed(p)
            speedFor = source
            applySpeed(speed)
        } else if (current) {
            applySpeed(speed)
        }
        val minLength = p.optInt("voiceSpeedMinLength", 0)
        val dur = durationOf(view)
        val longEnough = minLength <= 0 || dur >= minLength * 1000L
        val onlyActive = p.optBoolean("voiceSpeedOnlyActive", false)
        val active = if (!onlyActive) true else {
            val playing = current && call(player(), "isPlaying") == true
            val paused = current && longOf(call(player(), "currentPositionMs")) > 0L
            playing || paused
        }
        val showControls = longEnough && active
        val showDownload = p.optBoolean("voiceDownload", false)
        val showSkip = p.optBoolean("voiceSpeedShowSkip", true)
        val seconds = skipSeconds(p)
        var i = 0
        while (i < row.childCount) {
            val child = row.getChildAt(i)
            when (child.tag) {
                "pill" -> (child as TextView).text = label(if (current) speed else if (speedFor == null) defaultSpeed(p) else speed)
                "back" -> { (child as TextView).text = "-" + seconds + "s"; child.visibility = if (showSkip) View.VISIBLE else View.GONE }
                "forward" -> { (child as TextView).text = "+" + seconds + "s"; child.visibility = if (showSkip) View.VISIBLE else View.GONE }
            }
            i++
        }
        row.visibility = if (showControls) View.VISIBLE else View.GONE
        var beside = true
        val dl = view.getTag(TAG_DL) as? TextView
        if (dl != null) {
            dl.visibility = if (showDownload) View.VISIBLE else View.GONE
            if (showDownload) beside = placeArrow(view, dl)
        }
        padFor(view, showControls || (showDownload && !beside))
    }
}
