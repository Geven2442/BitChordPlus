package com.music.bitchord

import com.music.bitchord.songroom.AddAnswer
import com.music.bitchord.songroom.AddRequest
import com.music.bitchord.songroom.JoinAnswer
import com.music.bitchord.songroom.JoinRequest
import com.music.bitchord.songroom.RemoveRequest
import com.music.bitchord.songroom.RoomNow
import com.music.bitchord.songroom.RoomRow
import com.music.bitchord.songroom.RoomSong
import com.music.bitchord.songroom.RoomView
import com.music.bitchord.songroom.SearchAnswer
import com.music.bitchord.songroom.SameView
import com.music.bitchord.songroom.SongRoomAddress
import com.music.bitchord.songroom.SongRoomDesk
import com.music.bitchord.songroom.SongRoomGuests
import com.music.bitchord.songroom.SongRoomJson
import com.music.bitchord.songroom.SongRoomLine
import com.music.bitchord.songroom.SongRoomRelay
import com.music.bitchord.songroom.SongRoomServer
import com.music.bitchord.songroom.SongRoomServerLink
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 點歌房: the order of the line, who gets in, and the web server guests talk to. */
class SongRoomTest {

    // ---- The line ---------------------------------------------------------------

    /** Adds each of [asks] in turn and gives back the line it ends up as. */
    private fun line(asks: String, playing: String? = null, inTurn: Boolean = true): String {
        val waiting = mutableListOf<Pair<String, Int>>()
        val count = HashMap<String, Int>()
        asks.forEach { c ->
            val who = c.toString()
            val n = count.merge(who, 1, Int::plus)!!
            waiting.add(SongRoomLine.placeFor(who, waiting.map { it.first }, playing, inTurn), who to n)
        }
        return waiting.joinToString(" ") { "${it.first}${it.second}" }
    }

    @Test
    fun `taking turns gives everyone a first song before anyone's second`() {
        assertEquals("a1 b1 c1 a2 b2 a3 a4", line("aaaabbc"))
        assertEquals("a1 b1 a2 b2", line("abab"))
    }

    @Test
    fun `the song playing now was its asker's turn`() {
        assertEquals("b1 a1 a2", line("aab", playing = "a"))
    }

    @Test
    fun `without turns it is first come, first served, and one guest's songs keep their order`() {
        assertEquals("a1 a2 a3 b1", line("aaab", inTurn = false))
        assertEquals("a1 a2 a3", line("aaa"))
    }

    // ---- What may come in ---------------------------------------------------------

    @Test
    fun `only YouTube songs, with their text and artwork made safe`() {
        val song = RoomSong("dQw4w9WgXcQ", " WILD\u202E \n 01 ", "BABYMONSTER", "https://lh3.googleusercontent.com/x=w120-h120", "3:05")
        assertEquals("WILD 01", song.checked()!!.title)
        assertNotNull(song.checked()!!.art)
        assertNull(song.copy(id = "file:///sdcard").checked())
        assertNull(song.copy(title = "  ").checked())
        assertNull(song.copy(art = "http://192.168.0.1/reboot").checked()!!.art)
        assertNull(song.copy(art = "https://googleusercontent.com.evil.tw/a").checked()!!.art)
        assertNull(song.copy(dur = "<b>").checked()!!.dur)
    }

