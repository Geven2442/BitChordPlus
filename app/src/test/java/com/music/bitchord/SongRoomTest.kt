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
import com.music.bitchord.songroom.SongRoomAddress
import com.music.bitchord.songroom.SongRoomGuests
import com.music.bitchord.songroom.SongRoomJson
import com.music.bitchord.songroom.SongRoomLine
import com.music.bitchord.songroom.SongRoomServer
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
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
    fun `a room link is only ever a phone on a private network`() {
        assertEquals("http://192.168.43.1:47820/r/abcdefgh", SongRoomAddress.parse("http://192.168.43.1:47820/r/abcdefgh/"))
        assertNotNull(SongRoomAddress.parse("http://10.0.0.5:50000/r/abcdefgh"))
        listOf(
            null, "", "https://192.168.43.1:47820/r/abcdefgh", "http://8.8.8.8:47820/r/abcdefgh", "http://127.0.0.1:47820/r/abcdefgh",
            "http://192.168.43.1:80/r/abcdefgh", "http://192.168.43.1:47820/r/abcdefgh?x=1", "http://192.168.43.1:47820@evil.tw/r/abcdefgh",
            "http://192.168.43.999:47820/r/abcdefgh", "http://evil.tw:47820/r/abcdefgh",
        ).forEach { assertNull(it, SongRoomAddress.parse(it)) }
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

    private class FakeHost(override var inTurn: Boolean = true) : SongRoomServer.Host {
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

        override suspend fun line() = SongRoomServer.Line(
            RoomNow(RoomSong("ddddddddddd", "I LIKE IT", "BABYMONSTER"), "小明", playing = true),
            line.map { (rid, song, guest) -> RoomRow(rid, song, guest.name) to guest.id },
        )
    }

    private var server: SongRoomServer? = null
    @After fun stop() { server?.stop() }

    private val html get() = listOf("src/main/assets/songroom.html", "app/src/main/assets/songroom.html").map(::File).first { it.exists() }.readText()

    private fun open(host: FakeHost, guests: SongRoomGuests = SongRoomGuests()): String = runBlocking {
        val s = SongRoomServer("testroom", guests, host) { html }.also { server = it }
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

    /** Not a test: holds a room open for a browser when asked to by hand. */
    @Test
    fun `hold a room open for a browser`() {
        val file = System.getenv("SONGROOM_DEMO")
        assumeTrue(file != null)
        File(file!!).writeText(open(FakeHost()))
        while (File(file).exists()) Thread.sleep(200)
    }
}
