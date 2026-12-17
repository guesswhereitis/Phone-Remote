package dev.remote.phone

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Path
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * Accessibility service that keeps a WebSocket to the relay and executes
 * commands. Every acting command answers with the updated screen as soon as
 * the foreground app stops changing.
 *
 * Elements can be addressed by index from the last screen ("i") or by text
 * ("t": visible text, description or view id); text lookup scrolls the page
 * to find the element. "seq" runs several steps in one round trip.
 */
class RemoteService : AccessibilityService() {

    enum class State { OFF, NO_CONFIG, CONNECTING, CONNECTED, KEY_REJECTED, ERROR, CLOSED }

    companion object {
        @Volatile var instance: RemoteService? = null
        @Volatile var state: State = State.OFF
        @Volatile var detail: String = ""        // error text for State.ERROR
        const val ACTION_STOP = "dev.remote.phone.STOP"
        const val ACTION_CONFIRM = "dev.remote.phone.CONFIRM"
        private const val CONFIRM_CHANNEL = "confirm"
        private const val CONFIRM_NOTIF_ID = 2
        const val VERSION = "0.8.4"
        private val ACTING = setOf("tap", "long", "type", "swipe", "scroll", "key", "seq")
        private const val CHANNEL = "remote"
        private const val NOTIF_ID = 1
    }

    private class Entry(val node: AccessibilityNodeInfo, val label: String?, val desc: String?, val id: String?, val pkg: String)

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val client = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .build()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var running = false
    @Volatile private var lastEvent = 0L
    @Volatile private var entries: List<Entry> = emptyList()
    private var retryMs = 300L
    private var textLen = 90                    // max text length in the screen dump (per request)
    private val notifs = ArrayDeque<String>()   // recent notifications, newest last
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    // ---- confirmation on the phone: one question at a time; while it waits, the single
    // command thread is busy, so no other command (e.g. a tap on "Allow") can run.
    @Volatile private var confirmId = ""
    @Volatile private var confirmAnswer: String? = null
    @Volatile private var confirmLatch: CountDownLatch? = null

