package com.readest.webview_upgrade

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import android.os.Process
import android.util.Log
import android.webkit.WebView
import androidx.startup.Initializer
import com.norman.webviewup.lib.WebViewReplace
import com.norman.webviewup.lib.WebViewReplaceException
import java.io.File

// Bootstraps a WebView swap on devices whose system WebView is too old
// (Huawei e-ink readers, Moaan / Rockchip ROMs, AOSP builds without Play
// Store, etc.) by redirecting our in-process WebView loader to a sideloaded
// com.google.android.webview when one is installed and recent enough.
//
// When neither is recent enough, OutdatedNotice offers a WebView that only this
// app uses: WebViewStore downloads it, and the next start swaps to its files.
//
// Runs during process attach via App Startup, *before* Application.onCreate
// and long before Tauri/Wry creates any WebView. That ordering is the only
// window in which WebViewUpgrade is allowed to swap the provider — once any
// WebView exists in the process, the binding is locked.
//
// Thresholds (MIN_UPGRADE_MAJOR / MIN_SUPPORTED_MAJOR) come from
// `plugins.webview-upgrade` in the host's tauri.conf.json — baked into
// WebViewUpgradeConfig at Gradle build time. See build.gradle.kts.
class WebViewUpgradeInitializer : Initializer<Unit> {

    override fun create(context: Context) {
        if (!isMainProcess(context)) return
        try {
            maybeUpgradeWebView(context)
        } catch (t: Throwable) {
            Log.w(TAG, "WebView upgrade skipped due to unexpected error", t)
        }
    }

    override fun dependencies(): List<Class<out Initializer<*>>> = emptyList()

    private fun maybeUpgradeWebView(context: Context) {
        Log.i(
            TAG,
            "Device: manufacturer=${Build.MANUFACTURER} model=${Build.MODEL} " +
                "sdk=${Build.VERSION.SDK_INT} abis=${Build.SUPPORTED_ABIS.joinToString(",")}"
        )
        Log.i(
            TAG,
            "Config: minUpgradeMajor=${WebViewUpgradeConfig.MIN_UPGRADE_MAJOR} " +
                "minSupportedMajor=${WebViewUpgradeConfig.MIN_SUPPORTED_MAJOR}"
        )

        val systemPkg = try {
            WebView.getCurrentWebViewPackage()
        } catch (t: Throwable) {
            Log.w(TAG, "getCurrentWebViewPackage failed", t)
            null
        }
        if (systemPkg != null) {
            Log.i(
                TAG,
                "System WebView: package=${systemPkg.packageName} " +
                    "versionName=${systemPkg.versionName} " +
                    "versionCode=${versionCodeCompat(systemPkg)}"
            )
        } else {
            Log.w(TAG, "System WebView: NONE / could not query")
        }

        // Probed for diagnostic logs. The manifest's <queries> entries must
        // match these or PackageManager.getPackageInfo() returns null on
        // Android 11+.
        for (pkg in PROBED_PACKAGES) {
            describeInstalled(context, pkg)
        }

        val systemMajor = majorOf(systemPkg?.versionName)
        val androidWebViewMajor = installedPackageMajor(context, ANDROID_WEBVIEW_PKG)
        val upgradeCandidates = UPGRADE_CANDIDATES.map { pkg ->
            pkg to installedPackageMajor(context, pkg)
        }

        val store = WebViewStore(File(context.noBackupFilesDir, "webview"))
        // The major this start would get without the downloaded WebView.
        val otherMajor = if (systemMajor >= WebViewUpgradeConfig.MIN_UPGRADE_MAJOR) systemMajor
            else maxOf(systemMajor, upgradeCandidates.maxOf { (_, major) -> major })
        if (maybeUseDownloaded(context, store, otherMajor)) return

        val upgradedSuccessfully = maybeRunUpgrade(context, systemMajor, upgradeCandidates)

        // Notice condition: if neither com.android.webview nor any of the
        // upgrade candidates (com.google.android.webview plus the .beta /
        // .dev / .canary channels as fallbacks for devices where the stable
        // channel is also locked) meets the "supported" threshold AND we
        // didn't successfully upgrade to a recent provider, the user is
        // about to see a degraded render. Schedule a modal AlertDialog for
        // the first Activity that comes to the foreground.
        // "Not installed" (-1) is treated as "below threshold" — the user
        // can't render from it.
        //
        // Short-circuit: if the system's *currently active* WebView provider
        // already meets MIN_SUPPORTED_MAJOR (covers vendor providers such as
        // com.huawei.webview that aren't in UPGRADE_CANDIDATES), suppress the
        // notice — rendering will work, even if we couldn't swap to a Google
        // WebView candidate.
        if (!upgradedSuccessfully &&
            systemMajor < WebViewUpgradeConfig.MIN_SUPPORTED_MAJOR &&
            androidWebViewMajor < WebViewUpgradeConfig.MIN_SUPPORTED_MAJOR &&
            upgradeCandidates.all { (_, major) -> major < WebViewUpgradeConfig.MIN_SUPPORTED_MAJOR }
        ) {
            val download = pickDownload(store)
            Log.w(TAG, "Scheduling outdated-WebView notice, download=${download?.version}")
            OutdatedNotice(store, download).schedule(context.applicationContext as Application)
        } else {
            store.clear()
        }
    }