    @Test
    fun `a room link is a phone on a private network, or a relay over HTTPS`() {
        assertEquals("http://192.168.43.1:47820/r/abcdefgh", SongRoomAddress.parse("http://192.168.43.1:47820/r/abcdefgh/"))
        assertNotNull(SongRoomAddress.parse("http://10.0.0.5:50000/r/abcdefgh"))
        assertEquals("https://ktv.example.com:8443/r/abcdefgh", SongRoomAddress.parse(" https://ktv.example.com:8443/r/abcdefgh/ "))
        assertEquals("https://ktv.example.com/r/abcdefgh", SongRoomAddress.parse("https://ktv.example.com/r/abcdefgh"))
        listOf(
            "http://ktv.example.com:8443/r/abcdefgh", "https://ktv.example.com:99999/r/abcdefgh", "https://localhost/r/abcdefgh",
            "https://a@ktv.example.com/r/abcdefgh", "https://ktv.example.com/x/r/abcdefgh", "https://ktv.example.com/r/abcdefgh#x",
            "https://-ktv.example.com/r/abcdefgh", "https://8.8.8.8/r/abcdefgh",
            null, "", "https://192.168.43.1:47820/r/abcdefgh", "http://8.8.8.8:47820/r/abcdefgh", "http://127.0.0.1:47820/r/abcdefgh",
            "http://192.168.43.1:80/r/abcdefgh", "http://192.168.43.1:47820/r/abcdefgh?x=1", "http://192.168.43.1:47820@evil.tw/r/abcdefgh",
            "http://192.168.43.999:47820/r/abcdefgh", "http://evil.tw:47820/r/abcdefgh",
        ).forEach { assertNull(it, SongRoomAddress.parse(it)) }
    }

    @Test
    fun `a server's setup link gives its address and key, and nothing less does`() {
        val key = "0123456789abcdef0123456789abcdef"
        assertEquals(SongRoomServerLink("https://ktv.example.com:8443", key), SongRoomServerLink.parse(" https://ktv.example.com:8443/setup#$key\n"))
        val link = SongRoomServerLink("https://ktv.example.com:8443", key)
        assertEquals("ktv.example.com:8443", link.name)
        assertEquals(link, SongRoomServerLink.parse(link.text))
        listOf(
            null, "", "https://ktv.example.com:8443/setup", "https://ktv.example.com/setup#short", "http://ktv.example.com/setup#$key",
            "https://ktv.example.com/r/abcdefgh#$key", "https://1.2.3.4/setup#$key", "https://ktv.example.com:0/setup#$key",
        ).forEach { assertNull(it, SongRoomServerLink.parse(it)) }
    }

    @Test
    fun `names are told apart, and one shown the door stays out`() {
        val guests = SongRoomGuests()
        val (token, first) = guests.join(" 小明 ", "192.168.0.2")!!
        assertEquals("小明", first.name)
        assertEquals("小明 2", guests.join("小明", "192.168.0.3")!!.second.name)
        assertNull(guests.join("   ", "192.168.0.4"))
        guests.kick(first.id)
        assertNull(guests.of(token))
        assertNull(guests.join("別人", "192.168.0.2"))
        assertNotNull(guests.join("別人", "192.168.0.5"))
    }

    @Test
    fun `one device cannot fill the room, and asking too fast is refused for a while`() {
        var time = 1_000_000L
        val guests = SongRoomGuests(now = { time })
        repeat(30) { guests.join("x$it", "192.168.0.2") }
        assertEquals(4, guests.all().size)
        val (token, guest) = guests.join("y", "192.168.0.3")!!
        assertEquals(20, (1..60).count { guests.allow(guest) })
        time += 1_000
        guests.of(token)
        assertTrue(guests.allow(guest))
    }

    // ---- The server ----------------------------------------------------------------

    private class FakeHost(override var inTurn: Boolean = true) : SongRoomDesk.Host {
        override val roomName = "國聿的點歌房"
        val line = mutableListOf<Triple<String, RoomSong, SongRoomGuests.Guest>>()
        private var next = 0
        val catalogue = listOf(
            RoomSong("aaaaaaaaaaa", "WILD", "BABYMONSTER", null, "3:05"),
            RoomSong("bbbbbbbbbbb", "在一起 <img src=x onerror=alert(1)>", "欣菲", null, "4:12"),
            RoomSong("ccccccccccc", "DRIP (MV)", "BABYMONSTER", null, "3:20", video = true),
        )

        override suspend fun search(query: String, videos: Boolean) = when (query) {
            "壞掉" -> null
            "沒有" -> emptyList()
            else -> catalogue.filter { it.video == videos }
        }

