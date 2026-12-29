package org.fcitx.fcitx5.android.plugin.clipboard

import android.annotation.SuppressLint
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import java.util.concurrent.atomic.AtomicLong

private const val KEEPALIVE_TAG = "ClipboardPlugin"

/**
 * 开机与覆盖升级自恢复接收器：
 * 当系统未由 fcitx5-android 拉起插件（如国产 ROM 限制跨应用绑定）时，
 * 调度看门狗并尝试以 remoteMessaging 前台服务兜底拉起，失败则交由 JobService 豁免上下文重试。
 */
class BootCompletedReceiver : BroadcastReceiver() {

    companion object {
        internal const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
        private const val BOOT_START_DEDUP_MS = 5_000L
        private val lastStartDispatchAtMs = AtomicLong(0L)

        internal fun shouldStartOnBroadcast(
            enabled: Boolean,
            alreadyConnected: Boolean
        ): Boolean = enabled && !alreadyConnected
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in setOf(
                Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_USER_UNLOCKED,
                Intent.ACTION_MY_PACKAGE_REPLACED,
                ACTION_QUICKBOOT_POWERON
            )
        ) {
            return
        }

        val enabled = runCatching { PreferenceStore.getEnabled(context) }.getOrDefault(false)
        if (!enabled) {
            Log.d(KEEPALIVE_TAG, "Broadcast ($action) ignored: plugin disabled")
            return
        }

        // 确保周期看门狗处于已调度状态，即使此次拉起被系统限制也能在后续窗口自愈
        PluginWatchdogJob.schedule(context)

        if (!shouldStartOnBroadcast(enabled = true, alreadyConnected = MainService.isConnected())) {
            Log.d(KEEPALIVE_TAG, "Broadcast ($action) skipped: already connected")
            return
        }

        val now = SystemClock.elapsedRealtime()
        val prev = lastStartDispatchAtMs.get()
        if (prev != 0L && now - prev in 0 until BOOT_START_DEDUP_MS) {
            Log.d(KEEPALIVE_TAG, "Broadcast ($action) deduplicated within ${BOOT_START_DEDUP_MS}ms")
            return
        }
        if (!lastStartDispatchAtMs.compareAndSet(prev, now)) return

        val started = MainService.startKeepAlive(context, foreground = true)
        if (!started) {
            // 失败时回滚去重窗口，避免吞掉后续具备豁免资格的广播，并调度 JobService 重试
            lastStartDispatchAtMs.compareAndSet(now, 0L)
            PluginWatchdogJob.scheduleBootRetry(context)
        }
    }
}

/**
 * JobScheduler 看门狗：
 * 利用 Android 12+ JobService.onStartJob() 的前台服务豁免上下文，在插件被系统查杀或
 * 开机拉起受限时周期性检查并在失联时自动恢复连接。
 */
class PluginWatchdogJob : JobService() {

    companion object {
        private const val JOB_ID = 2001
        private const val BOOT_RETRY_JOB_ID = 2002
        private const val WATCHDOG_INTERVAL_MS = 15 * 60 * 1000L
        private const val BOOT_RETRY_MIN_LATENCY_MS = 5_000L
        private const val BOOT_RETRY_MAX_DELAY_MS = 30_000L

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val jobInfo = JobInfo.Builder(JOB_ID, ComponentName(context, PluginWatchdogJob::class.java))
                .setPeriodic(WATCHDOG_INTERVAL_MS)
                .setPersisted(true)
                .build()
            val result = scheduler.schedule(jobInfo)
            if (result != JobScheduler.RESULT_SUCCESS) {
                Log.w(KEEPALIVE_TAG, "Failed to schedule watchdog job")
            }
        }

        fun scheduleBootRetry(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val jobInfo = JobInfo.Builder(BOOT_RETRY_JOB_ID, ComponentName(context, PluginWatchdogJob::class.java))
                .setMinimumLatency(BOOT_RETRY_MIN_LATENCY_MS)
                .setOverrideDeadline(BOOT_RETRY_MAX_DELAY_MS)
                .setPersisted(true)
                .build()
            val result = scheduler.schedule(jobInfo)
            if (result != JobScheduler.RESULT_SUCCESS) {
                Log.w(KEEPALIVE_TAG, "Failed to schedule boot retry job")
            }
        }

        fun cancel(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            scheduler.cancel(JOB_ID)
            scheduler.cancel(BOOT_RETRY_JOB_ID)
        }
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        val enabled = runCatching { PreferenceStore.getEnabled(this) }.getOrDefault(false)
        if (!enabled) {
            cancel(this)
            return false
        }
        if (MainService.isConnected()) {
            return false
        }
        Log.i(KEEPALIVE_TAG, "Watchdog restoring MainService (jobId=${params?.jobId ?: JOB_ID})")
        MainService.startKeepAlive(this, foreground = true)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = true
}

/**
 * 系统后台保活与权限跳转辅助（参考 mfca 双入口引导逻辑）：
 * HyperOS/MIUI 的「省电策略无限制」不等同于 Android 原生电池优化白名单，
 * 且跨应用 bindService 需要开启系统「自启动」。
 */
object KeepAlivePermissions {

    fun isXiaomiDevice(): Boolean {
        val manufacturer = Build.MANUFACTURER.orEmpty().lowercase()
        val brand = Build.BRAND.orEmpty().lowercase()
        return manufacturer == "xiaomi" || brand in setOf("xiaomi", "redmi", "poco")
    }

    fun isBatteryOptimizationIgnored(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * 优先定向至 com.android.settings 打开 AOSP 原生电池优化白名单弹窗，
     * 避免被 com.miui.securitycenter 劫持到仅修改小米省电策略的页面。
     */
    @SuppressLint("BatteryLife")
    fun requestIgnoreBatteryOptimization(context: Context): Boolean {
        val pkgUri = Uri.parse("package:${context.packageName}")
        val candidates = listOf(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = pkgUri
                setPackage("com.android.settings")
            },
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = pkgUri
            },
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        )
        for (intent in candidates) {
            if (runCatching { context.startActivity(intent) }.isSuccess) {
                return true
            }
        }
        Toast.makeText(context, R.string.keepalive_open_settings_failed, Toast.LENGTH_SHORT).show()
        return false
    }

    /** 打开小米安全中心的省电策略页（控制小米 Millet 无限制策略），不可用时回退应用详情页。 */
    @SuppressLint("BatteryLife")
    fun openXiaomiBatteryStrategy(context: Context) {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            setPackage("com.miui.securitycenter")
        }
        runCatching { context.startActivity(intent) }
            .onFailure { openAppDetailsSettings(context) }
    }

    fun openAppDetailsSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
        }
        runCatching { context.startActivity(intent) }
            .onFailure {
                Toast.makeText(context, R.string.keepalive_open_settings_failed, Toast.LENGTH_SHORT).show()
            }
    }
}