    private val confirmReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.getStringExtra("id") != confirmId) return
            confirmAnswer = i.getStringExtra("answer")
            confirmLatch?.countDown()
        }
    }

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { log("stopped from the notification"); disableSelf() }
    }

    // ------------------------------------------------------------------ logging

    private val logFile by lazy { File(filesDir, "remote.log") }
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    @Synchronized private fun log(msg: String) {
        try {
            if (logFile.length() > 200_000) logFile.writeText(logFile.readLines().takeLast(300).joinToString("\n") + "\n")
            logFile.appendText("${fmt.format(Date())} $msg\n")
        } catch (_: Throwable) {}
    }

    private fun logTail(n: Int): String =
        try { logFile.readLines().takeLast(n).joinToString("\n") } catch (_: Throwable) { "" }

    // ---------------------------------------------------------------- lifecycle

    override fun attachBaseContext(base: Context) { super.attachBaseContext(Lang.wrap(base)) }

    override fun onServiceConnected() {
        instance = this
        running = true
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            log("CRASH in ${t.name}: ${e.stackTraceToString().take(1500)}")
            prev?.uncaughtException(t, e)
        }
        log("service started (v$VERSION)")
        val filter = IntentFilter(ACTION_STOP)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(stopReceiver, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(stopReceiver, filter)
        val cf = IntentFilter(ACTION_CONFIRM)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(confirmReceiver, cf, RECEIVER_NOT_EXPORTED)
        else registerReceiver(confirmReceiver, cf)
        showNotification()
        watchNetwork()
        connect()
    }

    /** A new network (Wi-Fi <-> mobile, Wi-Fi back after a drop): reconnect at once instead of waiting for a ping to fail. */
    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var first = true
            override fun onAvailable(network: Network) {
                if (first) { first = false; return }      // the callback fires once at registration
                log("network changed, reconnecting")
                main.post { reconnectNow() }
            }
        }
        try { cm.registerDefaultNetworkCallback(cb); netCallback = cb } catch (e: Throwable) { log("no NetworkCallback: ${e.message}") }
    }

    private fun ignoredPkg(p: String) =
        p == "com.android.systemui" || p.contains("inputmethod") || p.contains("honeyboard") ||
            p.contains("keyboard") || p == packageName

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val p = event?.packageName?.toString() ?: return
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            val txt = event.text.joinToString(" ").replace('\n', ' ').trim()
            if (txt.isNotEmpty() && p != packageName) synchronized(notifs) {
                notifs.addLast("${fmt.format(Date())} $p: ${txt.take(300)}")
                while (notifs.size > 40) notifs.removeFirst()
            }
            return
        }
        if (ignoredPkg(p)) return
        lastEvent = SystemClock.uptimeMillis()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        log("configuration changed: ${newConfig.locales}")
        if (running) showNotification()   // the app language may have changed
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean { log("onUnbind"); shutdown(); return super.onUnbind(intent) }

    override fun onDestroy() { log("onDestroy"); shutdown(); super.onDestroy() }

    private fun shutdown() {
        if (!running) return
        running = false
        instance = null
        try { unregisterReceiver(stopReceiver) } catch (_: Throwable) {}
        try { unregisterReceiver(confirmReceiver) } catch (_: Throwable) {}
        confirmLatch?.countDown()
        netCallback?.let { try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } catch (_: Throwable) {} }
        netCallback = null
        ws?.close(1000, "off")
        ws = null
        getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
        state = State.OFF
    }

    private fun showNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getBroadcast(
            this, 0, Intent(ACTION_STOP).setPackage(packageName), PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_remote)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, getString(R.string.notif_stop), stop).build())
            .build()
        nm.notify(NOTIF_ID, n)
    }

    // --------------------------------------------------------------- connection

    fun reconnectNow() {
        retryMs = 300
        val w = ws
        if (w != null) w.cancel() else connect()
    }

    private fun connect() {
        if (!running) return
        val url = Prefs.url(this).trim()
        val key = Prefs.key(this).trim()
        if (url.isEmpty() || key.isEmpty()) { state = State.NO_CONFIG; return }
        val wsUrl = url.trimEnd('/')
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://") +
            "/phone?key=" + URLEncoder.encode(key, "UTF-8")
        state = State.CONNECTING
        ws = client.newWebSocket(Request.Builder().url(wsUrl).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                retryMs = 300
                state = State.CONNECTED
                log("connected")
                val dm = resources.displayMetrics
                webSocket.send(JSONObject().put("hello", JSONObject()
                    .put("model", Build.MANUFACTURER + " " + Build.MODEL)
                    .put("android", Build.VERSION.RELEASE)
                    .put("app", VERSION)
                    .put("w", dm.widthPixels).put("h", dm.heightPixels)).toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (confirmLatch != null) {
                    // a question is waiting on the phone: refuse at once instead of queueing,
                    // so nothing runs late or behind the owner's back
                    val id = try { JSONObject(text).optString("id") } catch (_: Throwable) { "" }
                    webSocket.send(JSONObject().put("id", id).put("ok", false)
                        .put("error", "a confirmation question is waiting on the phone; wait for the answer first").toString())
                    return
                }
                worker.execute { handle(webSocket, text) }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== ws) return
                if (response?.code == 403) state = State.KEY_REJECTED else { detail = t.message ?: t.javaClass.simpleName; state = State.ERROR }
                log("connection lost: ${t.javaClass.simpleName}: ${t.message} (code ${response?.code})")
                scheduleReconnect()
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== ws) return
                state = State.CLOSED
                log("closed by the server: $code $reason")
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (!running) return
        ws = null
        main.postDelayed({ if (running && ws == null) connect() }, retryMs)
        retryMs = min(retryMs * 2, 5_000)
    }

    // ----------------------------------------------------------------- commands

    private fun handle(w: WebSocket, text: String) {
        val t0 = SystemClock.uptimeMillis()
        val res = JSONObject()
        var cmd = JSONObject()
        val uiMode: String
        try {
            cmd = JSONObject(text)
        } catch (e: Throwable) { return }
        if (cmd.optString("op") == "ping") { w.send(JSONObject().put("id", cmd.optString("id")).put("ok", true).toString()); return }
        res.put("id", cmd.optString("id"))
        uiMode = when (val u = cmd.opt("ui")) { false -> "none"; "full" -> "full"; else -> if (u == null || u == true) "app" else u.toString() }
        textLen = cmd.optInt("len", 90).coerceIn(20, 4000)
        try {
            var acted = false
            // screen before acting, to report whether the action changed anything
            val before = if (uiMode != "none" && cmd.optString("op") in ACTING) peekUi() else null
            if (cmd.optString("op") == "seq") {
                val steps = cmd.getJSONArray("steps")
                for (k in 0 until steps.length()) {
                    val st = steps.getJSONObject(k)
                    if (!st.has("pkg") && cmd.has("pkg")) st.put("pkg", cmd.getString("pkg"))
                    try { acted = runStep(st, res) or acted }
                    catch (e: Throwable) { throw IllegalStateException("step ${k + 1} (${st.optString("op")}): ${e.message}") }
                }
                res.put("steps_done", steps.length())
            } else acted = runStep(cmd, res)
            if (uiMode != "none") {
                val after = if (acted) stableDump(uiMode == "full", before != null) else dumpUi(uiMode == "full")
                putUi(res, cmd, after)
                // changed=false: the action left the app screen exactly as it was (tap did not land?).
                // Apps that hide their elements give no answer here (changed is left out).
                if (before != null && acted && before.contains("\n[")) {
                    val now = if (uiMode == "full") peekUi() else after
                    res.put("changed", now != before)
                }
            }
            if (cmd.optString("op") == "shot" || cmd.optBoolean("shot", false))
                res.put("shot", screenshot(cmd))
            res.put("ok", true)
        } catch (e: Throwable) {
            res.put("ok", false).put("error", e.message ?: e.toString())
            if (uiMode != "none") try { putUi(res, cmd, dumpUi(uiMode == "full")) } catch (_: Throwable) {}
        }
        res.put("front", frontPkg() ?: "")
        res.put("phone_ms", SystemClock.uptimeMillis() - t0)
        w.send(res.toString())
    }

    /**
     * Screen into the reply, filtered on the phone so less goes over the wire:
     *   q="text"   only lines that contain it (window headers are kept)
     *   only="click" only interactive elements
     *   since=HASH  the hash of a screen the operator already has: unchanged -> no text, ui_same=true
     */
    private fun putUi(res: JSONObject, cmd: JSONObject, ui: String) {
        val hash = Integer.toHexString(ui.hashCode())
        res.put("ui_hash", hash)
        if (cmd.optString("since") == hash) { res.put("ui_same", true); return }
        val q = cmd.optString("q").takeIf { it.isNotEmpty() }?.let { norm(it) }
        val onlyClick = cmd.optString("only") == "click"
        if (q == null && !onlyClick) { res.put("ui", ui); return }
        val sb = StringBuilder()
        for (line in ui.lineSequence()) {
            if (line.isEmpty()) continue
            if (line.startsWith("#")) { sb.append(line).append('\n'); continue }
            if (q != null && !norm(line).contains(q)) continue
            if (onlyClick && !(line.contains(" click") || line.contains(" edit") || line.contains(" scroll") || line.contains(" long"))) continue
            sb.append(line).append('\n')
        }
        res.put("ui", sb.toString())
    }

    /** Package of the app window in front (not the keyboard or system bars). */
    private fun frontPkg(): String? {
        val wins = try { windows } catch (_: Throwable) { null }
        if (!wins.isNullOrEmpty()) {
            wins.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive }?.root?.packageName?.let { return it.toString() }
            wins.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.maxByOrNull { it.layer }?.root?.packageName?.let { return it.toString() }
        }
        return rootInActiveWindow?.packageName?.toString()
    }

    /** "pkg" on a command: refuse to touch anything unless that app is in front (checked on the phone, no extra round trip). */
    private fun checkFront(cmd: JSONObject) {
        val want = cmd.optString("pkg").takeIf { it.isNotEmpty() } ?: return
        var p = frontPkg()
        var tries = 0
        while (p != want && tries < 4 && (p == null || p == "com.android.systemui")) { Thread.sleep(150); p = frontPkg(); tries++ }
        if (p != want) throw IllegalStateException("$p is in front, not $want; not touching anything")
    }

    /** Returns true if the step changed something on screen. */
    private fun runStep(cmd: JSONObject, res: JSONObject): Boolean {
        val op0 = cmd.getString("op")
        if (op0 in setOf("tap", "long", "type", "swipe", "paths", "scroll", "key")) checkFront(cmd)
        val acts = when (val op = op0) {
            "ui", "shot" -> false
            "tap" -> { tap(cmd, long = false); true }
            "long" -> { tap(cmd, long = true); true }
            "type" -> { type(cmd); true }
            "swipe" -> { swipe(cmd); true }
            "paths" -> { paths(cmd); true }
            "scroll" -> { scroll(cmd); true }
            "key" -> { key(cmd.getString("key")); true }
            "launch" -> { res.put("launched", launch(cmd.getString("app"))); true }
            "url" -> { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(cmd.getString("url"))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }
            "intent" -> { intent(cmd); true }
            "wait_for" -> { waitFor(cmd); false }
            "wait_change" -> { res.put("changed", waitChange(cmd)); false }
            "state" -> { state(res); false }
            "notifs" -> { res.put("notifs", JSONArray(synchronized(notifs) { notifs.toList() }.takeLast(cmd.optInt("n", 20)))); false }
            "apps" -> { res.put("apps", apps()); false }
            "apkls" -> { apkList(cmd, res); false }
            "apkget" -> { apkGet(cmd, res); false }
            "fls" -> { fileList(cmd, res); false }
            "fget" -> { fileGet(cmd, res); false }
            "fput" -> { filePut(cmd, res); false }
            "fdel" -> { fileDel(cmd, res); false }
            "sms" -> { smsList(cmd, res); false }
            "contacts" -> { contactsList(cmd, res); false }
            "calllog" -> { callLog(cmd, res); false }
            "photo" -> { res.put("photo", photo(cmd)); false }
            "rec" -> { res.put("audio", record(cmd)); false }
            "wake" -> { wake(); true }
            "confirm" -> { res.put("answer", confirm(cmd)); false }
            "wait" -> { Thread.sleep(min(cmd.optLong("ms", 1000), 30_000)); false }
            "log" -> { res.put("log", logTail(cmd.optInt("n", 60))); false }
            else -> throw IllegalArgumentException("unknown command: $op")
        }
        if (acts) settle(cmd.optLong("settle", 1500))
        return acts
    }

    /**
     * Screen after an action. Window animations send no accessibility events,
     * so a quiet event stream can still mean a half-finished transition:
     * read until two reads in a row agree (and an app window is present).
     */
    private fun stableDump(full: Boolean, quickEmpty: Boolean): String {
        var prev = dumpUi(full)
        var same = 0
        val deadline = SystemClock.uptimeMillis() + 1500
        while (SystemClock.uptimeMillis() < deadline) {
            Thread.sleep(70)
            val cur = dumpUi(full)
            if (cur == prev) {
                same++
                if (cur.contains("\n[")) return cur
                // apps that expose no elements at all (banking, canvas apps): an empty
                // screen that stays the same for ~0.3 s is final, no need to wait 1.5 s
                if (quickEmpty && same >= 4 && SystemClock.uptimeMillis() - lastEvent > 250) return cur
            } else same = 0
            prev = cur
        }
        return prev
    }

    /** Wait until the foreground app (not the keyboard / system bars) stops changing. */
    private fun settle(maxMs: Long) {
        val start = SystemClock.uptimeMillis()
        Thread.sleep(60)
        while (SystemClock.uptimeMillis() - start < maxMs) {
            if (SystemClock.uptimeMillis() - lastEvent > 150) return
            Thread.sleep(25)
        }
    }

    // ------------------------------------------------------------ finding nodes

    private fun norm(s: String) = s.lowercase().replace('\u0451', '\u0435').trim()   // Russian yo -> ye

    /** Best match for a text among the current screen's elements. */
    private fun match(q: String, exact: Boolean): AccessibilityNodeInfo? {
        val n = norm(q)
        val list = entries
        fun pick(p: (Entry) -> Boolean) = list.firstOrNull(p)?.node
        return pick { it.label != null && norm(it.label) == n }
            ?: pick { it.desc != null && norm(it.desc) == n }
            ?: pick { it.id != null && norm(it.id) == n }
            ?: if (exact) null else (
                pick { it.label != null && norm(it.label).contains(n) }
                    ?: pick { it.desc != null && norm(it.desc).contains(n) })
    }

    private fun mainScrollable(): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null; var score = 0L
        val r = Rect()
        for (e in entries) if (e.node.isScrollable) {
            e.node.getBoundsInScreen(r)
            val cls = e.node.className?.toString() ?: ""
            val list = cls.contains("RecyclerView") || cls.contains("ListView") || cls.contains("ViewPager").not() && cls.contains("Absl")
            val sc = r.width().toLong() * r.height() * (if (list) 3 else 1)
            if (sc > score) { score = sc; best = e.node }
        }
        return best
    }

    /** Find by text; if absent, scroll the main list down (then up) looking for it. */
    private fun findByText(q: String, exact: Boolean, allowScroll: Boolean): AccessibilityNodeInfo {
        dumpUi(false)
        match(q, exact)?.let { return it }
        if (allowScroll) {
            for (action in listOf(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
                repeat(12) {
                    val s = mainScrollable() ?: return@repeat
                    if (!s.performAction(action)) return@repeat
                    settle(700)
                    dumpUi(false)
                    match(q, exact)?.let { return it }
                }
            }
        }
        throw IllegalArgumentException("not on screen: \"$q\"")
    }

    private fun nodeArg(cmd: JSONObject): AccessibilityNodeInfo? {
        if (cmd.has("t")) return findByText(cmd.getString("t"), cmd.optBoolean("exact", false), cmd.optBoolean("scroll", true))
        if (!cmd.has("i")) return null
        val i = cmd.getInt("i")
        val n = entries.getOrNull(i)?.node ?: throw IllegalArgumentException("no element [$i]; read the screen (ui) again")
        n.refresh()
        return n
    }

    /**
     * Block until the app screen changes (or text t appears), checking only after
     * accessibility events, so a long wait costs one round trip and little CPU.
     * since=HASH compares against a screen the operator already has.
     */
    private fun waitChange(cmd: JSONObject): Boolean {
        val deadline = SystemClock.uptimeMillis() + min(cmd.optLong("timeout", 30_000), 115_000) - 1000
        val q = cmd.optString("t").takeIf { it.isNotEmpty() }
        val base = cmd.optString("since").takeIf { it.isNotEmpty() } ?: Integer.toHexString(dumpUi(false).hashCode())
        var checked = 0L
        while (SystemClock.uptimeMillis() < deadline) {
            val ev = lastEvent
            if (ev != checked && SystemClock.uptimeMillis() - ev > 120) {   // something happened and it has settled
                checked = ev
                val cur = dumpUi(false)
                if (q != null) { if (match(q, cmd.optBoolean("exact", false)) != null) return true }
                else if (Integer.toHexString(cur.hashCode()) != base) return true
            }
            Thread.sleep(40)
        }
        return false
    }

    // Read-only look into an installed app's own APK(s): list entries / fetch one file (a person's own device).
    private fun apkPaths(pkg: String): List<String> {
        val ai = packageManager.getApplicationInfo(pkg, 0)
        return listOf(ai.sourceDir) + (ai.splitSourceDirs?.toList() ?: emptyList())
    }

    private fun apkList(cmd: JSONObject, res: JSONObject) {
        val rx = Regex(cmd.optString("q", "."), RegexOption.IGNORE_CASE)
        val out = JSONArray()
        for (path in apkPaths(cmd.getString("pkg"))) java.util.zip.ZipFile(path).use { z ->
            for (e in z.entries()) if (rx.containsMatchIn(e.name)) out.put(JSONObject().put("apk", File(path).name).put("name", e.name).put("size", e.size))
        }
        res.put("entries", out)
    }

    private fun apkGet(cmd: JSONObject, res: JSONObject) {
        val name = cmd.getString("name")
        for (path in apkPaths(cmd.getString("pkg"))) java.util.zip.ZipFile(path).use { z ->
            val e = z.getEntry(name) ?: return@use
            if (e.size > 6_000_000) throw IllegalArgumentException("file is larger than 6 MB: ${e.size}")
            res.put("name", name).put("size", e.size).put("data", Base64.encodeToString(z.getInputStream(e).readBytes(), Base64.NO_WRAP))
            return
        }
        throw IllegalArgumentException("no such file: $name")
    }

    // Shared storage (Downloads, Pictures, Documents, ...), needs MANAGE_EXTERNAL_STORAGE; granted once in the app.
    private fun sharedRoot() = android.os.Environment.getExternalStorageDirectory()

    private fun resolve(rel: String): File {
        val f = File(sharedRoot(), rel).canonicalFile
        if (!f.path.startsWith(sharedRoot().canonicalFile.path)) throw IllegalArgumentException("outside shared storage: $rel")
        return f
    }

    private fun requireFiles() {
        if (Build.VERSION.SDK_INT >= 30 && !android.os.Environment.isExternalStorageManager())
            throw IllegalStateException("no file access: allow \"Files on the phone\" in the app")
    }

    private fun fileList(cmd: JSONObject, res: JSONObject) {
        requireFiles()
        val dir = resolve(cmd.optString("path", ""))
        val out = JSONArray()
        (dir.listFiles() ?: arrayOf()).sortedBy { it.name }.forEach {
            out.put(JSONObject().put("name", it.name).put("dir", it.isDirectory).put("size", it.length()).put("modified", it.lastModified()))
        }
        res.put("path", dir.path.removePrefix(sharedRoot().path)).put("entries", out)
    }

    private fun fileGet(cmd: JSONObject, res: JSONObject) {
        requireFiles()
        val f = resolve(cmd.getString("path"))
        if (!f.isFile) throw IllegalArgumentException("no such file: ${cmd.getString("path")}")
        if (f.length() > 6_000_000) throw IllegalArgumentException("file is larger than 6 MB: ${f.length()}")
        res.put("name", f.name).put("size", f.length()).put("data", Base64.encodeToString(f.readBytes(), Base64.NO_WRAP))
    }

    private fun filePut(cmd: JSONObject, res: JSONObject) {
        requireFiles()
        var f = resolve(cmd.getString("path"))
        if (f.isDirectory) throw IllegalArgumentException("this is a folder: ${cmd.getString("path")}")
        // noclobber: never replace an existing file, save as "name (1).ext" instead
        if (cmd.optBoolean("noclobber", false) && f.exists()) {
            val base = f.nameWithoutExtension; val ext = f.extension.let { if (it.isEmpty()) "" else ".$it" }
            var k = 1
            while (File(f.parentFile, "$base ($k)$ext").exists()) k++
            f = File(f.parentFile, "$base ($k)$ext")
        }
        f.parentFile?.mkdirs()
        f.writeBytes(Base64.decode(cmd.getString("data"), Base64.NO_WRAP))
        res.put("written", f.length()).put("path", f.path.removePrefix(sharedRoot().path).trimStart('/'))
        scan(f)
    }

    /** Make a new or removed file visible at once in the gallery, My Files and file pickers. */
    private fun scan(f: File) {
        try { android.media.MediaScannerConnection.scanFile(this, arrayOf(f.path), null, null) } catch (_: Throwable) {}
    }

    private fun fileDel(cmd: JSONObject, res: JSONObject) {
        requireFiles()
        val f = resolve(cmd.getString("path"))
        res.put("deleted", f.exists() && f.delete())
        scan(f)
    }

    private fun requirePerm(perm: String, label: String) {
        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED)
            throw IllegalStateException("no \"$label\" permission; allow it in the app")
    }

    private fun smsList(cmd: JSONObject, res: JSONObject) {
        requirePerm(Manifest.permission.READ_SMS, "SMS")
        val n = cmd.optInt("n", 20).coerceIn(1, 200)
        val q = cmd.optString("q").takeIf { it.isNotEmpty() }?.lowercase()
        val out = JSONArray()
        contentResolver.query(
            android.provider.Telephony.Sms.CONTENT_URI,
            arrayOf(android.provider.Telephony.Sms.ADDRESS, android.provider.Telephony.Sms.BODY,
                android.provider.Telephony.Sms.DATE, android.provider.Telephony.Sms.TYPE),
            null, null, "${android.provider.Telephony.Sms.DATE} DESC"
        )?.use { c ->
            val ia = c.getColumnIndex(android.provider.Telephony.Sms.ADDRESS)
            val ib = c.getColumnIndex(android.provider.Telephony.Sms.BODY)
            val id = c.getColumnIndex(android.provider.Telephony.Sms.DATE)
            val it_ = c.getColumnIndex(android.provider.Telephony.Sms.TYPE)
            while (c.moveToNext() && out.length() < n) {
                val addr = c.getString(ia) ?: ""; val body = c.getString(ib) ?: ""
                if (q != null && !addr.lowercase().contains(q) && !body.lowercase().contains(q)) continue
                out.put(JSONObject().put("from", addr).put("body", body)
                    .put("date", c.getLong(id)).put("incoming", c.getInt(it_) == android.provider.Telephony.Sms.MESSAGE_TYPE_INBOX))
            }
        }
        res.put("sms", out)
    }

    private fun contactsList(cmd: JSONObject, res: JSONObject) {
        requirePerm(Manifest.permission.READ_CONTACTS, "Contacts")
        val n = cmd.optInt("n", 200).coerceIn(1, 2000)
        val q = cmd.optString("q").takeIf { it.isNotEmpty() }?.lowercase()
        val out = JSONArray(); val seen = HashSet<String>()
        contentResolver.query(
            android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER),
            null, null, android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
        )?.use { c ->
            val iN = c.getColumnIndex(android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val iP = c.getColumnIndex(android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER)
            while (c.moveToNext() && out.length() < n) {
                val name = c.getString(iN) ?: ""; val num = c.getString(iP) ?: ""
                if (q != null && !name.lowercase().contains(q) && !num.contains(q)) continue
                if (!seen.add("$name|$num")) continue
                out.put(JSONObject().put("name", name).put("number", num))
            }
        }
        res.put("contacts", out)
    }

    private fun callLog(cmd: JSONObject, res: JSONObject) {
        requirePerm(Manifest.permission.READ_CALL_LOG, "Call log")
        val n = cmd.optInt("n", 20).coerceIn(1, 200)
        val out = JSONArray()
        contentResolver.query(
            android.provider.CallLog.Calls.CONTENT_URI,
            arrayOf(android.provider.CallLog.Calls.NUMBER, android.provider.CallLog.Calls.CACHED_NAME,
                android.provider.CallLog.Calls.TYPE, android.provider.CallLog.Calls.DATE, android.provider.CallLog.Calls.DURATION),
            null, null, "${android.provider.CallLog.Calls.DATE} DESC"
        )?.use { c ->
            val iNum = c.getColumnIndex(android.provider.CallLog.Calls.NUMBER)
            val iName = c.getColumnIndex(android.provider.CallLog.Calls.CACHED_NAME)
            val iType = c.getColumnIndex(android.provider.CallLog.Calls.TYPE)
            val iDate = c.getColumnIndex(android.provider.CallLog.Calls.DATE)
            val iDur = c.getColumnIndex(android.provider.CallLog.Calls.DURATION)
            val kind = mapOf(1 to "incoming", 2 to "outgoing", 3 to "missed", 5 to "rejected")
            while (c.moveToNext() && out.length() < n) {
                out.put(JSONObject().put("number", c.getString(iNum) ?: "")
                    .put("name", c.getString(iName) ?: "")
                    .put("type", kind[c.getInt(iType)] ?: c.getInt(iType).toString())
                    .put("date", c.getLong(iDate)).put("duration_s", c.getInt(iDur)))
            }
        }
        res.put("calls", out)
    }

    /** One JPEG from the back (or front) camera, headless via Camera2 + ImageReader. */
    private fun photo(cmd: JSONObject): JSONObject {
        requirePerm(Manifest.permission.CAMERA, "Camera")
        val front = cmd.optString("cam") == "front"
        val cm = getSystemService(CameraManager::class.java)
        val camId = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                (if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK)
        } ?: cm.cameraIdList.firstOrNull() ?: throw IllegalStateException("no camera found")
        val chars = cm.getCameraCharacteristics(camId)
        val sizes = chars.get(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.JPEG) ?: arrayOf()
        val size = sizes.minByOrNull { Math.abs(it.width * it.height - 1920 * 1080) } ?: sizes.firstOrNull()
            ?: throw IllegalStateException("no picture sizes available")
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 1)
        val thread = android.os.HandlerThread("cam").apply { start() }
        val handler = Handler(thread.looper)
        val latch = CountDownLatch(1)
        var jpeg: ByteArray? = null
        var error: String? = null
        reader.setOnImageAvailableListener({ r ->
            val img: Image? = r.acquireLatestImage()
            img?.let {
                val buf = it.planes[0].buffer
                val bytes = ByteArray(buf.remaining()); buf.get(bytes)
                jpeg = bytes; it.close()
            }
            latch.countDown()
        }, handler)
        try {
            val openLatch = CountDownLatch(1)
            var device: CameraDevice? = null
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
                throw IllegalStateException("no Camera permission")
            cm.openCamera(camId, object : android.hardware.camera2.CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { device = d; openLatch.countDown() }
                override fun onDisconnected(d: CameraDevice) { d.close(); openLatch.countDown() }
                override fun onError(d: CameraDevice, e: Int) { error = "camera error $e"; d.close(); openLatch.countDown() }
            }, handler)
            if (!openLatch.await(5, TimeUnit.SECONDS) || device == null) throw IllegalStateException(error ?: "camera did not open")
            val dev = device!!
            val sessionLatch = CountDownLatch(1)
            var session: CameraCaptureSession? = null
            dev.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) { session = s; sessionLatch.countDown() }
                override fun onConfigureFailed(s: CameraCaptureSession) { error = "camera session could not be configured"; sessionLatch.countDown() }
            }, handler)
            if (!sessionLatch.await(5, TimeUnit.SECONDS) || session == null) throw IllegalStateException(error ?: "camera session not ready")
            val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface); set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }.build()
            session!!.capture(req, null, handler)
            if (!latch.await(6, TimeUnit.SECONDS)) throw IllegalStateException("no picture received")
            dev.close()
            val data = jpeg ?: throw IllegalStateException(error ?: "empty picture")
            return JSONObject().put("jpg", Base64.encodeToString(data, Base64.NO_WRAP)).put("w", size.width).put("h", size.height)
        } finally { reader.close(); thread.quitSafely() }
    }

    /** Microphone recording, ms capped to 30s, file capped to 6 MB. */
    private fun record(cmd: JSONObject): JSONObject {
        requirePerm(Manifest.permission.RECORD_AUDIO, "Microphone")
        val ms = cmd.optLong("ms", 5000).coerceIn(500, 30_000)
        val f = File(cacheDir, "rec_${System.currentTimeMillis()}.m4a")
        val rec = MediaRecorder().apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setOutputFile(f.path)
        }
        try {
            rec.prepare(); rec.start()
            Thread.sleep(ms)
        } finally {
            try { rec.stop() } catch (_: Throwable) {}
            rec.release()
        }
        if (f.length() > 6_000_000) { f.delete(); throw IllegalStateException("recording is larger than 6 MB") }
        val data = f.readBytes(); f.delete()
        return JSONObject().put("m4a", Base64.encodeToString(data, Base64.NO_WRAP)).put("ms", ms)
    }

    private fun state(res: JSONObject) {
        val pm = getSystemService(PowerManager::class.java)
        val km = getSystemService(KeyguardManager::class.java)
        val cm = getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val net = when {
            caps == null -> "none"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            else -> "other"
        }
        val bm = getSystemService(android.os.BatteryManager::class.java)
        res.put("screen_on", pm.isInteractive).put("locked", km.isKeyguardLocked)
            .put("net", net).put("battery", bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY))
            .put("charging", bm.isCharging).put("app", VERSION)
    }

    private fun waitFor(cmd: JSONObject) {
        val q = cmd.getString("t")
        val gone = cmd.optBoolean("gone", false)
        val deadline = SystemClock.uptimeMillis() + min(cmd.optLong("timeout", 5000), 110_000)
        while (true) {
            dumpUi(false)
            val found = match(q, cmd.optBoolean("exact", false)) != null
            if (found != gone) return
            if (SystemClock.uptimeMillis() > deadline)
                throw IllegalStateException(if (gone) "\"$q\" did not disappear" else "\"$q\" did not appear")
            Thread.sleep(80)
        }
    }

    // ------------------------------------------------------------------ actions

    private fun center(n: AccessibilityNodeInfo): Pair<Float, Float> {
        val r = Rect(); n.getBoundsInScreen(r)
        return r.exactCenterX() to r.exactCenterY()
    }

    private fun tap(cmd: JSONObject, long: Boolean) {
        val n = nodeArg(cmd)
        if (n != null && !cmd.optBoolean("gesture", false)) {
            val action = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
            var c: AccessibilityNodeInfo? = n
            while (c != null && !(if (long) c.isLongClickable else c.isClickable)) c = c.parent
            if (c != null && c.performAction(action)) return
        }
        val (x, y) = if (n != null) center(n)
            else cmd.getDouble("x").toFloat() to cmd.getDouble("y").toFloat()
        val p = Path().apply { moveTo(x, y) }
        gesture(p, if (long) 700 else 40)
    }

    private fun type(cmd: JSONObject) {
        val n = nodeArg(cmd)
            ?: findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: throw IllegalStateException("no focused input field; give i or t")
        var text = cmd.optString("text", "")
        if (cmd.optBoolean("append", false)) text = (n.text?.toString() ?: "") + text
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (!n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            n.refresh()
            if (!n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
                throw IllegalStateException("the field does not accept text")
        }
        if (cmd.optBoolean("enter", false)) {
            n.refresh()
            n.performAction(AccessibilityAction.ACTION_IME_ENTER.id)
        }
    }

    private fun swipe(cmd: JSONObject) {
        val p = Path().apply {
            moveTo(cmd.getDouble("x1").toFloat(), cmd.getDouble("y1").toFloat())
            lineTo(cmd.getDouble("x2").toFloat(), cmd.getDouble("y2").toFloat())
        }
        gesture(p, cmd.optLong("ms", 300))
    }

    /** Draw polylines: {"paths":[{"pts":[[x,y],...],"ms":600}, ...]}, one gesture per path. */
    private fun paths(cmd: JSONObject) {
        val arr = cmd.getJSONArray("paths")
        for (k in 0 until arr.length()) {
            val o = arr.getJSONObject(k)
            val pts = o.getJSONArray("pts")
            if (pts.length() < 1) continue
            val p = Path()
            for (j in 0 until pts.length()) {
                val pt = pts.getJSONArray(j)
                val x = pt.getDouble(0).toFloat(); val y = pt.getDouble(1).toFloat()
                if (j == 0) p.moveTo(x, y) else p.lineTo(x, y)
            }
            if (pts.length() == 1) { val pt = pts.getJSONArray(0); p.lineTo(pt.getDouble(0).toFloat() + 0.1f, pt.getDouble(1).toFloat()) }
            gesture(p, o.optLong("ms", 400).coerceIn(10, 20000))
        }
    }

    private fun scroll(cmd: JSONObject) {
        val dir = cmd.optString("dir", "down")
        val a = when (dir) { "up", "left" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                             else -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
        var c: AccessibilityNodeInfo? = nodeArg(cmd) ?: run { dumpUi(false); mainScrollable() }
        while (c != null && !c.isScrollable) c = c.parent
        if (c != null && c.performAction(a)) return
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat(); val h = dm.heightPixels.toFloat()
        val (x1, y1, x2, y2) = when (dir) {
            "up" -> listOf(w / 2, h * 0.3f, w / 2, h * 0.75f)
            "left" -> listOf(w * 0.2f, h / 2, w * 0.8f, h / 2)
            "right" -> listOf(w * 0.8f, h / 2, w * 0.2f, h / 2)
            else -> listOf(w / 2, h * 0.75f, w / 2, h * 0.3f)
        }
        gesture(Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, 300)
    }

    private fun gesture(p: Path, durationMs: Long) {
        val latch = CountDownLatch(1)
        var ok = false
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, max(1L, durationMs)))
            .build()
        main.post {
            val sent = dispatchGesture(g, object : GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { ok = true; latch.countDown() }
                override fun onCancelled(d: GestureDescription?) { latch.countDown() }
            }, null)
            if (!sent) latch.countDown()
        }
        latch.await(durationMs + 3000, TimeUnit.MILLISECONDS)
        if (!ok) throw IllegalStateException("gesture not performed (screen off or locked?)")
    }

    private fun key(k: String) {
        val a = when (k) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power" -> GLOBAL_ACTION_POWER_DIALOG
            "lock" -> GLOBAL_ACTION_LOCK_SCREEN
            "screenshot" -> GLOBAL_ACTION_TAKE_SCREENSHOT
            else -> throw IllegalArgumentException("unknown key: $k")
        }
        if (!performGlobalAction(a)) throw IllegalStateException("action $k not performed")
    }

    private fun intent(cmd: JSONObject) {
        val i = Intent(cmd.getString("action")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        cmd.optString("data").takeIf { it.isNotEmpty() }?.let { i.data = Uri.parse(it) }
        cmd.optString("pkg").takeIf { it.isNotEmpty() }?.let { i.setPackage(it) }
        cmd.optJSONObject("extras")?.let { ex -> ex.keys().forEach { k -> i.putExtra(k, ex.getString(k)) } }
        startActivity(i)
    }

    private fun launcherApps(): List<Pair<String, String>> {
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(i, 0)
            .map { it.loadLabel(packageManager).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
    }

    private fun apps(): JSONArray {
        val a = JSONArray()
        for ((label, pkg) in launcherApps()) a.put("$label = $pkg")
        return a
    }

    private fun launch(app: String): String {
        val pkg = if (packageManager.getLaunchIntentForPackage(app) != null) app else {
            val q = norm(app)
            val all = launcherApps()
            (all.firstOrNull { norm(it.first) == q }
                ?: all.firstOrNull { norm(it.first).contains(q) }
                ?: all.firstOrNull { it.second.lowercase().contains(q) })?.second
                ?: throw IllegalArgumentException("app not found: $app")
        }
        val intent = packageManager.getLaunchIntentForPackage(pkg)!!
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        startActivity(intent)
        // wait until the app is actually in front
        val deadline = SystemClock.uptimeMillis() + 3000
        while (SystemClock.uptimeMillis() < deadline) {
            if (rootInActiveWindow?.packageName == pkg) break
            Thread.sleep(40)
        }
        return pkg
    }

    /**
     * Ask the owner on the phone: a heads-up notification with Allow / Decline (in the app language).
     * Allow needs the phone unlocked. Returns "yes", "no" or "timeout".
     */
    private fun confirm(cmd: JSONObject): String {
        val title = cmd.optString("title").ifBlank { getString(R.string.confirm_title) }.take(120)
        val text = cmd.optString("text").take(1500)
        val timeout = cmd.optLong("timeout", 90_000).coerceIn(5_000, 110_000)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CONFIRM_CHANNEL, getString(R.string.confirm_channel), NotificationManager.IMPORTANCE_HIGH).apply {
            description = getString(R.string.confirm_channel_desc); enableVibration(true)
        })
        val id = java.util.UUID.randomUUID().toString()
        confirmId = id; confirmAnswer = null
        val latch = CountDownLatch(1); confirmLatch = latch
        fun action(answer: String, label: String, code: Int, auth: Boolean): Notification.Action {
            val pi = PendingIntent.getBroadcast(this, code,
                Intent(ACTION_CONFIRM).setPackage(packageName).putExtra("id", id).putExtra("answer", answer),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val b = Notification.Action.Builder(null, label, pi)
            if (auth && Build.VERSION.SDK_INT >= 31) b.setAuthenticationRequired(true)
            return b.build()
        }
        val n = Notification.Builder(this, CONFIRM_CHANNEL)
            .setSmallIcon(R.drawable.ic_remote)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setOngoing(true)
            .setAutoCancel(false)
            .setTimeoutAfter(timeout)
            .addAction(action("yes", getString(R.string.confirm_allow), 101, true))
            .addAction(action("no", getString(R.string.confirm_deny), 102, false))
            .build()
        wake()
        nm.notify(CONFIRM_NOTIF_ID, n)
        log("confirmation: $title - $text")
        val got = latch.await(timeout, TimeUnit.MILLISECONDS)
        nm.cancel(CONFIRM_NOTIF_ID)
        confirmId = ""; confirmLatch = null
        val ans = if (got) (confirmAnswer ?: "no") else "timeout"
        log("confirmation answer: $ans")
        return ans
    }

    @Suppress("DEPRECATION")
    private fun wake() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isInteractive) return
        pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "remote:wake"
        ).acquire(3000)
    }

    // ------------------------------------------------------------------- screen

    private fun screenRect(): Rect = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds

    /**
     * Compact screen: one line per useful element.
     *   [12] "Send" Button id=send @540,1830 click
     * Clickable containers without their own text take the text of their
     * children, and those children are not listed separately. By default only
     * app windows (and the focused system window, e.g. the notification shade)
     * are listed; full=true adds the keyboard and system bars.
     */
    private fun dumpUi(full: Boolean): String {
        val list = ArrayList<Entry>()
        val sb = StringBuilder()
        val screen = screenRect()
        val wins = try { windows.sortedByDescending { it.layer } } catch (_: Throwable) { emptyList() }
        var keyboard = false
        if (wins.isEmpty()) {
            rootInActiveWindow?.let { sb.append("# ").append(it.packageName).append('\n'); walk(it, 0, false, list, sb, screen) }
        } else for (w in wins) {
            if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) keyboard = true
            val include = full || w.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                (w.type == AccessibilityWindowInfo.TYPE_SYSTEM && (w.isActive || w.isFocused))
            if (!include) continue
            val root = w.root ?: continue
            sb.append("# ").append(root.packageName ?: "?")
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) sb.append(' ').append(winType(w.type))
            if (w.isActive) sb.append(" active")
            sb.append('\n')
            walk(root, 0, false, list, sb, screen)
        }
        if (keyboard && !full) sb.append("# (keyboard open)\n")
        entries = list
        return sb.toString()
    }

    /** Screen text without replacing the element numbering the operator is using. */
    private fun peekUi(): String {
        val keep = entries
        return try { dumpUi(false) } finally { entries = keep }
    }

    private fun winType(t: Int) = when (t) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "app"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "keyboard"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "overlay"
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "divider"
        else -> "window"
    }

    private fun clean(s: CharSequence?): String? =
        s?.toString()?.replace('\n', ' ')?.trim()?.take(textLen)?.takeIf { it.isNotEmpty() }

    /** Text of non-interactive descendants, used to label a bare clickable container. */
    private fun childText(n: AccessibilityNodeInfo, out: MutableList<String>, depth: Int = 0) {
        if (out.size >= 3 || depth > 6) return
        for (k in 0 until n.childCount) {
            val c = n.getChild(k) ?: continue
            if (!c.isVisibleToUser) continue
            if (c.isClickable || c.isEditable || c.isCheckable) continue
            (clean(c.text) ?: clean(c.contentDescription))?.let { out.add(it) }
            childText(c, out, depth + 1)
            if (out.size >= 3) return
        }
    }

    private fun walk(n: AccessibilityNodeInfo, depth: Int, labelled: Boolean,
                     list: MutableList<Entry>, sb: StringBuilder, screen: Rect) {
        if (depth > 70 || !n.isVisibleToUser) return
        val r = Rect(); n.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0 || !Rect.intersects(r, screen)) return

        val text = clean(n.text)
        val desc = clean(n.contentDescription)
        val hint = clean(n.hintText)
        val pressable = n.isClickable || n.isLongClickable || n.isCheckable
        val interactive = pressable || n.isEditable || n.isScrollable
        var label = text
        var derived = false
        if (label == null && pressable && desc == null) {
            val parts = ArrayList<String>(); childText(n, parts)
            if (parts.isNotEmpty()) { label = parts.joinToString(" · "); derived = true }
        }

        val show = interactive || ((text != null || desc != null) && !labelled)
        if (show) {
            val id = n.viewIdResourceName?.substringAfter(":id/")
            list.add(Entry(n, label, desc, id, n.packageName?.toString() ?: ""))
            sb.append('[').append(list.size - 1).append(']')
            if (label != null) sb.append(" \"").append(label).append('"')
            if (desc != null && desc != label) sb.append(" desc=\"").append(desc).append('"')
            if (hint != null && hint != label) sb.append(" hint=\"").append(hint).append('"')
            if (interactive || label == null)
                sb.append(' ').append(n.className?.toString()?.substringAfterLast('.') ?: "View")
            if (id != null && (interactive || label == null)) sb.append(" id=").append(id)
            sb.append(" @").append(r.centerX()).append(',').append(r.centerY())
            if (n.isClickable) sb.append(" click")
            if (n.isLongClickable) sb.append(" long")
            if (n.isEditable) sb.append(" edit")
            if (n.isScrollable) sb.append(" scroll")
            if (n.isCheckable) sb.append(if (n.isChecked) " [x]" else " [ ]")
            if (n.isSelected) sb.append(" selected")
            if (n.isFocused && n.isEditable) sb.append(" focused")
            if (n.isPassword) sb.append(" password")
            if (!n.isEnabled) sb.append(" disabled")
            sb.append('\n')
        }
        for (k in 0 until n.childCount) n.getChild(k)?.let { walk(it, depth + 1, labelled || derived, list, sb, screen) }
    }

    /** Screenshot; crop=[x1,y1,x2,y2] in screen px cuts it on the phone, fmt="webp" is ~30% smaller than JPEG. */
    private fun screenshot(cmd: JSONObject): JSONObject {
        val maxSide = cmd.optInt("max", 1080); val quality = cmd.optInt("q", 60)
        val crop = cmd.optJSONArray("crop")
        val webp = cmd.optString("fmt") == "webp"
        repeat(4) {
            val latch = CountDownLatch(1)
            var bmp: Bitmap? = null
            var err = -1
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(s: ScreenshotResult) {
                    try {
                        val hw = Bitmap.wrapHardwareBuffer(s.hardwareBuffer, s.colorSpace)
                        bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        hw?.recycle()
                    } finally { s.hardwareBuffer.close(); latch.countDown() }
                }
                override fun onFailure(code: Int) { err = code; latch.countDown() }
            })
            latch.await(5, TimeUnit.SECONDS)
            var b = bmp
            if (b != null && crop != null && crop.length() == 4) {
                val x1 = crop.getInt(0).coerceIn(0, b.width - 1); val y1 = crop.getInt(1).coerceIn(0, b.height - 1)
                val x2 = crop.getInt(2).coerceIn(x1 + 1, b.width); val y2 = crop.getInt(3).coerceIn(y1 + 1, b.height)
                val c = Bitmap.createBitmap(b, x1, y1, x2 - x1, y2 - y1)
                if (c !== b) b.recycle()
                b = c
            }
            if (b != null) {
                val scale = min(1f, maxSide.toFloat() / max(b.width, b.height))
                val out = if (scale < 1f)
                    Bitmap.createScaledBitmap(b, (b.width * scale).toInt(), (b.height * scale).toInt(), true)
                    else b
                val bos = ByteArrayOutputStream()
                out.compress(if (webp) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.JPEG, quality.coerceIn(20, 95), bos)
                val res = JSONObject()
                    .put(if (webp) "webp" else "jpg", Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP))
                    .put("w", out.width).put("h", out.height).put("scale", scale.toDouble())
                if (crop != null && crop.length() == 4) res.put("x0", crop.getInt(0)).put("y0", crop.getInt(1))
                if (out !== b) out.recycle()
                b.recycle()
                return res
            }
            if (err == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) Thread.sleep(350)
            else if (err == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW)
                throw IllegalStateException("a secure window is on screen; the app forbids screenshots")
            else if (err != -1) throw IllegalStateException("screenshot failed, code $err")
        }
        throw IllegalStateException("no screenshot received")
    }
}
