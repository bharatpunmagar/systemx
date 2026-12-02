package com.venice.systemx

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.WindowManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

object Dns {
    @Volatile var running = false

    fun start(gw: String) {
        Thread {
            try {
                val sock = DatagramSocket(53, InetAddress.getByName("0.0.0.0"))
                val ipb = InetAddress.getByName(gw).address
                running = true
                val buf = ByteArray(512)
                while (running) {
                    val p = DatagramPacket(buf, buf.size)
                    try { sock.receive(p) } catch (e: Exception) { break }
                    val d = p.data.copyOf(p.length)
                    if (d.size < 12) continue
                    var i = 12
                    while (i < d.size && d[i].toInt() != 0) i += d[i] + 1
                    i += 1
                    if (i + 4 > d.size) continue
                    val q = d.copyOfRange(12, i + 4)
                    val out = d.copyOfRange(0, 2) + byteArrayOf(
                        0x81.toByte(), 0x80.toByte(),
                        0, 1, 0, 1, 0, 0, 0, 0
                    ) + q + byteArrayOf(
                        0xC0.toByte(), 0x0C,
                        0, 1, 0, 1,
                        0, 0, 0, 60,
                        0, 4
                    ) + ipb
                    try { sock.send(DatagramPacket(out, out.size, p.address, p.port)) } catch (e: Exception) {}
                }
                sock.close()
            } catch (e: Exception) {
                running = false
            }
        }.start()
    }

    fun stop() { running = false }
}

class Server(port: Int, private val ctx: android.content.Context) : NanoHTTPD(port) {

    class Client {
        val q = ConcurrentLinkedQueue<JSONObject>()
    }

    val clients = ConcurrentHashMap<String, Client>()
    val files = ConcurrentHashMap<String, Pair<File, String>>()
    @Volatile var gw: String? = null

    fun push(type: String, text: String? = null, fileId: String? = null, label: String? = null) {
        val o = JSONObject().put("type", type)
        text?.let { o.put("text", it) }
        fileId?.let { o.put("url", "/f/$it"); o.put("name", label ?: "file") }
        clients.values.forEach { it.q.add(o) }
    }

    override fun serve(s: IHTTPSession): Response {
        val uri = s.uri
        return when {
            uri == "/" || uri == "/index.html" -> page()
            uri == "/generate_204" || uri == "/gen_204" ||
                uri == "/hotspot-detect.html" || uri == "/connecttest.txt" ||
                uri == "/ncsi.txt" -> redirect(s)
            uri == "/api/join" -> {
                val id = Integer.toHexString((Math.random() * 0xFFFFFF).toInt()).uppercase()
                clients[id] = Client()
                json(JSONObject().put("id", id).toString())
            }
            uri == "/api/poll" -> {
                val c = s.parameters["id"]?.firstOrNull()?.let { clients[it] }
                if (c == null) json("[]") else {
                    val a = JSONArray()
                    while (true) a.put(c.q.poll() ?: break)
                    json(a.toString())
                }
            }
            uri.startsWith("/f/") -> media(uri.substring(3))
            else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "404")
        }
    }

    private fun page(): Response {
        val html = ctx.assets.open("index.html").bufferedReader().use { it.readText() }
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
    }

    private fun redirect(s: IHTTPSession): Response {
        val host = gw ?: s.headers["host"] ?: "192.168.43.1"
        val r = newFixedLengthResponse(
            Response.Status.REDIRECT, "text/html; charset=utf-8",
            "<meta http-equiv=refresh content='0;url=http://" + host + "/'>"
        )
        r.addHeader("Location", "http://" + host + "/")
        return r
    }

    private fun media(id: String): Response {
        val pair = files[id]
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "404")
        val r = newFixedLengthResponse(
            Response.Status.OK, pair.second, FileInputStream(pair.first), pair.first.length()
        )
        r.addHeader("Content-Disposition", "inline; filename=\"" + pair.first.name.substringAfter('_') + "\"")
        r.addHeader("Accept-Ranges", "bytes")
        return r
    }

    private fun json(t: String) =
        newFixedLengthResponse(Response.Status.OK, "application/json", t)
}

class MainActivity : AppCompatActivity() {

