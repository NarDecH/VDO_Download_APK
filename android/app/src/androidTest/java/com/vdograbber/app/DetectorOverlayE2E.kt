package com.vdograbber.app

import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * v1.9.31: the floating download button that [Detector.INJECT_JS] draws over
 * the playing video.
 *
 * A real WebView loads a page with a <video>, the real injection script runs,
 * and the test asserts: the button exists and sits over the video with the
 * video's own URL, a click sends that URL to the AndroidBridge interface, and
 * a blob:/MSE source gets no button at all (the engine cannot reach it).
 */
@RunWith(AndroidJUnit4::class)
class DetectorOverlayE2E {

    private val instr = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = instr.targetContext

    companion object {
        @Volatile private var tapped: String? = null
    }

    private fun newWeb(): WebView {
        lateinit var web: WebView
        instr.runOnMainSync {
            web = WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                addJavascriptInterface(object {
                    @JavascriptInterface
                    fun reportMedia(json: String) {}

                    @JavascriptInterface
                    fun downloadOverlay(json: String) {
                        tapped = json
                    }
                }, "AndroidBridge")
            }
        }
        return web
    }

    /** A detached WebView has no viewport until it is measured and laid out. */
    private fun sizeWeb(web: WebView) = instr.runOnMainSync {
        web.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
        )
        web.layout(0, 0, 1080, 800)
    }

    private fun load(web: WebView, html: String) {
        val done = CountDownLatch(1)
        sizeWeb(web)
        instr.runOnMainSync {
            web.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    done.countDown()
                }
            }
            web.loadDataWithBaseURL("http://127.0.0.1:9/page.html", html, "text/html", "utf-8", null)
        }
        assertTrue("page must finish loading", done.await(20, TimeUnit.SECONDS))
        js(web, Detector.INJECT_JS)
    }

    /** evaluateJavascript with a latch: JS callbacks arrive on the UI thread. */
    private fun js(web: WebView, script: String): String {
        var out = "null"
        val latch = CountDownLatch(1)
        instr.runOnMainSync {
            web.evaluateJavascript(script) { v ->
                out = v ?: "null"
                latch.countDown()
            }
        }
        latch.await(15, TimeUnit.SECONDS)
        return out
    }

    private fun waitJs(web: WebView, script: String, label: String): String {
        val end = System.currentTimeMillis() + 10_000
        var last = ""
        while (System.currentTimeMillis() < end) {
            last = js(web, script)
            if (last.contains("true")) return last
            Thread.sleep(200)
        }
        throw AssertionError("timed out waiting for $label (last=$last)")
    }

    @Test
    fun buttonSitsOnTheVideoAndSendsItsUrl() {
        tapped = null
        val web = newWeb()
        try {
            load(
                web,
                "<!doctype html><html><body style='margin:0'>" +
                    "<video id='v' src='http://127.0.0.1:9/clip.mp4' " +
                    "style='width:320px;height:240px'></video></body></html>",
            )
            waitJs(web, "!!document.getElementById('__vg_dl_btn')", "the overlay button")
            waitJs(
                web,
                "(function(){var b=document.getElementById('__vg_dl_btn');" +
                    "return !!b && getComputedStyle(b).display !== 'none';})()",
                "a visible overlay button",
            )

            val url = js(web, "document.getElementById('__vg_dl_btn').__vgUrl")
            assertEquals("\"http://127.0.0.1:9/clip.mp4\"", url)

            // it must sit on the video's top-left corner, not somewhere else
            val box = js(
                web,
                "(function(){var b=document.getElementById('__vg_dl_btn').getBoundingClientRect()," +
                    "v=document.getElementById('v').getBoundingClientRect();" +
                    "return [b.top>=0 && b.top<v.bottom, b.left>=0 && b.left<v.right].join(',');})()",
            )
            assertTrue("button must be inside the video box ($box)", box.contains("true,true"))

            js(web, "document.getElementById('__vg_dl_btn').click()")
            val end = System.currentTimeMillis() + 5000
            while (tapped == null && System.currentTimeMillis() < end) Thread.sleep(100)
            val payload = tapped
            assertTrue("the click must reach AndroidBridge ($payload)", payload != null)
            assertTrue(
                "the bridge must get the video URL (got $payload)",
                payload!!.contains("http://127.0.0.1:9/clip.mp4"),
            )
        } finally {
            instr.runOnMainSync { web.destroy() }
        }
    }

    @Test
    fun sameOriginIframeVideoGetsItsOwnButton() {
        tapped = null
        val web = newWeb()
        try {
            load(
                web,
                "<!doctype html><html><body style='margin:0'>" +
                    "<iframe id='f' style='width:400px;height:300px;border:0' srcdoc=\"" +
                    "<body style='margin:0'><video id='v' src='http://127.0.0.1:9/frame.mp4' " +
                    "style='width:320px;height:240px'></video></body>\">" +
                    "</iframe></body></html>",
            )
            val sel = "document.getElementById('f').contentDocument.getElementById('__vg_dl_btn')"
            waitJs(web, "!!$sel", "the overlay button inside the iframe")
            waitJs(web, "(function(){var b=$sel;return !!b && getComputedStyle(b).display !== 'none';})()",
                "a visible iframe overlay button")

            val url = js(web, "$sel.__vgUrl")
            assertEquals("\"http://127.0.0.1:9/frame.mp4\"", url)

            // the frame's button must report the frame video and the top page
            js(web, "$sel.click()")
            val end = System.currentTimeMillis() + 5000
            while (tapped == null && System.currentTimeMillis() < end) Thread.sleep(100)
            val payload = tapped
            assertTrue("the iframe click must reach AndroidBridge ($payload)", payload != null)
            assertTrue("the bridge must get the frame video URL (got $payload)",
                payload!!.contains("http://127.0.0.1:9/frame.mp4"))
            assertTrue("the bridge must get the top page URL (got $payload)",
                payload.contains("http://127.0.0.1:9/page.html"))
        } finally {
            instr.runOnMainSync { web.destroy() }
        }
    }

    @Test
    fun blobSourceGetsNoButton() {
        val web = newWeb()
        try {
            load(
                web,
                "<!doctype html><html><body style='margin:0'>" +
                    "<video id='v' src='blob:https://example.com/6f1a' " +
                    "style='width:320px;height:240px'></video></body></html>",
            )
            // the button may be created, but it must never be shown
            val display = js(
                web,
                "(function(){var b=document.getElementById('__vg_dl_btn');" +
                    "return b ? getComputedStyle(b).display : 'missing';})()",
            )
            assertTrue("a blob: video must not show the button (display=$display)", display.contains("none"))
            val url = js(
                web,
                "(function(){var b=document.getElementById('__vg_dl_btn');return b ? String(b.__vgUrl) : '';})()",
            )
            assertTrue("a blob: video must carry no download URL (got $url)", !url.contains("blob:"))
        } finally {
            instr.runOnMainSync { web.destroy() }
        }
    }
}
