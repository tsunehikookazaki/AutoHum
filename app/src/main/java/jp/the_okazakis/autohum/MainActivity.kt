package jp.the_okazakis.autohum

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Service
import android.app.PendingIntent
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.os.IBinder
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Notification
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Build
import android.view.WindowInsets
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.*
import android.text.InputType
import android.util.Base64
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.security.MessageDigest
import java.security.SecureRandom
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.spec.IvParameterSpec
import java.util.concurrent.Executors
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import java.util.Locale

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("AutoHumPrefs", MODE_PRIVATE) }
    private lateinit var tempText: TextView
    private lateinit var humidityText: TextView
    private lateinit var powerText: TextView
    private lateinit var statusText: TextView
    private lateinit var modeGroup: RadioGroup
    private lateinit var onThreshold: EditText
    private lateinit var offThreshold: EditText
    private lateinit var tokenField: EditText
    private lateinit var secretField: EditText
    private lateinit var tapoIpField: EditText
    private lateinit var tapoEmailField: EditText
    private lateinit var tapoPasswordField: EditText
    private var tapoPasswordIsMask = false
    private lateinit var tapoStatusView: TextView
    private lateinit var tapoPowerView: TextView
    private lateinit var tapoSwitchStateView: TextView
    private lateinit var waterEmptyThresholdField: EditText
    private lateinit var waterEmptyDurationField: EditText
    private lateinit var waterEmptySettingView: TextView
    private lateinit var waterMonitorStatusView: TextView
    private var waterMonitorRunning = false
    private var lowPowerSinceMs: Long? = null
    private var lowPowerSampleCount = 0
    private val waterMonitorHandler = Handler(Looper.getMainLooper())
    private val waterMonitorIntervalMs = 30_000L
    private var waterEmptyShutdownIssued = false
    private lateinit var humidityControlStatusView: TextView
    private lateinit var retryConnectionButton: Button
    private lateinit var stopAutoHumButton: Button
    private var autoHumStopped = false
    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { stopAutoHum("通知から停止") }
    }
    private var humidityControlRunning = false
    private var waterEmptyAlertIssued = false
    private var communicationAlertIssued = false
    private var manualTapoStop = false
    private val notificationChannelId = "autohum_alerts"
    private val notificationPermissionRequest = 4102
    private var tts: TextToSpeech? = null
    private var startupInProgress = false
    private lateinit var alert1Field: EditText
    private lateinit var alert2Field: EditText
    private val humidityControlHandler = Handler(Looper.getMainLooper())
    private val manualStopHandler = Handler(Looper.getMainLooper())
    private val reconnectHandler = Handler(Looper.getMainLooper())
    private var consecutiveCommunicationFailures = 0
    private var reconnectScheduled = false
    private val reconnectIntervalMs = 30_000L
    private val humidityControlIntervalMs = 60_000L

    private data class KlapSession(
        val key: ByteArray,
        val ivPrefix: ByteArray,
        val signatureKey: ByteArray,
        var sequence: Int,
        val cookie: String
    )
    private var mode = "AUTO"
    private var lastPowerOn = false
    private val networkExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var selectedMeterId: String? = null
    private var showingSettings = false
    private lateinit var rootPage: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mode = prefs.getString("mode", "AUTO") ?: "AUTO"
        lastPowerOn = prefs.getBoolean("lastPowerOn", false)
        prefs.edit().putString("water_empty_threshold_w", prefs.getString("water_empty_threshold_w", "10"))
            .putString("water_empty_duration_min", prefs.getString("water_empty_duration_min", "2"))
            .putInt("onThreshold", prefs.getInt("onThreshold", 40))
            .putInt("offThreshold", prefs.getInt("offThreshold", 60)).apply()
        selectedMeterId = prefs.getString("selected_meter_id", null)
        // 旧バージョンの安全ロック設定は使用しない。
        prefs.edit().remove("water_empty_safety_lock").apply()
        autoHumStopped = false
        prefs.edit().putBoolean("autohum_stopped", false).apply()
        buildScreen()
        renderDemoState()
        if (!autoHumStopped) startAutoHumForegroundService()
        registerStopReceiver()
        createAlertNotificationChannel()
        requestAlertNotificationPermissionIfNeeded()
        tts = TextToSpeech(this) { result ->
            if (result == TextToSpeech.SUCCESS) tts?.language = Locale.JAPAN
        }
        // アプリ起動時に自動接続・自動制御を開始
        mainHandler.postDelayed({ startAutomaticStartup() }, 500)
    }

    private fun startAutoHumForegroundService() {
        val intent = Intent(this, AutoHumForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerStopReceiver() {
        val filter = IntentFilter(AutoHumForegroundService.ACTION_STOP_BROADCAST)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stopReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(stopReceiver, filter)
        }
    }

    private fun stopAutoHum(reason: String) {
        if (autoHumStopped) return
        autoHumStopped = true
        prefs.edit().putBoolean("autohum_stopped", true).apply()
        waterMonitorRunning = false
        humidityControlRunning = false
        reconnectScheduled = false
        waterMonitorHandler.removeCallbacksAndMessages(null)
        humidityControlHandler.removeCallbacksAndMessages(null)
        reconnectHandler.removeCallbacksAndMessages(null)
        manualStopHandler.removeCallbacksAndMessages(null)
        mainHandler.removeCallbacksAndMessages(null)
        tts?.stop()
        stopService(Intent(this, AutoHumForegroundService::class.java))
        if (::statusText.isInitialized) statusText.text = "SwitchBot：停止中"
        if (::tapoStatusView.isInitialized) tapoStatusView.text = "Tapo接続状態：停止中"
        if (::humidityControlStatusView.isInitialized) humidityControlStatusView.text = "AutoHum：停止中（$reason）"
        if (::waterMonitorStatusView.isInitialized) waterMonitorStatusView.text = "水切れ監視：停止中"
        if (::stopAutoHumButton.isInitialized) stopAutoHumButton.text = "AutoHum停止中"
        if (::retryConnectionButton.isInitialized) {
            retryConnectionButton.isEnabled = true
            updateRetryButtonColor(false)
        }
        Toast.makeText(this, "AutoHumを停止しました", Toast.LENGTH_SHORT).show()
    }

    private fun buildScreen() { buildMainScreen() }

    private fun buildMainScreen() {
        showingSettings = false
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFFAF7FC.toInt())
        }

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF6200EE.toInt())
            setPadding(dp(14), dp(10), dp(8), dp(10))
        }
        val titleText = getString(R.string.app_title, getString(R.string.app_name), getString(R.string.app_version))
        top.addView(label(titleText, 22, true).apply { setTextColor(0xFFFFFFFF.toInt()) }, LinearLayout.LayoutParams(0, -2, 1f))
        val menuButton = Button(this).apply {
            text = "⋮"; textSize = 24f; minWidth = dp(48); isAllCaps = false
            setTextColor(0xFFFFFFFF.toInt())
            background = roundedBackground(0xFF6200EE.toInt())
            setOnClickListener { showSettingsMenu(this) }
        }
        top.addView(menuButton)
        rootLayout.addView(top)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        rootPage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 18, 20, 24)
            setBackgroundColor(0xFFFAF7FC.toInt())
        }
        scroll.addView(rootPage)
        rootLayout.addView(scroll)

        applySystemBarInsets(scroll, top)
        setContentView(rootLayout)
        configureSystemBars()

        rootPage.addView(label("加湿器自動管理", 13, false))
        val readings = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tempText = metricCard("温度", "--.- ℃")
        humidityText = metricCard("湿度", "-- %")
        readings.addView(tempText, LinearLayout.LayoutParams(0, dp(104), 1f).apply { marginEnd = dp(8) })
        readings.addView(humidityText, LinearLayout.LayoutParams(0, dp(104), 1f))
        rootPage.addView(readings)
        rootPage.addView(section("運転モード"))
        modeGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val auto = RadioButton(this).apply { id = View.generateViewId(); text = "自動（湿度で制御）"; tag = "AUTO" }
        val forceOn = RadioButton(this).apply { id = View.generateViewId(); text = "強制ON"; tag = "FORCE_ON" }
        val forceOff = RadioButton(this).apply { id = View.generateViewId(); text = "強制OFF"; tag = "FORCE_OFF" }
        modeGroup.addView(auto); modeGroup.addView(forceOn); modeGroup.addView(forceOff)
        modeGroup.setOnCheckedChangeListener { group, checked ->
            val selected = group.findViewById<RadioButton>(checked) ?: return@setOnCheckedChangeListener
            mode = selected.tag.toString(); prefs.edit().putString("mode", mode).apply()
            if (::statusText.isInitialized) statusText.text = "運転モード：${modeLabel(mode)}"
        }
        rootPage.addView(modeGroup)
        when(mode) { "FORCE_ON" -> forceOn.isChecked = true; "FORCE_OFF" -> forceOff.isChecked = true; else -> auto.isChecked = true }
        rootPage.addView(section("機器の状態"))
        powerText = label("Tapo P110M：未接続", 16, true)
        statusText = label("SwitchBot：温湿度計未選択", 14, false)
        tapoStatusView = label("Tapo接続状態：未確認", 14, false)
        tapoSwitchStateView = label("Tapo電源状態：不明", 14, true)
        tapoPowerView = label("瞬間消費電力：-- W", 14, false)
        rootPage.addView(powerText); rootPage.addView(tapoStatusView); rootPage.addView(tapoSwitchStateView); rootPage.addView(tapoPowerView); rootPage.addView(statusText)
        rootPage.addView(section("湿度自動制御"))
        retryConnectionButton = actionButton("接続・制御を再試行") {
            autoHumStopped = false
            startupInProgress = false
            prefs.edit().putBoolean("autohum_stopped", false).apply()
            if (::stopAutoHumButton.isInitialized) stopAutoHumButton.text = "AutoHumを停止"
            updateRetryButtonColor(false)
            startAutoHumForegroundService()
            showControlStartedNotification()
            startAutomaticStartup()
        }
        rootPage.addView(retryConnectionButton)
        updateRetryButtonColor(false)
        stopAutoHumButton = actionButton(if (autoHumStopped) "AutoHum停止中" else "AutoHumを停止", 0xFF777777.toInt()) { stopAutoHum("画面ボタンから停止") }
        rootPage.addView(stopAutoHumButton)
        humidityControlStatusView = label(humidityControlInitialStatus(), 14, true)
        rootPage.addView(humidityControlStatusView)
        rootPage.addView(section("水切れ監視"))
        waterMonitorStatusView = label("水切れ監視：起動時に自動開始", 14, true)
        rootPage.addView(waterMonitorStatusView)
        rootPage.addView(label("設定値の変更は右上の ⋮ → 設定値入力 から行います。", 12, false))
    }

    // ステータスバー・ナビゲーションバーを透明にし、システム領域分の余白を
    // ScrollView側に確保する。コンテンツが上下のシステム領域に入り込まない。
    private fun configureSystemBars() {
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.decorView.windowInsetsController?.setSystemBarsAppearance(
                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            )
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                    View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
    }

    private fun scrollToFocusedView(scroll: ScrollView, view: View) {
        val targetView = (view.parent as? View) ?: view
        val rect = android.graphics.Rect()
        targetView.getDrawingRect(rect)
        try {
            scroll.offsetDescendantRectToMyCoords(targetView, rect)
            val targetScrollY = (rect.top - dp(16)).coerceAtLeast(0)
            scroll.smoothScrollTo(0, targetScrollY)
        } catch (_: Exception) {}
    }

    private fun applySystemBarInsets(scroll: ScrollView, topBar: View? = null) {
        scroll.clipToPadding = false
        val root = (scroll.parent as? View) ?: scroll
        root.setOnApplyWindowInsetsListener { _, insets ->
            val sysBars = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(android.view.WindowInsets.Type.systemBars())
            } else {
                @Suppress("DEPRECATION")
                android.graphics.Insets.of(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
            }
            val ime = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(android.view.WindowInsets.Type.ime())
            } else {
                android.graphics.Insets.NONE
            }

            if (topBar != null) {
                topBar.setPadding(dp(14), sysBars.top + dp(10), dp(8), dp(10))
                scroll.setPadding(0, 0, 0, maxOf(sysBars.bottom, ime.bottom))
            } else {
                scroll.setPadding(0, sysBars.top, 0, maxOf(sysBars.bottom, ime.bottom))
            }

            val currentFocused = window.currentFocus
            if (currentFocused != null && currentFocused is EditText) {
                scrollToFocusedView(scroll, currentFocused)
            }
            insets
        }
        root.requestApplyInsets()
    }

    private fun showSettingsMenu(anchor: View) {
        android.widget.PopupMenu(this, anchor).apply {
            menu.add("設定値入力")
            setOnMenuItemClickListener { openSettingsScreen(); true }
            show()
        }
    }

    private fun openSettingsScreen() {
        showingSettings = true
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFFAF7FC.toInt())
        }

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF6200EE.toInt())
            setPadding(dp(14), dp(10), dp(8), dp(10))
        }
        val backButton = Button(this).apply {
            text = "←"
            textSize = 22f
            minWidth = dp(48)
            isAllCaps = false
            setTextColor(0xFFFFFFFF.toInt())
            background = roundedBackground(0xFF6200EE.toInt())
            setOnClickListener { buildMainScreen() }
        }
        top.addView(backButton)
        top.addView(label("設定値入力", 20, true).apply { setTextColor(0xFFFFFFFF.toInt()) }, LinearLayout.LayoutParams(0, -2, 1f))
        rootLayout.addView(top)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 18, 20, 24)
            setBackgroundColor(0xFFFAF7FC.toInt())
        }
        scroll.addView(page)
        rootLayout.addView(scroll)

        applySystemBarInsets(scroll, top)
        setContentView(rootLayout)

        page.addView(section("SwitchBot API設定"))
        page.addView(label("保存済みの認証情報は伏字（********）で表示します。", 12, false))
        tokenField = secretInput().apply {
            hint = "APIトークン"
            if (readSecret("switchbot_token").isNotEmpty()) setText("********")
            setOnFocusChangeListener { _, focus -> if (focus && text.toString() == "********") text.clear() }
        }
        secretField = secretInput().apply {
            hint = "クライアントシークレット"
            if (readSecret("switchbot_secret").isNotEmpty()) setText("********")
            setOnFocusChangeListener { _, focus -> if (focus && text.toString() == "********") text.clear() }
        }
        page.addView(fieldColumn("APIトークン", tokenField)); page.addView(fieldColumn("シークレット", secretField))
        page.addView(actionButton("SwitchBot情報を保存") { saveSwitchBotCredentials() })
        page.addView(section("Tapo P110M設定"))
        tapoIpField = EditText(this).apply { setSingleLine(true); textSize = 16f; hint = "TapoのIPアドレスを入力"; setText(prefs.getString("tapo_ip", "") ?: ""); inputType = InputType.TYPE_CLASS_TEXT }
        tapoEmailField = EditText(this).apply { setSingleLine(true); textSize = 16f; hint = "Tapoアカウントのメールアドレス"; setText(readSecret("tapo_email")); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS }
        tapoPasswordField = secretInput().apply { hint = "Tapoアカウントのパスワード"; if (readSecret("tapo_password").isNotEmpty()) { setText("********"); tapoPasswordIsMask = true }; setOnFocusChangeListener { _, focus -> if (focus && tapoPasswordIsMask) { setText(""); tapoPasswordIsMask = false } } }
        page.addView(fieldColumn("IPアドレス", tapoIpField)); page.addView(fieldColumn("メールアドレス", tapoEmailField)); page.addView(fieldColumn("パスワード", tapoPasswordField))
        page.addView(actionButton("Tapo情報を保存") { saveTapoCredentials() })
        page.addView(actionButton("Tapo接続確認・消費電力取得") { testTapoConnection() })
        page.addView(section("湿度制御の設定値"))
        onThreshold = numberField(prefs.getInt("onThreshold", 40).toString()); offThreshold = numberField(prefs.getInt("offThreshold", 60).toString())
        page.addView(fieldColumn("ON湿度（％以下）", onThreshold)); page.addView(fieldColumn("OFF湿度（％以上）", offThreshold))
        page.addView(actionButton("湿度設定を保存") { saveThresholds() })
        page.addView(section("水切れ検知の設定値"))
        waterEmptyThresholdField = decimalNumberField(prefs.getString("water_empty_threshold_w", "10") ?: "10").apply { hint = "判定電力（W以下）" }
        waterEmptyDurationField = numberField(prefs.getString("water_empty_duration_min", "2") ?: "2").apply { hint = "継続時間（分）" }
        page.addView(fieldColumn("水切れ判定電力（W以下）", waterEmptyThresholdField)); page.addView(fieldColumn("継続時間（分）", waterEmptyDurationField))
        page.addView(actionButton("水切れ検知設定を保存") { saveWaterEmptySettings() })
        waterEmptySettingView = label(waterEmptySettingsSummary(), 13, false); page.addView(waterEmptySettingView)
        page.addView(section("音声アラート設定"))
        val defaultAlert1 = "加湿器の水がなくなりました給水してください"
        alert1Field = EditText(this).apply {
            setSingleLine(false)
            minLines = 2
            textSize = 16f
            gravity = Gravity.TOP or Gravity.START
            setText(prefs.getString("alert1_text", defaultAlert1))
        }

        val defaultAlert2 = "機器と通信ができません値を確認してください"
        alert2Field = EditText(this).apply {
            setSingleLine(false)
            minLines = 2
            textSize = 16f
            gravity = Gravity.TOP or Gravity.START
            setText(prefs.getString("alert2_text", defaultAlert2))
        }

        page.addView(fieldColumn("アラート1（水切れ）", alert1Field))
        page.addView(fieldColumn("アラート2（通信不可）", alert2Field))
        page.addView(actionButton("アラート文言を保存") {
            val a1 = alert1Field.text.toString().trim().ifBlank { defaultAlert1 }
            val a2 = alert2Field.text.toString().trim().ifBlank { defaultAlert2 }
            prefs.edit().putString("alert1_text", a1)
                .putString("alert2_text", a2).apply()
            Toast.makeText(this@MainActivity, "アラート文言を保存しました", Toast.LENGTH_SHORT).show()
        })
    }


    private fun secretInput() = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        textSize = 16f
        setSingleLine(true)
    }

    private fun saveSwitchBotCredentials() {
        val token = tokenField.text.toString().trim()
        val secret = secretField.text.toString().trim()
        val actualToken = if (token == "********" || token.isBlank()) readSecret("switchbot_token") else token
        val actualSecret = if (secret == "********" || secret.isBlank()) readSecret("switchbot_secret") else secret
        if (actualToken.isEmpty() || actualSecret.isEmpty()) {
            Toast.makeText(this, "トークンとシークレットを入力してください", Toast.LENGTH_LONG).show()
            return
        }
        try {
            writeSecret("switchbot_token", actualToken)
            writeSecret("switchbot_secret", actualSecret)
            tokenField.setText("********")
            secretField.setText("********")
            tokenField.clearFocus()
            secretField.clearFocus()
            Toast.makeText(this, "SwitchBot情報を暗号化して保存しました。入力欄を消去しました", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "保存できませんでした：${e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }


    private fun saveTapoCredentials() {
        val ip = tapoIpField.text.toString().trim()
        val typedEmail = tapoEmailField.text.toString().trim()
        val typedPassword = tapoPasswordField.text.toString()
        val email = typedEmail
        // 伏字そのものをパスワードとして保存しない。空欄なら既存の保存値を維持する。
        val password = if (tapoPasswordIsMask || typedPassword.isBlank()) {
            readSecret("tapo_password")
        } else {
            typedPassword
        }
        if (ip.isBlank() || email.isBlank() || password.isBlank()) {
            Toast.makeText(this, "IPアドレス・メールアドレス・パスワードを入力してください", Toast.LENGTH_LONG).show()
            return
        }
        // 簡易的なIPv4形式チェック
        val parts = ip.split(".")
        val validIp = parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }
        if (!validIp) {
            Toast.makeText(this, "IPアドレスの形式を確認してください", Toast.LENGTH_LONG).show()
            return
        }
        try {
            prefs.edit().putString("tapo_ip", ip).apply()
            writeSecret("tapo_email", email)
            writeSecret("tapo_password", password)
            tapoPasswordField.setText("********")
            tapoPasswordIsMask = true
            tapoPasswordField.clearFocus()
            Toast.makeText(this, "Tapo情報を暗号化して保存しました。パスワードは********で表示します", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Tapo情報を保存できませんでした：${e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }


    private fun testTapoConnection() {
        val ip = prefs.getString("tapo_ip", "") ?: ""
        val email = readSecret("tapo_email")
        val password = readSecret("tapo_password")
        if (ip.isBlank()) {
            Toast.makeText(this, "先にTapoのIPアドレスを入力して保存してください", Toast.LENGTH_LONG).show()
            tapoStatusView.text = "Tapo接続状態：未設定（IPアドレスを設定してください）"
            refreshRetryButtonColor()
            return
        }
        if (email.isBlank() || password.isBlank()) {
            Toast.makeText(this, "先にTapo情報を入力して暗号化保存してください", Toast.LENGTH_LONG).show()
            return
        }
        tapoStatusView.text = "Tapo接続状態：接続中..."
        refreshRetryButtonColor()
        tapoSwitchStateView.text = "Tapo電源状態：確認中..."
        tapoPowerView.text = "瞬間消費電力：取得中..."
        networkExecutor.execute {
            try {
                val info = tapoKlappRequest(ip, email, password, "get_device_info")
                val infoResult = info.optJSONObject("result") ?: info
                val deviceOn = findDeviceOn(infoResult)
                var wattsText = "瞬間消費電力：取得できません（電力応答なし）"
                try {
                    val energy = tapoKlappRequest(ip, email, password, "get_energy_usage")
                    val result = energy.optJSONObject("result") ?: energy
                    val watts = findPowerValue(result)
                    if (watts != null) wattsText = "瞬間消費電力：%.2f W".format(watts)
                } catch (_: Exception) {
                    // 接続認証が通っても、機器/ファームウェアがこの電力メソッドに応答しない場合がある。
                }
                mainHandler.post {
                    tapoStatusView.text = "Tapo接続状態：接続成功"
                    refreshRetryButtonColor()
                    tapoSwitchStateView.text = "Tapo電源状態：${deviceOn?.let { if (it) "ON" else "OFF" } ?: "取得できません"}"
                    tapoPowerView.text = wattsText
                    Toast.makeText(this, "Tapo P110MとのKLAP認証に成功しました", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                val rawMsg = e.message ?: e.javaClass.simpleName
                val friendlyMsg = when {
                    rawMsg.contains("failed to connect", ignoreCase = true) || rawMsg.contains("timeout", ignoreCase = true) || rawMsg.contains("Unreachable", ignoreCase = true) ->
                        "IPアドレス ($ip) に接続できません。スマホがTapoと同じWi-Fiに接続されているか、IPアドレスを確認してください"
                    else -> rawMsg
                }
                mainHandler.post {
                    tapoStatusView.text = "Tapo接続状態：接続失敗"
                    refreshRetryButtonColor()
                    tapoSwitchStateView.text = "Tapo電源状態：不明"
                    tapoPowerView.text = "瞬間消費電力：-- W"
                    Toast.makeText(this, "Tapo接続エラー：$friendlyMsg", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun scheduleManualStopCheck() {
        manualStopHandler.removeCallbacksAndMessages(null)
        manualStopHandler.postDelayed({
            if (!manualTapoStop) return@postDelayed
            val ip = prefs.getString("tapo_ip", "") ?: ""
            val email = readSecret("tapo_email")
            val password = readSecret("tapo_password")
            networkExecutor.execute {
                try {
                    val info = tapoKlappRequest(ip, email, password, "get_device_info")
                    val on = findDeviceOn(info.optJSONObject("result") ?: info)
                    mainHandler.post {
                        if (on == true && manualTapoStop) {
                            manualTapoStop = false
                            prefs.edit().putBoolean("manual_tapo_stop", false).putBoolean("lastPowerOn", true).apply()
                            lastPowerOn = true
                            humidityControlRunning = true
                            humidityControlStatusView.text = "Tapo手動ONを確認：湿度自動制御を再開"
                            statusText.text = "Tapo手動ON：自動制御に復帰しました"
                            startWaterMonitor()
                            runHumidityControlCycle()
                        } else if (manualTapoStop) {
                            scheduleManualStopCheck()
                        }
                    }
                } catch (_: Exception) {
                    mainHandler.post { if (manualTapoStop) scheduleManualStopCheck() }
                }
            }
        }, 30_000L)
    }

    private fun startWaterMonitor() {
        if (autoHumStopped) return
        val threshold = prefs.getString("water_empty_threshold_w", "10")?.toDoubleOrNull()
        val durationMin = prefs.getString("water_empty_duration_min", "2")?.toLongOrNull()
        if (threshold == null || !threshold.isFinite() || threshold <= 0.0 ||
            durationMin == null || durationMin !in 1..60) {
            Toast.makeText(this, "先に水切れ検知の電力値と継続時間を保存してください", Toast.LENGTH_LONG).show()
            return
        }
        if (readSecret("tapo_email").isBlank() || readSecret("tapo_password").isBlank()) {
            Toast.makeText(this, "先にTapo情報を暗号化して保存してください", Toast.LENGTH_LONG).show()
            return
        }
        waterMonitorHandler.removeCallbacksAndMessages(null)
        waterEmptyShutdownIssued = false
        waterEmptyAlertIssued = false
        lowPowerSinceMs = null
        lowPowerSampleCount = 0
        waterMonitorRunning = true
        waterMonitorStatusView.text = "水切れ監視：開始（Tapo電源ON確認後、30秒ごとに確認）"
        Toast.makeText(this, "水切れ監視を開始しました。AutoHumを表示したままにしてください", Toast.LENGTH_LONG).show()
        pollWaterPower()
    }

    private fun stopWaterMonitor(reason: String) {
        waterMonitorRunning = false
        waterMonitorHandler.removeCallbacksAndMessages(null)
        lowPowerSinceMs = null
        lowPowerSampleCount = 0
        if (::waterMonitorStatusView.isInitialized) {
            waterMonitorStatusView.text = "水切れ監視：停止（$reason）"
        }
    }

    private fun pollWaterPower() {
        if (!waterMonitorRunning) return
        val ip = prefs.getString("tapo_ip", "") ?: ""
        val email = readSecret("tapo_email")
        val password = readSecret("tapo_password")
        val threshold = prefs.getString("water_empty_threshold_w", "10")?.toDoubleOrNull()
        val durationMin = prefs.getString("water_empty_duration_min", "2")?.toLongOrNull()
        if (threshold == null || !threshold.isFinite() || durationMin == null || durationMin !in 1..60) {
            stopWaterMonitor("設定値が不正")
            return
        }

        networkExecutor.execute {
            try {
                // 電源OFF中の0Wを水切れと誤認しないよう、毎回先に電源状態を確認する。
                val info = tapoKlappRequest(ip, email, password, "get_device_info")
                val infoResult = info.optJSONObject("result") ?: info
                val deviceOn = findDeviceOn(infoResult)
                if (deviceOn == null) throw IllegalStateException("Tapo電源状態を確認できません")
                if (!deviceOn) {
                    mainHandler.post {
                        if (::tapoSwitchStateView.isInitialized) tapoSwitchStateView.text = "Tapo電源状態：OFF"
                        if (::waterMonitorStatusView.isInitialized) waterMonitorStatusView.text = "水切れ監視：Tapo OFFのため待機（ON復帰を確認中）"
                        if (waterMonitorRunning) waterMonitorHandler.postDelayed({ pollWaterPower() }, waterMonitorIntervalMs)
                    }
                    return@execute
                }

                val energy = tapoKlappRequest(ip, email, password, "get_energy_usage")
                val result = energy.optJSONObject("result") ?: energy
                val watts = findPowerValue(result)
                    ?: throw IllegalStateException("瞬間電力の項目が応答にありません")
                if (!watts.isFinite() || watts < 0.0 || watts > 2000.0) {
                    throw IllegalStateException("電力値が範囲外です：$watts W")
                }

                mainHandler.post {
                    if (!waterMonitorRunning) return@post
                    tapoSwitchStateView.text = "Tapo電源状態：ON"
                    tapoPowerView.text = "瞬間消費電力：%.2f W".format(watts)

                    if (watts <= threshold) {
                        val now = SystemClock.elapsedRealtime()
                        if (lowPowerSinceMs == null) lowPowerSinceMs = now
                        lowPowerSampleCount += 1
                        val elapsed = (now - (lowPowerSinceMs ?: now)) / 1000
                        val required = durationMin * 60
                        val remaining = (required - elapsed).coerceAtLeast(0)
                        waterMonitorStatusView.text =
                            "低電力確認：${lowPowerSampleCount}回連続（残り${remaining / 60}分${remaining % 60}秒）"
                        // 低電力が設定時間続いたら水切れを通知。TapoはONのまま監視を継続。
                        if (lowPowerSampleCount >= 3 && elapsed >= required && !waterEmptyAlertIssued) {
                            waterEmptyAlertIssued = true
                            waterEmptyShutdownIssued = true
                            lowPowerSinceMs = null
                            lowPowerSampleCount = 0
                            waterMonitorStatusView.text = "水切れ検知：給水待ち（Tapo電源維持・電力回復を監視中）"
                            tapoSwitchStateView.text = "Tapo電源状態：ON（電源は維持）"
                            speakAlert(1)
                            Toast.makeText(this@MainActivity, "水切れを検知しました。給水後は電力回復を自動確認します", Toast.LENGTH_LONG).show()
                        }
                    } else {
                        lowPowerSinceMs = null
                        lowPowerSampleCount = 0
                        if (waterEmptyAlertIssued && watts > threshold) {
                            waterEmptyAlertIssued = false
                            waterEmptyShutdownIssued = false
                            waterMonitorStatusView.text = "給水後の運転を確認：水切れ監視を自動再開しました"
                        } else {
                            waterMonitorStatusView.text = "水切れ監視：正常（%.2f W／しきい値 %.2f W）".format(watts, threshold)
                        }
                    }

                    if (waterMonitorRunning) {
                        waterMonitorHandler.postDelayed({ pollWaterPower() }, waterMonitorIntervalMs)
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    if (waterMonitorRunning) {
                        // 通信失敗・応答異常は低電力の継続とみなさず、必ず連続回数と時間をリセット。
                        lowPowerSinceMs = null
                        lowPowerSampleCount = 0
                        waterMonitorStatusView.text = "水切れ監視：取得エラー（判定をリセット）"
                        recordCommunicationFailure(e.message ?: e.javaClass.simpleName)
                        waterMonitorHandler.postDelayed({ pollWaterPower() }, waterMonitorIntervalMs)
                    }
                }
            }
        }
    }

        private fun findDeviceOn(json: JSONObject): Boolean? {
        if (json.has("device_on") && !json.isNull("device_on")) {
            val value = json.opt("device_on")
            if (value is Boolean) return value
            if (value is Number) return value.toInt() != 0
        }
        val keys = json.keys()
        while (keys.hasNext()) {
            val value = json.opt(keys.next())
            if (value is JSONObject) {
                val found = findDeviceOn(value)
                if (found != null) return found
            } else if (value is JSONArray) {
                for (i in 0 until value.length()) {
                    val item = value.optJSONObject(i) ?: continue
                    val found = findDeviceOn(item)
                    if (found != null) return found
                }
            }
        }
        return null
    }

    private fun findPowerValue(json: JSONObject): Double? {
        val keys = listOf("current_power", "power", "current_power_mw")
        for (key in keys) {
            if (json.has(key)) {
                val value = json.optDouble(key, Double.NaN)
                if (!value.isNaN()) {
                    return if (value >= 1000.0) value / 1000.0 else value / 1000.0
                }
            }
        }
        val result = json.optJSONObject("result")
        if (result != null && result !== json) return findPowerValue(result)
        return null
    }

    /**
     * KLAP v2 local session for Tapo smart devices.
     * Implements handshake1/2 and authenticated encrypted request.
     */
    private fun tapoKlappRequest(
        host: String,
        username: String,
        password: String,
        method: String,
        params: JSONObject = JSONObject()
    ): JSONObject {
        val normalizedUsername = username.trim().lowercase()
        val localSeed = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val authHash = sha256(sha1(normalizedUsername.toByteArray(Charsets.UTF_8)) +
                sha1(password.toByteArray(Charsets.UTF_8)))
        val handshake1 = httpPostBytes("http://$host/app/handshake1", localSeed, null)
        if (handshake1.first != 200) throw IllegalStateException("Handshake1 HTTP ${handshake1.first}")
        val response = handshake1.second
        if (response.size != 48) throw IllegalStateException("KLAP応答形式が違います（${response.size} bytes）")
        val remoteSeed = response.copyOfRange(0, 16)
        val serverHash = response.copyOfRange(16, 48)
        val expectedHash = sha256(localSeed + remoteSeed + authHash)
        if (!MessageDigest.isEqual(serverHash, expectedHash)) {
            throw IllegalStateException("認証に失敗しました。Tapoメールアドレス/パスワードを確認してください")
        }
        val cookie = handshake1.third ?: throw IllegalStateException("TapoからセッションCookieが返りません")
        val handshake2Payload = sha256(remoteSeed + localSeed + authHash)
        val handshake2 = httpPostBytes("http://$host/app/handshake2", handshake2Payload, cookie)
        if (handshake2.first != 200) throw IllegalStateException("Handshake2 HTTP ${handshake2.first}")

        val key = sha256("lsk".toByteArray() + localSeed + remoteSeed + authHash).copyOfRange(0, 16)
        val fullIv = sha256("iv".toByteArray() + localSeed + remoteSeed + authHash)
        val ivPrefix = fullIv.copyOfRange(0, 12)
        val seq = ByteBuffer.wrap(fullIv, 28, 4).order(ByteOrder.BIG_ENDIAN).int
        val sigKey = sha256("ldk".toByteArray() + localSeed + remoteSeed + authHash).copyOfRange(0, 28)
        val session = KlapSession(key, ivPrefix, sigKey, seq, cookie)

        val requestJson = JSONObject()
            .put("method", method)
            .put("params", params)
            .toString()
            .toByteArray(Charsets.UTF_8)
        val encrypted = klapEncrypt(session, requestJson)
        val requestUrl = "http://$host/app/request?seq=${session.sequence}"
        val result = httpPostBytes(requestUrl, encrypted, cookie)
        if (result.first != 200) throw IllegalStateException("TapoコマンドHTTP ${result.first}")
        val plain = klapDecryptAndVerify(session, result.second, session.sequence)
        return JSONObject(plain)
    }

    private fun httpPostBytes(url: String, body: ByteArray, cookie: String?): Triple<Int, ByteArray, String?> {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8000
            readTimeout = 10000
            doOutput = true
            useCaches = false
            setRequestProperty("Content-Type", "application/octet-stream")
            setRequestProperty("Accept", "*/*")
            if (cookie != null) setRequestProperty("Cookie", cookie)
            setFixedLengthStreamingMode(body.size)
        }
        try {
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            var sessionCookie: String? = null
            for ((key, values) in connection.headerFields) {
                if (key != null && key.equals("Set-Cookie", ignoreCase = true)) {
                    for (v in values) {
                        val found = v.split(";").map { it.trim() }.firstOrNull { it.startsWith("TP_SESSIONID=") }
                        if (found != null) {
                            sessionCookie = found
                            break
                        }
                    }
                }
            }
            if (sessionCookie == null) sessionCookie = cookie
            return Triple(code, bytes, sessionCookie)
        } finally {
            connection.disconnect()
        }
    }

    private fun klapEncrypt(session: KlapSession, plain: ByteArray): ByteArray {
        session.sequence += 1
        val seqBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(session.sequence).array()
        val iv = session.ivPrefix + seqBytes
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(session.key, "AES"), IvParameterSpec(iv))
        val encrypted = cipher.doFinal(plain)
        val signature = sha256(session.signatureKey + seqBytes + encrypted)
        return signature + encrypted
    }

    private fun klapDecryptAndVerify(session: KlapSession, payload: ByteArray, sequence: Int): String {
        if (payload.size < 48 || (payload.size - 32) % 16 != 0) {
            throw IllegalStateException("Tapo応答がKLAP暗号データではありません（${payload.size} bytes）")
        }
        val seqBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(sequence).array()
        val encrypted = payload.copyOfRange(32, payload.size)
        val signature = sha256(session.signatureKey + seqBytes + encrypted)
        if (!MessageDigest.isEqual(payload.copyOfRange(0, 32), signature)) {
            throw IllegalStateException("Tapo応答署名の検証に失敗しました")
        }
        val iv = session.ivPrefix + seqBytes
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(session.key, "AES"), IvParameterSpec(iv))
        return String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }

    private fun sha1(data: ByteArray) = MessageDigest.getInstance("SHA-1").digest(data)
    private fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)

    private fun speakAlert(which: Int) {
        val defaultText = if (which == 1) "加湿器の水がなくなりました給水してください" else "機器と通信ができません値を確認してください"
        val key = if (which == 1) "alert1_text" else "alert2_text"
        val message = prefs.getString(key, defaultText) ?: defaultText
        mainHandler.post {
            tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "AutoHumAlert$which")
            showAlertNotification(which, message)
        }
    }

    private fun createAlertNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(notificationChannelId, "AutoHum アラート", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "水切れ・機器通信エラーのお知らせ"
                enableVibration(true)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun requestAlertNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), notificationPermissionRequest)
        }
    }

    // 再試行ボタンが押された時点で、接続成否にかかわらず開始通知を表示する。
    private fun showControlStartedNotification() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, notificationChannelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }.setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("AutoHum")
            .setContentText("加湿器の制御を始めました")
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(2001, notification)
    }

    private fun showAlertNotification(which: Int, message: String) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val title = if (which == 1) "AutoHum 水切れ" else "AutoHum 通信エラー"
        val manager = getSystemService(NotificationManager::class.java)
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, notificationChannelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }.setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(Notification.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .build()
        manager.notify(1000 + which, notification)
    }

    // 一時的な通信断は即座に異常確定せず、30秒ごとに自動再接続する。
    private fun recordCommunicationFailure(detail: String) {
        consecutiveCommunicationFailures++
        if (::statusText.isInitialized) {
            statusText.text = "通信再試行中：${consecutiveCommunicationFailures}回目の失敗（30秒後に再試行）"
        }
        if (consecutiveCommunicationFailures >= 3 && !communicationAlertIssued) {
            communicationAlertIssued = true
            speakAlert(2)
        }
        if (!reconnectScheduled) {
            reconnectScheduled = true
            reconnectHandler.postDelayed({
                reconnectScheduled = false
                if (!isFinishing && !isDestroyed && !startupInProgress) {
                    startAutomaticStartup()
                }
            }, reconnectIntervalMs)
        }
    }

    private fun recordCommunicationSuccess() {
        consecutiveCommunicationFailures = 0
        communicationAlertIssued = false
        reconnectScheduled = false
        reconnectHandler.removeCallbacksAndMessages(null)
    }

    private fun handleCommunicationFailure(detail: String) {
        if (!communicationAlertIssued) {
            communicationAlertIssued = true
            speakAlert(2)
        }
        val ip = prefs.getString("tapo_ip", "") ?: ""
        val email = readSecret("tapo_email")
        val password = readSecret("tapo_password")
        networkExecutor.execute {
            try {
                if (email.isNotBlank() && password.isNotBlank()) {
                    val info = tapoKlappRequest(ip, email, password, "get_device_info")
                    val on = findDeviceOn(info.optJSONObject("result") ?: info)
                    if (on == true) tapoKlappRequest(ip, email, password, "set_device_info", JSONObject().put("device_on", false))
                }
            } catch (_: Exception) { /* Tapo自体が通信不能ならOFF命令は送れない */ }
            mainHandler.post {
                if (::tapoSwitchStateView.isInitialized) tapoSwitchStateView.text = "Tapo電源状態：通信異常・OFF指令確認不可"
                if (::statusText.isInitialized) statusText.text = "通信異常：$detail"
                if (::tapoStatusView.isInitialized) tapoStatusView.text = "Tapo接続状態：未接続・確認が必要"
                refreshRetryButtonColor()
                if (::humidityControlStatusView.isInitialized) humidityControlStatusView.text = "湿度自動制御：通信異常"
                humidityControlRunning = false
                humidityControlHandler.removeCallbacksAndMessages(null)
                Toast.makeText(this, "機器と通信できません。Tapoの電源OFFを試行しました", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun startAutomaticStartup() {
        if (autoHumStopped || startupInProgress) return
        startupInProgress = true
        communicationAlertIssued = false
        if (::statusText.isInitialized) statusText.text = "起動処理：SwitchBotに接続中..."
        val token = readSecret("switchbot_token")
        val secret = readSecret("switchbot_secret")
        if (token.isBlank() || secret.isBlank()) {
            startupInProgress = false
            recordCommunicationFailure("SwitchBot API設定がありません")
            return
        }
        networkExecutor.execute {
            try {
                val json = switchBotGet("/v1.1/devices", token, secret)
                val list = json.getJSONObject("body").optJSONArray("deviceList") ?: JSONArray()
                var foundId: String? = null
                var foundName = "温湿度計"
                for (i in 0 until list.length()) {
                    val item = list.getJSONObject(i)
                    if (item.optString("deviceType").contains("Meter", ignoreCase = true)) {
                        foundId = item.optString("deviceId")
                        foundName = item.optString("deviceName", foundName)
                        break
                    }
                }
                val meterId = foundId ?: throw IllegalStateException("温湿度計が見つかりません")
                val meterJson = switchBotGet("/v1.1/devices/$meterId/status", token, secret)
                val meterBody = meterJson.getJSONObject("body")
                val humidity = meterBody.getInt("humidity")
                val temperature = meterBody.getDouble("temperature")
                if (humidity !in 0..100) throw IllegalStateException("湿度値が範囲外です")
                mainHandler.post {
                    selectedMeterId = meterId
                    prefs.edit().putString("selected_meter_id", meterId).putString("selected_meter_name", foundName).apply()
                    tempText.text = "温度\n%.1f ℃".format(temperature)
                    humidityText.text = "湿度\n%d %%".format(humidity)
                    statusText.text = "SwitchBot：接続成功（$foundName）"
                    refreshRetryButtonColor()
                    startupConnectTapoAndStart()
                }
            } catch (e: Exception) {
                mainHandler.post { startupInProgress = false; recordCommunicationFailure(e.message ?: "SwitchBot通信エラー") }
            }
        }
    }

    private fun startupConnectTapoAndStart() {
        val ip = prefs.getString("tapo_ip", "") ?: ""
        val email = readSecret("tapo_email")
        val password = readSecret("tapo_password")
        if (ip.isBlank() || email.isBlank() || password.isBlank() || email == "********") {
            startupInProgress = false
            mainHandler.post {
                val detail = when {
                    ip.isBlank() -> "IPアドレスを設定してください"
                    else -> "設定値入力からメールアドレス/パスワードを保存してください"
                }
                tapoStatusView.text = "Tapo接続状態：未設定（$detail）"
                refreshRetryButtonColor()
            }
            recordCommunicationFailure(if (ip.isBlank()) "Tapo IPアドレスが未設定です" else "Tapo設定が未入力です")
            return
        }
        networkExecutor.execute {
            try {
                val info = tapoKlappRequest(ip, email, password, "get_device_info")
                val deviceOn = findDeviceOn(info.optJSONObject("result") ?: info)
                    ?: throw IllegalStateException("Tapo電源状態を取得できません")
                val energy = tapoKlappRequest(ip, email, password, "get_energy_usage")
                val watts = findPowerValue(energy.optJSONObject("result") ?: energy)
                mainHandler.post {
                    startupInProgress = false
                    tapoStatusView.text = "Tapo接続状態：接続成功"
                    refreshRetryButtonColor()
                    tapoSwitchStateView.text = "Tapo電源状態：${if (deviceOn) "ON" else "OFF"}"
                    lastPowerOn = deviceOn
                    prefs.edit().putBoolean("lastPowerOn", deviceOn).apply()
                    tapoPowerView.text = "瞬間消費電力：${watts?.let { "%.2f W".format(it) } ?: "-- W"}"
                    manualTapoStop = prefs.getBoolean("manual_tapo_stop", false) && !deviceOn
                    if (manualTapoStop) {
                        humidityControlRunning = false
                        humidityControlStatusView.text = "手動停止中：Tapoを手動でONにすると自動制御を再開します"
                        waterMonitorStatusView.text = "水切れ監視：手動停止中（Tapo ON待ち）"
                    } else {
                        humidityControlRunning = true
                        humidityControlStatusView.text = "湿度自動制御：自動起動（約60秒ごと）"
                        runHumidityControlCycle()
                        startWaterMonitor()
                    }
                    recordCommunicationSuccess()
                }
            } catch (e: Exception) {
                val rawMsg = e.message ?: e.javaClass.simpleName
                val friendlyMsg = when {
                    rawMsg.contains("failed to connect", ignoreCase = true) || rawMsg.contains("timeout", ignoreCase = true) || rawMsg.contains("Unreachable", ignoreCase = true) ->
                        "IP ($ip) に接続不可。Wi-Fi接続とIPを確認してください"
                    else -> rawMsg
                }
                mainHandler.post {
                    startupInProgress = false
                    tapoStatusView.text = "Tapo接続状態：接続失敗（$friendlyMsg）"
                    refreshRetryButtonColor()
                    recordCommunicationFailure(friendlyMsg)
                }
            }
        }
    }

    private fun loadSwitchBotDevices() {
        val token = readSecret("switchbot_token")
        val secret = readSecret("switchbot_secret")
        if (token.isBlank() || secret.isBlank()) {
            Toast.makeText(this, "先にSwitchBot情報を暗号化して保存してください", Toast.LENGTH_LONG).show()
            return
        }
        statusText.text = "SwitchBot：デバイス一覧を取得中..."
        networkExecutor.execute {
            try {
                val json = switchBotGet("/v1.1/devices", token, secret)
                val body = json.getJSONObject("body")
                val list = body.optJSONArray("deviceList") ?: JSONArray()
                val meters = mutableListOf<Pair<String, String>>()
                for (i in 0 until list.length()) {
                    val item = list.getJSONObject(i)
                    val type = item.optString("deviceType")
                    if (type.contains("Meter", ignoreCase = true)) {
                        meters.add(item.optString("deviceName") to item.optString("deviceId"))
                    }
                }
                mainHandler.post {
                    if (meters.isEmpty()) {
                        statusText.text = "SwitchBot：温湿度計が見つかりません"
                        Toast.makeText(this, "デバイス一覧に温湿度計がありません。Cloud Service設定を確認してください", Toast.LENGTH_LONG).show()
                    } else {
                        val names = meters.map { it.first }.toTypedArray()
                        android.app.AlertDialog.Builder(this)
                            .setTitle("温湿度計を選択")
                            .setItems(names) { _, which ->
                                selectedMeterId = meters[which].second
                                fetchMeterStatus(meters[which].first, meters[which].second)
                                if (::humidityControlStatusView.isInitialized && !humidityControlRunning) {
                                    humidityControlStatusView.text = "温湿度計選択済み：湿度自動制御は停止中"
                                }
                            }
                            .setNegativeButton("キャンセル", null)
                            .show()
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    statusText.text = "SwitchBot：取得エラー"
                    Toast.makeText(this, "SwitchBot接続エラー：${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun fetchMeterStatus(deviceName: String, deviceId: String) {
        val token = readSecret("switchbot_token")
        val secret = readSecret("switchbot_secret")
        statusText.text = "SwitchBot：$deviceName の状態を取得中..."
        networkExecutor.execute {
            try {
                val json = switchBotGet("/v1.1/devices/$deviceId/status", token, secret)
                val body = json.getJSONObject("body")
                val temperature = body.getDouble("temperature")
                val humidity = body.getInt("humidity")
                mainHandler.post {
                    tempText.text = "温度\n%.1f ℃".format(temperature)
                    humidityText.text = "湿度\n%d %%".format(humidity)
                    statusText.text = "SwitchBot：接続成功（$deviceName）"
                    refreshRetryButtonColor()
                }
            } catch (e: Exception) {
                mainHandler.post {
                    statusText.text = "SwitchBot：状態取得エラー"
                    Toast.makeText(this, "温湿度取得エラー：${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun humidityControlInitialStatus(): String = "湿度自動制御：起動時に自動開始"

    private fun startHumidityControl() {
        if (autoHumStopped) return
        if (mode == "AUTO" && selectedMeterId.isNullOrBlank()) {
            Toast.makeText(this, "先に『SwitchBotから温湿度を取得』で温湿度計を選択してください", Toast.LENGTH_LONG).show()
            return
        }
        if (readSecret("tapo_email").isBlank() || readSecret("tapo_password").isBlank()) {
            Toast.makeText(this, "先にTapo情報を保存してください", Toast.LENGTH_LONG).show()
            return
        }
        if (mode == "AUTO" && (readSecret("switchbot_token").isBlank() || readSecret("switchbot_secret").isBlank())) {
            Toast.makeText(this, "先にSwitchBot API情報を保存してください", Toast.LENGTH_LONG).show()
            return
        }
        humidityControlHandler.removeCallbacksAndMessages(null)
        humidityControlRunning = true
        humidityControlStatusView.text = "湿度自動制御：開始（約60秒ごとに確認）"
        runHumidityControlCycle()
        Toast.makeText(this, "湿度自動制御を開始しました", Toast.LENGTH_LONG).show()
    }

    private fun stopHumidityControl(reason: String) {
        humidityControlRunning = false
        humidityControlHandler.removeCallbacksAndMessages(null)
        if (::humidityControlStatusView.isInitialized) {
            humidityControlStatusView.text = "湿度自動制御：停止中（$reason）"
        }
    }

    private fun runHumidityControlCycle() {
        if (!humidityControlRunning) return
        val ip = prefs.getString("tapo_ip", "") ?: ""
        val email = readSecret("tapo_email")
        val password = readSecret("tapo_password")
        val meterId = selectedMeterId
        val selectedMode = mode
        val on = prefs.getInt("onThreshold", 40)
        val off = prefs.getInt("offThreshold", 60)

        networkExecutor.execute {
            try {
                val info = tapoKlappRequest(ip, email, password, "get_device_info")
                val infoResult = info.optJSONObject("result") ?: info
                val currentOn = findDeviceOn(infoResult)
                    ?: throw IllegalStateException("Tapo電源状態を確認できません")

                if (!currentOn && lastPowerOn) {
                    mainHandler.post {
                        manualTapoStop = true
                        prefs.edit().putBoolean("manual_tapo_stop", true).apply()
                        humidityControlRunning = false
                        humidityControlHandler.removeCallbacksAndMessages(null)
                        stopWaterMonitor("Tapo手動OFF")
                        tapoSwitchStateView.text = "Tapo電源状態：OFF（手動停止中）"
                        humidityControlStatusView.text = "手動停止中：Tapoを手動でONにすると自動制御を再開します"
                        statusText.text = "手動停止中：アラートなし・自動ONしません"
                        scheduleManualStopCheck()
                    }
                    return@execute
                }
                if (currentOn && manualTapoStop) {
                    mainHandler.post {
                        manualTapoStop = false
                        prefs.edit().putBoolean("manual_tapo_stop", false).apply()
                        humidityControlRunning = true
                        humidityControlStatusView.text = "Tapo手動ONを確認：湿度自動制御を再開"
                        startWaterMonitor()
                    }
                }
                lastPowerOn = currentOn
                prefs.edit().putBoolean("lastPowerOn", currentOn).apply()

                var humidity: Int? = null
                var temperature: Double? = null
                if (selectedMode == "AUTO") {
                    val id = meterId ?: throw IllegalStateException("温湿度計が選択されていません")
                    val json = switchBotGet("/v1.1/devices/$id/status", readSecret("switchbot_token"), readSecret("switchbot_secret"))
                    val body = json.getJSONObject("body")
                    humidity = body.getInt("humidity")
                    temperature = body.optDouble("temperature", Double.NaN)
                    if (humidity !in 0..100) throw IllegalStateException("湿度値が範囲外です")
                }

                val desiredOn = when (selectedMode) {
                    "FORCE_ON" -> true
                    "FORCE_OFF" -> false
                    else -> decideAutoPower(humidity!!, on, off, currentOn)
                }

                var actionText = "電源状態を維持"
                var finalOn = currentOn
                if (desiredOn != currentOn) {
                    tapoKlappRequest(ip, email, password, "set_device_info", JSONObject().put("device_on", desiredOn))
                    val verify = tapoKlappRequest(ip, email, password, "get_device_info")
                    val verified = findDeviceOn(verify.optJSONObject("result") ?: verify)
                        ?: throw IllegalStateException("切替後のTapo電源状態を確認できません")
                    if (verified != desiredOn) throw IllegalStateException("Tapo電源切替後の状態が一致しません")
                    finalOn = verified
                    lastPowerOn = verified
                    prefs.edit().putBoolean("lastPowerOn", verified).apply()
                    actionText = if (verified) "TapoをON（確認済み）" else "TapoをOFF（確認済み）"
                }

                recordCommunicationSuccess()
                mainHandler.post {
                    if (!humidityControlRunning) return@post
                    tapoSwitchStateView.text = "Tapo電源状態：${if (finalOn) "ON" else "OFF"}"
                    if (selectedMode == "AUTO") {
                        tempText.text = "温度\n%.1f ℃".format(temperature)
                        humidityText.text = "湿度\n%d %%".format(humidity)
                        humidityControlStatusView.text = "湿度自動制御：稼働中（湿度${humidity}%／ON ${on}%以下・OFF ${off}%以上）。$actionText"
                    } else {
                        humidityControlStatusView.text = "湿度自動制御：稼働中（${modeLabel(selectedMode)}）。$actionText"
                    }
                    humidityControlHandler.postDelayed({ runHumidityControlCycle() }, humidityControlIntervalMs)
                }
            } catch (e: Exception) {
                mainHandler.post {
                    if (humidityControlRunning && !manualTapoStop) {
                        humidityControlStatusView.text = "通信エラー：自動再接続を試行します（30秒間隔）"
                        recordCommunicationFailure(e.message ?: e.javaClass.simpleName)
                    }
                }
            }
        }
    }

    private fun switchBotGet(path: String, token: String, secret: String): JSONObject {
        val timestamp = System.currentTimeMillis().toString()
        val nonce = UUID.randomUUID().toString()
        val data = token + timestamp + nonce
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val sign = Base64.encodeToString(mac.doFinal(data.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        val connection = (URL("https://api.switch-bot.com$path").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 15000
            setRequestProperty("Authorization", token)
            setRequestProperty("sign", sign)
            setRequestProperty("nonce", nonce)
            setRequestProperty("t", timestamp)
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val response = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val json = JSONObject(response)
            if (json.optInt("statusCode") != 100) {
                throw IllegalStateException(json.optString("message", "API status error"))
            }
            return json
        } finally {
            connection.disconnect()
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(stopReceiver) } catch (_: Exception) {}
        // 画面を閉じてもForeground Serviceで監視を継続する。
        super.onDestroy()
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "AutoHumSwitchBotKey"
        val existing = keyStore.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun writeSecret(key: String, value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val packed = cipher.iv + encrypted
        prefs.edit().putString(key, Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
    }

    private fun readSecret(key: String): String {
        val packedText = prefs.getString(key, null) ?: return ""
        return try {
            val packed = Base64.decode(packedText, Base64.NO_WRAP)
            val iv = packed.copyOfRange(0, 12)
            val encrypted = packed.copyOfRange(12, packed.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }


    private fun decimalNumberField(value: String) = EditText(this).apply {
        setText(value)
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        textSize = 20f
        setSingleLine(true)
    }

    private fun saveWaterEmptySettings() {
        val threshold = waterEmptyThresholdField.text.toString().trim().toDoubleOrNull()
        val duration = waterEmptyDurationField.text.toString().trim().toIntOrNull()
        if (threshold == null || threshold <= 0.0 || threshold > 2000.0) {
            Toast.makeText(this, "水切れ判定電力は0より大きく2000W以下で入力してください", Toast.LENGTH_LONG).show()
            return
        }
        if (duration == null || duration !in 1..60) {
            Toast.makeText(this, "継続時間は1～60分で入力してください", Toast.LENGTH_LONG).show()
            return
        }
        prefs.edit()
            .putString("water_empty_threshold_w", threshold.toString())
            .putString("water_empty_duration_min", duration.toString())
            .apply()
        waterEmptySettingView.text = waterEmptySettingsSummary()
        Toast.makeText(this, "水切れ検知設定を保存しました", Toast.LENGTH_LONG).show()
    }

    private fun waterEmptySettingsSummary(): String {
        val threshold = prefs.getString("water_empty_threshold_w", "10") ?: "10"
        val duration = prefs.getString("water_empty_duration_min", "2") ?: "2"
        return if (threshold.isBlank() || duration.isBlank()) {
            "保存状態：未設定（設定値を保存すると表示されます）"
        } else {
            "保存済み：${threshold} W以下が${duration}分継続した場合に水切れ候補"
        }
    }

    private fun renderDemoState() {
        tempText.text = "温度\n--.- ℃"
        humidityText.text = "湿度\n-- %"
        powerText.text = "Tapo P110M：未接続"
    }

    private fun saveThresholds() {
        val on = onThreshold.text.toString().toIntOrNull()
        val off = offThreshold.text.toString().toIntOrNull()
        if (on == null || off == null || on !in 0..100 || off !in 0..100 || on >= off) {
            Toast.makeText(this, "ON湿度・OFF湿度を0～100の範囲で入力し、ON値をOFF値より小さくしてください", Toast.LENGTH_LONG).show()
            return
        }
        prefs.edit().putInt("onThreshold", on).putInt("offThreshold", off).apply()
        Toast.makeText(this, "湿度設定を保存しました", Toast.LENGTH_SHORT).show()
    }

    // Hysteresis rule to be used by the device-control layer after sensor integration.
    private fun decideAutoPower(humidity: Int, on: Int, off: Int, previousOn: Boolean): Boolean =
        when { humidity <= on -> true; humidity >= off -> false; else -> previousOn }

    private fun roundedBackground(color: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(28).toFloat()
    }

    private fun updateRetryButtonColor(connected: Boolean) {
        if (!::retryConnectionButton.isInitialized) return
        // 未接続時は現在の鮮やかな赤、両機器接続時は赤みのあるグレー
        val color = if (connected) 0xFFB9A5AA.toInt() else 0xFFD4145A.toInt()
        retryConnectionButton.background = roundedBackground(color)
    }

    private fun refreshRetryButtonColor() {
        if (!::retryConnectionButton.isInitialized || !::statusText.isInitialized || !::tapoStatusView.isInitialized) return
        if (autoHumStopped) {
            updateRetryButtonColor(false)
            updatePowerText()
            return
        }
        val switchBotConnected = statusText.text.toString().contains("接続成功")
        val tapoConnected = tapoStatusView.text.toString().contains("接続成功")
        updateRetryButtonColor(switchBotConnected && tapoConnected)
        updatePowerText()
    }

    private fun updatePowerText() {
        if (!::powerText.isInitialized || !::tapoStatusView.isInitialized) return
        val tapoText = tapoStatusView.text.toString()
        powerText.text = when {
            tapoText.contains("接続成功") -> "Tapo P110M：接続成功"
            tapoText.contains("接続失敗") -> "Tapo P110M：接続失敗"
            else -> "Tapo P110M：未接続"
        }
    }

    private fun actionButton(text: String, color: Int = 0xFFD4145A.toInt(), onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            textSize = 15f
            setTextColor(0xFFFFFFFF.toInt())
            background = roundedBackground(color)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            // ボタン同士が接触・重なって見えないよう上下に間隔を確保
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(5)
                bottomMargin = dp(5)
            }
            setOnClickListener { onClick() }
        }

    private fun metricCard(title: String, value: String): TextView =
        TextView(this).apply {
            text = "$title\n$value"; textSize = 20f; gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD); setTextColor(0xFF18324A.toInt())
            setBackgroundColor(0xFFFFFFFF.toInt())
        }

    private fun inputBackground(): GradientDrawable = GradientDrawable().apply {
        setColor(0xFFFFFFFF.toInt())
        cornerRadius = dp(8).toFloat()
        setStroke(dp(1), 0xFFCCCCCC.toInt())
    }

    private fun styleEditText(editText: EditText): EditText = editText.apply {
        setTextColor(0xFF203040.toInt())
        setHintTextColor(0xFF888888.toInt())
        background = inputBackground()
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setOnFocusChangeListener { view, hasFocus ->
            if (hasFocus) {
                var parentView = view.parent
                while (parentView != null && parentView !is ScrollView) {
                    parentView = parentView.parent
                }
                (parentView as? ScrollView)?.let { scroll ->
                    scroll.postDelayed({ scrollToFocusedView(scroll, view) }, 100)
                    scroll.postDelayed({ scrollToFocusedView(scroll, view) }, 300)
                }
            }
        }
    }

    private fun fieldColumn(caption: String, field: EditText): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
                bottomMargin = dp(6)
            }
            addView(label(caption, 13, true))
            addView(styleEditText(field))
        }

    private fun numberField(value: String) = EditText(this).apply {
        setText(value); inputType = InputType.TYPE_CLASS_NUMBER
        textSize = 16f; setSingleLine(true)
    }

    private fun section(text: String) = label(text, 18, true).apply { setPadding(0, dp(20), 0, dp(8)) }
    private fun label(text: String, size: Int, bold: Boolean) = TextView(this).apply {
        this.text = text; textSize = size.toFloat(); setTextColor(0xFF203040.toInt())
        if (bold) setTypeface(null, Typeface.BOLD)
        setPadding(0, dp(5), 0, dp(5))
    }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun modeLabel(m: String) = when(m) { "FORCE_ON" -> "強制ON"; "FORCE_OFF" -> "強制OFF"; else -> "自動" }
}


class AutoHumForegroundService : Service() {
    companion object {
        const val ACTION_STOP = "jp.the_okazakis.autohum.ACTION_STOP_SERVICE"
        const val ACTION_STOP_BROADCAST = "jp.the_okazakis.autohum.ACTION_STOP_AUTOhUM"
        private const val CHANNEL_ID = "autohum_running"
        private const val NOTIFICATION_ID = 5101
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "AutoHum監視", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        startForeground(NOTIFICATION_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            getSharedPreferences("AutoHumPrefs", MODE_PRIVATE).edit().putBoolean("autohum_stopped", true).apply()
            sendBroadcast(Intent(ACTION_STOP_BROADCAST).setPackage(packageName))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, AutoHumForegroundService::class.java).setAction(ACTION_STOP)
        val pending = PendingIntent.getService(this, 5102, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val openIntent = packageManager.getLaunchIntentForPackage(packageName)
        val openPending = openIntent?.let { PendingIntent.getActivity(this, 5103, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE) }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        builder.setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("AutoHum 動作中")
            .setContentText("温湿度・加湿器をバックグラウンドで監視しています")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", pending).build())
        if (openPending != null) builder.setContentIntent(openPending)
        return builder.build()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
