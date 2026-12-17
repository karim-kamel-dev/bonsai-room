package dev.karim.bonsairoom;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.webkit.WebViewCompat;
import org.json.JSONObject;

import java.io.IOException;

/**
 * The whole app is a loopback web server plus one WebView pointed at it. Nothing is intercepted:
 * the page and the model weights come from a real HTTP origin on 127.0.0.1, so the response headers
 * the loader sees are the ones LoopbackServer writes.
 */
public final class MainActivity extends Activity {
    private static final String TAG = "BonsaiRoom";

    private WebView web;
    private ModelStore store;
    private LoopbackServer server;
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

        try {
            server = new LoopbackServer(this, store);
        } catch (IOException e) {
            Log.e(TAG, "loopback server failed to start", e);
        }

        web = new WebView(this);
        web.setBackgroundColor(Color.rgb(18, 16, 15));
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setGeolocationEnabled(false);
        settings.setSupportMultipleWindows(false);
        settings.setSupportZoom(false);
        settings.setTextZoom(100);
        settings.setMediaPlaybackRequiresUserGesture(false);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(bridge, "Bridge");
        setContentView(web);

        if (server == null) {
            web.loadData("<h1 dir=rtl>مش قادر أشغّل السيرفر الداخلي</h1>", "text/html", "utf-8");
        } else {
            web.loadUrl("http://127.0.0.1:" + server.port() + "/");
        }
    }

    @Override protected void onDestroy() {
        if (server != null) server.close();
        if (web != null) {
            web.removeJavascriptInterface("Bridge");
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    /** What the page can ask the native side for. Only download() touches the network. */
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

        @JavascriptInterface public String copy(String text) {
            if (text == null || text.length() > 200000) return "ERR";
            try {
                ClipboardManager manager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (manager == null) return "ERR";
                manager.setPrimaryClip(ClipData.newPlainText("Bonsai Room", text));
                return "OK";
            } catch (Exception e) {
                return "ERR";
            }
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
                out.put("origin", server == null ? "" : "http://127.0.0.1:" + server.port());
            } catch (Exception e) {
                Log.w(TAG, "info failed", e);
            }
            return out.toString();
        }
    }
}
