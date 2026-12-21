package com.vdograbber.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the MediaStore LRU behaviour - mirrors
 * scripts/test_units.py on the desktop side (no Android framework needed).
 */
class MediaStoreTest {

    private fun fill(n: Int) {
        for (i in 0 until n) {
            MediaStore.add("http://x/$i.mp4", "mp4", "t", "p", "T")
        }
    }

    @Test
    fun `holds up to limit and evicts oldest`() {
        fill(200)
        MediaStore.add("http://x/200.mp4", "mp4", "t", "p", "T")
        val urls = MediaStore.list().map { it.url }.toSet()
        assertEquals(200, urls.size)
        assertFalse("http://x/0.mp4" in urls)
        assertTrue("http://x/200.mp4" in urls)
    }

    @Test
    fun `re-detecting touches entry - LRU not FIFO`() {
        fill(200)
        // touch the OLDEST entry (0) -> it must survive the next eviction
        assertFalse(MediaStore.add("http://x/0.mp4", "mp4", "t", "p", "T"))
        MediaStore.add("http://x/200.mp4", "mp4", "t", "p", "T")
        val urls = MediaStore.list().map { it.url }.toSet()
        assertEquals(200, urls.size)
        assertTrue("touched entry must survive", "http://x/0.mp4" in urls)
        assertFalse("entry 1 is now the LRU victim", "http://x/1.mp4" in urls)
    }

    @Test
    fun `duplicate add returns false and keeps original item`() {
        assertTrue(MediaStore.add("http://x/a.mp4", "mp4", "first", "p", "T"))
        assertFalse(MediaStore.add("http://x/a.mp4", "mp4", "second", "p", "T"))
        assertEquals(1, MediaStore.list().size)
        assertEquals("first", MediaStore.list()[0].label)
    }

    @Test
    fun `clear empties the store`() {
        fill(10)
        MediaStore.clear()
        assertEquals(0, MediaStore.list().size)
    }

    // -------------------------------------- v1.4.0 origin reset (user request)

    @Test
    fun `originOf parses scheme host and port`() {
        assertEquals("https://x.com", MediaStore.originOf("https://x.com/a/b?c#d"))
        assertEquals("https://x.com:8443", MediaStore.originOf("HTTPS://X.com:8443/a"))
        assertEquals("http://x.com", MediaStore.originOf("http://x.com:80/a"))
        assertEquals("http://x.com:8080", MediaStore.originOf("http://x.com:8080"))
        assertEquals("", MediaStore.originOf("blob:https://x.com/1"))
        assertEquals("", MediaStore.originOf("about:blank"))
    }

    @Test
    fun `main-frame navigation across origins clears the list`() {
        MediaStore.clear()
        MediaStore.onMainFrameNavigate("https://site-a.example/page1")
        fill(3)
        assertEquals(3, MediaStore.list().size)
        // same-origin navigation keeps the detections (multi-page players)
        assertEquals(0, MediaStore.onMainFrameNavigate("https://site-a.example/page2"))
        assertEquals(3, MediaStore.list().size)
        // crossing to another origin wipes them and returns the count
        assertEquals(3, MediaStore.onMainFrameNavigate("https://site-b.example/"))
        assertEquals(0, MediaStore.list().size)
        // repeated loads of the same new page stay armed and keep it empty
        assertEquals(0, MediaStore.onMainFrameNavigate("https://site-b.example/"))
        MediaStore.clear()
    }

    @Test
    fun `non-http main frame keeps the current list`() {
        MediaStore.clear()
        MediaStore.onMainFrameNavigate("https://site-a.example/")
        fill(2)
        // error pages / about:blank must not silently wipe detections
        assertEquals(0, MediaStore.onMainFrameNavigate("about:blank"))
        assertEquals(2, MediaStore.list().size)
        MediaStore.clear()
    }

    // ------------------------------ v1.9.22 media sheet ordering (field log)

    @Test
    fun `ordered puts master first, sd last, embed after every file`() {
        MediaStore.clear()
        MediaStore.add("https://cdn/p-SD.m3u8", "m3u8", "sd", "p", "T")
        MediaStore.add("https://cdn/p-master.m3u8", "m3u8", "master", "p", "T")
        MediaStore.add("https://cdn/p-HD.m3u8", "m3u8", "hd", "p", "T")
        MediaStore.add("https://cdn/clip.mp4", "mp4", "file", "p", "T")
        MediaStore.add("https://site/player/1/", "embed", "embed", "p", "T")
        val urls = MediaStore.ordered(MediaStore.list()).map { it.url }
        assertEquals("https://cdn/p-master.m3u8", urls[0])
        assertEquals("https://cdn/p-HD.m3u8", urls[1])
        assertEquals("https://cdn/p-SD.m3u8", urls[2])
        assertEquals("https://cdn/clip.mp4", urls[3])
        assertEquals("https://site/player/1/", urls[4])
        MediaStore.clear()
    }

    // ------------------------------ v1.9.39 download-all: one job per clip

