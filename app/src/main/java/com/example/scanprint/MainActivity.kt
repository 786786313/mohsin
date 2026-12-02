package com.example.scanprint

import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.text.InputType
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_PDF
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_FULL
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

class MainActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("p", Context.MODE_PRIVATE) }
    private lateinit var info: TextView

    private val scanLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { res ->
        val uri = GmsDocumentScanningResult.fromActivityResultIntent(res.data)?.pdf?.uri
        if (uri != null) printPdf(uri)
    }

    // ---------------- UI ----------------
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val l = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
        }
        l.addView(TextView(this).apply { text = "Scan Print"; textSize = 28f })
        info = TextView(this).apply { textSize = 16f; setPadding(0, 24, 0, 48) }
        l.addView(info)
        l.addView(Button(this).apply {
            text = "📷  Scan & Print"; textSize = 22f; minimumHeight = 320
            setOnClickListener { if (prefs.getString("mode", null) == null) setup() else startScan() }
        })
        l.addView(Button(this).apply {
            text = "🖨️  Printer setup"; textSize = 18f
            setOnClickListener { setup() }
        })
        l.addView(Button(this).apply {
            text = "⚙️  Print settings"; textSize = 18f
            setOnClickListener { settingsDialog() }
        })
        setContentView(l)
        if (prefs.getString("mode", null) == null) setup()
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() {
        val ip = prefs.getString("ip", "") ?: ""
        info.text = when (prefs.getString("mode", null)) {
            "ipp" -> "Printer: $ip  ✓ connected (IPP)"
            "raw" -> "Printer: $ip  ✓ connected (port 9100)"
            "system" -> "Printer: Android system print"
            else -> "No printer connected yet. Tap Printer setup."
        }
        info.text = info.text.toString() + "\n" +
            listOf("A4", "Legal")[prefs.getInt("paper", 0)] + " · " +
            listOf("Single-sided", "Double (long edge)", "Double (short edge)")[prefs.getInt("sides", 0)] + " · " +
            listOf("Light", "Normal", "Dark")[prefs.getInt("dark", 1)]
    }

    // ---------------- Print settings ----------------
    private fun settingsDialog() {
        fun spin(opts: List<String>, sel: Int) = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, opts)
            setSelection(sel)
        }
        val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 24, 48, 0) }
        val s1 = spin(listOf("A4", "Legal"), prefs.getInt("paper", 0))
        val s2 = spin(listOf("Single-sided", "Double-sided (long edge)", "Double-sided (short edge)"), prefs.getInt("sides", 0))
        val s3 = spin(listOf("Light", "Normal", "Dark"), prefs.getInt("dark", 1))
        l.addView(TextView(this).apply { text = "Paper size" }); l.addView(s1)
        l.addView(TextView(this).apply { text = "Sides"; setPadding(0, 24, 0, 0) }); l.addView(s2)
        l.addView(TextView(this).apply { text = "Darkness"; setPadding(0, 24, 0, 0) }); l.addView(s3)
        AlertDialog.Builder(this).setTitle("Print settings").setView(l)
            .setPositiveButton("Save") { _, _ ->
                prefs.edit().putInt("paper", s1.selectedItemPosition)
                    .putInt("sides", s2.selectedItemPosition)
                    .putInt("dark", s3.selectedItemPosition).apply()
                refresh()
            }.setNegativeButton("Cancel", null).show()
    }

    // ---------------- Printer setup (once) ----------------
    private fun setup() {
        AlertDialog.Builder(this).setTitle("Connect printer")
            .setItems(arrayOf("🔍 Search printers on Wi-Fi", "✏️ Enter IP manually", "🖨️ Use Android system print")) { _, i ->
                when (i) {
                    0 -> search()
                    1 -> manual()
                    else -> { prefs.edit().putString("mode", "system").apply(); refresh() }
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun manual() {
        val et = EditText(this).apply {
            hint = "192.168.1.50"; inputType = InputType.TYPE_CLASS_PHONE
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
                refresh()
            } else {
                val raw = withContext(Dispatchers.IO) {
                    try { Socket().use { it.connect(InetSocketAddress(ip, 9100), 2500) }; true } catch (e: Exception) { false }
                }
                val b = AlertDialog.Builder(this@MainActivity).setTitle("Printer not connected")
                    .setMessage("Could not talk IPP to $ip.\n\n• Phone and printer on same Wi-Fi?\n• IPP enabled? (Command Center RX > Network > Protocol)\n• IP correct? (print the printer network status page)")
                    .setNegativeButton("Use Android system print") { _, _ ->
                        prefs.edit().putString("mode", "system").apply(); refresh()
                    }
                    .setNeutralButton("Retry") { _, _ -> connect(ip) }
                if (raw) b.setPositiveButton("Use port 9100") { _, _ ->
                    prefs.edit().putString("mode", "raw").putString("ip", ip).apply(); refresh()
                }
                b.show()
            }
        }
    }

    private fun probe(ip: String): Pair<String, String>? {
        val tries = listOf("631" to "/ipp/print", "631" to "/ipp", "631" to "/ipp/lp",
            "631" to "/", "80" to "/ipp/print", "80" to "/ipp")
        for ((port, path) in tries) {
            val url = "http://$ip:$port$path"
            val puri = "ipp://$ip:$port$path"
            try {
                val code = ipp(url, puri, 0x000B, null, 2500)
                if (code in 0..0xFF) return Pair(url, puri)
            } catch (e: Exception) { }
        }
        return null
    }

    // ---------------- Scan ----------------
    private fun startScan() {
        val opts = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(30)
            .setResultFormats(RESULT_FORMAT_PDF)
            .setScannerMode(SCANNER_MODE_FULL)
            .build()
        GmsDocumentScanning.getClient(opts).getStartScanIntent(this)
            .addOnSuccessListener { scanLauncher.launch(IntentSenderRequest.Builder(it).build()) }
            .addOnFailureListener { toast("Scanner error: ${it.message}") }
    }

    // ---------------- Print ----------------
    private fun printPdf(uri: Uri) {
        val mode = prefs.getString("mode", "")
        if (mode == "system") { printViaSystem(uri); return }
        lifecycleScope.launch {
            val err: String? = withContext(Dispatchers.IO) {
                try {
                    val pdf = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                    if (mode == "raw") {
                        Socket().use { s ->
                            s.connect(InetSocketAddress(prefs.getString("ip", ""), 9100), 5000)
                            s.getOutputStream().use { out -> pdfToPcl(uri, out) }
                        }
                        null
                    } else {
                        val code = ipp(prefs.getString("url", "")!!, prefs.getString("puri", "")!!, 0x0002, pdf, 60000)
                        if (code in 0..0xFF) null else "IPP status 0x" + code.toString(16)
                    }
                } catch (e: Exception) { e.message ?: e.toString() }
            }
            if (err == null) toast("Sent to printer ✓")
            else AlertDialog.Builder(this@MainActivity).setTitle("Print failed")
                .setMessage(err)
                .setPositiveButton("Print via system dialog") { _, _ -> printViaSystem(uri) }
                .setNegativeButton("Printer setup") { _, _ -> setup() }
                .show()
        }
    }

    // Printer does not read PDF on port 9100 -> render pages and send as PCL raster (1-bit, 300 dpi)
    private fun pdfToPcl(uri: Uri, out: java.io.OutputStream) {
        val iso = Charsets.ISO_8859_1
        val f = File(cacheDir, "job.pdf")
        contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { o -> i.copyTo(o) } }
        val pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        val r = PdfRenderer(pfd)
        val E = "\u001b"
        val legal = prefs.getInt("paper", 0) == 1
        val bw = if (legal) 2400 else 2304
        val bh = if (legal) 4050 else 3300
        val off = if (legal) 75 else 90
        val bpr = bw / 8
        val thr = listOf(140, 175, 210)[prefs.getInt("dark", 1)]
        val sides = prefs.getInt("sides", 0)
        out.write((E + "E" + E + "&u300D" + E + "&l" + (if (legal) "3" else "26") + "A" + E + "&l" + sides + "S").toByteArray(iso))
        for (n in 0 until r.pageCount) {
            val p = r.openPage(n)
            val pw = p.width.toFloat(); val ph = p.height.toFloat()
            val sc = minOf(bw / pw, bh / ph)
            val tw = (pw * sc).toInt().coerceAtLeast(1)
            val th = (ph * sc).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(-1)
            p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
            p.close()
            val xo = (bw - tw) / 2
            out.write((E + "*p" + off + "x" + off + "Y" + E + "*t300R" + E + "*r" + bw + "S" + E + "*r1A").toByteArray(iso))
            val px = IntArray(tw); val row = ByteArray(bpr)
            val hdr = (E + "*b" + bpr + "W").toByteArray(iso)
            for (y in 0 until th) {
                bmp.getPixels(px, 0, tw, 0, y, tw, 1)
                java.util.Arrays.fill(row, 0.toByte())
                for (x in 0 until tw) {
                    val c = px[x]
                    val lum = (((c shr 16) and 0xFF) * 30 + ((c shr 8) and 0xFF) * 59 + (c and 0xFF) * 11) / 100
                    if (lum < thr) {
                        val bx = x + xo
                        row[bx shr 3] = (row[bx shr 3].toInt() or (0x80 shr (bx and 7))).toByte()
                    }
                }
                out.write(hdr); out.write(row)
            }
            out.write((E + "*rC" + "\u000c").toByteArray(iso))
            bmp.recycle()
        }
        r.close(); pfd.close()
        out.write((E + "E").toByteArray(iso))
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
    private fun ipp(url: String, puri: String, op: Int, doc: ByteArray?, timeout: Int): Int {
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
            attr(0x44, "media", "iso_a4_210x297mm")
            attr(0x44, "print-scaling", "fit")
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

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