    // Uses the downloaded WebView only while it is the newest one here, so that
    // Chromium never sees a downgrade: it deletes the app's web data on one.
    private fun maybeUseDownloaded(
        context: Context,
        store: WebViewStore,
        otherMajor: Int,
    ): Boolean {
        val dir = store.newest()?.takeIf {
            WebViewUpgradeConfig.DOWNLOADS.isNotEmpty() && majorOf(it.name) > otherMajor
        }
        store.keepOnly(dir)
        if (dir == null) return false
        if (!store.beginStart(dir)) {
            Log.e(TAG, "Downloaded WebView ${dir.name} failed to start twice; removed")
            return false
        }
        try {
            WebViewReplace.replace(context, "$dir/base.apk", "$dir/lib")
        } catch (e: WebViewReplaceException) {
            Log.e(TAG, "Could not use the downloaded WebView ${dir.name}; removed", e)
            store.reject(dir)
            return false
        }
        store.endStart()
        Log.i(TAG, "Using the downloaded WebView ${WebViewReplace.getReplaceWebViewVersion()}")
        StartWatch(store, dir, pickDownload(store)).register(context.applicationContext as Application)
        return true
    }

    private fun maybeRunUpgrade(
        context: Context,
        systemMajor: Int,
        candidates: List<Pair<String, Int>>,
    ): Boolean {
        if (systemMajor < 0) {
            Log.i(TAG, "Could not determine system WebView major version; leaving as-is")
            return false
        }
        if (systemMajor >= WebViewUpgradeConfig.MIN_UPGRADE_MAJOR) {
            Log.i(
                TAG,
                "System WebView major=$systemMajor >= ${WebViewUpgradeConfig.MIN_UPGRADE_MAJOR}; " +
                    "no upgrade needed"
            )
            return true
        }
        // Candidates are tried in preference order — stable channel first,
        // then the .dev channel for users whose stable WebView is itself
        // not updatable.
        val viable = candidates.firstOrNull { (_, major) ->
            major >= WebViewUpgradeConfig.MIN_UPGRADE_MAJOR
        }
        if (viable == null) {
            val summary = candidates.joinToString { (pkg, major) -> "$pkg=$major" }
            Log.w(
                TAG,
                "System WebView major=$systemMajor < ${WebViewUpgradeConfig.MIN_UPGRADE_MAJOR}, " +
                    "but no upgrade candidate is viable ($summary). " +
                    "Sideload a recent $GOOGLE_WEBVIEW_PKG APK to fix rendering."
            )
            return false
        }
        val (pkg, major) = viable

        Log.i(TAG, "Upgrading WebView: system major=$systemMajor -> $pkg major=$major")
        return try {
            WebViewReplace.replace(context, context.packageManager.getPackageInfo(pkg, 0))
            Log.i(
                TAG,
                "WebView upgraded to ${WebViewReplace.getReplaceWebViewPackageName()} " +
                    "${WebViewReplace.getReplaceWebViewVersion()}"
            )
            true
        } catch (e: WebViewReplaceException) {
            Log.w(TAG, "WebView upgrade failed", e)
            false
        }
    }

