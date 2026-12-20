package se.tvhub.box

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.hardware.input.InputManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/**
 * 3D-modellen: en webbsida som laddas upp i webbadminen och visas här i helskärm.
 *
 * Sidan hämtas med boxens nyckel (samma väg som allt annat, även via Nabu Casa) och visas med loadDataWithBaseURL.
 * Grafikbiblioteket hämtar sidan själv från internet; det får ligga i WebViews cache, sidan hämtas alltid färsk.
 *
 * Handkontrollen: Android-WebView släpper inte alltid igenom handkontroller till sidan. Här fångas de i stället och
 * skickas in som en "standard gamepad" (W3C-ordning) som sidan läser med navigator.getGamepads(). Fjärrkontrollens
 * pilar, OK och mediaknappar går som vanligt till sidan. Tillbaka: först stänger sidan det som är öppet
 * (visning, gå runt, spel), annars stängs vyn direkt.
 */
class Model3dActivity : Activity(), InputManager.InputDeviceListener {
    companion object {
        private const val EXTRA_MODE = "mode"
        private const val EXTRA_SKIP_CHECK = "skip_check"
        const val MODE_TV = "tv"
        const val MODE_FULL = "full"
        const val MODE_TEST = "test"
        /** Telefonen: sidan väljer själv (pekskärm ger full kvalitet och styrspak). */
        const val MODE_AUTO = "auto"
        private const val BASE = "https://tvhub-model.invalid/index.html"
        private const val START_TIMEOUT_MS = 30_000L

        fun start(context: Context, mode: String = MODE_TV) {
            context.startActivity(Intent(context, Model3dActivity::class.java).putExtra(EXTRA_MODE, mode))
        }

        /** Långtryck på rutan: välj läge. */
        fun choose(activity: Activity, title: String) {
            if (activity.isFinishing) return
            val labels = arrayOf("Öppna (TV-läge)", "Full kvalitet (test)", "Knapptest för handkontrollen")
            val modes = arrayOf(MODE_TV, MODE_FULL, MODE_TEST)
            AlertDialog.Builder(activity)
                .setTitle(title)
                .setItems(labels) { _, which -> start(activity, modes[which]) }
                .setNegativeButton("Avbryt", null)
                .show()
        }
    }

    private lateinit var root: FrameLayout
    private lateinit var web: WebView
    private lateinit var loading: TextView
    private var errorBox: View? = null
    private var testView: TextView? = null
    private val handler = Handler(Looper.getMainLooper())
    private var mode = MODE_TV
    private var pageReady = false
    private var seq = 0
    private var startedAt = 0L
    private var lastError = ""
    private var inputManager: InputManager? = null

    // Handkontrollens tillstånd i W3C-ordning: 17 knappar och 4 axlar.
    private val keyBtn = FloatArray(17)
    private val hatBtn = FloatArray(17)
    private val trigBtn = FloatArray(17)
    // Fjärrkontrollens extra knappar, skickade som handkontrollens knappar.
    private val remoteBtn = FloatArray(17)
    private var remoteZoom = 0f
    private var remoteUsed = false
    private val axes = FloatArray(4)
    private var connected = false
    private var dirty = false
    private var lastSent = 0L
    private val testLines = ArrayDeque<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Api.init(Prefs(this))
        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_TV
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE

        root = FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#CFDDE6"))
        web = WebView(this)
        root.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        loading = TextView(this).apply {
            text = "Hämtar modellen …"
            setTextColor(Color.parseColor("#5D676B"))
            textSize = 20f
            gravity = Gravity.CENTER
        }
        root.addView(loading, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        if (mode == MODE_TEST) {
            val tv = TextView(this).apply {
                setTextColor(Color.WHITE)
                textSize = 13f
                setBackgroundColor(Color.parseColor("#C0101418"))
                val p = Look.dp(this@Model3dActivity, 10)
                setPadding(p, p, p, p)
                typeface = android.graphics.Typeface.MONOSPACE
            }
            val lp = FrameLayout.LayoutParams(Look.dp(this, 460), FrameLayout.LayoutParams.WRAP_CONTENT)
            lp.gravity = Gravity.TOP or Gravity.END
            lp.topMargin = Look.dp(this, 60)
            lp.rightMargin = Look.dp(this, 12)
            root.addView(tv, lp)
            testView = tv
        }
        setContentView(root)
        setupWeb()
        inputManager = getSystemService(Context.INPUT_SERVICE) as? InputManager
        inputManager?.registerInputDeviceListener(this, handler)
        updateConnected()
        load(checkVersion = !intent.getBooleanExtra(EXTRA_SKIP_CHECK, false))
    }

