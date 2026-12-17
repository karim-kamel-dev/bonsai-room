package dev.karim.bonsairoom;

import android.content.Context;
import android.util.Log;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HashMap;
import java.util.Map;

/**
 * A real HTTP origin on 127.0.0.1, for the length of a session. The page and the model are served
 * from here so response headers are produced by this class and not rewritten by the WebView: a real
 * Content-Length, a real Content-Range for ranged GETs, and a normal answer to HEAD.
 */
final class LoopbackServer {
    private static final String TAG = "BonsaiRoom";
    private static final String MIME_HTML = "text/html; charset=utf-8";
    private static final String MIME_PNG = "image/png";
    private static final String MIME_BIN = "application/octet-stream";
    private static final String MIME_JSON = "application/json";
    private static final String MIME_TEXT = "text/plain; charset=utf-8";

    private final Context context;
    private final ModelStore store;
    private final ServerSocket socket;
    private volatile boolean running = true;

    LoopbackServer(Context context, ModelStore store) throws IOException {
        this.context = context;
        this.store = store;
        this.socket = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
        Thread thread = new Thread(new Runnable() {
            @Override public void run() { accept(); }
        }, "loopback-accept");
        thread.setDaemon(true);
        thread.start();
    }

    int port() { return socket.getLocalPort(); }

    void close() {
        running = false;
        try { socket.close(); } catch (IOException ignored) { }
    }

    private void accept() {
        while (running) {
            try {
                final Socket client = socket.accept();
                Thread worker = new Thread(new Runnable() {
                    @Override public void run() { handle(client); }
                }, "loopback-conn");
                worker.setDaemon(true);
                worker.start();
            } catch (IOException e) {
                if (running) Log.w(TAG, "accept failed", e);
                return;
            }
        }
    }