        override suspend fun add(guest: SongRoomGuests.Guest, song: RoomSong, force: Boolean): AddAnswer {
            line.firstOrNull { it.second.id == song.id }?.takeIf { !force }?.let { return AddAnswer("dup", it.third.name) }
            val place = SongRoomLine.placeFor(guest.id, line.map { it.third.id }, null, inTurn)
            line.add(place, Triple("r${next++}", song, guest))
            return AddAnswer("ok", ahead = place)
        }

        override suspend fun remove(guest: SongRoomGuests.Guest, rid: String) = line.removeAll { it.first == rid && it.third.id == guest.id }

        override suspend fun line() = SongRoomDesk.Line(
            RoomNow(RoomSong("ddddddddddd", "I LIKE IT", "BABYMONSTER"), "小明", playing = true),
            line.map { (rid, song, guest) -> RoomRow(rid, song, guest.name) to guest.id },
        )
    }

    private var server: SongRoomServer? = null
    @After fun stop() { server?.stop() }

    private val html get() = listOf("src/main/assets/songroom.html", "app/src/main/assets/songroom.html").map(::File).first { it.exists() }.readText()

    private fun open(host: FakeHost, guests: SongRoomGuests = SongRoomGuests()): String = runBlocking {
        val s = SongRoomServer("testroom", SongRoomDesk(guests, host)) { html }.also { server = it }
        "http://127.0.0.1:${s.start()}/r/testroom"
    }

