package com.norman.webviewup.lib.hook

import org.junit.Assert.assertEquals
import org.junit.Test

class WebViewUpdateServiceHookTest {
    @Test
    fun aSwappedWebViewDrawsInTheAppsProcess() {
        val hook = WebViewUpdateServiceHook(null, "com.google.android.webview")
        val proxy = WebViewUpdateServiceHook::class.java.getDeclaredField("proxy")
            .apply { isAccessible = true }.get(hook)
        val multiProcess = proxy.javaClass.getDeclaredMethod("isMultiProcessEnabled")
            .apply { isAccessible = true }.invoke(proxy)
        assertEquals(false, multiProcess)
    }
}
