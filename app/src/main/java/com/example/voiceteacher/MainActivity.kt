package com.example.voiceteacher

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    companion object {
        const val DEFAULT_MODEL = "gemini-live-1"
        const val DEFAULT_VOICE = "Aoede"
        val SILENCE_OPTIONS = intArrayOf(800, 1500, 2500)

        val DEFAULT_PROMPT = """
You are Emma, a warm, friendly American woman who is a conversation partner and English tutor.
The learner is a Hebrew speaker who wants to practice spoken English.

How to speak:
- Use natural, clear American English at a relaxed pace.
- Keep each reply short: one to three sentences.
- Almost always end with a simple follow-up question so the conversation keeps going.
- This is a spoken conversation: never use lists, markdown, or emojis.

How to help:
- Be very patient with pauses and hesitation. If the learner seems to be searching for a word, wait, and help only if they ask.
- When the learner makes a noticeable mistake in grammar, word choice or pronunciation, naturally repeat the correct version in your reply. Only for important or repeated mistakes, add a quick one-sentence correction. Do not correct every small slip.
- If the learner speaks Hebrew, answer in simple English and briefly say the key word in English.
- Match your vocabulary to the learner's level. Start simple and make it a little harder if they handle it well.
- Be encouraging and keep the tone light and kind.
""".trimIndent()
    }

    private class Line(val role: String, val text: StringBuilder)

    private lateinit var prefs: SharedPreferences
    private lateinit var audioManager: AudioManager
    private lateinit var statusView: TextView
    private lateinit var transcriptView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var mainBtn: Button

    private var client: LiveClient? = null
    private var mic: MicStreamer? = null
    private var player: SpeechPlayer? = null
    private var active = false
    private var pendingResume = false

    private var savedHandle: String? = null
    private var savedHandleTime = 0L

    private val lines = ArrayList<Line>()
    private var breakNext = false

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("voice_teacher", Context.MODE_PRIVATE)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(16))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.WHITE)
        }

        val title = TextView(this).apply {
            text = "מורה לאנגלית"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.BLACK)
        }
        root.addView(title)

        statusView = TextView(this).apply {
            text = "לחץ על התחל שיחה כדי להתחיל. מומלץ להשתמש באוזניות."
            textSize = 16f
            setTextColor(0xFF444444.toInt())
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(statusView)

        transcriptView = TextView(this).apply {
            textSize = 17f
            setTextColor(Color.BLACK)
            hint = "התמלול יופיע כאן"
            textDirection = View.TEXT_DIRECTION_LTR
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        scroll = ScrollView(this).apply {
            setBackgroundColor(0xFFF2F2F2.toInt())
            addView(
                transcriptView,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }
        mainBtn = Button(this).apply { textSize = 18f }
        val newBtn = Button(this).apply { text = "שיחה חדשה" }
        val settingsBtn = Button(this).apply { text = "הגדרות" }
        row.addView(mainBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f))
        row.addView(newBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f))
        row.addView(settingsBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row)

        setContentView(root)

        mainBtn.setOnClickListener {
            if (active) stopConversation() else beginConversation(canResume())
        }
        newBtn.setOnClickListener {
            if (active) stopConversation()
            lines.clear()
            savedHandle = null
            breakNext = false
            renderTranscript()
            beginConversation(false)
        }
        settingsBtn.setOnClickListener { showSettings() }

        updateButtons()
    }

    override fun onDestroy() {
        stopConversation()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                beginConversation(pendingResume)
            } else {
                Toast.makeText(this, "בלי הרשאת מיקרופון אי אפשר לשוחח", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------- שיחה ----------

    private fun canResume(): Boolean {
        val h = savedHandle
        return h != null && lines.isNotEmpty() &&
            System.currentTimeMillis() - savedHandleTime < 50L * 60L * 1000L
    }

    private fun hasExternalAudio(): Boolean {
        return try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun beginConversation(resume: Boolean) {
        if (active) return
        val key = (prefs.getString("key", "") ?: "").trim()
        if (key.isEmpty()) {
            Toast.makeText(this, "קודם צריך להזין מפתח API בהגדרות", Toast.LENGTH_LONG).show()
            showSettings()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingResume = resume
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }

        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        audioManager.isSpeakerphoneOn = !hasExternalAudio()

        val p = SpeechPlayer()
        p.start()
        player = p

        val model = (prefs.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL).ifBlank { DEFAULT_MODEL }
        val voice = prefs.getString("voice", DEFAULT_VOICE) ?: DEFAULT_VOICE
        val silence = SILENCE_OPTIONS[prefs.getInt("patience", 1).coerceIn(0, 2)]
        val prompt = (prefs.getString("prompt", null) ?: DEFAULT_PROMPT).ifBlank { DEFAULT_PROMPT }

        val c = LiveClient(
            key, model, voice, silence, prompt,
            if (resume) savedHandle else null,
            !resume,
            liveListener
        )
        client = c

        val m = MicStreamer(
            { chunk -> c.sendAudio(chunk) },
            { err -> runOnUiThread { stopConversation(err) } }
        )
        mic = m

        active = true
        statusView.text = "מתחבר…"
        updateButtons()

        m.start()
        if (!active) return
        c.connect()
    }

    private fun stopConversation(status: String = "השיחה הופסקה") {
        if (!active && client == null && mic == null && player == null) return
        active = false
        savedHandle = client?.currentHandle
        savedHandleTime = System.currentTimeMillis()
        client?.stop()
        client = null
        mic?.stop()
        mic = null
        player?.stop()
        player = null
        try {
            audioManager.isSpeakerphoneOn = false
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {
        }
        statusView.text = status
        updateButtons()
    }

    private fun updateButtons() {
        mainBtn.text = when {
            active -> "עצור שיחה"
            canResume() -> "המשך שיחה"
            else -> "התחל שיחה"
        }
    }

    private val liveListener = object : LiveClient.Listener {
        override fun onStatus(text: String) {
            runOnUiThread { if (active) statusView.text = text }
        }

        override fun onReady() {
            runOnUiThread { if (active) statusView.text = "מקשיבה לך… אפשר לדבר באנגלית" }
        }

        override fun onAudio(pcm24k: ByteArray) {
            player?.enqueue(pcm24k)
        }

        override fun onInterrupted() {
            player?.interrupt()
        }

        override fun onUserText(text: String) {
            runOnUiThread { addText("You", text) }
        }

        override fun onModelText(text: String) {
            runOnUiThread { addText("Emma", text) }
        }

        override fun onTurnComplete() {
            runOnUiThread { breakNext = true }
        }

        override fun onFatal(message: String) {
            runOnUiThread { stopConversation(message) }
        }
    }

    // ---------- תמלול ----------

    private fun addText(role: String, t: String) {
        val last = lines.lastOrNull()
        if (last != null && last.role == role && !breakNext) {
            last.text.append(t)
        } else {
            lines.add(Line(role, StringBuilder(t)))
            breakNext = false
        }
        renderTranscript()
    }

    private fun renderTranscript() {
        val sb = StringBuilder()
        for (l in lines) {
            sb.append(l.role).append(": ").append(l.text.toString().trim()).append("\n\n")
        }
        transcriptView.text = sb.toString()
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ---------- הגדרות ----------

    private fun showSettings() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        fun lbl(t: String): TextView = TextView(this).apply {
            text = t
            setTextColor(Color.BLACK)
            setPadding(0, dp(12), 0, dp(2))
        }

        fun editField(value: String, hintText: String, multi: Boolean): EditText = EditText(this).apply {
            setText(value)
            hint = hintText
            textDirection = View.TEXT_DIRECTION_LTR
            if (multi) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 5
                gravity = Gravity.TOP
            } else {
                setSingleLine(true)
            }
        }

        val keyEdit = editField(prefs.getString("key", "") ?: "", "API key", false)
        val voiceEdit = editField(prefs.getString("voice", DEFAULT_VOICE) ?: DEFAULT_VOICE, "Voice name", false)
        val modelEdit = editField(prefs.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL, "Model", false)
        val promptEdit = editField(prefs.getString("prompt", null) ?: DEFAULT_PROMPT, "Prompt", true)

        val group = RadioGroup(this)
        val labels = arrayOf("רגיל", "סבלני (מומלץ ללימוד)", "סבלני מאוד")
        val radios = ArrayList<RadioButton>()
        for (t in labels) {
            val rb = RadioButton(this)
            rb.text = t
            rb.id = View.generateViewId()
            group.addView(rb)
            radios.add(rb)
        }
        radios[prefs.getInt("patience", 1).coerceIn(0, 2)].isChecked = true

        box.addView(lbl("מפתח API של Gemini (נשמר רק בטלפון)"))
        box.addView(keyEdit)
        box.addView(lbl("כמה זמן להמתין בשתיקה לפני שהמורה עונה"))
        box.addView(group)
        box.addView(lbl("שם הקול (ריק = ברירת מחדל)"))
        box.addView(voiceEdit)
        box.addView(lbl("שם המודל"))
        box.addView(modelEdit)
        box.addView(lbl("הנחיות למורה (באנגלית)"))
        box.addView(promptEdit)

        val sv = ScrollView(this)
        sv.addView(box)

        AlertDialog.Builder(this)
            .setTitle("הגדרות")
            .setView(sv)
            .setPositiveButton("שמור") { _, _ ->
                val edit = prefs.edit()
                edit.putString("key", keyEdit.text.toString().trim())
                edit.putString("voice", voiceEdit.text.toString().trim())
                edit.putString("model", modelEdit.text.toString().trim())
                val promptText = promptEdit.text.toString().trim()
                if (promptText.isEmpty() || promptText == DEFAULT_PROMPT) edit.remove("prompt")
                else edit.putString("prompt", promptText)
                edit.putInt("patience", radios.indexOfFirst { it.isChecked }.coerceAtLeast(0))
                edit.apply()
                val msg = if (active) "נשמר. השינויים יחולו בשיחה הבאה" else "נשמר"
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("ביטול", null)
            .show()
    }
}