    private void handle(Socket client) {
        try {
            BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(), "ISO-8859-1"));
            String request = reader.readLine();
            if (request == null) return;
            String[] parts = request.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase();
            String path = parts[1];
            int query = path.indexOf('?');
            if (query >= 0) path = path.substring(0, query);
            Map<String, String> headers = new HashMap<String, String>();
            String line;
            while ((line = reader.readLine()) != null && line.length() > 0) {
                int colon = line.indexOf(':');
                if (colon > 0) headers.put(line.substring(0, colon).trim().toLowerCase(), line.substring(colon + 1).trim());
            }
            respond(client.getOutputStream(), method, path, headers);
        } catch (Exception e) {
            Log.w(TAG, "connection failed", e);
        } finally {
            try { client.close(); } catch (IOException ignored) { }
        }
    }

    private void respond(OutputStream raw, String method, String path, Map<String, String> headers) throws IOException {
        BufferedOutputStream out = new BufferedOutputStream(raw, 65536);
        if (path.equals("/") || path.equals("/index.html")) {
            sendAsset(out, method, "index.html", MIME_HTML, headers);
            return;
        }
        if (path.startsWith("/kernels/")) {
            // The loader asks for /kernels/webgpu-kernels/<id>/resolve/<revision>/build/webgpu/<file>;
            // the APK keeps the same artifacts at assets/kernels/<id>/<file>. Map it here, and say both
            // sides out loud when a path does not map, so a mismatch is never silent again.
            String[] parts = path.split("/");
            if (parts.length < 9 || !"webgpu-kernels".equals(parts[2])
                    || !"build".equals(parts[6]) || !"webgpu".equals(parts[7])) {
                sendError(out, 404, "kernel path not understood: " + path + "\n" + inventory());
                return;
            }
            String id = parts[3];
            StringBuilder name = new StringBuilder();
            for (int i = 8; i < parts.length; i++) {
                if (name.length() > 0) name.append('/');
                name.append(parts[i]);
            }
            String asset = "kernels/" + id + "/" + name;
            byte[] body;
            try {
                body = readAsset(asset);
            } catch (IOException missing) {
                sendError(out, 404, "kernel asset missing\n  request: " + path
                        + "\n  mapped to: assets/" + asset + "\n" + kernelInventory(id));
                return;
            }
            sendBytes(out, method, body, asset.endsWith(".json") ? MIME_JSON : MIME_TEXT, headers);
            return;
        }
        if (path.startsWith("/model/")) {
            sendFile(out, method, store.modelFile(path.substring("/model/".length())), MIME_BIN, headers);
            return;
        }
        if (path.startsWith("/gallery/")) {
            String name = path.substring("/gallery/".length());
            if (!name.matches("[0-9]{6,20}\\.png")) { sendError(out, 404, "no image"); return; }
            sendFile(out, method, new File(store.galleryDir(), name), MIME_PNG, headers);
            return;
        }
        sendError(out, 404, "not found");
    }

    /**
     * Assets are served from memory, not through AssetManager.openFd(): aapt2 deflates them, and
     * openFd() refuses a compressed asset, which is how a perfectly present index.html came back as
     * "missing asset". Reading the stream works for both stored and compressed entries.
     */
    private void sendAsset(OutputStream out, String method, String assetPath, String mime, Map<String, String> headers) throws IOException {
        byte[] body;
        try {
            body = readAsset(assetPath);
        } catch (IOException missing) {
            sendError(out, 404, "missing asset: " + assetPath + "\n" + inventory());
            return;
        }
        sendBytes(out, method, body, mime, headers);
    }

    private byte[] readAsset(String path) throws IOException {
        InputStream in = context.getAssets().open(path);
        try {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[65536];
            int read;
            long total = 0;
            while ((read = in.read(chunk)) > 0) {
                total += read;
                if (total > 32L * 1024 * 1024) throw new IOException("asset too large: " + path);
                buffer.write(chunk, 0, read);
            }
            return buffer.toByteArray();
        } finally {
            in.close();
        }
    }

    private String kernelInventory(String id) {
        try {
            String[] files = context.getAssets().list("kernels/" + id);
            if (files == null || files.length == 0) return "  assets/kernels/" + id + " is empty or absent";
            StringBuilder text = new StringBuilder("  assets/kernels/" + id + " holds " + files.length + ":");
            for (int i = 0; i < Math.min(files.length, 12); i++) text.append(' ').append(files[i]);
            return text.toString();
        } catch (IOException e) {
            return "  could not list assets/kernels/" + id + ": " + e.getMessage();
        }
    }

    /** What the APK actually contains, so a packaging miss is readable on the phone. */
    private String inventory() {
        StringBuilder text = new StringBuilder("assets at the root:");
        try {
            String[] root = context.getAssets().list("");
            for (String name : root) text.append(' ').append(name);
            String[] kernels = context.getAssets().list("kernels");
            text.append("\nkernels: ").append(kernels == null ? 0 : kernels.length).append(" entries");
        } catch (IOException e) {
            text.append(" (listing failed: ").append(e.getMessage()).append(')');
        }
        return text.toString();
    }

    private void sendBytes(OutputStream out, String method, byte[] body, String mime, Map<String, String> headers) throws IOException {
        long length = body.length;
        long start = 0;
        long end = length - 1;
        boolean partial = false;
        String range = headers.get("range");
        if (range != null && range.startsWith("bytes=")) {
            String spec = range.substring(6).trim();
            int dash = spec.indexOf('-');
            try {
                if (dash > 0) {
                    start = Long.parseLong(spec.substring(0, dash).trim());
                    String tail = spec.substring(dash + 1).trim();
                    if (tail.length() > 0) end = Math.min(Long.parseLong(tail), length - 1);
                    partial = true;
                }
            } catch (NumberFormatException bad) {
                start = 0;
                end = length - 1;
                partial = false;
            }
        }
        if (start < 0) start = 0;
        if (end >= length) end = length - 1;
        if (start > end) { sendError(out, 416, "bad range"); return; }
        if ("HEAD".equals(method)) {
            writeHead(out, 200, "OK", mime, length, null);
            out.flush();
            return;
        }
        long count = end - start + 1;
        String contentRange = partial ? "bytes " + start + "-" + end + "/" + length : null;
        writeHead(out, partial ? 206 : 200, partial ? "Partial Content" : "OK", mime, count, contentRange);
        out.write(body, (int) start, (int) count);
        out.flush();
    }

    private void sendFile(OutputStream out, String method, File file, String mime, Map<String, String> headers) throws IOException {
        if (file == null || !file.isFile()) { sendError(out, 404, "missing file"); return; }
        long length = file.length();
        long start = 0;
        long end = length - 1;
        boolean partial = false;
        String range = headers.get("range");
        if (range != null && range.startsWith("bytes=")) {
            String spec = range.substring(6).trim();
            int dash = spec.indexOf('-');
            try {
                if (dash > 0) {
                    start = Long.parseLong(spec.substring(0, dash).trim());
                    String tail = spec.substring(dash + 1).trim();
                    if (tail.length() > 0) end = Math.min(Long.parseLong(tail), length - 1);
                    partial = true;
                } else if (dash == 0 && spec.length() > 1) {
                    start = Math.max(0, length - Long.parseLong(spec.substring(1).trim()));
                    partial = true;
                }
            } catch (NumberFormatException bad) {
                start = 0;
                end = length - 1;
                partial = false;
            }
        }
        if (start < 0) start = 0;
        if (end >= length) end = length - 1;
        if (start > end) { sendError(out, 416, "bad range"); return; }
        long count = end - start + 1;
        String contentRange = partial ? "bytes " + start + "-" + end + "/" + length : null;

        if ("HEAD".equals(method)) {
            writeHead(out, 200, "OK", mime, length, null);
            out.flush();
            return;
        }
        FileInputStream in = new FileInputStream(file);
        try {
            long skipped = 0;
            while (skipped < start) {
                long step = in.skip(start - skipped);
                if (step <= 0) break;
                skipped += step;
            }
            writeHead(out, partial ? 206 : 200, partial ? "Partial Content" : "OK", mime, count, contentRange);
            copy(in, out, count);
        } finally {
            in.close();
        }
        out.flush();
    }

    private void writeHead(OutputStream out, int status, String reason, String mime, long length, String contentRange) throws IOException {
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
        head.append("Content-Type: ").append(mime).append("\r\n");
        head.append("Content-Length: ").append(length).append("\r\n");
        head.append("Accept-Ranges: bytes\r\n");
        head.append("Cache-Control: no-store\r\n");
        head.append("Connection: close\r\n");
        if (contentRange != null) head.append("Content-Range: ").append(contentRange).append("\r\n");
        head.append("\r\n");
        out.write(head.toString().getBytes("ISO-8859-1"));
    }

    private void sendError(OutputStream out, int status, String message) throws IOException {
        byte[] body = message.getBytes("UTF-8");
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(status).append(" Error\r\n");
        head.append("Content-Type: text/plain; charset=utf-8\r\n");
        head.append("Content-Length: ").append(body.length).append("\r\n");
        head.append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes("ISO-8859-1"));
        out.write(body);
        out.flush();
    }

    private void copy(InputStream in, OutputStream out, long count) throws IOException {
        byte[] buffer = new byte[65536];
        long left = count;
        while (left > 0) {
            int read = in.read(buffer, 0, (int) Math.min(buffer.length, left));
            if (read < 0) break;
            out.write(buffer, 0, read);
            left -= read;
        }
    }
}
