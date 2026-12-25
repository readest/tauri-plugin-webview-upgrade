package com.readest.webview_upgrade

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface.BUTTON_NEGATIVE
import android.content.DialogInterface.BUTTON_POSITIVE
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.InsetDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.format.Formatter
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.updateLayoutParams
import com.google.android.material.button.MaterialButton
import com.google.android.material.shape.CornerFamily
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel
import java.io.IOException
import kotlin.concurrent.thread

private const val TAG = "WebViewUpgrade"

private val WEBVIEW_DOWNLOAD_LINKS = listOf(
    "APKMirror" to "https://www.apkmirror.com/apk/google-inc/android-system-webview/",
    "Uptodown" to "https://android-system-webview.en.uptodown.com/android",
)

// Tells that the WebView is too old and offers [download], or links to the APKs
// when there is none for this device.
//
// AlertDialog (vs the old Toast): doesn't auto-dismiss, has system-themed
// buttons users must tap to acknowledge, and renders at the device's standard
// dialog text size (Toast's font was too small for serious messages). The text
// comes from the per-locale string resource, so the user's system language
// picks one of the bundled translations.
internal class OutdatedNotice(
    private val store: WebViewStore,
    private val download: WebViewDownload?,
) {
    // The Initializer runs before any Activity exists; an AlertDialog can only
    // be shown against a live Activity, so we hook ActivityLifecycleCallbacks
    // and surface the notice on the first onActivityResumed.
    fun schedule(app: Application) {
        app.registerActivityLifecycleCallbacks(object : ActivityCallbacks {
            private var shown = false

            override fun onActivityResumed(activity: Activity) {
                if (shown) return
                if (activity.isFinishing || activity.isDestroyed) return
                shown = true
                app.unregisterActivityLifecycleCallbacks(this)
                if (download == null) {
                    val message = activity.getString(R.string.webview_upgrade_outdated_message)
                    showDialog(activity, withLinks(activity, message), null)
                } else {
                    offer(activity, download)
                }
            }
        })
    }

    private fun offer(activity: Activity, download: WebViewDownload) {
        val size = formatSize(activity, download.size)
        val dialog = showDialog(
            activity,
            activity.getString(R.string.webview_upgrade_offer_message, size),
            activity.getString(R.string.webview_upgrade_download_button),
        )
        // Set after show(): AlertDialog's own listener would close the dialog.
        dialog.getButton(BUTTON_POSITIVE).setOnClickListener { start(activity, dialog, download) }
    }

    private fun start(activity: Activity, dialog: AlertDialog, download: WebViewDownload) {
        val text = dialog.findViewById<TextView>(android.R.id.message)!!
        val button = dialog.getButton(BUTTON_POSITIVE)
        fun show(percent: Int) {
            text.text = activity.getString(R.string.webview_upgrade_progress_message, percent)
        }
        show(0)
        button.visibility = View.GONE
        dialog.setCanceledOnTouchOutside(false)
        // E-readers drop Wi-Fi when they sleep.
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        thread(name = "webview-download") {
            try {
                val done = store.fetch(
                    download,
                    progress = { percent -> activity.runOnUiThread { show(percent) } },
                    cancelled = { !dialog.isShowing },
                )
                // Cancelled while it was unpacked: it is there for the next start.
                if (done) activity.runOnUiThread { if (dialog.isShowing) restart(activity) }
            } catch (e: IOException) {
                Log.w(TAG, "WebView download failed", e)
                activity.runOnUiThread {
                    text.text = if (e is NoSpaceException) {
                        val missing = formatSize(activity, e.missing)
                        activity.getString(R.string.webview_upgrade_no_space_message, missing)
                    } else {
                        withLinks(activity, activity.getString(R.string.webview_upgrade_failed_message))
                    }
                    button.setText(R.string.webview_upgrade_retry_button)
                    button.visibility = View.VISIBLE
                    dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
    }

    // With a no-break space, so that number and unit stay on one line.
    private fun formatSize(context: Context, bytes: Long): String =
        Formatter.formatShortFileSize(context, bytes).replace(' ', '\u00A0')

    // A provider can only be swapped before the process has made a WebView.
    private fun restart(activity: Activity) {
        activity.startActivity(Intent.makeRestartActivityTask(activity.componentName))
        Process.killProcess(Process.myPid())
    }

    // Append download hyperlinks (Play Store's WebView is a split bundle the
    // swap can't load, so point at monolithic builds; Uptodown is the backup
    // mirror). Many e-ink ROMs ship without a browser, so taps are guarded.
    private fun withLinks(activity: Activity, message: String): SpannableString {
        val download = activity.getString(
            R.string.webview_upgrade_download_message,
            *WEBVIEW_DOWNLOAD_LINKS.map { it.first }.toTypedArray()
        )
        val text = SpannableString("$message\n\n$download")
        for ((label, url) in WEBVIEW_DOWNLOAD_LINKS) {
            val start = text.indexOf(label, message.length)
            text.setSpan(
                object : ClickableSpan() {
                    override fun onClick(widget: View) = openLink(activity, url)

                    override fun updateDrawState(ds: TextPaint) {
                        super.updateDrawState(ds)
                        // E-ink: pure black links (the Material accent renders
                        // as a gray link on the panel).
                        if (isEinkDevice()) {
                            ds.color = Color.BLACK
                            ds.isUnderlineText = true
                        }
                    }
                },
                start,
                start + label.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return text
    }

    private fun openLink(activity: Activity, url: String) {
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            // Sealed ROMs (confirmed on an iReader A10: zero https handlers)
            // ship without any browser, so the tap has nowhere to go. Land the
            // address on the clipboard so it can be pasted once a browser is
            // installed — including bundled app-store browsers — or sent to
            // another device.
            Log.w(TAG, "Cannot open $url", e)
            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("webview-download-url", url))
            Toast.makeText(activity, R.string.webview_upgrade_no_browser_toast, Toast.LENGTH_LONG).show()
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot open $url", t)
        }
    }

    // E-ink dialog chrome on the stock AlertDialog: the App already uses
    // Theme.MaterialComponents, so this dialog's fonts/layout/button are the
    // original Material design. Keep that component and change only the
    // chrome - repaint the window background as white with a black stroke
    // (no elevation/shadow, stock padding preserved via InsetDrawable) and
    // give the MaterialButtons a black stroke, or a black fill for the main
    // one of two. E-ink only; other platforms keep the dialog untouched.
    private fun showDialog(activity: Activity, text: CharSequence, action: String?): AlertDialog {
        val eink = isEinkDevice()
        val density = activity.resources.displayMetrics.density
        val stroke = (1f * density).toInt().coerceAtLeast(1)
        // Match the app's dialog tokens (themes.ts: --radius-box 1rem for
        // panels, --radius-field 0.5rem for buttons; CSS px ≈ dp here) so
        // the native dialog reads like every web dialog on the same panel.
        val radius = 16f * density
        val buttonRadius = 8f * density
        // Create first so the e-ink window attributes can be pinned BEFORE
        // show(): the window is added with whatever dim its attributes carry,
        // so clearing the dim only after show() briefly displays the stock
        // dim veil - on e-ink that is a real drawn frame that later
        // refreshes ghost.
        val dialog = AlertDialog.Builder(activity).setMessage(text).apply {
            if (action == null) {
                setPositiveButton(android.R.string.ok, null)
            } else {
                setPositiveButton(action, null)
                setNegativeButton(android.R.string.cancel, null)
            }
        }.create()
        if (eink) {
            dialog.window?.setDimAmount(0f)
            dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        dialog.show()
        if (eink) {
            val panel = MaterialShapeDrawable(
                ShapeAppearanceModel.builder()
                    .setAllCorners(CornerFamily.ROUNDED, radius)
                    .build(),
            ).apply {
                fillColor = ColorStateList.valueOf(Color.WHITE)
                strokeWidth = stroke.toFloat()
                strokeColor = ColorStateList.valueOf(Color.BLACK)
                elevation = 0f
            }
            val pad = Rect()
            dialog.window?.decorView?.background?.getPadding(pad)
            val background = if (pad.left != 0 || pad.top != 0 || pad.right != 0 || pad.bottom != 0) {
                InsetDrawable(panel, pad.left, pad.top, pad.right, pad.bottom)
            } else {
                panel
            }
            dialog.window?.setBackgroundDrawable(background)
            dialog.findViewById<TextView>(android.R.id.message)?.setTextColor(Color.BLACK)
            for (which in listOf(BUTTON_POSITIVE, BUTTON_NEGATIVE)) {
                val filled = action != null && which == BUTTON_POSITIVE
                (dialog.getButton(which) as? MaterialButton)?.let { button ->
                    button.setTextColor(if (filled) Color.WHITE else Color.BLACK)
                    button.setBackgroundColor(if (filled) Color.BLACK else Color.WHITE)
                    button.strokeWidth = stroke
                    button.strokeColor = ColorStateList.valueOf(Color.BLACK)
                    button.cornerRadius = buttonRadius.toInt()
                    if (filled) {
                        button.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                            // Both: the button style sets a left margin, which
                            // wins in an app without android:supportsRtl.
                            leftMargin = (8f * density).toInt()
                            marginStart = leftMargin
                        }
                    }
                }
            }
            // The dialog's outline shadow must be killed AFTER show():
            // generateLayout re-applies the theme-resolved elevation (16dp)
            // while showing, clobbering any pre-show value, and RenderThread
            // then draws the decor's shadow into the ~66px surface insets
            // around the panel - a gray gradient e-ink renders as a dirty
            // halo. window.setElevation reaches the live decor directly once
            // it exists, so zeroing here wins.
            dialog.window?.setElevation(0f)
        }
        dialog.findViewById<TextView>(android.R.id.message)?.movementMethod =
            LinkMovementMethod.getInstance()
        return dialog
    }
}

internal interface ActivityCallbacks : Application.ActivityLifecycleCallbacks {
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