    private fun call(url: String, token: String? = null, body: String? = null): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        token?.let { c.setRequestProperty("X-Room-Token", it) }
        if (body != null) {
            c.requestMethod = "POST"; c.doOutput = true
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        return c.responseCode to ((if (c.responseCode == 200) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty())
    }

    private inline fun <reified T> json(value: T) = SongRoomJson.encodeToString(kotlinx.serialization.serializer<T>(), value)
    private inline fun <reified T> read(text: String) = SongRoomJson.decodeFromString(kotlinx.serialization.serializer<T>(), text)
    private fun join(room: String, name: String) = read<JoinAnswer>(call("$room/join", body = json(JoinRequest(name))).second).token

    @Test
    fun `a guest searches, asks, sees the line and takes back only their own`() {
        val room = open(FakeHost())
        val ming = join(room, "小明")
        val mei = join(room, "小美")
        assertNotEquals(ming, mei)

        val found = read<SearchAnswer>(call("$room/search?q=${java.net.URLEncoder.encode("怪獸", "UTF-8")}&v=0", ming).second).songs
        assertEquals(listOf("aaaaaaaaaaa", "bbbbbbbbbbb"), found.map { it.id })
        assertEquals("ok", read<AddAnswer>(call("$room/add", ming, json(AddRequest(found[0]))).second).status)
        assertEquals(1, read<AddAnswer>(call("$room/add", ming, json(AddRequest(found[1]))).second).ahead)

        // Her first song goes ahead of his second; his first is already waiting.
        val dup = read<AddAnswer>(call("$room/add", mei, json(AddRequest(found[0]))).second)
        assertEquals("dup" to "小明", dup.status to dup.by)
        assertEquals("ok", read<AddAnswer>(call("$room/add", mei, json(AddRequest(found[0], force = true))).second).status)

        val view = read<RoomView>(call("$room/state", mei).second)
        assertEquals("小美", view.you)
        assertEquals("I LIKE IT", view.now!!.song.title)
        assertEquals(listOf("小明", "小美", "小明"), view.queue.map { it.by })
        assertEquals(listOf(false, true, false), view.queue.map { it.mine })

        assertEquals(409, call("$room/remove", mei, json(RemoveRequest(view.queue[0].rid))).first)
        assertEquals(200, call("$room/remove", mei, json(RemoveRequest(view.queue[1].rid))).first)
        assertEquals(2, read<RoomView>(call("$room/state", ming).second).queue.size)
    }

    @Test
    fun `a page that already has the line is told so instead of getting it again`() {
        val host = FakeHost()
        val room = open(host)
        val ming = join(room, "小明")
        val mei = join(room, "小美")
        val view = read<RoomView>(call("$room/state", ming).second)
        assertTrue(read<SameView>(call("$room/state?e=${view.tag}", ming).second).same)
        // The same line reads differently to somebody else.
        assertNotEquals(view.tag, read<RoomView>(call("$room/state", mei).second).tag)
        call("$room/add", mei, json(AddRequest(host.catalogue[0])))
        val changed = read<RoomView>(call("$room/state?e=${view.tag}", ming).second)
        assertEquals(1, changed.queue.size)
        assertNotEquals(view.tag, changed.tag)
    }

    @Test
    fun `nothing answers without the code or a name, and bad input is turned away`() {
        val guests = SongRoomGuests()
        val room = open(FakeHost(), guests)
        val root = room.substringBefore("/r/")
        assertEquals(404, call(root).first)
        assertEquals(404, call("$root/r/wrongone").first)
        assertEquals(404, call("$root/r/wrongone/state").first)
        assertEquals(200, call(room).first)
        assertTrue(call(room).second.contains("BitChord+"))
        assertEquals(401, call("$room/state").first)
        assertEquals(401, call("$room/add", "made-up", json(AddRequest(RoomSong("aaaaaaaaaaa", "x")))).first)

        val token = join(room, "小明")
        assertEquals(400, call("$room/add", token, "{").first)
        assertEquals(400, call("$room/add", token, json(AddRequest(RoomSong("../../etc", "x")))).first)
        assertEquals(400, call("$room/add", token, "x".repeat(9_000)).first)
        assertEquals(502, call("$room/search?q=${java.net.URLEncoder.encode("壞掉", "UTF-8")}", token).first)

        assertEquals(429, (1..60).map { call("$room/search?q=a", token).first }.last())
        guests.kick(guests.all().single().id)
        assertEquals(403, call("$room/state", token).first)
        assertEquals(403, call("$room/join", body = json(JoinRequest("又來了"))).first)
    }

    @Test
    fun `only this network's own devices are answered`() {
        listOf("192.168.1.9", "10.1.2.3", "127.0.0.1", "fe80::1%wlan0").forEach { assertTrue(it, SongRoomServer.isLocal(it)) }
        listOf("8.8.8.8", "100.64.1.1", "").forEach { assertFalse(it, SongRoomServer.isLocal(it)) }
    }

    // ---- Through a relay -------------------------------------------------------------

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @After fun cancel() = scope.cancel()

    /** The relay's end of one phone's connection. */
    private class RelayEnd : WebSocketListener() {
        val heard = LinkedBlockingQueue<String>()
        lateinit var socket: WebSocket
        override fun onOpen(webSocket: WebSocket, response: Response) { socket = webSocket }
        override fun onMessage(webSocket: WebSocket, text: String) { heard += text }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
        fun next(): String = heard.poll(5, TimeUnit.SECONDS) ?: error("the phone said nothing")
    }

    private fun phone(relay: MockWebServer, guests: SongRoomGuests = SongRoomGuests()) = SongRoomRelay(
        SongRoomServerLink("http://127.0.0.1:${relay.port}", "the-key"), "testroom", "<p>page</p>", SongRoomDesk(guests, FakeHost()), scope,
    )

    private fun SongRoomRelay.await(status: SongRoomRelay.Status) = runBlocking { withTimeout(8_000) { this@await.status.first { it == status } } }

    @Test
    fun `the phone brings its room to the relay, answers through it, comes back after a drop and says goodbye`() {
        MockWebServer().use { web ->
            val ends = List(2) { RelayEnd() }
            ends.forEach { web.enqueue(MockResponse().withWebSocketUpgrade(it)) }
            web.start()
            val guests = SongRoomGuests()
            val phone = phone(web, guests)
            phone.start()
            val request = web.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/host" to "Bearer the-key", request.path to request.getHeader("Authorization"))
            assertEquals("""{"code":"testroom","page":"<p>page</p>"}""", ends[0].next())
            assertEquals(SongRoomRelay.Status.CONNECTING, phone.status.value)
            ends[0].socket.send("""{"ready":true}""")
            phone.await(SongRoomRelay.Status.ON)
            assertEquals("http://127.0.0.1:${web.port}/r/testroom", phone.address)

            ends[0].socket.send("""{"id":7,"call":"join","from":"d:abc","body":"{\"name\":\"小明\"}"}""")
            val joined = ends[0].next()
            assertTrue(joined, joined.startsWith("""{"id":7,"status":200,"body":"{\"token\":"""))
            assertEquals("relay:d:abc", guests.all().single().address)
            ends[0].socket.send("""{"id":8,"call":"state","from":"d:abc","token":"nope"}""")
            assertEquals("""{"id":8,"status":401,"body":"{\"error\":\"join\"}"}""", ends[0].next())

            ends[0].socket.close(1001, "restarting")
            assertEquals("""{"code":"testroom","page":"<p>page</p>"}""", ends[1].next())
            ends[1].socket.send("""{"ready":true}""")
            phone.await(SongRoomRelay.Status.ON)
            phone.stop()
            assertEquals("""{"bye":true}""", ends[1].next())
        }
    }

    @Test
    fun `a wrong key is not tried again, and a full relay is`() {
        MockWebServer().use { web ->
            web.enqueue(MockResponse().setResponseCode(401))
            web.start()
            val phone = phone(web)
            phone.start()
            phone.await(SongRoomRelay.Status.REFUSED)
            Thread.sleep(1_500)
            assertEquals(1, web.requestCount)
        }
        MockWebServer().use { web ->
            val full = object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) { webSocket.close(4001, "full") }
            }
            val end = RelayEnd()
            web.enqueue(MockResponse().withWebSocketUpgrade(full))
            web.enqueue(MockResponse().withWebSocketUpgrade(end))
            web.start()
            val phone = phone(web)
            phone.start()
            phone.await(SongRoomRelay.Status.FULL)
            phone.networkChanged(another = false)
            end.next()
            end.socket.send("""{"ready":true}""")
            phone.await(SongRoomRelay.Status.ON)
            phone.stop()
        }
    }

    /**
     * The phone's side against the real server, given its address and key by hand
     * (`SONGROOM_RELAY=http://127.0.0.1:8443#key`). With `SONGROOM_DEMO` too, holds the room open for a browser.
     */
    @Test
    fun `through the real relay`() {
        val (base, key) = System.getenv("SONGROOM_RELAY")?.split("#").also { assumeTrue(it != null) }!!
        val host = FakeHost()
        val code = SongRoomGuests.randomCode(8)
        val phone = SongRoomRelay(SongRoomServerLink(base, key), code, html, SongRoomDesk(SongRoomGuests(), host), scope)
        phone.start()
        phone.await(SongRoomRelay.Status.ON)
        val room = phone.address
        assertEquals(200 to html, call(room))
        val ming = join(room, "小明")
        val found = read<SearchAnswer>(call("$room/search?q=${java.net.URLEncoder.encode("怪獸 & 怪獸", "UTF-8")}&v=0", ming).second).songs
        assertEquals("在一起 <img src=x onerror=alert(1)>", found[1].title)
        assertEquals("ok", read<AddAnswer>(call("$room/add", ming, json(AddRequest(found[0]))).second).status)
        val view = read<RoomView>(call("$room/state", ming).second)
        assertEquals("小明", view.queue.single().by)
        assertTrue(read<SameView>(call("$room/state?e=${view.tag}", ming).second).same)
        assertEquals(502, call("$room/search?q=${java.net.URLEncoder.encode("壞掉", "UTF-8")}", ming).first)
        System.getenv("SONGROOM_DEMO")?.let { file ->
            File(file).writeText(room)
            while (File(file).exists()) {
                // A file next to it stands for the phone losing its network.
                if (File("$file.drop").delete()) phone.networkChanged(another = true)
                Thread.sleep(200)
            }
        }
        phone.stop()
        Thread.sleep(500)
        assertEquals(404, call("$room/state", ming).first)
    }

    /** Not a test: holds a room open for a browser when asked to by hand. */
    @Test
    fun `hold a room open for a browser`() {
        val file = System.getenv("SONGROOM_DEMO")
        assumeTrue(file != null)
        File(file!!).writeText(open(FakeHost()))
        while (File(file).exists()) Thread.sleep(200)
    }
}
