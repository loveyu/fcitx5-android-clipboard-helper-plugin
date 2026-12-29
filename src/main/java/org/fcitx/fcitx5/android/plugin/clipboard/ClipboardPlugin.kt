package org.fcitx.fcitx5.android.plugin.clipboard

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Messenger
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Toast
import org.fcitx.fcitx5.android.common.ipc.IClipboardEntryTransformer
import org.fcitx.fcitx5.android.common.ipc.IFcitxRemoteService
import org.fcitx.fcitx5.android.plugin.clipboard.databinding.ActivityPluginBinding
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "ClipboardPlugin"
private val STATUS_COLOR_NEUTRAL = R.color.status_neutral
private val STATUS_BG_NEUTRAL = R.color.status_neutral_bg
private val STATUS_COLOR_INFO = R.color.status_info
private val STATUS_BG_INFO = R.color.status_info_bg
private val STATUS_COLOR_SUCCESS = R.color.status_success
private val STATUS_BG_SUCCESS = R.color.status_success_bg
private val STATUS_COLOR_WARNING = R.color.status_warning
private val STATUS_BG_WARNING = R.color.status_warning_bg
private val STATUS_COLOR_ERROR = R.color.status_error
private val STATUS_BG_ERROR = R.color.status_error_bg

/** Main application ID of fcitx5-android — injected per build type via BuildConfig. */
private val FCITX_APP_ID get() = BuildConfig.FCITX_APP_ID

object AppContextHolder {
    @Volatile
    private var appContext: Context? = null
    fun init(context: Context) { appContext = context.applicationContext }
    fun get(): Context? = appContext
}

class PluginApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppContextHolder.init(this)
    }
}

/**
 * Plugin service required by the fcitx5-android plugin protocol.
 *
 * When fcitx5-android binds this service, we in turn bind back to fcitx5-android's
 * [IFcitxRemoteService] and register an [IClipboardEntryTransformer].  Every time
 * fcitx5-android processes a clipboard entry it calls [IClipboardEntryTransformer.transform];
 * we enqueue the text for background forwarding via [HttpSender] and return it unchanged.
 *
 * When fcitx5-android cannot bind us (e.g. blocked by OEM AutoStart policies), keep-alive
 * startup from [PluginActivity] / [BootCompletedReceiver] / [PluginWatchdogJob] can temporarily
 * host the reverse IPC registration using a low-priority remoteMessaging foreground service,
 * and automatically drops the notification once fcitx5-android binds this service.
 */
class MainService : android.app.Service() {

    enum class Status {
        /** Plugin service has not yet been bound by fcitx5-android. */
        IDLE,
        /** fcitx5-android bound our service; waiting for the IPC back-connection. */
        CONNECTING,
        /** IPC connected and transformer successfully registered. */
        CONNECTED,
        /** IPC binding failed (permission denied or service not found). */
        IPC_FAILED,
        /** Was connected, but the IPC service dropped the connection. */
        DISCONNECTED,
    }

