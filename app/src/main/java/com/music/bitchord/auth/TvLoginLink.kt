package com.music.bitchord.auth

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.widget.Toast
import com.music.bitchord.BitChordApplication
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import kotlin.concurrent.thread

/**
 * "Send my sign-in to the TV" (BitChord+ fork).
 *
 * The TV's sign-in page offers a `bitchord://tvlogin?host=<ip>:<port>` link.
 * Opening it on the phone lands here: after the user confirms, this phone's
 * YouTube Music session is posted to the TV's `/submit` endpoint over the LAN.
 *
 * Safety: a link can come from anywhere, so the target must be a private LAN
 * address and the user must confirm it before anything is sent.
 */
object TvLoginLink {

    private const val SCHEME = "bitchord"
    private const val HOST = "tvlogin"
    private const val EXTRA_CONSUMED = "bitchord.tvLoginConsumed"

    /** Returns true when [intent] was a TV-login link and has been taken care of. */
    fun consume(activity: Activity, intent: Intent?): Boolean {
        if (intent == null || intent.action != Intent.ACTION_VIEW) return false
        if (intent.getBooleanExtra(EXTRA_CONSUMED, false)) return false
        val uri = runCatching { URI(intent.dataString ?: return false) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase() != SCHEME || uri.host?.lowercase() != HOST) return false
        intent.putExtra(EXTRA_CONSUMED, true)

        val target = parseTarget(uri.rawQuery)
        if (target == null) {
            toast(activity, "電視位址無效，只能傳送到同一個區域網路內的電視")
            return true
        }
        if (!BitChordApplication.authStore.isSignedIn || activeCookie().isNullOrBlank()) {
            toast(activity, "這支手機的 BitChord+ 還沒登入 YouTube Music，請先登入再試一次")
            return true
        }
        AlertDialog.Builder(activity)
            .setTitle("傳送登入到電視")
            .setMessage("要把這支手機的 YouTube Music 登入傳送到 $target 的電視嗎？\n\n只有在你剛剛在電視上看到登入畫面時才選「傳送」。")
            .setPositiveButton("傳送") { _, _ -> send(activity, target) }
            .setNegativeButton("取消", null)
            .show()
        return true
    }

    /** `host=192.168.x.x:8765` → "192.168.x.x:8765" if it is a private IPv4 plus a sane port. */
    private fun parseTarget(rawQuery: String?): String? {
        val raw = rawQuery?.split('&')
            ?.map { it.split('=', limit = 2) }
            ?.firstOrNull { it.size == 2 && it[0] == "host" }
            ?.get(1)
            ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() }
            ?: return null
        val parts = raw.split(':')
        if (parts.size != 2) return null
        val octets = parts[0].split('.').map { it.toIntOrNull() ?: return null }
        if (octets.size != 4 || octets.any { it !in 0..255 }) return null
        val port = parts[1].toIntOrNull() ?: return null
        if (port !in 1024..65535) return null
        val (a, b) = octets[0] to octets[1]
        val private = a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
        return if (private) "${parts[0]}:$port" else null
    }

    private fun send(activity: Activity, target: String) {
        val cookie = activeCookie() ?: return
        thread(name = "tv-login-send") {
            val ok = runCatching {
                val host = target.substringBefore(':')
                val port = target.substringAfter(':').toInt()
                // A raw socket: the app blocks cleartext HTTP for normal clients, and this
                // goes only to a private LAN address the user just confirmed.
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), 5000)
                    s.soTimeout = 8000
                    val body = "cookie=" + URLEncoder.encode(cookie, "UTF-8")
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    val head = "POST /submit HTTP/1.1\r\n" +
                        "Host: $target\r\n" +
                        "Content-Type: application/x-www-form-urlencoded\r\n" +
                        "Content-Length: ${bytes.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    s.getOutputStream().apply { write(head.toByteArray()); write(bytes); flush() }
                    val status = s.getInputStream().bufferedReader().readLine().orEmpty()
                    status.contains(" 200")
                }
            }.getOrDefault(false)
            activity.runOnUiThread {
                toast(
                    activity,
                    if (ok) "已傳送到電視，請看電視畫面" else "傳送失敗，請確認手機和電視在同一個 Wi-Fi，且電視還停在登入畫面",
                )
            }
        }
    }

    private fun activeCookie(): String? =
        BitChordApplication.authStore.activeSession?.cookie ?: BitChordApplication.authStore.cookie

    private fun toast(activity: Activity, msg: String) =
        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
}
