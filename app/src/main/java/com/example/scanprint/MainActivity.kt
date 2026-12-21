package com.example.scanprint

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.provider.MediaStore
import android.text.InputType
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebViewClient
import android.webkit.WebView
import android.widget.EditText
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import fi.iki.elonen.NanoHTTPD
import android.graphics.BitmapFactory
import android.view.WindowManager
import java.net.Inet4Address
import java.net.NetworkInterface
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

class MainActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("p", Context.MODE_PRIVATE) }
    private lateinit var web: WebView
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private var probeErr = ""
    private val recDir by lazy { File(filesDir, "recs").also { it.mkdirs() } }

    private var pickKind = "scan"

    // ---- Customer mode: customers send files from their own phones; nothing prints until the shop approves ----
    class Job(
        val id: String, val who: String, val kind: String, val mode: String, val copies: Int,
        val files: List<File>, val time: Long, val thumb: String, val ip: String,
        val action: String, val opt: String
    ) { @Volatile var state = "waiting" }
    private val jobList = java.util.Collections.synchronizedList(ArrayList<Job>())
    private var portal: Portal? = null
    private val portalPort = 8080
    private var scanKind = "scan"
    private var pendingShare: List<Uri>? = null

    // Google's document scanner: finds the page, straightens it, cleans it (all on the phone)
    private val scanLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        val pages = GmsDocumentScanningResult.fromActivityResultIntent(res.data)?.pages
        if (res.resultCode == android.app.Activity.RESULT_OK && pages != null && pages.isNotEmpty()) {
            toast("Loading " + pages.size + " page(s)…")
            sendImages(scanKind, pages.map { it.imageUri }, true)
        }
    }

    // Import files that were already scanned elsewhere (CamScanner, etc.)
    private val importPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val d = r.data
        if (r.resultCode == android.app.Activity.RESULT_OK && d != null) {
            val uris = ArrayList<Uri>()
            val cd = d.clipData
            if (cd != null) { for (i in 0 until cd.itemCount) uris.add(cd.getItemAt(i).uri) }
            else { d.data?.let { uris.add(it) } }
            if (uris.isEmpty()) toast("No file selected")
            else { toast("Loading " + uris.size + " file(s)…"); sendImages("scan", uris, true) }
        }
    }
    private val imgPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val d = r.data
        if (r.resultCode == android.app.Activity.RESULT_OK && d != null) {
            val uris = ArrayList<Uri>()
            val cd = d.clipData
            if (cd != null) { for (i in 0 until cd.itemCount) uris.add(cd.getItemAt(i).uri) }
            else { d.data?.let { uris.add(it) } }
            if (uris.isEmpty()) toast("No photo selected")
            else { toast("Loading " + uris.size + " photo(s)…"); sendImages(pickKind, uris, false) }
        }
    }

    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        fileCb?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data))
        fileCb = null
    }

    // ---------------- WebView host ----------------
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "Android")
        web.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
                AlertDialog.Builder(this@MainActivity).setMessage(message)
                    .setPositiveButton("OK") { _, _ -> result.confirm() }
                    .setOnCancelListener { result.cancel() }.show()
                return true
            }
            override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean {
                AlertDialog.Builder(this@MainActivity).setMessage(message)
                    .setPositiveButton("OK") { _, _ -> result.confirm() }
                    .setNegativeButton("Cancel") { _, _ -> result.cancel() }
                    .setOnCancelListener { result.cancel() }.show()
                return true
            }
            override fun onShowFileChooser(
                w: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams
            ): Boolean {
                fileCb?.onReceiveValue(null)
                fileCb = cb
                return try { picker.launch(p.createIntent()); true } catch (e: Exception) { fileCb = null; false }
            }
        }
        // Serve the bundled page from a real https origin so storage works reliably
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (request.url.host == "scanprint.local") {
                    val path = (request.url.path ?: "").trimStart('/').ifEmpty { "index.html" }
                    return try { WebResourceResponse("text/html", "utf-8", assets.open(path)) } catch (e: Exception) { null }
                }
                return null
            }
            override fun onPageFinished(view: WebView, url: String) {
                val l = pendingShare
                if (l != null) { pendingShare = null; sendImages("scan", l, true) }
            }
            @android.annotation.TargetApi(26)
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                toast("The page ran out of memory and restarted")
                runOnUiThread { recreate() }
                return true
            }
        }
        pendingShare = shareUris(intent)
        web.loadUrl("https://scanprint.local/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("window.goBack&&goBack()") { if (it != "true") finish() }
            }
        })
        if (prefs.getString("mode", null) == null) setup()
        if (prefs.getBoolean("portal", false)) startPortal()
    }

    override fun onDestroy() { stopPortal(); super.onDestroy() }

    override fun onResume() { super.onResume(); pushInfo(); checkPrinter() }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val l = shareUris(intent)
        if (l != null) { toast("Loading " + l.size + " shared file(s)…"); sendImages("scan", l, true) }
    }

    // Files shared to this app from CamScanner, Gallery, Files, ...
    @Suppress("DEPRECATION")
    private fun shareUris(i: Intent?): List<Uri>? {
        if (i == null) return null
        val out = ArrayList<Uri>()
        if (i.action == Intent.ACTION_SEND) {
            val u = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            if (u != null) out.add(u)
        } else if (i.action == Intent.ACTION_SEND_MULTIPLE) {
            val l = if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
            if (l != null) out.addAll(l)
        }
        return if (out.isEmpty()) null else out
    }

    private fun infoText(): String {
        val ip = prefs.getString("ip", "") ?: ""
        return when (prefs.getString("mode", null)) {
            "ipp" -> "$ip  ✓ connected (IPP)"
            "raw" -> "$ip  ✓ connected (port 9100)"
            "system" -> "Android system print"
            else -> "No printer connected yet"
        }
    }

    // Tells the page whether the saved printer can be reached right now (green / red button)
    private fun pushStatus(ok: Boolean, text: String) {
        if (!::web.isInitialized) return
        web.evaluateJavascript("window.setPrinterStatus&&setPrinterStatus(" + ok + "," + JSONObject.quote(text) + ")", null)
    }

    private fun checkPrinter() {
        val mode = prefs.getString("mode", null)
        val ip = prefs.getString("ip", "") ?: ""
        if (mode == null) { pushStatus(false, ""); return }
        if (mode == "system") { pushStatus(true, "Android system print"); return }
        val port = if (mode == "raw") 9100 else {
            try { URL(prefs.getString("url", "") ?: "").port.let { if (it > 0) it else 631 } } catch (e: Exception) { 631 }
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = try { Socket().use { it.connect(InetSocketAddress(ip, port), 1800) }; true } catch (e: Exception) { false }
            withContext(Dispatchers.Main) { pushStatus(ok, if (ok) ip else "$ip is not reachable") }
        }
    }

    private fun pushInfo() {
        if (!::web.isInitialized) return
        web.evaluateJavascript("window.setPrinterInfo&&setPrinterInfo(" + JSONObject.quote(infoText()) + ")", null)
    }

    // JS -> Android
    inner class Bridge {
        @JavascriptInterface fun printerInfo(): String = infoText()
        @JavascriptInterface fun jobs(): String {
            val a = JSONArray()
            synchronized(jobList) {
                for (j in jobList) a.put(
                    JSONObject().put("id", j.id).put("who", j.who).put("kind", j.kind).put("mode", j.mode)
                        .put("copies", j.copies).put("count", j.files.size).put("state", j.state)
                        .put("time", j.time).put("thumb", j.thumb).put("action", j.action).put("opt", j.opt)
                )
            }
            return a.toString()
        }
        @JavascriptInterface fun jobApprove(id: String) {
            val j = synchronized(jobList) { jobList.firstOrNull { it.id == id } } ?: return
            if (j.state != "waiting") return
            j.state = "printing"
            runOnUiThread { sendImages(j.kind, j.files.map { Uri.fromFile(it) }, j.mode == "pdf") }
        }
        @JavascriptInterface fun shopSet(name: String, wa: String) {
            prefs.edit().putString("shop", name.trim().take(40)).putString("wa", wa.filter { it.isDigit() }.take(20)).apply()
        }
        @JavascriptInterface fun openUrl(url: String) {
            if (!url.startsWith("http://") && !url.startsWith("https://")) return
            runOnUiThread {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { toast("No browser found") }
            }
        }
        @JavascriptInterface fun jobReject(id: String) { setJob(id, "rejected") }
        @JavascriptInterface fun jobDone(id: String) { setJob(id, "done") }
        @JavascriptInterface fun jobFail(id: String) { setJob(id, "failed") }
        @JavascriptInterface fun portalInfo(): String {
            val ip = if (portal != null) localIp() else null
            return JSONObject().put("on", portal != null).put("url", if (ip != null) "http://$ip:$portalPort" else "").toString()
        }
        @JavascriptInterface fun portalSet(on: Boolean) {
            runOnUiThread {
                prefs.edit().putBoolean("portal", on).apply()
                if (on) startPortal() else stopPortal()
            }
        }
        @JavascriptInterface fun checkPrinter() { runOnUiThread { this@MainActivity.checkPrinter() } }
        @JavascriptInterface fun msg(s: String) { toast(s) }
        @JavascriptInterface fun scanDocs(kind: String) {
            runOnUiThread {
                scanKind = kind
                val opts = GmsDocumentScannerOptions.Builder()
                    .setGalleryImportAllowed(true)
                    .setPageLimit(if (kind == "id") 2 else 30)
                    .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                    .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                    .build()
                GmsDocumentScanning.getClient(opts).getStartScanIntent(this@MainActivity)
                    .addOnSuccessListener { scanLauncher.launch(IntentSenderRequest.Builder(it).build()) }
                    .addOnFailureListener {
                        toast("Google scanner unavailable: " + it.message)
                        web.evaluateJavascript("window.onScanFailed&&onScanFailed(" + JSONObject.quote(kind) + ")", null)
                    }
            }
        }
        @JavascriptInterface fun importFiles() {
            runOnUiThread {
                importPicker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "image/*"))
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    addCategory(Intent.CATEGORY_OPENABLE)
                })
            }
        }
        @JavascriptInterface fun pickImages(kind: String) {
            runOnUiThread {
                pickKind = kind
                imgPicker.launch(Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "image/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    addCategory(Intent.CATEGORY_OPENABLE)
                })
            }
        }
        @JavascriptInterface fun getSettings(): String = prefs.getString("settings", "") ?: ""
        @JavascriptInterface fun setSettings(j: String) { prefs.edit().putString("settings", j).apply() }
        @JavascriptInterface fun recSave(id: String, json: String) { File(recDir, id.filter { it.isDigit() } + ".json").writeText(json) }
        @JavascriptInterface fun recDelete(id: String) { File(recDir, id.filter { it.isDigit() } + ".json").delete() }
        @JavascriptInterface fun recList(): String {
            val sb = StringBuilder("[")
            var first = true
            recDir.listFiles()?.filter { it.name.endsWith(".json") }?.forEach {
                if (!first) sb.append(','); first = false; sb.append(it.readText())
            }
            return sb.append("]").toString()
        }
        @JavascriptInterface fun printerSetup() { runOnUiThread { setup() } }
        @JavascriptInterface fun printPdf(b64: String, quality: String, color: String, duplex: String) {
            val f = File(cacheDir, "job.pdf")
            f.writeBytes(Base64.decode(b64, Base64.DEFAULT))
            printFile(f, quality, if (duplex == "long") 1 else if (duplex == "short") 2 else 0)
        }
        @JavascriptInterface fun printTest() {
            val doc = android.graphics.pdf.PdfDocument()
            val pg = doc.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(595, 842, 1).create())
            val paint = android.graphics.Paint()
            paint.color = android.graphics.Color.BLACK
            paint.textSize = 28f
            pg.canvas.drawText("Scan Studio - test page", 60f, 120f, paint)
            paint.textSize = 16f
            pg.canvas.drawText("If you can read this, printing works.", 60f, 160f, paint)
            paint.style = android.graphics.Paint.Style.STROKE
            paint.strokeWidth = 2f
            pg.canvas.drawRect(40f, 40f, 555f, 802f, paint)
            doc.finishPage(pg)
            val f = File(cacheDir, "test.pdf")
            f.outputStream().use { doc.writeTo(it) }
            doc.close()
            printFile(f, "high", 0)
        }
        @JavascriptInterface fun sharePdf(b64: String, name: String) {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            runOnUiThread { sharePdfBytes(bytes, name) }
        }
    }

    // Decodes the chosen photos / PDF pages here (fixes rotation, limits size) and hands them to the page
    private fun sendImages(kind: String, uris: List<Uri>, ready: Boolean) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val jobs = ArrayList<Pair<() -> String, String>>()
                for (u in uris) {
                    val t = contentResolver.getType(u) ?: ""
                    if (t.contains("pdf") || (u.path ?: "").lowercase().endsWith(".pdf")) {
                        val n = pdfPageCount(u)
                        for (p in 0 until n) jobs.add(Pair({ renderPdfPage(u, p) }, "pdf"))
                    } else {
                        jobs.add(Pair({ loadScaled(u, 2400) }, "image"))
                    }
                }
                for ((i, jp) in jobs.withIndex()) {
                    val url = jp.first()
                    withContext(Dispatchers.Main) {
                        web.evaluateJavascript("window.onNativeImage(" + JSONObject.quote(kind) + "," + i + "," + jobs.size + "," + JSONObject.quote(url) + "," + ready + "," + JSONObject.quote(jp.second) + ")", null)
                    }
                }
            } catch (e: Throwable) { toast("File error: " + (e.message ?: e.toString())) }
        }
    }

    private fun pdfPageCount(u: Uri): Int {
        val pfd = contentResolver.openFileDescriptor(u, "r")!!
        val r = PdfRenderer(pfd)
        try { return r.pageCount } finally { r.close(); pfd.close() }
    }

    private fun renderPdfPage(u: Uri, idx: Int): String {
        val pfd = contentResolver.openFileDescriptor(u, "r")!!
        val r = PdfRenderer(pfd)
        try {
            val p = r.openPage(idx)
            val sc = 1654f / p.width
            val bmp = Bitmap.createBitmap(1654, maxOf(1, (p.height * sc).toInt()), Bitmap.Config.ARGB_8888)
            bmp.eraseColor(-1)
            p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            p.close()
            val bo = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 90, bo)
            bmp.recycle()
            return "data:image/jpeg;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP)
        } finally { r.close(); pfd.close() }
    }

    private fun loadScaled(u: Uri, maxDim: Int): String {
        val o = android.graphics.BitmapFactory.Options()
        o.inJustDecodeBounds = true
        contentResolver.openInputStream(u)!!.use { android.graphics.BitmapFactory.decodeStream(it, null, o) }
        var s = 1
        while (maxOf(o.outWidth, o.outHeight) / s > maxDim * 2) s *= 2
        val o2 = android.graphics.BitmapFactory.Options()
        o2.inSampleSize = s
        var bmp = contentResolver.openInputStream(u)!!.use { android.graphics.BitmapFactory.decodeStream(it, null, o2) }!!
        val rot = try {
            contentResolver.openInputStream(u)!!.use {
                android.media.ExifInterface(it).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)
            }
        } catch (e: Exception) { 1 }
        val deg = if (rot == 6) 90f else if (rot == 3) 180f else if (rot == 8) 270f else 0f
        val k = minOf(1f, maxDim.toFloat() / maxOf(bmp.width, bmp.height))
        if (deg != 0f || k < 1f) {
            val m = Matrix()
            m.postRotate(deg)
            m.postScale(k, k)
            val nb = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            if (nb !== bmp) { bmp.recycle(); bmp = nb }
        }
        val bo = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, bo)
        bmp.recycle()
        return "data:image/jpeg;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP)
    }

    private fun setJob(id: String, state: String) {
        val j = synchronized(jobList) { jobList.firstOrNull { it.id == id } } ?: return
        j.state = state
        try { j.files.firstOrNull()?.parentFile?.deleteRecursively() } catch (e: Exception) { }   // customer files are removed once the job is finished
        synchronized(jobList) { while (jobList.size > 60) jobList.removeAt(jobList.size - 1) }
    }

    private fun localIp(): String? {
        try {
            for (ni in java.util.Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in java.util.Collections.list(ni.inetAddresses)) {
                    if (a is Inet4Address && a.isSiteLocalAddress) return a.hostAddress
                }
            }
        } catch (e: Exception) { }
        return null
    }

    private fun startPortal() {
        if (portal != null) return
        try {
            val p = Portal(portalPort)
            p.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            portal = p
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            File(filesDir, "customer").listFiles()?.forEach {
                if (System.currentTimeMillis() - it.lastModified() > 86400000L) it.deleteRecursively()
            }
        } catch (e: Throwable) {
            portal = null
            prefs.edit().putBoolean("portal", false).apply()
            toast("Customer mode could not start: " + (e.message ?: e.toString()))
        }
    }

    private fun stopPortal() {
        try { portal?.stop() } catch (e: Exception) { }
        portal = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun nextJobId(): String = synchronized(this) {
        val n = prefs.getInt("jobSeq", 0) + 1
        prefs.edit().putInt("jobSeq", n).apply()
        n.toString()
    }

    // Only known settings, with safe values, are accepted from customers
    private fun cleanOpt(s: String?): String {
        try {
            val o = JSONObject(s ?: "{}")
            val out = JSONObject()
            val im = o.optString("imgmode")
            if (im == "text" || im == "mixed" || im == "photo") out.put("imgmode", im)
            out.put("dens", o.optInt("dens", 0).coerceIn(-3, 3))
            out.put("range", o.optString("range").replace(Regex("[^0-9,\\- ]"), "").take(40))
            val du = o.optString("dup")
            if (du == "off" || du == "long" || du == "short") out.put("dup", du)
            val ori = o.optString("orient")
            if (ori == "portrait" || ori == "landscape") out.put("orient", ori)
            return out.toString()
        } catch (e: Exception) { return "{}" }
    }

    private fun makeThumb(f: File): String {
        try {
            val o = BitmapFactory.Options()
            o.inJustDecodeBounds = true
            BitmapFactory.decodeFile(f.path, o)
            var s = 1
            while (maxOf(o.outWidth, o.outHeight) / s > 240) s *= 2
            val o2 = BitmapFactory.Options()
            o2.inSampleSize = s
            val b = BitmapFactory.decodeFile(f.path, o2) ?: return ""
            val bo = ByteArrayOutputStream()
            b.compress(Bitmap.CompressFormat.JPEG, 70, bo)
            b.recycle()
            return "data:image/jpeg;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP)
        } catch (e: Throwable) { return "" }
    }

    // Small web server for customers on the shop Wi-Fi
    inner class Portal(port: Int) : NanoHTTPD(port) {
        private fun reply(status: NanoHTTPD.Response.Status, type: String, body: String): NanoHTTPD.Response =
            NanoHTTPD.newFixedLengthResponse(status, type, body)

        override fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
            return try {
                val uri = session.uri
                if (session.method == NanoHTTPD.Method.GET && (uri == "/" || uri == "/index.html")) {
                    val shop = android.text.TextUtils.htmlEncode(prefs.getString("shop", "Mohsin Photostat") ?: "Mohsin Photostat")
                    val wa = (prefs.getString("wa", "") ?: "").filter { it.isDigit() }
                    val html = assets.open("customer.html").bufferedReader().use { it.readText() }
                        .replace("{{SHOP}}", shop).replace("{{WA}}", wa)
                    reply(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", html)
                } else if (session.method == NanoHTTPD.Method.GET && uri == "/status") {
                    val id = session.parms["id"] ?: ""
                    val j = synchronized(jobList) { jobList.firstOrNull { it.id == id } }
                    reply(NanoHTTPD.Response.Status.OK, "application/json", JSONObject().put("state", j?.state ?: "unknown").toString())
                } else if (session.method == NanoHTTPD.Method.POST && uri == "/upload") {
                    upload(session)
                } else {
                    reply(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "Not found")
                }
            } catch (e: Throwable) {
                reply(NanoHTTPD.Response.Status.INTERNAL_ERROR, "text/plain", "The shop could not receive this. Please try again.")
            }
        }

        private fun upload(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
            val len = session.headers["content-length"]?.toLongOrNull() ?: 0L
            if (len > 80L * 1024 * 1024) return reply(NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain", "The files are too large (80 MB maximum).")
            val ip = session.headers["remote-addr"] ?: ""
            val waiting = synchronized(jobList) { jobList.count { it.state == "waiting" && it.ip == ip } }
            if (waiting >= 4) return reply(NanoHTTPD.Response.Status.FORBIDDEN, "text/plain", "You already have jobs waiting. Please wait for the shop.")
            val tmp = HashMap<String, String>()
            session.parseBody(tmp)
            val pr = session.parms
            val kind = if (pr["kind"] == "id") "id" else "scan"
            val mode = if (pr["mode"] == "pdf") "pdf" else "photo"
            val action = if (pr["action"] == "send") "send" else "print"
            val opt = cleanOpt(pr["opt"])
            val copies = (pr["copies"]?.toIntOrNull() ?: 1).coerceIn(1, 20)
            val who = (pr["who"] ?: "").replace(Regex("[^\\p{L}\\p{N} .+_-]"), "").take(40)
            val keys = tmp.keys.filter { Regex("f\\d+").matches(it) }.sortedBy { it.substring(1).toInt() }
            if (keys.isEmpty() || keys.size > 20) return reply(NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain", "Please choose between 1 and 20 files.")
            if (kind == "id" && keys.size != 2) return reply(NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain", "An ID card needs a front and a back photo.")
            if (mode == "pdf" && keys.any { !(pr[it] ?: "").lowercase().endsWith(".pdf") }) {
                return reply(NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain", "Only PDF files are accepted here.")
            }
            val id = nextJobId()
            val dir = File(filesDir, "customer/" + id)
            dir.mkdirs()
            val files = ArrayList<File>()
            for ((n, k) in keys.withIndex()) {
                val f = File(dir, "f" + n + (if (mode == "pdf") ".pdf" else ".jpg"))
                File(tmp[k]!!).copyTo(f, true)
                files.add(f)
            }
            val thumb = if (mode == "photo") makeThumb(files[0]) else ""
            jobList.add(0, Job(id, who, kind, mode, copies, files, System.currentTimeMillis(), thumb, ip, action, opt))
            runOnUiThread {
                toast("New customer job #" + id)
                web.evaluateJavascript("window.onJobsChanged&&onJobsChanged()", null)
            }
            return reply(NanoHTTPD.Response.Status.OK, "application/json", JSONObject().put("id", id).toString())
        }
    }

    private fun sharePdfBytes(bytes: ByteArray, name: String) {
        if (Build.VERSION.SDK_INT < 29) { toast("Sharing needs Android 10 or newer"); return }
        try {
            val v = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)!!
            contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
            toast("Saved in Downloads: $name")
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, "Share PDF"))
        } catch (e: Exception) { toast("Share failed: ${e.message}") }
    }

    // ---------------- Printer setup (once) ----------------
    private fun setup() {
        AlertDialog.Builder(this).setTitle("Printer: " + (prefs.getString("ip", "")?.ifEmpty { "not connected" } ?: "not connected"))
            .setItems(arrayOf("🔍 Search printers on Wi-Fi", "✏️ Enter IP manually", "🖨️ Use Android system print")) { _, i ->
                when (i) {
                    0 -> search()
                    1 -> manual()
                    else -> { prefs.edit().putString("mode", "system").apply(); pushInfo(); checkPrinter() }
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun manual() {
        val et = EditText(this).apply {
            hint = "192.168.1.12"; inputType = InputType.TYPE_CLASS_PHONE
            setText(prefs.getString("ip", ""))
        }
        AlertDialog.Builder(this).setTitle("Printer IP").setView(et)
            .setPositiveButton("Connect") { _, _ -> connect(et.text.toString().trim()) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun search() {
        toast("Searching… (7 seconds)")
        discover { list ->
            if (list.isEmpty()) { toast("No printer found. Enter IP manually."); manual() }
            else AlertDialog.Builder(this).setTitle("Choose your printer")
                .setItems(list.map { "${it.first}\n${it.second}" }.toTypedArray()) { _, i -> connect(list[i].second) }
                .setNegativeButton("Cancel", null).show()
        }
    }

    private fun discover(onDone: (List<Pair<String, String>>) -> Unit) {
        val nsd = getSystemService(Context.NSD_SERVICE) as NsdManager
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("ipp").apply { setReferenceCounted(true); acquire() }
        val found = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        val pending = ArrayDeque<NsdServiceInfo>()
        var busy = false

        fun next() {
            synchronized(pending) {
                if (busy) return
                val s = pending.removeFirstOrNull() ?: return
                busy = true
                nsd.resolveService(s, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(si: NsdServiceInfo, e: Int) {
                        synchronized(pending) { busy = false }; next()
                    }
                    override fun onServiceResolved(si: NsdServiceInfo) {
                        val h = si.host?.hostAddress
                        if (h != null && !h.contains(":")) found.add(Pair(si.serviceName, h))
                        synchronized(pending) { busy = false }; next()
                    }
                })
            }
        }

        val dl = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onServiceFound(s: NsdServiceInfo) { synchronized(pending) { pending.add(s) }; next() }
            override fun onServiceLost(s: NsdServiceInfo) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) {}
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
        }
        nsd.discoverServices("_ipp._tcp", NsdManager.PROTOCOL_DNS_SD, dl)
        Handler(Looper.getMainLooper()).postDelayed({
            try { nsd.stopServiceDiscovery(dl) } catch (e: Exception) {}
            try { lock.release() } catch (e: Exception) {}
            onDone(found.toList().distinctBy { it.second })
        }, 7000)
    }

    private fun connect(ip: String) {
        if (ip.isBlank()) return
        toast("Connecting to $ip …")
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { probe(ip) }
            if (ok != null) {
                prefs.edit().putString("mode", "ipp").putString("ip", ip)
                    .putString("url", ok.first).putString("puri", ok.second).apply()
                toast("Printer connected ✓")
                pushInfo(); checkPrinter()
            } else {
                val raw = withContext(Dispatchers.IO) {
                    try { Socket().use { it.connect(InetSocketAddress(ip, 9100), 2500) }; true } catch (e: Exception) { false }
                }
                val b = AlertDialog.Builder(this@MainActivity).setTitle("IPP not available")
                    .setMessage("Could not talk IPP to $ip.\n\n• Same Wi-Fi?\n• IP correct?\n\nPort 9100: " + (if (raw) "reachable" else "NOT reachable") + "\nDetails: " + probeErr)
                    .setNegativeButton("Use Android system print") { _, _ ->
                        prefs.edit().putString("mode", "system").apply(); pushInfo(); checkPrinter()
                    }
                    .setNeutralButton("Retry") { _, _ -> connect(ip) }
                if (raw) b.setPositiveButton("Use port 9100") { _, _ ->
                    prefs.edit().putString("mode", "raw").putString("ip", ip).apply(); pushInfo(); checkPrinter()
                }
                b.show()
            }
        }
    }

    private fun probe(ip: String): Pair<String, String>? {
        val tries = listOf("631" to "/ipp/print", "631" to "/ipp", "631" to "/ipp/lp",
            "631" to "/", "80" to "/ipp/print", "80" to "/ipp")
        probeErr = ""
        for ((port, path) in tries) {
            val url = "http://$ip:$port$path"
            val puri = "ipp://$ip:$port$path"
            try {
                val code = ipp(url, puri, 0x000B, null, 2500)
                if (code in 0..0xFF) return Pair(url, puri)
            } catch (e: Exception) { if (probeErr.isEmpty()) probeErr = e.message ?: e.toString() }
        }
        return null
    }

    // ---------------- Print ----------------
    private fun printFile(f: File, quality: String, duplex: Int) {
        val mode = prefs.getString("mode", "")
        toast("Print job received (" + (f.length() / 1024) + " KB)")
        if (mode == "system") { runOnUiThread { printViaSystem(Uri.fromFile(f)) }; return }
        if (mode == null || mode == "") { runOnUiThread { setup() }; return }
        lifecycleScope.launch(Dispatchers.IO) {
            val err: String? = try {
                if (mode == "raw") {
                    Socket().use { s ->
                        s.connect(InetSocketAddress(prefs.getString("ip", ""), 9100), 5000)
                        s.getOutputStream().use { os -> pdfToPcl(f, os, if (quality == "std") 150 else 300, duplex) }
                    }
                    null
                } else {
                    val code = ipp(prefs.getString("url", "")!!, prefs.getString("puri", "")!!, 0x0002, f.readBytes(), 60000, if (duplex == 1) "two-sided-long-edge" else if (duplex == 2) "two-sided-short-edge" else "one-sided")
                    if (code in 0..0xFF) null else "IPP status 0x" + code.toString(16)
                }
            } catch (e: Throwable) { e.message ?: e.toString() }
            withContext(Dispatchers.Main) {
                if (err == null) toast("Sent to printer ✓")
                else AlertDialog.Builder(this@MainActivity).setTitle("Print failed")
                    .setMessage(err)
                    .setPositiveButton("Print via system dialog") { _, _ -> printViaSystem(Uri.fromFile(f)) }
                    .setNegativeButton("Printer setup") { _, _ -> setup() }
                    .show()
            }
        }
    }

    // Renders each PDF page at true size and sends it as PCL raster (halftoned, 1-bit)
    private fun pdfToPcl(f: File, out: OutputStream, dpi: Int, duplex: Int) {
        val iso = Charsets.ISO_8859_1
        val pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        val r = PdfRenderer(pfd)
        val E = "\u001b"
        val m = dpi / 6                       // ~4.2 mm unprintable margin
        val esu = E + "%-12345X"
        if (duplex != 0) {   // PJL tells most printers to print this job double-sided
            out.write((esu + "@PJL\r\n@PJL SET DUPLEX=ON\r\n@PJL SET BINDING=" + (if (duplex == 1) "LONGEDGE" else "SHORTEDGE") + "\r\n@PJL ENTER LANGUAGE=PCL\r\n").toByteArray(iso))
        }
        out.write((E + "E" + E + "&u300D").toByteArray(iso))
        var lastCode = ""
        for (n in 0 until r.pageCount) {
            val p = r.openPage(n)
            val land = p.width > p.height   // landscape pages are rotated onto portrait paper
            val wPx = ((if (land) p.height else p.width) / 72f * dpi).toInt()
            val hPx = ((if (land) p.width else p.height) / 72f * dpi).toInt()
            toast("Preparing page " + (n + 1) + " of " + r.pageCount)
            val longSide = maxOf(p.width, p.height)
            val code = if (longSide > 950) "3" else if (longSide > 815) "26" else "2"   // legal / A4 / letter
            val w = wPx - 2 * m
            val h = hPx - 2 * m
            val bpr = (w + 7) / 8
            val pg = ByteArrayOutputStream(bpr * h + 256)   // whole page is prepared first, then sent in one go
            val sizeCmd = if (code != lastCode) E + "&l" + code + "A" else ""
            lastCode = code
            val dupCmd = if (n == 0) E + "&l" + duplex + "S" else ""
            pg.write((sizeCmd + dupCmd + E + "*p0x0Y" + E + "*t" + dpi + "R" + E + "*r" + w + "S" + E + "*r1A").toByteArray(iso))
            val px = IntArray(w)
            val row = ByteArray(bpr)
            var e0 = IntArray(w + 2)
            var e1 = IntArray(w + 2)
            val hdr = (E + "*b" + bpr + "W").toByteArray(iso)
            val bandH = 256
            val band = Bitmap.createBitmap(wPx, bandH, Bitmap.Config.ARGB_8888)
            val sc = dpi / 72f
            var done = 0
            while (done < h) {
                val rows = minOf(bandH, h - done)
                band.eraseColor(-1)
                val mx = Matrix()
                if (land) {
                    // landscape page -> turned 90 degrees counter-clockwise onto the portrait sheet
                    mx.setValues(floatArrayOf(0f, sc, 0f, -sc, 0f, p.width * sc - (m + done), 0f, 0f, 1f))
                } else {
                    mx.postScale(sc, sc)
                    mx.postTranslate(0f, -(m + done).toFloat())
                }
                p.render(band, null, mx, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                for (y in 0 until rows) {
                    band.getPixels(px, 0, w, m, y, w, 1)
                    java.util.Arrays.fill(row, 0.toByte())
                    for (x in 0 until w) {
                        val c = px[x]
                        val g = (((c shr 16) and 0xFF) * 30 + ((c shr 8) and 0xFF) * 59 + (c and 0xFF) * 11) / 100
                        val v = g * 16 + e0[x + 1]
                        val nv = if (v < 2048) 0 else 4080
                        if (nv == 0) row[x shr 3] = (row[x shr 3].toInt() or (0x80 shr (x and 7))).toByte()
                        val e = v - nv
                        e0[x + 2] += e * 7 / 16
                        e1[x] += e * 3 / 16
                        e1[x + 1] += e * 5 / 16
                        e1[x + 2] += e / 16
                    }
                    val t = e0; e0 = e1; e1 = t
                    java.util.Arrays.fill(e1, 0)
                    pg.write(hdr); pg.write(row)
                }
                done += rows
            }
            band.recycle()
            p.close()
            pg.write((E + "*rC" + "\u000c").toByteArray(iso))
            out.write(pg.toByteArray())
            out.flush()
        }
        r.close(); pfd.close()
        out.write((E + "E").toByteArray(iso))
        if (duplex != 0) out.write((esu + "@PJL EOJ\r\n" + esu).toByteArray(iso))
        out.flush()
    }

    private fun printViaSystem(uri: Uri) {
        val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
        pm.print("Scan", object : PrintDocumentAdapter() {
            override fun onLayout(
                oldA: PrintAttributes?, newA: PrintAttributes?, c: CancellationSignal?,
                cb: PrintDocumentAdapter.LayoutResultCallback, extras: Bundle?
            ) {
                if (c?.isCanceled == true) { cb.onLayoutCancelled(); return }
                cb.onLayoutFinished(
                    PrintDocumentInfo.Builder("scan.pdf")
                        .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                        .setPageCount(PrintDocumentInfo.PAGE_COUNT_UNKNOWN).build(), true
                )
            }
            override fun onWrite(
                pages: Array<out PageRange>?, dest: ParcelFileDescriptor, c: CancellationSignal?,
                cb: PrintDocumentAdapter.WriteResultCallback
            ) {
                try {
                    contentResolver.openInputStream(uri)!!.use { i ->
                        FileOutputStream(dest.fileDescriptor).use { o -> i.copyTo(o) }
                    }
                    cb.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                } catch (e: Exception) { cb.onWriteFailed(e.message) }
            }
        }, null)
    }

    // ---------------- IPP (0x0002 Print-Job, 0x000B Get-Printer-Attributes) ----------------
    private fun ipp(url: String, puri: String, op: Int, doc: ByteArray?, timeout: Int, sides: String = "one-sided"): Int {
        val b = ByteArrayOutputStream(); val o = DataOutputStream(b)
        fun attr(tag: Int, name: String, value: String) {
            o.writeByte(tag); o.writeShort(name.length); o.writeBytes(name)
            val v = value.toByteArray(); o.writeShort(v.size); o.write(v)
        }
        o.writeShort(0x0200); o.writeShort(op); o.writeInt(1); o.writeByte(0x01)
        attr(0x47, "attributes-charset", "utf-8")
        attr(0x48, "attributes-natural-language", "en")
        attr(0x45, "printer-uri", puri)
        if (op == 0x0002) {
            attr(0x42, "requesting-user-name", "scanprint")
            attr(0x49, "document-format", "application/pdf")
            o.writeByte(0x02)
            attr(0x44, "sides", sides)
        } else {
            attr(0x44, "requested-attributes", "printer-name")
        }
        o.writeByte(0x03)
        if (doc != null) o.write(doc)
        val body = b.toByteArray()

        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true
        c.connectTimeout = timeout; c.readTimeout = timeout
        c.setRequestProperty("Content-Type", "application/ipp")
        c.setFixedLengthStreamingMode(body.size)
        c.outputStream.use { it.write(body) }
        if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode} from $url")
        val resp = c.inputStream.use { it.readBytes() }
        return ((resp[2].toInt() and 0xFF) shl 8) or (resp[3].toInt() and 0xFF)
    }

    private fun toast(s: String) = runOnUiThread { Toast.makeText(this, s, Toast.LENGTH_LONG).show() }
}
