package com.kevin.bulkuplog

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Hosts the bulkup-log web app. The page stays the single source of truth for the UI and data;
 * this shell adds the notifications that a WebView cannot deliver while the app is closed.
 */
class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pageReady = false
    private var pendingOpenHiit = false

    private val pickFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        fileCallback?.onReceiveValue(uri?.let { arrayOf(it) })
        fileCallback = null
    }

    private val askNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingOpenHiit = intent?.getBooleanExtra("openHiit", false) == true
        // Personal app: lets the saved workout data be inspected and repaired from a PC over USB.
        WebView.setWebContentsDebuggingEnabled(true)
        web = WebView(this)
        // The window draws edge to edge, so keep the page clear of the status bar, the gesture bar
        // and the keyboard; the page itself sees no insets inside a WebView.
        val root = FrameLayout(this).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bg))
            addView(web)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }
        setContentView(root)
        WorkoutReminders.scheduleNext(this)
        GymVisitReminders.scheduleNext(this)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
        }
        web.setBackgroundColor(ContextCompat.getColor(this, R.color.bg))
        web.addJavascriptInterface(NativeBridge(), "BulkupNative")
        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                pageReady = false
            }

            override fun onPageFinished(view: WebView, url: String?) {
                pageReady = true
                openHiitIfRequested()
            }

            // Keep the app's own pages inside; open everything else (YouTube guides, etc.) outside.
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.host == APP_HOST && url.path.orEmpty().startsWith(APP_PATH)) return false
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                pickFile.launch("*/*")
                return true
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })

        if (savedInstanceState != null) web.restoreState(savedInstanceState) else web.loadUrl(APP_URL)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onStart() {
        super.onStart()
        visible = true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("openHiit", false)) {
            pendingOpenHiit = true
            openHiitIfRequested()
        }
    }

    private fun openHiitIfRequested() {
        if (!pageReady || !pendingOpenHiit) return
        pendingOpenHiit = false
        web.evaluateJavascript("if (typeof openHiitFromNative === 'function') openHiitFromNative()", null)
    }

    override fun onResume() {
        super.onResume()
        if (::web.isInitialized) {
            GymVisitReminders.scheduleNext(this)
            web.evaluateJavascript("if (typeof render === 'function') render()", null)
        }
    }

    override fun onStop() {
        visible = false
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    /** Methods the page calls as `window.BulkupNative.*`. They run on a background thread. */
    inner class NativeBridge {
        @JavascriptInterface
        fun workoutRemindersEnabled(): Boolean = WorkoutReminders.isEnabled(this@MainActivity)

        @JavascriptInterface
        fun setWorkoutReminders(enabled: Boolean) {
            WorkoutReminders.setEnabled(this@MainActivity, enabled)
        }

        @JavascriptInterface
        fun notificationsEnabled(): Boolean = WorkoutReminders.notificationsEnabled(this@MainActivity)

        @JavascriptInterface
        fun testWorkoutReminder() {
            WorkoutReminders.showTest(this@MainActivity)
        }

        @JavascriptInterface
        fun gymVisitRemindersEnabled(): Boolean = GymVisitReminders.isEnabled(this@MainActivity)

        @JavascriptInterface
        fun setGymVisitReminders(enabled: Boolean) {
            GymVisitReminders.setEnabled(this@MainActivity, enabled)
        }

        @JavascriptInterface
        fun gymExactAlarmAllowed(): Boolean = GymVisitReminders.exactAlarmAllowed(this@MainActivity)

        @JavascriptInterface
        fun testGymVisitReminder() {
            GymVisitReminders.showTest(this@MainActivity)
        }

        @JavascriptInterface
        fun openGymExactAlarmSettings() {
            runOnUiThread {
                if (Build.VERSION.SDK_INT >= 31) {
                    runCatching {
                        startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                            data = Uri.parse("package:$packageName")
                        })
                    }.onFailure {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.parse("package:$packageName")
                        })
                    }
                }
            }
        }

        @JavascriptInterface
        fun openNotificationSettings() {
            runOnUiThread {
                startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                })
            }
        }

        /** Starts (or restarts) the rest countdown that ends at [endEpochMs] and lasts [totalMs]. */
        @JavascriptInterface
        fun startRest(endEpochMs: Double, totalMs: Double, nextText: String?) {
            RestTimerService.start(this@MainActivity, endEpochMs.toLong(), totalMs.toLong(), nextText)
        }

        @JavascriptInterface
        fun stopRest() {
            RestTimerService.stop(this@MainActivity)
        }

        @JavascriptInterface
        fun hiitState(): String = HiitTimerService.state(this@MainActivity)

        @JavascriptInterface
        fun clearHiitCompletion(id: String) {
            HiitTimerService.clearCompletion(this@MainActivity, id)
        }

        @JavascriptInterface
        fun startHiit(configJson: String) {
            HiitTimerService.start(this@MainActivity, configJson)
        }

        @JavascriptInterface
        fun controlHiit(action: String) {
            HiitTimerService.control(this@MainActivity, action)
        }

        @JavascriptInterface
        fun testHiitCue(sound: Boolean, vibration: Boolean) {
            HiitTimerService.testCue(this@MainActivity, sound, vibration)
        }

        @JavascriptInterface
        fun testHiitVoiceCue(sound: Boolean, vibration: Boolean, voice: Boolean) {
            HiitTimerService.testCue(this@MainActivity, sound, vibration, voice)
        }

        /** Saves a backup file to Downloads; WebView cannot follow `data:` download links. */
        @JavascriptInterface
        fun saveFile(name: String, text: String) {
            val ok = runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                    if (Build.VERSION.SDK_INT >= 29) put(MediaStore.MediaColumns.RELATIVE_PATH, "Download")
                }
                val uri = contentResolver.insert(
                    if (Build.VERSION.SDK_INT >= 29) MediaStore.Downloads.EXTERNAL_CONTENT_URI
                    else MediaStore.Files.getContentUri("external"),
                    values
                ) ?: error("no uri")
                contentResolver.openOutputStream(uri)!!.use { it.write(text.toByteArray()) }
            }.isSuccess
            runOnUiThread {
                Toast.makeText(
                    this@MainActivity,
                    if (ok) "다운로드 폴더에 저장했어요: $name" else "저장하지 못했어요",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    companion object {
        /** True while the page is on screen; it shows its own rest-over alert then. */
        @Volatile
        var visible = false

        private const val APP_HOST = "kevin260705.github.io"
        private const val APP_PATH = "/bulkup-log"
        private const val APP_URL = "https://$APP_HOST$APP_PATH/"
    }
}