    @Test
    fun `onePerClip keeps one master playlist per X clip`() {
        val urls = listOf(
            "https://video.twimg.com/amplify_video/2131794233157660672/pl/avc1/480x270/HE0o_iUXrA7HgeRn.m3u8",
            "https://video.twimg.com/amplify_video/2131794233157660672/pl/Wmf52HeYe1-2LwTo.m3u8?tag=29&v=cfc",
            "https://video.twimg.com/amplify_video/2131794233157660672/pl/avc1/3840x2160/uKlCAv0mXkY3ASrq.m3u8",
            "https://video.twimg.com/amplify_video/2131794209266892800/pl/glsgruMeJrL8QQyx.m3u8?tag=29&v=cfc",
            "https://video.twimg.com/amplify_video/2131794209266892800/pl/avc1/1280x720/QDCQSm2Gdnhna_Ik.m3u8",
            "https://cdn.example.com/a.mp4",
            "https://cdn.example.com/b.mp4",
        )
        val items = urls.map { MediaStore.Item(it, "hls", "x", "p", "T") }
        val picked = MediaStore.onePerClip(items).map { it.url }
        assertEquals(4, picked.size)
        assertTrue(picked.contains("https://video.twimg.com/amplify_video/2131794233157660672/pl/Wmf52HeYe1-2LwTo.m3u8?tag=29&v=cfc"))
        assertTrue(picked.contains("https://video.twimg.com/amplify_video/2131794209266892800/pl/glsgruMeJrL8QQyx.m3u8?tag=29&v=cfc"))
        assertTrue(picked.contains("https://cdn.example.com/a.mp4"))
        assertTrue(picked.contains("https://cdn.example.com/b.mp4"))
        // without a master playlist the largest rendition wins
        val variantsOnly = urls.take(3).filter { it.contains("/avc1/") }
            .map { MediaStore.Item(it, "m3u8", "x", "p", "T") }
        val best = MediaStore.onePerClip(variantsOnly)
        assertEquals(1, best.size)
        assertTrue(best[0].url.contains("/avc1/3840x2160/"))
        assertTrue(MediaStore.clipKeyOf(urls[0]) == MediaStore.clipKeyOf(urls[1]))
        assertTrue(MediaStore.clipKeyOf(urls[1]) != MediaStore.clipKeyOf(urls[3]))
    }

    // ------------------------------ v1.9.40 clip groups + current-page match

    @Test
    fun `clipGroups keeps every rendition and puts the best first`() {
        val urls = listOf(
            "https://video.twimg.com/amplify_video/2131794233157660672/pl/avc1/480x270/HE0o_iUXrA7HgeRn.m3u8",
            "https://video.twimg.com/amplify_video/2131794233157660672/pl/avc1/3840x2160/uKlCAv0mXkY3ASrq.m3u8",
            "https://video.twimg.com/amplify_video/2131794233157660672/pl/Wmf52HeYe1-2LwTo.m3u8?tag=29&v=cfc",
            "https://video.twimg.com/amplify_video/2131794209266892800/pl/glsgruMeJrL8QQyx.m3u8?tag=29&v=cfc",
            "https://cdn.example.com/a.mp4",
        )
        val items = urls.map { MediaStore.Item(it, "m3u8", "x", "p", "T") }
        val groups = MediaStore.clipGroups(items)
        assertEquals(3, groups.size)
        assertEquals(3, groups[0].size)
        assertTrue(groups[0][0].url.contains("/pl/Wmf52HeYe1-2LwTo.m3u8"))
        assertEquals(1, groups[1].size)
        assertEquals(1, groups[2].size)
        assertEquals("master", MediaStore.renditionTag(groups[0][0]))
        assertEquals("3840×2160", MediaStore.renditionTag(groups[0][1]))
        assertEquals("480×270", MediaStore.renditionTag(groups[0][2]))
    }

    @Test
    fun `onPage compares origin and path ignoring query and trailing slash`() {
        assertTrue(MediaStore.onPage("https://x.com/SpaceX/status/1", "https://x.com/SpaceX/status/1/?s=20"))
        assertTrue(MediaStore.onPage("https://x.com/SpaceX/status/1", "https://x.com/SpaceX/status/1#top"))
        assertFalse(MediaStore.onPage("https://x.com/SpaceX/status/1", "https://x.com/SpaceX/status/9"))
        assertFalse(MediaStore.onPage("https://x.com/SpaceX/status/1", "https://x.com/home"))
        assertFalse(MediaStore.onPage("https://a.com/x", "https://b.com/x"))
        assertTrue("unknown item page keeps working", MediaStore.onPage("", "https://x.com/home"))
        assertTrue("unknown current page keeps working", MediaStore.onPage("https://x.com/a", ""))
    }

    // ---------------------- v1.9.35 downloaded links (โหลดอีกครั้ง button)

    @Test
    fun `downloaded urls persist and flag the row`() {
        val dir = java.io.File(System.getProperty("java.io.tmpdir"), "vg-dl-${System.nanoTime()}")
        dir.mkdirs()
        try {
            DownloadedUrls.init(dir)
            MediaStore.clear()
            MediaStore.add("http://x/seen.mp4", "mp4", "t", "p", "T")
            MediaStore.add("http://x/new.mp4", "mp4", "t", "p", "T")
            assertTrue("nothing downloaded yet", MediaStore.list().none { it.downloaded })

            assertTrue("first mark is new", DownloadedUrls.mark("http://x/seen.mp4"))
            assertFalse("second mark is a repeat", DownloadedUrls.mark("http://x/seen.mp4"))
            val flags = MediaStore.list().associate { it.url to it.downloaded }
            assertTrue("seen row must be flagged", flags["http://x/seen.mp4"] == true)
            assertFalse("new row must stay plain", flags["http://x/new.mp4"] == true)

            // a re-init (app restart) still knows the URL
            DownloadedUrls.init(java.io.File(dir.absolutePath))
            assertTrue("flag must persist on disk", DownloadedUrls.contains("http://x/seen.mp4"))
            assertFalse("unknown URL stays plain", DownloadedUrls.contains("http://x/new.mp4"))
            MediaStore.clear()
        } finally {
            dir.deleteRecursively()
        }
    }
}
