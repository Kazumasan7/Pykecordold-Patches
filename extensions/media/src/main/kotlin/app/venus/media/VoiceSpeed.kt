package app.venus.media

import android.content.Context
import android.graphics.Color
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

    private fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    private fun chip(context: Context, text: String): TextView {
        val t = TextView(context)
        t.text = text
        t.setTextColor(Color.WHITE)
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        t.gravity = Gravity.CENTER
        t.isSingleLine = true
        t.includeFontPadding = false
        t.setPadding(dp(context, 8), dp(context, 3), dp(context, 8), dp(context, 3))
        val bg = GradientDrawable()
        bg.cornerRadius = dp(context, 12).toFloat()
        bg.setColor(Color.argb(170, 30, 31, 34))
        t.background = bg
        return t
    }

    /**
     * Called at the start of AudioPlayerView.setState: puts the controls on the view once, then refreshes them.
     * Never throws; with the plugin off it removes whatever it added.
     */
    @JvmStatic
    fun attach(view: View?) {
        try {
            if (view !is FrameLayout) return
            if (appContext == null) appContext = view.context?.applicationContext
            val p = prefs()
            var row = view.getTag(TAG) as? LinearLayout
            if (p == null) {
                if (row != null) row.visibility = View.GONE
                return
            }
            if (row == null) {
                row = build(view) ?: return
                view.setTag(TAG, row)
            }
            refresh(view, row, p)
        } catch (_: Throwable) { }
    }

    private fun build(view: FrameLayout): LinearLayout? {
        val context = view.context ?: return null
        val row = LinearLayout(context)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        val back = chip(context, "-")
        val pill = chip(context, "1x")
        val forward = chip(context, "+")
        val gap = dp(context, 4)
        // Fixed widths: Discord's chat layout does not measure this row again when a label changes, so a label that grows
        // ("1x" to "1.25x") would stay cut at the first width.
        val backLp = LinearLayout.LayoutParams(dp(context, 46), ViewGroup.LayoutParams.WRAP_CONTENT)
        backLp.leftMargin = gap
        val pillLp = LinearLayout.LayoutParams(dp(context, 52), ViewGroup.LayoutParams.WRAP_CONTENT)
        pillLp.leftMargin = gap
        val forwardLp = LinearLayout.LayoutParams(dp(context, 46), ViewGroup.LayoutParams.WRAP_CONTENT)
        forwardLp.leftMargin = gap
        row.addView(back, backLp)
        row.addView(pill, pillLp)
        row.addView(forward, forwardLp)
        back.tag = "back"; pill.tag = "pill"; forward.tag = "forward"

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

        val params = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.TOP)
        params.topMargin = dp(context, 2)
        params.rightMargin = dp(context, 6)
        view.addView(row, params)
        row.elevation = dp(context, 4).toFloat()
        return row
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
        row.visibility = if (longEnough && active) View.VISIBLE else View.GONE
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
    }
}