    companion object {
        internal const val ACTION_START_KEEPALIVE =
            "org.fcitx.fcitx5.android.plugin.clipboard.action.START_KEEPALIVE"
        internal const val EXTRA_START_FOREGROUND = "start_foreground"
        private const val NOTIFICATION_CHANNEL_ID = "clipboard_plugin_keepalive"
        private const val NOTIFICATION_ID = 1001
        internal val RECONNECT_DELAYS_MS = longArrayOf(2_000L, 5_000L, 15_000L)

        @Volatile var status: Status = Status.IDLE
            private set
        @Volatile var failReason: String? = null
            private set
        @Volatile var isBoundByFcitx: Boolean = false
            private set
        @Volatile internal var statusListener: (() -> Unit)? = null

        fun isConnected(): Boolean = status == Status.CONNECTED

        internal fun setStatus(s: Status, reason: String? = null) {
            status = s
            failReason = reason
            statusListener?.invoke()
        }

        internal fun setBoundByFcitx(bound: Boolean) {
            isBoundByFcitx = bound
            statusListener?.invoke()
        }

        /**
         * 启动保活模式反连 fcitx5-android IPC。
         * Android 12+ 后台上下文启动前台服务可能抛出 IllegalStateException（含 ForegroundServiceStartNotAllowedException）
         * 或 SecurityException，均在此处捕获并返回 false 交由调用方走 JobService 兜底。
         */
        fun startKeepAlive(context: Context, foreground: Boolean): Boolean {
            val intent = Intent(context, MainService::class.java).apply {
                action = ACTION_START_KEEPALIVE
                putExtra(EXTRA_START_FOREGROUND, foreground)
            }
            return try {
                if (foreground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (e: SecurityException) {
                Log.w(TAG, "startKeepAlive(fg=$foreground) denied: ${e.message}")
                false
            } catch (e: IllegalStateException) {
                Log.w(TAG, "startKeepAlive(fg=$foreground) not allowed: ${e.message}")
                false
            }
        }

        /** 停止保活服务（统一使用 stopService，严禁通过 startForegroundService 触发停服）。 */
        fun stopKeepAlive(context: Context) {
            runCatching { context.stopService(Intent(context, MainService::class.java)) }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ipcExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "clipboard-ipc").also { it.isDaemon = true }
    }
    @Volatile
    private var remoteService: IFcitxRemoteService? = null
    private var keepAlive = false
    private var fcitxBound = false
    private var isInForeground = false
    private var remoteBinding = false
    private var remoteConnectionBound = false
    private var reconnectAttempts = 0
    private var reconnectRunnable: Runnable? = null
    private val messenger by lazy { Messenger(mainHandler) }

    private val transformer = object : IClipboardEntryTransformer.Stub() {
        override fun getPriority(): Int = 0
        override fun getDescription(): String = "ClipboardHelperPlugin"
        override fun transform(clipboardText: String): String {
            if (!PreferenceStore.getEnabled(this@MainService)) return clipboardText
            Log.d(TAG, "Received clipboard text (${clipboardText.length} chars)")
            // Keep the Binder callback non-blocking: offload preview persistence, Base64 encoding and HTTP POST.
            HttpSender.enqueueClipboard(clipboardText)
            return clipboardText
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            cancelReconnect()
            reconnectAttempts = 0
            remoteBinding = false
            remoteConnectionBound = true
            val remote = IFcitxRemoteService.Stub.asInterface(service)
            remoteService = remote
            // Offload synchronous AIDL registration off the main thread to avoid ANR when host is busy.
            ipcExecutor.execute {
                try {
                    remote.registerClipboardEntryTransformer(transformer)
                    mainHandler.post {
                        if (remoteService === remote) {
                            setStatus(Status.CONNECTED)
                            Log.d(TAG, "Connected to fcitx5-android, transformer registered")
                        }
                    }
                } catch (e: SecurityException) {
                    mainHandler.post {
                        if (remoteService === remote) {
                            setStatus(Status.IPC_FAILED, "IPC 权限被拒绝，请确认插件与 fcitx5-android 使用相同签名证书")
                            Log.e(TAG, "Transformer registration denied — signing certificate mismatch? ${e.message}")
                            disconnectRemoteService()
                        }
                    }
                } catch (e: Exception) {
                    val reason = e.message ?: e.javaClass.simpleName
                    mainHandler.post {
                        if (remoteService === remote) {
                            Log.e(TAG, "Transformer registration failed (transient): $reason")
                            handleDeadBinding("register failed: $reason")
                        }
                    }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            // AMS still retains this BIND_AUTO_CREATE connection until unbindService() or onBindingDied().
            remoteBinding = false
            remoteService = null
            setStatus(if (keepAlive || fcitxBound) Status.DISCONNECTED else Status.IDLE)
            Log.d(TAG, "Disconnected from fcitx5-android")
        }

        override fun onBindingDied(name: ComponentName) {
            Log.w(TAG, "Binding died for fcitx5-android IPC, reconnecting")
            handleDeadBinding("binding died")
        }

        override fun onNullBinding(name: ComponentName) {
            Log.w(TAG, "Null binding received from fcitx5-android IPC")
            handleDeadBinding("null binding")
        }
    }

    override fun onBind(intent: Intent): IBinder {
        fcitxBound = true
        reconnectAttempts = 0
        setBoundByFcitx(true)
        // Once hosted by fcitx5-android, drop the fallback foreground notification.
        exitForegroundIfNeeded()
        Log.d(TAG, "Bound by fcitx5-android")
        ensureRemoteConnection("bound by fcitx5-android")
        return messenger.binder
    }

    override fun onRebind(intent: Intent?) {
        fcitxBound = true
        reconnectAttempts = 0
        setBoundByFcitx(true)
        exitForegroundIfNeeded()
        Log.d(TAG, "Rebound by fcitx5-android")
        ensureRemoteConnection("rebound by fcitx5-android")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requestedForeground = intent?.getBooleanExtra(EXTRA_START_FOREGROUND, false) == true
        if (requestedForeground) {
            if (!enterForeground()) {
                // Always stopSelf(startId) to clear the started state if FGS startup was rejected.
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }

        if (!PreferenceStore.getEnabled(this)) {
            keepAlive = false
            exitForegroundIfNeeded()
            if (!fcitxBound) {
                cancelReconnect()
                disconnectRemoteService()
                setStatus(Status.IDLE)
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (intent == null || intent.action == ACTION_START_KEEPALIVE) {
            keepAlive = true
            reconnectAttempts = 0
            if (fcitxBound) {
                exitForegroundIfNeeded()
            } else if (!isInForeground) {
                // START_STICKY restart (intent == null) or non-FG start: best-effort promote to foreground.
                enterForeground()
            }
            val source = if (intent == null) "restarted by system" else "keepalive start"
            Log.d(TAG, "Keep-alive active ($source)")
            ensureRemoteConnection(source)
        }
        return START_STICKY
    }

    override fun onUnbind(intent: Intent?): Boolean {
        fcitxBound = false
        setBoundByFcitx(false)
        if (!keepAlive || !PreferenceStore.getEnabled(this)) {
            keepAlive = false
            cancelReconnect()
            disconnectRemoteService()
            setStatus(Status.IDLE)
            stopSelf()
        } else if (!isInForeground) {
            // fcitx5 dropped its binding while keep-alive is enabled: restore foreground protection.
            enterForeground()
        }
        Log.d(TAG, "Unbound from fcitx5-android plugin connection")
        // Return true so onRebind() is invoked if fcitx5-android binds again while keepAlive is active.
        return true
    }

    override fun onDestroy() {
        cancelReconnect()
        disconnectRemoteService()
        exitForegroundIfNeeded()
        keepAlive = false
        fcitxBound = false
        setBoundByFcitx(false)
        setStatus(Status.IDLE)
        ipcExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun handleDeadBinding(reason: String) {
        disconnectRemoteService()
        if (keepAlive || fcitxBound) {
            setStatus(Status.DISCONNECTED)
            scheduleReconnect(reason)
        } else {
            setStatus(Status.IDLE)
        }
    }

    private fun scheduleReconnect(reason: String) {
        if (reconnectAttempts >= RECONNECT_DELAYS_MS.size) {
            Log.w(TAG, "Reconnect attempts exhausted after $reason")
            return
        }
        cancelReconnect()
        val delayMs = RECONNECT_DELAYS_MS[reconnectAttempts++]
        val task = Runnable {
            reconnectRunnable = null
            if (keepAlive || fcitxBound) {
                ensureRemoteConnection("reconnect #$reconnectAttempts ($reason)")
            }
        }
        reconnectRunnable = task
        mainHandler.postDelayed(task, delayMs)
        Log.d(TAG, "Scheduled IPC reconnect in ${delayMs}ms ($reason)")
    }

    private fun cancelReconnect() {
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        reconnectRunnable = null
    }

    private fun ensureRemoteConnection(source: String) {
        if (remoteService != null || remoteBinding) {
            Log.d(TAG, "Skip remote bind ($source): already connected or connecting")
            return
        }
        cancelReconnect()
        if (remoteConnectionBound) {
            // Release any stale binding left over from an earlier disconnect before binding fresh.
            runCatching { unbindService(connection) }
            remoteConnectionBound = false
        }
        try {
            remoteBinding = true
            val bound = bindService(
                Intent("$FCITX_APP_ID.IPC").setPackage(FCITX_APP_ID),
                connection,
                Context.BIND_AUTO_CREATE
            )
            if (bound) {
                remoteConnectionBound = true
                setStatus(Status.CONNECTING)
                Log.d(TAG, "Binding to fcitx5-android IPC ($source)")
            } else {
                remoteBinding = false
                runCatching { unbindService(connection) }
                setStatus(Status.IPC_FAILED, "bindService 返回 false，请确认 fcitx5-android 已安装并运行")
                Log.w(TAG, "bindService returned false ($source) — IPC service unavailable or permission denied")
                if (keepAlive || fcitxBound) {
                    scheduleReconnect("bindService false")
                }
            }
        } catch (e: SecurityException) {
            remoteBinding = false
            runCatching { unbindService(connection) }
            setStatus(Status.IPC_FAILED, "IPC 权限被拒绝，请确认插件与 fcitx5-android 使用相同签名证书")
            Log.e(TAG, "IPC bind denied ($source) — signing certificate mismatch? ${e.message}")
        }
    }

    private fun disconnectRemoteService() {
        val remoteToUnregister = remoteService
        remoteService = null
        if (remoteToUnregister != null) {
            runCatching {
                ipcExecutor.execute {
                    runCatching { remoteToUnregister.unregisterClipboardEntryTransformer(transformer) }
                }
            }
        }
        if (remoteConnectionBound || remoteBinding) {
            runCatching { unbindService(connection) }
        }
        remoteBinding = false
        remoteConnectionBound = false
    }

    private fun enterForeground(): Boolean {
        val notification = buildKeepAliveNotification()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isInForeground = true
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "startForeground denied: ${e.message}")
            false
        } catch (e: IllegalStateException) {
            Log.w(TAG, "startForeground not allowed: ${e.message}")
            false
        }
    }

    private fun exitForegroundIfNeeded() {
        if (!isInForeground) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        isInForeground = false
    }

    private fun buildKeepAliveNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm != null && nm.getNotificationChannel(NOTIFICATION_CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    getString(R.string.keepalive_notification_channel_name),
                    NotificationManager.IMPORTANCE_MIN
                ).apply {
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }

        val openSettingsIntent = Intent(this, PluginActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingIntent = PendingIntent.getActivity(this, 0, openSettingsIntent, pendingFlags)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle(getString(R.string.keepalive_notification_title))
            .setContentText(getString(R.string.keepalive_notification_text))
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }
}

class PluginActivity : Activity() {

    private lateinit var binding: ActivityPluginBinding
    private var statusProbeGeneration = 0
    private var statusProbeConnection: ServiceConnection? = null
    private val logcatGeneration = AtomicInteger(0)
    @Volatile
    private var activeLogcatProcess: Process? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val logcatExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "clipboard-logcat-reader").also { it.isDaemon = true }
    }
    private val probeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "clipboard-ipc-probe").also { it.isDaemon = true }
    }
    private val delayedStatusRefresh = Runnable {
        if (isActive) refreshConnectionStatus()
    }
    private val serviceStatusListener: () -> Unit = {
        mainHandler.post {
            if (isActive) refreshConnectionStatus()
        }
    }

    /** Guards background logcat threads from updating a paused/destroyed activity. */
    @Volatile
    private var isActive = false

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        refreshClipboardPreview()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPluginBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyEdgeToEdgeInsets()

        val savedUrl = PreferenceStore.getUrl(this)
        binding.currentUrlText.text = savedUrl.ifEmpty { getString(R.string.url_not_set) }
        binding.urlInput.setText(savedUrl)
        binding.ignoreCertCheckbox.isChecked = PreferenceStore.getIgnoreCert(this)
        updateSslLayoutVisibility(binding.urlInput.text?.toString() ?: "")

        binding.enableSwitch.isChecked = PreferenceStore.getEnabled(this)
        binding.enableSwitch.setOnCheckedChangeListener { _, checked ->
            PreferenceStore.setEnabled(this, checked)
            if (checked) {
                PluginWatchdogJob.schedule(this)
                if (!MainService.isBoundByFcitx) {
                    MainService.startKeepAlive(this, foreground = true)
                }
            } else {
                PluginWatchdogJob.cancel(this)
                // Always clear started keep-alive state even when fcitx5 currently holds a binding.
                MainService.stopKeepAlive(this)
            }
            binding.connectionStatusText.removeCallbacks(delayedStatusRefresh)
            binding.connectionStatusText.postDelayed(delayedStatusRefresh, 400)
        }

        setupKeepAliveSection()

        binding.urlInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updateSslLayoutVisibility(s?.toString() ?: "")
            }
        })

        binding.saveButton.setOnClickListener {
            val url = binding.urlInput.text?.toString().orEmpty().trim()
            if (url.isEmpty()) {
                Toast.makeText(this, getString(R.string.url_empty_warning), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!HttpSender.isValidHttpUrl(url)) {
                Toast.makeText(this, getString(R.string.url_invalid_warning), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val ignoreCert = binding.ignoreCertCheckbox.isChecked
            PreferenceStore.save(this, url, ignoreCert)
            binding.currentUrlText.text = url
            Toast.makeText(this, getString(R.string.settings_saved), Toast.LENGTH_SHORT).show()
        }

        binding.refreshLogButton.setOnClickListener { refreshDynamicState() }
    }

    override fun onResume() {
        super.onResume()
        isActive = true
        MainService.statusListener = serviceStatusListener
        val enabled = PreferenceStore.getEnabled(this)
        binding.enableSwitch.isChecked = enabled
        var justStartedKeepAlive = false
        if (enabled) {
            PluginWatchdogJob.schedule(this)
            if (!MainService.isBoundByFcitx && !MainService.isConnected()) {
                justStartedKeepAlive = MainService.startKeepAlive(this, foreground = true)
            }
        }
        PreferenceStore.addOnChangeListener(this, prefsListener)
        refreshBatteryStatus()
        refreshClipboardPreview()
        refreshLogcat()
        if (justStartedKeepAlive && MainService.status == MainService.Status.IDLE) {
            // Avoid a duplicate cross-process bindService probe while MainService is already booting up.
            renderConnectionStatus(
                getString(R.string.connection_status_connecting),
                STATUS_COLOR_INFO,
                STATUS_BG_INFO
            )
            binding.connectionStatusText.removeCallbacks(delayedStatusRefresh)
            binding.connectionStatusText.postDelayed(delayedStatusRefresh, 800)
        } else {
            refreshConnectionStatus()
        }
    }

    override fun onPause() {
        super.onPause()
        isActive = false
        if (MainService.statusListener === serviceStatusListener) {
            MainService.statusListener = null
        }
        binding.connectionStatusText.removeCallbacks(delayedStatusRefresh)
        cancelStatusProbe()
        PreferenceStore.removeOnChangeListener(this, prefsListener)
    }

    override fun onDestroy() {
        activeLogcatProcess?.destroyForcibly()
        activeLogcatProcess = null
        logcatExecutor.shutdownNow()
        probeExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun applyEdgeToEdgeInsets() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (isNight) 0 else mask, mask)
        }
        val baseLeft = binding.contentContainer.paddingLeft
        val baseTop = binding.contentContainer.paddingTop
        val baseRight = binding.contentContainer.paddingRight
        val baseBottom = binding.contentContainer.paddingBottom
        binding.root.setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or
                        WindowInsets.Type.displayCutout() or
                        WindowInsets.Type.ime()
                )
                binding.contentContainer.setPadding(
                    baseLeft + bars.left,
                    baseTop + bars.top,
                    baseRight + bars.right,
                    baseBottom + bars.bottom
                )
            } else {
                @Suppress("DEPRECATION")
                binding.contentContainer.setPadding(
                    baseLeft + insets.systemWindowInsetLeft,
                    baseTop + insets.systemWindowInsetTop,
                    baseRight + insets.systemWindowInsetRight,
                    baseBottom + insets.systemWindowInsetBottom
                )
            }
            insets
        }
        binding.root.requestApplyInsets()
    }

    private fun setupKeepAliveSection() {
        val isXiaomi = KeepAlivePermissions.isXiaomiDevice()
        binding.keepaliveHintText.text = getString(
            if (isXiaomi) R.string.keepalive_hint_xiaomi else R.string.keepalive_hint_generic
        )
        binding.btnIgnoreBattery.setOnClickListener {
            KeepAlivePermissions.requestIgnoreBatteryOptimization(this)
        }
        binding.btnAppSettings.setOnClickListener {
            KeepAlivePermissions.openAppDetailsSettings(this)
        }
    }

    private fun refreshDynamicState() {
        refreshBatteryStatus()
        refreshClipboardPreview()
        refreshConnectionStatus()
        refreshLogcat()
    }

    private fun refreshBatteryStatus() {
        val ignored = KeepAlivePermissions.isBatteryOptimizationIgnored(this)
        binding.batteryStatusText.text = getString(
            if (ignored) R.string.keepalive_battery_allowed else R.string.keepalive_battery_restricted
        )
        applyPillStyle(
            binding.batteryStatusText,
            if (ignored) STATUS_COLOR_SUCCESS else STATUS_COLOR_WARNING,
            if (ignored) STATUS_BG_SUCCESS else STATUS_BG_WARNING
        )
        binding.btnIgnoreBattery.visibility = if (ignored) View.GONE else View.VISIBLE
    }

    private fun refreshClipboardPreview() {
        val lastClip = PreferenceStore.getLastClipboard(this)
        binding.clipboardPreview.text = lastClip.ifEmpty { getString(R.string.clipboard_empty) }
    }

    private fun refreshConnectionStatus() {
        when (MainService.status) {
            MainService.Status.IDLE -> probeIdleConnectionStatus()
            MainService.Status.CONNECTING -> {
                cancelStatusProbe()
                renderConnectionStatus(
                    getString(R.string.connection_status_connecting),
                    STATUS_COLOR_INFO,
                    STATUS_BG_INFO
                )
            }
            MainService.Status.CONNECTED -> {
                cancelStatusProbe()
                if (MainService.isBoundByFcitx) {
                    renderConnectionStatus(
                        getString(R.string.connection_status_connected),
                        STATUS_COLOR_SUCCESS,
                        STATUS_BG_SUCCESS
                    )
                } else {
                    renderConnectionStatus(
                        getString(R.string.connection_status_connected_keepalive),
                        STATUS_COLOR_WARNING,
                        STATUS_BG_WARNING
                    )
                }
            }
            MainService.Status.IPC_FAILED -> {
                cancelStatusProbe()
                renderConnectionStatus(
                    getString(
                        R.string.connection_status_failed,
                        MainService.failReason ?: getString(R.string.connection_status_unknown_reason)
                    ),
                    STATUS_COLOR_ERROR,
                    STATUS_BG_ERROR
                )
            }
            MainService.Status.DISCONNECTED -> {
                cancelStatusProbe()
                renderConnectionStatus(
                    getString(R.string.connection_status_disconnected),
                    STATUS_COLOR_WARNING,
                    STATUS_BG_WARNING
                )
            }
        }
    }

    private fun probeIdleConnectionStatus() {
        cancelStatusProbe()
        renderConnectionStatus(
            getString(R.string.connection_status_checking),
            STATUS_COLOR_NEUTRAL,
            STATUS_BG_NEUTRAL
        )

        val generation = ++statusProbeGeneration
        val connection = object : ServiceConnection {
            var bound = false

            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                val remote = IFcitxRemoteService.Stub.asInterface(service)
                runCatching {
                    probeExecutor.execute {
                        val state = try {
                            val loadedPlugins = remote.getLoadedPlugins()
                            if (loadedPlugins.containsKey(packageName)) {
                                Triple(
                                    getString(R.string.connection_status_loaded_waiting),
                                    STATUS_COLOR_NEUTRAL,
                                    STATUS_BG_NEUTRAL
                                )
                            } else {
                                Triple(
                                    getString(R.string.connection_status_not_loaded),
                                    STATUS_COLOR_WARNING,
                                    STATUS_BG_WARNING
                                )
                            }
                        } catch (e: SecurityException) {
                            Triple(
                                getString(R.string.connection_status_permission_denied),
                                STATUS_COLOR_ERROR,
                                STATUS_BG_ERROR
                            )
                        } catch (e: Exception) {
                            Triple(
                                getString(
                                    R.string.connection_status_failed,
                                    e.message ?: e.javaClass.simpleName
                                ),
                                STATUS_COLOR_ERROR,
                                STATUS_BG_ERROR
                            )
                        }
                        mainHandler.post { finish(state) }
                    }
                }.onFailure {
                    finish(
                        Triple(
                            getString(R.string.connection_status_remote_unavailable),
                            STATUS_COLOR_WARNING,
                            STATUS_BG_WARNING
                        )
                    )
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                finish(
                    Triple(
                        getString(R.string.connection_status_remote_unavailable),
                        STATUS_COLOR_WARNING,
                        STATUS_BG_WARNING
                    )
                )
            }

            override fun onBindingDied(name: ComponentName) {
                finish(
                    Triple(
                        getString(R.string.connection_status_remote_unavailable),
                        STATUS_COLOR_WARNING,
                        STATUS_BG_WARNING
                    )
                )
            }

            override fun onNullBinding(name: ComponentName) {
                finish(
                    Triple(
                        getString(R.string.connection_status_remote_unavailable),
                        STATUS_COLOR_WARNING,
                        STATUS_BG_WARNING
                    )
                )
            }

            private fun finish(state: Triple<String, Int, Int>) {
                if (statusProbeConnection === this) {
                    statusProbeConnection = null
                }
                if (bound) {
                    runCatching { unbindService(this) }
                    bound = false
                }
                if (isActive && statusProbeGeneration == generation && MainService.status == MainService.Status.IDLE) {
                    renderConnectionStatus(state.first, state.second, state.third)
                }
            }
        }

        statusProbeConnection = connection
        try {
            connection.bound = bindService(
                Intent("$FCITX_APP_ID.IPC").setPackage(FCITX_APP_ID),
                connection,
                Context.BIND_AUTO_CREATE
            )
            if (!connection.bound) {
                statusProbeConnection = null
                runCatching { unbindService(connection) }
                renderConnectionStatus(
                    getString(R.string.connection_status_remote_unavailable),
                    STATUS_COLOR_WARNING,
                    STATUS_BG_WARNING
                )
            }
        } catch (e: SecurityException) {
            statusProbeConnection = null
            runCatching { unbindService(connection) }
            renderConnectionStatus(
                getString(R.string.connection_status_permission_denied),
                STATUS_COLOR_ERROR,
                STATUS_BG_ERROR
            )
        }
    }

    private fun cancelStatusProbe() {
        statusProbeGeneration++
        statusProbeConnection?.also { runCatching { unbindService(it) } }
        statusProbeConnection = null
    }

    private fun renderConnectionStatus(text: String, textColorRes: Int, bgColorRes: Int) {
        binding.connectionStatusText.text = text
        applyPillStyle(binding.connectionStatusText, textColorRes, bgColorRes)
    }

    private fun applyPillStyle(view: android.widget.TextView, textColorRes: Int, bgColorRes: Int) {
        view.setTextColor(getColor(textColorRes))
        view.background?.mutate()?.setTint(getColor(bgColorRes))
    }

    private fun refreshLogcat() {
        val gen = logcatGeneration.incrementAndGet()
        runCatching {
            logcatExecutor.execute {
                val output = readLogcat()
                if (isActive && logcatGeneration.get() == gen) {
                    runOnUiThread {
                        if (isActive && logcatGeneration.get() == gen) {
                            binding.logOutput.text = output.ifEmpty { getString(R.string.log_empty) }
                        }
                    }
                }
            }
        }
    }

    private fun readLogcat(): String {
        var process: Process? = null
        var killer: Runnable? = null
        return try {
            process = ProcessBuilder(
                "logcat", "-d", "-t", "3", "ClipboardPlugin:V", "ClipboardHttpSender:V", "*:S"
            ).redirectErrorStream(true).start()
            val started = process
            activeLogcatProcess = started
            // Enforce a hard 3s wall-clock cap even if logcat stdout stalls before EOF.
            killer = Runnable { started.destroyForcibly() }.also {
                mainHandler.postDelayed(it, 3_000L)
            }
            val output = started.inputStream.bufferedReader().use { it.readText() }.trim()
            if (!started.waitFor(3, TimeUnit.SECONDS)) {
                started.destroyForcibly()
            }
            output
        } catch (e: Exception) {
            "读取日志失败: ${e.message}"
        } finally {
            killer?.let { mainHandler.removeCallbacks(it) }
            if (activeLogcatProcess === process) {
                activeLogcatProcess = null
            }
            process?.destroy()
        }
    }

    private fun updateSslLayoutVisibility(url: String) {
        val isHttps = url.trim().lowercase().startsWith("https://")
        binding.ignoreCertLayout.visibility = if (isHttps) View.VISIBLE else View.GONE
        if (!isHttps) {
            binding.ignoreCertCheckbox.isChecked = false
        }
    }
}
