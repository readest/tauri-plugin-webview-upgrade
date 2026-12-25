package com.norman.webviewup.lib.reflect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

/** What an app sees when a system service behind the proxy refuses a call. */
class ReflectProxyTest {
    interface Service {
        fun open(name: String): String

        @Throws(IOException::class)
        fun read(name: String): String
    }

    private val service = object : Service {
        override fun open(name: String): String =
            if (name == "refused") throw SecurityException("no grant") else name

        override fun read(name: String): String = throw IOException("gone")
    }

    private fun proxy(vararg hooked: String): Service {
        val proxy = ReflectProxy(Service::class.java)
        for (name in hooked) {
            proxy.addInvoke(object : ReflectProxy.Invoke(name) {
                override fun onInvoke(context: ReflectProxy.InvokeContext) {
                    context.setResult(context.invoke())
                }
            }, true, true)
        }
        proxy.setTarget(service)
        return proxy.newProxyInstance() as Service
    }

    @Test
    fun passesResultsThrough() {
        assertEquals("book", proxy().open("book"))
        assertEquals("book", proxy("open").open("book"))
    }

    @Test
    fun throwsWhatTheServiceThrew() {
        val e = assertThrows(SecurityException::class.java) { proxy().open("refused") }
        assertEquals("no grant", e.message)
        assertThrows(IOException::class.java) { proxy().read("book") }
    }

    @Test
    fun throwsWhatTheServiceThrewFromAHookedCall() {
        assertThrows(SecurityException::class.java) { proxy("open").open("refused") }
    }
}
