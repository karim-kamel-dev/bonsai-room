package dev.karim.bonsairoom;

import android.app.Activity;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.webkit.WebViewAssetLoader;
import androidx.webkit.WebViewCompat;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * The app is one local page in a WebView. The model snapshot is served out of private files storage
 * through this class, so the page never talks to the network for weights: the only request that
 * leaves the device is the one-time download, and that is done natively.
 */
public final class MainActivity extends Activity {
    private static final String TAG = "BonsaiRoom";
    private static final String HOST = WebViewAssetLoader.DEFAULT_DOMAIN;
    private static final String HOME = "https://" + HOST + "/assets/index.html";
    private static final String MIME_PNG = "image/png";
    private static final String MIME_BIN = "application/octet-stream";

    private WebView web;
    private WebViewAssetLoader loader;
    private ModelStore store;
    private final Bridge bridge = new Bridge();
    private String pendingPrompt = "";
    private int pendingWidth;
    private int pendingHeight;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(Color.rgb(18, 16, 15));
        getWindow().setNavigationBarColor(Color.rgb(18, 16, 15));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        store = new ModelStore(this);

        web = new WebView(this);
        web.setBackgroundColor(Color.rgb(18, 16, 15));
        loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setGeolocationEnabled(false);
        settings.setSupportMultipleWindows(false);
        settings.setSupportZoom(false);
        settings.setTextZoom(100);
        settings.setMediaPlaybackRequiresUserGesture(false);

        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }

            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                try {
                    return route(request);
                } catch (Exception e) {
                    Log.e(TAG, "intercept failed: " + request.getUrl(), e);
                    return error(500, "intercept failed");
                }
            }
        });
        web.addJavascriptInterface(bridge, "Bridge");
        setContentView(web);
        web.loadUrl(HOME);
    }

    private WebResourceResponse route(WebResourceRequest request) throws IOException {
        // A WebView adds its own Content-Length to an intercepted HEAD (0), which ends up next to
        // ours as "0, 2263022529" and makes the loader reject the file. Refusing HEAD makes it fall
        // back to a one-byte ranged GET, where our Content-Range states the size unambiguously.
        if ("HEAD".equalsIgnoreCase(request.getMethod())) return error(405, "HEAD not served");
        Uri url = request.getUrl();
        String host = url.getHost();
        String path = url.getPath();

        if (HOST.equals(host) && path != null) {
            if (path.startsWith("/assets/")) {
                WebResourceResponse asset = loader.shouldInterceptRequest(url);
                return asset != null ? asset : error(404, "no asset");
            }
            if (path.startsWith("/model/")) {
                return serve(store.modelFile(path.substring("/model/".length())), request, MIME_BIN);
            }
            if (path.startsWith("/gallery/")) {
                String name = path.substring("/gallery/".length());
                if (!name.matches("[0-9]{6,20}\\.png")) return error(404, "no image");
                return serve(new File(store.galleryDir(), name), request, MIME_PNG);
            }
            return error(404, "not found");
        }

        if ("huggingface.co".equals(host) && path != null) {
            if (path.startsWith("/kernels/")) return serveKernel(path);
            // The weights are local. Nothing else on the Hub may be reached from the page.
            Log.w(TAG, "blocked hub request " + path);
            return error(403, "blocked");
        }

        return null;
    }

    /** Kernels ship inside the APK, at the pinned revisions the bundled Diffusers.js expects. */
    private WebResourceResponse serveKernel(String path) throws IOException {
        String[] parts = path.split("/");
        if (parts.length < 9 || !"kernels".equals(parts[1]) || !"webgpu-kernels".equals(parts[2])
                || !"build".equals(parts[6]) || !"webgpu".equals(parts[7])) {
            return error(404, "bad kernel path");
        }
        String id = parts[3];
        StringBuilder name = new StringBuilder();
        for (int i = 8; i < parts.length; i++) {
            if (name.length() > 0) name.append('/');
            name.append(parts[i]);
        }
        String assetPath = "kernels/" + id + "/" + name;
        try {
            long length = getAssets().openFd(assetPath).getLength();
            InputStream in = getAssets().open(assetPath);
            Map<String, String> headers = new HashMap<String, String>();
            headers.put("Content-Length", String.valueOf(length));
            headers.put("Cache-Control", "public, max-age=31536000, immutable");
            String mime = assetPath.endsWith(".json") ? "application/json" : "text/plain";
            return new WebResourceResponse(mime, "utf-8", 200, "OK", headers, in);
        } catch (IOException missing) {
            Log.w(TAG, "kernel asset missing: " + assetPath);
            return error(404, "kernel missing");
        }
    }

    /** Serves a file from private storage, honouring a single byte range. */
    private WebResourceResponse serve(File file, WebResourceRequest request, String mime) throws IOException {
        if (file == null || !file.isFile()) return error(404, "missing");
        long length = file.length();
        long start = 0;
        long end = length - 1;
        boolean partial = false;
        String range = null;
        Map<String, String> requestHeaders = request.getRequestHeaders();
        if (requestHeaders != null) range = requestHeaders.get("Range");
        if (range != null && range.startsWith("bytes=")) {
            try {
                String spec = range.substring(6).trim();
                int dash = spec.indexOf('-');
                if (dash > 0) {
                    start = Long.parseLong(spec.substring(0, dash).trim());
                    String tail = spec.substring(dash + 1).trim();
                    if (tail.length() > 0) end = Math.min(Long.parseLong(tail), length - 1);
                } else if (dash == 0 && spec.length() > 1) {
                    long suffix = Long.parseLong(spec.substring(1));
                    start = Math.max(0, length - suffix);
                }
                if (start < 0) start = 0;
                if (start > end) return error(416, "range");
                partial = true;
            } catch (NumberFormatException bad) {
                start = 0;
                end = length - 1;
                partial = false;
            }
        }
        long count = end - start + 1;
        FileInputStream in = new FileInputStream(file);
        long skipped = 0;
        while (skipped < start) {
            long step = in.skip(start - skipped);
            if (step <= 0) break;
            skipped += step;
        }
        Map<String, String> headers = new HashMap<String, String>();
        headers.put("Accept-Ranges", "bytes");
        headers.put("Content-Type", mime);
        headers.put("Content-Length", String.valueOf(count));
        headers.put("Cache-Control", "no-store");
        if (partial) headers.put("Content-Range", "bytes " + start + "-" + end + "/" + length);
        InputStream body = new Bounded(in, count);
        return new WebResourceResponse(mime, null, partial ? 206 : 200, partial ? "Partial Content" : "OK", headers, body);
    }

    private WebResourceResponse error(int status, String message) {
        return new WebResourceResponse("text/plain", "utf-8", status, message,
                new HashMap<String, String>(), new ByteArrayInputStream(new byte[0]));
    }

    private static final class Bounded extends FilterInputStream {
        private long left;

        Bounded(InputStream in, long limit) {
            super(in);
            left = limit;
        }

        @Override public int read() throws IOException {
            if (left <= 0) return -1;
            int value = super.read();
            if (value >= 0) left--;
            return value;
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            if (left <= 0) return -1;
            int read = super.read(buffer, offset, (int) Math.min(length, left));
            if (read > 0) left -= read;
            return read;
        }

        @Override public long skip(long count) throws IOException {
            long skipped = super.skip(Math.min(count, left));
            left -= skipped;
            return skipped;
        }
    }

    @Override protected void onDestroy() {
        if (web != null) {
            web.removeJavascriptInterface("Bridge");
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    /** What the page can ask the native side for. Nothing here touches the network except download(). */
    private final class Bridge {
        @JavascriptInterface public String state() {
            return store.snapshot().toString();
        }

        @JavascriptInterface public String download() {
            store.download();
            return "OK";
        }

        @JavascriptInterface public String cancel() {
            store.cancel();
            return "OK";
        }

        @JavascriptInterface public String saveBegin(String prompt, int width, int height) {
            pendingPrompt = prompt == null ? "" : prompt;
            pendingWidth = width;
            pendingHeight = height;
            return store.beginImage();
        }

        @JavascriptInterface public String saveChunk(String base64) {
            return store.appendImage(base64);
        }

        @JavascriptInterface public String saveEnd() {
            return store.endImage(pendingPrompt, pendingWidth, pendingHeight);
        }

        @JavascriptInterface public String list() {
            return store.listImages().toString();
        }

        @JavascriptInterface public String export(String id) {
            return store.export(id);
        }

        @JavascriptInterface public String info() {
            JSONObject out = new JSONObject();
            try {
                out.put("model", Build.MANUFACTURER + " " + Build.MODEL);
                out.put("android", Build.VERSION.RELEASE);
                out.put("sdk", Build.VERSION.SDK_INT);
                PackageInfo info = null;
                try { info = WebViewCompat.getCurrentWebViewPackage(MainActivity.this); } catch (Exception ignored) { }
                out.put("webview", info == null || info.versionName == null ? "?" : info.versionName);
            } catch (Exception e) {
                Log.w(TAG, "info failed", e);
            }
            return out.toString();
        }
    }
}