    private fun pickDownload(store: WebViewStore): WebViewDownload? {
        val abis = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
        return store.pick(WebViewUpgradeConfig.DOWNLOADS, abis.first(), Build.VERSION.SDK_INT)
    }

    private fun describeInstalled(context: Context, pkg: String) {
        val info = try {
            context.packageManager.getPackageInfo(pkg, 0)
        } catch (_: Throwable) {
            null
        }
        if (info == null) {
            Log.i(TAG, "Candidate $pkg: NOT installed (or hidden by package visibility)")
            return
        }
        val major = majorOf(info.versionName)
        val sourceDir = info.applicationInfo?.sourceDir
        Log.i(
            TAG,
            "Candidate $pkg: installed versionName=${info.versionName} " +
                "major=$major sourceDir=$sourceDir"
        )
    }

    private fun installedPackageMajor(context: Context, pkg: String): Int = try {
        majorOf(context.packageManager.getPackageInfo(pkg, 0).versionName)
    } catch (_: Throwable) {
        -1
    }

    // PackageInfo.longVersionCode was introduced in API 28 (P). The plugin's
    // minSdk is 21, and devices in the wild (e.g. Kobo mooInk Plus 2 on API 27)
    // still call into here, so an unguarded read crashes with NoSuchMethodError.
    // Fall back to the deprecated int versionCode on API < 28.
    @Suppress("DEPRECATION")
    private fun versionCodeCompat(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else info.versionCode.toLong()

    // App Startup invokes Initializers in the main process only when they're
    // declared under InitializationProvider, but the host may also pull
    // androidx.startup into sandboxed child processes transitively. Guarding
    // here keeps the hook strictly main-process even in that case.
    private fun isMainProcess(context: Context): Boolean {
        val expected = context.packageName
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return expected == Application.getProcessName()
        }
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return true
        val pid = Process.myPid()
        val processes = am.runningAppProcesses ?: return true
        return processes.firstOrNull { it.pid == pid }?.processName == expected
    }

    companion object {
        private const val TAG = "WebViewUpgrade"
        private const val GOOGLE_WEBVIEW_PKG = "com.google.android.webview"
        private const val GOOGLE_WEBVIEW_BETA_PKG = "com.google.android.webview.beta"
        private const val GOOGLE_WEBVIEW_DEV_PKG = "com.google.android.webview.dev"
        private const val GOOGLE_WEBVIEW_CANARY_PKG = "com.google.android.webview.canary"
        private const val ANDROID_WEBVIEW_PKG = "com.android.webview"

        // Upgrade preference order: stable first, then progressively less
        // stable channels as fallbacks for devices where the stable
        // com.google.android.webview is also pinned to an old version and
        // can't be updated through normal channels.
        private val UPGRADE_CANDIDATES = listOf(
            GOOGLE_WEBVIEW_PKG,
            GOOGLE_WEBVIEW_BETA_PKG,
            GOOGLE_WEBVIEW_DEV_PKG,
            GOOGLE_WEBVIEW_CANARY_PKG,
        )

        private val PROBED_PACKAGES = listOf(
            GOOGLE_WEBVIEW_PKG,
            GOOGLE_WEBVIEW_BETA_PKG,
            GOOGLE_WEBVIEW_DEV_PKG,
            GOOGLE_WEBVIEW_CANARY_PKG,
            ANDROID_WEBVIEW_PKG,
            "com.android.chrome",
            "com.huawei.webview",
        )
    }
}
