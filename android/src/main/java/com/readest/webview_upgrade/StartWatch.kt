package com.readest.webview_upgrade

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

/**
 * Watches a start on the downloaded WebView in [dir]. It went well once the
 * page process answers. Leaving the app before that is no failure; dying is.
 */
internal class StartWatch(
    private val store: WebViewStore,
    private val dir: File,
    private val download: WebViewDownload?,
) : ActivityCallbacks {
    private val handler = Handler(Looper.getMainLooper())

    fun register(app: Application) = app.registerActivityLifecycleCallbacks(this)

    // The activity makes its WebView right after this.
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        store.beginStart(dir)
    }

    override fun onActivityResumed(activity: Activity) {
        store.beginStart(dir)
        check(activity)
    }

    override fun onActivityPaused(activity: Activity) {
        handler.removeCallbacksAndMessages(null)
        store.endStart()
    }

    override fun onActivityDestroyed(activity: Activity) = store.endStart()

    private fun check(activity: Activity) {
        handler.postDelayed({
            findWebView(activity.window.decorView)?.evaluateJavascript("1") { worked(activity) }
            check(activity)
        }, 2_000)
    }

    private fun worked(activity: Activity) {
        handler.removeCallbacksAndMessages(null)
        activity.application.unregisterActivityLifecycleCallbacks(this)
        store.startWorked()
        fetchNewer(activity)
    }

    // The host's update lists a newer WebView: have it ready for the next start.
    private fun fetchNewer(context: Context) {
        val newer = download?.takeIf { VERSION_ORDER.compare(it.version, dir.name) > 0 } ?: return
        val network = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (network.isActiveNetworkMetered) return
        thread(name = "webview-download") {
            try {
                store.fetch(newer, {})
                Log.i("WebViewUpgrade", "Downloaded WebView ${newer.version} for the next start")
            } catch (e: IOException) {
                Log.w("WebViewUpgrade", "Could not download WebView ${newer.version}", e)
            }
        }
    }

    private fun findWebView(view: View): WebView? = when (view) {
        is WebView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findWebView(view.getChildAt(it)) }
        else -> null
    }
}