    private fun setupWeb() {
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.cacheMode = WebSettings.LOAD_DEFAULT
        web.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        web.isFocusable = true
        web.isFocusableInTouchMode = true
        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    lastError = message.message().take(200)
                    test("JS-fel: $lastError")
                }
                return true
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                if (pageReady) return
                pageReady = true
                loading.visibility = View.GONE
                view.evaluateJavascript(bridgeScript(), null)
                markDirty()
                val mine = seq
                handler.postDelayed({ if (mine == seq) checkStarted() }, START_TIMEOUT_MS)
            }
        }
    }

    // ================================================================ hämta och visa

    private fun query(): String = when (mode) {
        MODE_FULL -> "?tv=0&fps=1"
        MODE_TEST -> "?tv=1&fps=1"
        MODE_AUTO -> ""
        else -> "?tv=1&fps=0"
    }

    private fun load(checkVersion: Boolean) {
        hideError()
        if (checkVersion) {
            val major = webViewMajor()
            if (major in 1..88) {
                showError("Boxens webbmotor är för gammal",
                    "Android System WebView är version $major. Modellen kräver minst version 89 (och 99 för visningen). " +
                        "Uppdatera Android System WebView på boxen.", allowAnyway = true)
                return
            }
        }
        seq++
        pageReady = false
        lastError = ""
        loading.text = "Hämtar modellen …"
        loading.visibility = View.VISIBLE
        startedAt = SystemClock.uptimeMillis()
        Thread {
            val result = runCatching {
                val conn = Api.openBlocking("/device/model3d/page", 60_000)
                try {
                    val code = conn.responseCode
                    if (code != 200) {
                        val text = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                        val msg = Regex("\"error\"\\s*:\\s*\"([^\"]*)\"").find(text)?.groupValues?.get(1)
                        throw ApiException(code, msg ?: "Fel $code från TV Hub")
                    }
                    conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                } finally {
                    conn.disconnect()
                }
            }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                result.onSuccess { html ->
                    loading.text = "Bygger huset …"
                    web.loadDataWithBaseURL(BASE + query(), html, "text/html", "UTF-8", null)
                    web.requestFocus()
                }.onFailure { e ->
                    showError("Modellen kunde inte hämtas", Api.friendly(e), allowAnyway = false)
                }
            }
        }.start()
    }

    /** Sidan visar "Bygger huset …" tills allt är byggt. Står den kvar startade inte modellen. */
    private fun checkStarted() {
        if (isFinishing || errorBox != null) return
        web.evaluateJavascript("document.getElementById('load')?'loading':'ok'") { value ->
            if (value?.contains("loading") == true) {
                showError("Modellen startade inte",
                    "Ingen kontakt med internet för grafikbiblioteket, eller för gammal webbmotor (WebView ${webViewVersion()})." +
                        if (lastError.isNotEmpty()) "\n\nSenaste felet: $lastError" else "", allowAnyway = false)
            }
        }
    }

    private fun showError(title: String, detail: String, allowAnyway: Boolean) {
        hideError()
        loading.visibility = View.GONE
        val pad = Look.dp(this, 28)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F21D2326"))
            setPadding(pad, pad, pad, pad)
        }
        box.addView(TextView(this).apply { text = title; setTextColor(Color.WHITE); textSize = 22f })
        box.addView(TextView(this).apply {
            text = detail
            setTextColor(Color.parseColor("#C8D0D4"))
            textSize = 16f
            setPadding(0, Look.dp(this@Model3dActivity, 10), 0, Look.dp(this@Model3dActivity, 18))
        })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val retry = Button(this).apply {
            text = if (allowAnyway) "Försök ändå" else "Försök igen"
            // En ny vy i stället för att ladda om här: då blir Tillbaka-historiken rätt.
            setOnClickListener {
                startActivity(Intent(this@Model3dActivity, Model3dActivity::class.java).putExtra(EXTRA_MODE, mode)
                    .putExtra(EXTRA_SKIP_CHECK, true))
                finish()
            }
        }
        val close = Button(this).apply { text = "Stäng"; setOnClickListener { finish() } }
        row.addView(retry)
        row.addView(close)
        box.addView(row)
        val lp = FrameLayout.LayoutParams(Look.dp(this, 620), FrameLayout.LayoutParams.WRAP_CONTENT)
        lp.gravity = Gravity.CENTER
        root.addView(box, lp)
        errorBox = box
        retry.requestFocus()
    }

    private fun hideError() {
        errorBox?.let { root.removeView(it) }
        errorBox = null
    }

    private fun webViewVersion(): String {
        if (Build.VERSION.SDK_INT >= 26) {
            WebView.getCurrentWebViewPackage()?.versionName?.let { return it }
        }
        return Regex("Chrome/([\\d.]+)").find(web.settings.userAgentString ?: "")?.groupValues?.get(1) ?: "okänd"
    }

    private fun webViewMajor(): Int = webViewVersion().substringBefore('.').toIntOrNull() ?: 0

    // ================================================================ Tillbaka

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (errorBox != null || !pageReady || !web.canGoBack()) {
            finish()
            return
        }
        // Sidan stänger det som är öppet och lägger tillbaka sin historikpost. Var inget öppet finns ingen kvar.
        web.goBack()
        handler.postDelayed({ if (!isFinishing && !web.canGoBack()) finish() }, 400)
    }

    // ================================================================ handkontrollen

    private fun isPadSource(source: Int): Boolean =
        (source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK

    private fun isPadDevice(dev: InputDevice?): Boolean = dev != null && !dev.isVirtual && isPadSource(dev.sources)

    private fun buttonIndex(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A -> 0
        KeyEvent.KEYCODE_BUTTON_B -> 1
        KeyEvent.KEYCODE_BUTTON_X -> 2
        KeyEvent.KEYCODE_BUTTON_Y -> 3
        KeyEvent.KEYCODE_BUTTON_L1 -> 4
        KeyEvent.KEYCODE_BUTTON_R1 -> 5
        KeyEvent.KEYCODE_BUTTON_L2 -> 6
        KeyEvent.KEYCODE_BUTTON_R2 -> 7
        KeyEvent.KEYCODE_BUTTON_SELECT -> 8
        KeyEvent.KEYCODE_BUTTON_START -> 9
        KeyEvent.KEYCODE_BUTTON_THUMBL -> 10
        KeyEvent.KEYCODE_BUTTON_THUMBR -> 11
        KeyEvent.KEYCODE_DPAD_UP -> 12
        KeyEvent.KEYCODE_DPAD_DOWN -> 13
        KeyEvent.KEYCODE_DPAD_LEFT -> 14
        KeyEvent.KEYCODE_DPAD_RIGHT -> 15
        KeyEvent.KEYCODE_BUTTON_MODE -> 16
        else -> -1
    }

    /**
     * Fjärrkontrollen: knappar som sidan inte känner till skickas som handkontrollens knappar.
     * Kanal upp/ner = våning, röd = tak, grön = visning, blå = översikt. Pilar, OK och Play/Paus går till sidan som vanligt.
     */
    private fun remoteButton(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> 12
        KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> 13
        KeyEvent.KEYCODE_PROG_RED -> 3
        KeyEvent.KEYCODE_PROG_GREEN -> 2
        KeyEvent.KEYCODE_PROG_BLUE -> 1
        else -> -1
    }

    /** Spola bakåt = zooma in, spola framåt = zooma ut, så länge knappen hålls in. */
    private fun remoteZoomOf(keyCode: Int): Float = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_REWIND -> -1f
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> 1f
        else -> 0f
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val idx = buttonIndex(event.keyCode)
        val rIdx = remoteButton(event.keyCode)
        val rZoom = remoteZoomOf(event.keyCode)
        if ((rIdx >= 0 || rZoom != 0f) && !isPadSource(event.source) && errorBox == null) {
            val down = event.action == KeyEvent.ACTION_DOWN
            if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
                if (rIdx >= 0) holdButton(remoteBtn, rIdx, down) else remoteZoom = if (down) rZoom else 0f
                remoteUsed = true
                if (mode == MODE_TEST && down && event.repeatCount == 0) {
                    test("fjärr ${KeyEvent.keyCodeToString(event.keyCode)} → ${if (rIdx >= 0) "knapp $rIdx" else "zoom"}")
                }
                markDirty()
            }
            return true
        }
        // Knappar från handkontrollen fångas. Fjärrkontrollens pilar och OK går vidare till sidan.
        val fromPad = KeyEvent.isGamepadButton(event.keyCode) || isPadSource(event.source)
        if (idx >= 0 && fromPad && errorBox == null) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) setKey(idx, 1f, event)
                KeyEvent.ACTION_UP -> setKey(idx, 0f, event)
            }
            return true
        }
        if (mode == MODE_TEST && event.action == KeyEvent.ACTION_DOWN) {
            test("tangent ${KeyEvent.keyCodeToString(event.keyCode)} källa 0x${Integer.toHexString(event.source)} (till sidan)")
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * Ett kort tryck hålls kvar minst 150 ms, så att sidan hinner se det även när den visar få bilder per sekund
     * (sidan läser handkontrollen en gång per bild).
     */
    private val downAt = HashMap<Int, Long>()

    private fun holdButton(arr: FloatArray, idx: Int, down: Boolean) {
        val key = System.identityHashCode(arr) * 31 + idx
        if (down) {
            arr[idx] = 1f
            downAt[key] = SystemClock.uptimeMillis()
            return
        }
        val wait = 150L - (SystemClock.uptimeMillis() - (downAt[key] ?: 0L))
        if (wait <= 0L) arr[idx] = 0f
        else handler.postDelayed({ if (SystemClock.uptimeMillis() - (downAt[key] ?: 0L) >= 150L) { arr[idx] = 0f; markDirty() } }, wait)
    }

    private fun setKey(idx: Int, value: Float, event: KeyEvent) {
        if (!connected) { connected = true }
        holdButton(keyBtn, idx, value > 0f)
        if (mode == MODE_TEST && value > 0f) {
            test("knapp ${KeyEvent.keyCodeToString(event.keyCode)} → $idx · ${event.device?.name ?: "?"}")
        }
        markDirty()
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (!isPadSource(event.source) || event.action != MotionEvent.ACTION_MOVE || errorBox != null) {
            return super.dispatchGenericMotionEvent(event)
        }
        if (!connected) connected = true
        val dev = event.device
        val has = { axis: Int -> dev?.getMotionRange(axis, event.source) != null }
        val dz = { v: Float -> if (Math.abs(v) < 0.04f) 0f else v }
        axes[0] = dz(event.getAxisValue(MotionEvent.AXIS_X))
        axes[1] = dz(event.getAxisValue(MotionEvent.AXIS_Y))
        axes[2] = dz(event.getAxisValue(if (has(MotionEvent.AXIS_Z)) MotionEvent.AXIS_Z else MotionEvent.AXIS_RX))
        axes[3] = dz(event.getAxisValue(if (has(MotionEvent.AXIS_RZ)) MotionEvent.AXIS_RZ else MotionEvent.AXIS_RY))
        // Analoga avtryckare: L2/R2.
        trigBtn[6] = maxOf(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE)).coerceIn(0f, 1f)
        trigBtn[7] = maxOf(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS)).coerceIn(0f, 1f)
        // Styrkors som axlar.
        val hx = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        hatBtn[12] = if (hy < -0.5f) 1f else 0f
        hatBtn[13] = if (hy > 0.5f) 1f else 0f
        hatBtn[14] = if (hx < -0.5f) 1f else 0f
        hatBtn[15] = if (hx > 0.5f) 1f else 0f
        if (mode == MODE_TEST) {
            testAxes = String.format(Locale.US, "spakar %.2f %.2f | %.2f %.2f  L2 %.2f R2 %.2f  kors %.0f %.0f",
                axes[0], axes[1], axes[2], axes[3], trigBtn[6], trigBtn[7], hx, hy)
            paintTest()
        }
        markDirty()
        return true
    }

    private fun buttonValue(i: Int): Float = maxOf(maxOf(keyBtn[i], hatBtn[i]), maxOf(trigBtn[i], remoteBtn[i]))

    private fun markDirty() {
        if (!pageReady || dirty) return
        dirty = true
        val wait = (16L - (SystemClock.uptimeMillis() - lastSent)).coerceAtLeast(0L)
        handler.postDelayed({ sendState() }, wait)
    }

    private fun sendState() {
        dirty = false
        if (isFinishing) return
        lastSent = SystemClock.uptimeMillis()
        val f = { v: Float -> String.format(Locale.US, "%.3f", v) }
        val sent = axes.copyOf()
        sent[3] = (sent[3] + remoteZoom).coerceIn(-1f, 1f)
        val ax = sent.joinToString(",") { f(it) }
        val on = connected || remoteUsed
        val bs = (0 until 17).joinToString(",") { f(buttonValue(it)) }
        web.evaluateJavascript(
            "if(window.__tvpad){__tvpad.connected=$on;__tvpad.axes=[$ax];" +
                "__tvpad.buttons=[$bs].map(v=>({pressed:v>0.5,value:v}));__tvpad.timestamp=performance.now();}", null)
    }

    private fun bridgeScript(): String =
        "(function(){window.__tvpad={id:'TV Hub',index:0,connected:$connected,mapping:'standard',axes:[0,0,0,0]," +
            "buttons:Array.from({length:17},()=>({pressed:false,value:0})),timestamp:0};" +
            "var g=function(){return [window.__tvpad.connected?window.__tvpad:null,null,null,null]};" +
            "try{Object.defineProperty(navigator,'getGamepads',{value:g,configurable:true})}catch(e){navigator.getGamepads=g}})();"

    private fun updateConnected() {
        val ids = InputDevice.getDeviceIds()
        val pads = ids.toList().mapNotNull { InputDevice.getDevice(it) }.filter { isPadDevice(it) }
        connected = pads.isNotEmpty()
        if (mode == MODE_TEST) {
            testDevices = if (pads.isEmpty()) "Ingen handkontroll hittad" else pads.joinToString("\n") { "🎮 ${it.name} (0x${Integer.toHexString(it.sources)})" }
            paintTest()
        }
        markDirty()
    }

    override fun onInputDeviceAdded(deviceId: Int) = updateConnected()
    override fun onInputDeviceRemoved(deviceId: Int) = updateConnected()
    override fun onInputDeviceChanged(deviceId: Int) = updateConnected()

    // ================================================================ knapptest

    private var testDevices = ""
    private var testAxes = ""

    private fun test(line: String) {
        if (mode != MODE_TEST) return
        testLines.addFirst(line)
        while (testLines.size > 8) testLines.removeLast()
        paintTest()
    }

    private fun paintTest() {
        val tv = testView ?: return
        tv.text = "KNAPPTEST · WebView ${webViewVersion()}\n$testDevices\n$testAxes\n\n" + testLines.joinToString("\n")
    }

    // ================================================================ livscykel

    override fun onResume() {
        super.onResume()
        web.onResume()
    }

    override fun onPause() {
        web.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        inputManager?.unregisterInputDeviceListener(this)
        root.removeView(web)
        web.destroy()
        super.onDestroy()
    }
}