    private var server: Server? = null
    private lateinit var status: TextView
    private lateinit var urlTv: TextView
    private lateinit var logTv: TextView
    private lateinit var toggle: Button
    private lateinit var input: EditText
    private val h = Handler(Looper.getMainLooper())

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) stage(u)
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(18), dp(26), dp(18), dp(26))
        root.setBackgroundColor(0xFF080B08.toInt())

        val title = TextView(this)
        title.text = "SYSTEM-X"
        title.textSize = 26f
        title.setTextColor(0xFF00FF9C.toInt())
        title.letterSpacing = .3f
        root.addView(title)

        status = TextView(this)
        status.text = "OFFLINE"
        status.textSize = 13f
        status.setTextColor(0xFFFF5252.toInt())
        root.addView(status)

        urlTv = TextView(this)
        urlTv.textSize = 16f
        urlTv.setTextColor(0xFF00FF9C.toInt())
        urlTv.isTextIsSelectable = true
        urlTv.setPadding(0, dp(10), 0, dp(4))
        root.addView(urlTv)

        toggle = Button(this)
        toggle.text = "START SYSTEM"
        toggle.setOnClickListener { if (server == null) start() else stop() }
        root.addView(toggle)

        val ctl = TextView(this)
        ctl.text = "— CONTROL —"
        ctl.textSize = 12f
        ctl.setTextColor(0xFF6E8B7A.toInt())
        ctl.setPadding(0, dp(12), 0, dp(4))
        root.addView(ctl)

        input = EditText(this)
        input.hint = "message for target"
        input.setTextColor(0xFF00FF9C.toInt())
        input.setHintTextColor(0xFF4A6155.toInt())
        root.addView(input)

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        val btns = listOf(
            "TEXT" to "text", "IMG" to "image/*", "VID" to "video/*",
            "AUD" to "audio/*", "FILE" to "*/*"
        )
        for (p in btns) {
            val b = Button(this)
            b.text = p.first
            b.textSize = 10f
            b.setOnClickListener {
                if (p.second == "text") sendText() else picker.launch(arrayOf(p.second))
            }
            row.addView(b, LinearLayout.LayoutParams(0, dp(48), 1f))
        }
        root.addView(row)

        logTv = TextView(this)
        logTv.textSize = 11f
        logTv.setTextColor(0xFF7FBF9F.toInt())
        logTv.setPadding(0, dp(14), 0, 0)
        root.addView(logTv)

        val sc = ScrollView(this)
        sc.addView(root)
        setContentView(sc)
        h.post(tick)
    }

    private val tick = object : Runnable {
        override fun run() {
            val s = server
            if (s != null) {
                val ip = localIp()
                if (ip != null) {
                    s.gw = ip
                    urlTv.text = "http://" + ip + "/"
                    if (!Dns.running) Dns.start(ip)
                }
                status.text = "ONLINE — " + s.clients.size + " connected"
            }
            h.postDelayed(this, 2000)
        }
    }

    private fun start() {
        try {
            val s = Server(80, this)
            s.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            server = s
            toggle.text = "STOP SYSTEM"
            log("server up")
        } catch (e: Exception) {
            log("fail: " + e.message)
        }
    }

    private fun stop() {
        Dns.stop()
        server?.stop()
        server = null
        status.text = "OFFLINE"
        urlTv.text = ""
        toggle.text = "START SYSTEM"
    }

    private fun sendText() {
        val t = input.text.toString().trim()
        if (t.isEmpty() || server == null) return
        server?.push("text", text = t)
        log("-> text: " + t)
        input.setText("")
    }

    private fun stage(uri: Uri) {
        val s = server ?: return
        var name = "file"
        contentResolver.query(uri, null, null, null, null)?.use {
            if (it.moveToFirst()) name = it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
        }
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        val out = File(cacheDir, "push_" + System.currentTimeMillis() + "_" + name)
        contentResolver.openInputStream(uri)!!.use { i -> out.outputStream().use { o -> i.copyTo(o) } }

        val type = when {
            mime.startsWith("image/") -> "image"
            mime.startsWith("video/") -> "video"
            mime.startsWith("audio/") -> "audio"
            else -> "file"
        }
        val id = UUID.randomUUID().toString().take(10)
        s.files[id] = out to mime
        s.push(type, fileId = id, label = name)
        log("-> " + type + ": " + name)
    }

    private fun localIp(): String? {
        val all = NetworkInterface.getNetworkInterfaces().toList()
        val pref = all.filter {
            it.name.startsWith("ap") || it.name.startsWith("wlan") || it.name.startsWith("swlan")
        }
        for (n in pref + all) {
            if (!n.isUp || n.isLoopback) continue
            for (a in n.inetAddresses) {
                if (a is Inet4Address && a.isSiteLocalAddress) return a.hostAddress
            }
        }
        return null
    }

    private fun log(t: String) { logTv.text = t + "\n" + logTv.text }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() { stop(); super.onDestroy() }
}
