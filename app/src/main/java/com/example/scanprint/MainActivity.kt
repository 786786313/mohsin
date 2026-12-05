package com.cnicapp.scanner;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.webkit.WebViewAssetLoader;

import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {

    private static final int REQ_FILE = 11;
    private static final int REQ_CAMERA = 12;
    private static final int REQ_SCAN = 13;
    private static final String[] IPP_PATHS = {"/ipp/print", "/ipp", "/"};
    private static final String ORIGIN = "https://appassets.androidplatform.net";

    private WebView web;
    private ValueCallback<Uri[]> filePathCallback;
    private PermissionRequest pendingPermission;
    private String scanMode = "cnic";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);

        File scansDir = new File(getCacheDir(), "scans");
        scansDir.mkdirs();

        // Serves assets and scanned images over https (same origin)
        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .addPathHandler("/scans/", new WebViewAssetLoader.InternalStoragePathHandler(this, scansDir))
                .build();

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return loader.shouldInterceptRequest(r.getUrl());
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> {
                    if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        request.grant(request.getResources());
                    } else {
                        pendingPermission = request;
                        requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
                    }
                });
            }

            @Override
            public boolean onShowFileChooser(WebView w, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = cb;
                try {
                    startActivityForResult(params.createIntent(), REQ_FILE);
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
                return true;
            }
        });

        web.addJavascriptInterface(new Bridge(), "Android");
        web.loadUrl(ORIGIN + "/assets/index.html");
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE && filePathCallback != null) {
            filePathCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data));
            filePathCallback = null;
        } else if (requestCode == REQ_SCAN) {
            if (resultCode == RESULT_OK && data != null) {
                handleScanResult(data);
            } else {
                callJs("onScanCancel", false, "");
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == REQ_CAMERA && pendingPermission != null) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
                pendingPermission.grant(pendingPermission.getResources());
            } else {
                pendingPermission.deny();
            }
            pendingPermission = null;
        }
    }

    private void callJs(String fn, boolean ok, String msg) {
        final String js = "window." + fn + "(" + ok + "," + JSONObject.quote(msg) + ")";
        runOnUiThread(() -> web.evaluateJavascript(js, null));
    }

    /* ---------------- Google ML Kit Document Scanner ---------------- */
    private void startScan(String mode, int limit) {
        scanMode = mode;
        GmsDocumentScannerOptions options = new GmsDocumentScannerOptions.Builder()
                .setGalleryImportAllowed(true)
                .setPageLimit(limit)
                .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                .build();
        GmsDocumentScanning.getClient(options)
                .getStartScanIntent(this)
                .addOnSuccessListener(intentSender -> {
                    try {
                        startIntentSenderForResult(intentSender, REQ_SCAN, null, 0, 0, 0);
                    } catch (IntentSender.SendIntentException e) {
                        callJs("onScanCancel", false, "Could not open the scanner");
                    }
                })
                .addOnFailureListener(e -> callJs("onScanCancel", false,
                        "Scanner not available (needs Google Play Services): " + e.getMessage()));
    }

    private void handleScanResult(final Intent data) {
        new Thread(() -> {
            try {
                GmsDocumentScanningResult res = GmsDocumentScanningResult.fromActivityResultIntent(data);
                if (res == null || res.getPages() == null || res.getPages().isEmpty()) {
                    callJs("onScanCancel", false, "No pages were scanned");
                    return;
                }
                File dir = new File(getCacheDir(), "scans");
                dir.mkdirs();
                File[] old = dir.listFiles();
                if (old != null) for (File f : old) f.delete();

                JSONArray arr = new JSONArray();
                long ts = System.currentTimeMillis();
                int i = 0;
                for (GmsDocumentScanningResult.Page p : res.getPages()) {
                    File out = new File(dir, "scan_" + ts + "_" + i + ".jpg");
                    try (InputStream in = getContentResolver().openInputStream(p.getImageUri());
                         FileOutputStream fo = new FileOutputStream(out)) {
                        byte[] buf = new byte[8192];
                        int n;
                        while (in != null && (n = in.read(buf)) > 0) fo.write(buf, 0, n);
                    }
                    arr.put(ORIGIN + "/scans/" + out.getName());
                    i++;
                }
                final String js = "window.onScanResult(" + JSONObject.quote(scanMode) + "," + arr.toString() + ")";
                runOnUiThread(() -> web.evaluateJavascript(js, null));
            } catch (Exception e) {
                callJs("onScanCancel", false, "Could not read the scan: " + e.getMessage());
            }
        }).start();
    }

    /* ---------------- JavaScript bridge ---------------- */
    private class Bridge {

        @JavascriptInterface
        public void scanDocs(final String mode, final int limit) {
            runOnUiThread(() -> startScan(mode, limit));
        }

        @JavascriptInterface
        public void openPdf(final String b64, final String name) {
            try {
                byte[] data = Base64.decode(b64, Base64.DEFAULT);
                File dir = new File(getCacheDir(), "pdf");
                dir.mkdirs();
                File f = new File(dir, name.replaceAll("[^A-Za-z0-9._-]", "_"));
                FileOutputStream fo = new FileOutputStream(f);
                fo.write(data);
                fo.close();
                final Uri uri = FileProvider.getUriForFile(MainActivity.this,
                        getPackageName() + ".fileprovider", f);
                runOnUiThread(() -> {
                    Intent i = new Intent(Intent.ACTION_SEND);
                    i.setType("application/pdf");
                    i.putExtra(Intent.EXTRA_STREAM, uri);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(i, "Share PDF"));
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        "Could not share PDF", Toast.LENGTH_LONG).show());
            }
        }

        @JavascriptInterface
        public void testPrinter(final String ip) {
            new Thread(() -> {
                String[] r = ippSend(ip, 0x000B, "", 1, "", "", null);
                boolean ok = "ok".equals(r[0]);
                callJs("onPrinterTest", ok, ok ? "Printer connected" : r[1]);
            }).start();
        }

        @JavascriptInterface
        public void printIpp(final String b64, final String name, final String ip,
                             final int copies, final String sides, final String media) {
            new Thread(() -> {
                try {
                    byte[] pdf = Base64.decode(b64, Base64.DEFAULT);
                    String safe = name.replaceAll("[^A-Za-z0-9._-]", "_");
                    String[] r = ippSend(ip, 0x0002, safe, copies, sides, media, pdf);
                    boolean ok = "ok".equals(r[0]);
                    callJs("onPrintResult", ok, ok ? "Sent to printer" : r[1]);
                } catch (Exception e) {
                    callJs("onPrintResult", false, "Print failed: " + e.getMessage());
                }
            }).start();
        }
    }

    /* ---------------- IPP (Internet Printing Protocol) ---------------- */
    private static void put(ByteArrayOutputStream o, int tag, String name, byte[] val) {
        byte[] n = name.getBytes(StandardCharsets.UTF_8);
        o.write(tag);
        o.write((n.length >> 8) & 0xff);
        o.write(n.length & 0xff);
        o.write(n, 0, n.length);
        o.write((val.length >> 8) & 0xff);
        o.write(val.length & 0xff);
        o.write(val, 0, val.length);
    }

    private static void putStr(ByteArrayOutputStream o, int tag, String name, String v) {
        put(o, tag, name, v.getBytes(StandardCharsets.UTF_8));
    }

    private static void putInt(ByteArrayOutputStream o, String name, int v) {
        put(o, 0x21, name, new byte[]{(byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v});
    }

    private static byte[] buildIpp(int op, String uri, String jobName, int copies,
                                   String sides, String media, byte[] doc) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(2); o.write(0);                              // IPP 2.0
        o.write((op >> 8) & 0xff); o.write(op & 0xff);       // operation
        o.write(0); o.write(0); o.write(0); o.write(1);      // request id
        o.write(0x01);                                       // operation attributes
        putStr(o, 0x47, "attributes-charset", "utf-8");
        putStr(o, 0x48, "attributes-natural-language", "en");
        putStr(o, 0x45, "printer-uri", uri);
        putStr(o, 0x42, "requesting-user-name", "cnicapp");
        if (op == 0x0002) {                                  // Print-Job
            putStr(o, 0x42, "job-name", jobName);
            putStr(o, 0x49, "document-format", "application/pdf");
            o.write(0x02);                                   // job attributes
            if (copies > 1) putInt(o, "copies", copies);
            if (sides != null && sides.length() > 0) putStr(o, 0x44, "sides", sides);
            if (media != null && media.length() > 0) putStr(o, 0x44, "media", media);
        } else {                                             // Get-Printer-Attributes
            putStr(o, 0x44, "requested-attributes", "printer-state");
        }
        o.write(0x03);                                       // end of attributes
        if (doc != null) o.write(doc, 0, doc.length);
        return o.toByteArray();
    }

    private static byte[] readAll(InputStream is) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }

    // returns {"ok" | "fail", message}
    private String[] ippSend(String ip, int op, String jobName, int copies,
                             String sides, String media, byte[] doc) {
        String host = ip.trim();
        int port = 631;
        int c = host.lastIndexOf(':');
        if (c > 0) {
            try {
                port = Integer.parseInt(host.substring(c + 1));
                host = host.substring(0, c);
            } catch (Exception ignored) { }
        }
        String last = "No answer from printer";
        for (String path : IPP_PATHS) {
            try {
                String uri = "ipp://" + host + ":" + port + path;
                byte[] req = buildIpp(op, uri, jobName, copies, sides, media, doc);
                HttpURLConnection con = (HttpURLConnection)
                        new URL("http://" + host + ":" + port + path).openConnection();
                con.setConnectTimeout(5000);
                con.setReadTimeout(90000);
                con.setUseCaches(false);
                con.setRequestMethod("POST");
                con.setDoOutput(true);
                con.setRequestProperty("Content-Type", "application/ipp");
                con.setFixedLengthStreamingMode(req.length);
                OutputStream os = con.getOutputStream();
                os.write(req);
                os.close();
                int http = con.getResponseCode();
                if (http != 200) {
                    last = "Printer answered HTTP " + http;
                    con.disconnect();
                    continue;
                }
                byte[] r = readAll(con.getInputStream());
                con.disconnect();
                if (r.length < 4) { last = "Invalid printer reply"; continue; }
                int status = ((r[2] & 0xff) << 8) | (r[3] & 0xff);
                if (status < 0x0100) return new String[]{"ok", "OK"};
                if (status == 0x040A) return new String[]{"fail", "Printer does not accept PDF files"};
                last = "Printer refused the job (IPP 0x" + Integer.toHexString(status) + ")";
            } catch (ConnectException | SocketTimeoutException e) {
                return new String[]{"fail", "Cannot reach printer at " + ip + " (check Wi-Fi and IP)"};
            } catch (IOException e) {
                last = "Network error: " + e.getMessage();
            }
        }
        return new String[]{"fail", last};
    }
}
