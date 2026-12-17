package dev.karim.bonsairoom;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * The model snapshot lives in the app's private files directory, never in cache: Android keeps
 * files/ across an app update, and nothing here may evict it under storage pressure. The directory
 * name carries no version, so an update finds the same weights and skips the download entirely.
 */
final class ModelStore {
    static final String REPO = "prism-ml/bonsai-image-ternary-4B-mlx-2bit";
    static final String SLUG = "bonsai-image-ternary-4B-mlx-2bit";
    private static final String TAG = "BonsaiRoom";
    private static final String MANIFEST = "manifest.json";

    private final Context context;
    private final File root;
    private final File gallery;

    private volatile boolean downloading;
    private volatile boolean cancelled;
    private volatile long done;
    private volatile long completedBytes;
    private volatile long total;
    private volatile double speed;
    private volatile String error = "";
    private volatile int filesDone;
    private volatile int filesTotal;

    ModelStore(Context context) {
        this.context = context.getApplicationContext();
        this.root = new File(new File(this.context.getFilesDir(), "models"), SLUG);
        this.gallery = new File(this.context.getFilesDir(), "gallery");
    }

    File root() { return root; }
    File galleryDir() { return gallery; }

    /** A file inside the snapshot, or null for a path that tries to escape it. */
    File modelFile(String relative) {
        try {
            File file = new File(root, relative);
            String base = root.getCanonicalPath();
            if (!file.getCanonicalPath().startsWith(base + File.separator)) return null;
            return file;
        } catch (Exception e) {
            return null;
        }
    }

    private File manifestFile() { return new File(root, MANIFEST); }

    private JSONObject readManifest() {
        try {
            File file = manifestFile();
            if (!file.isFile()) return null;
            byte[] bytes = new byte[(int) file.length()];
            FileInputStream in = new FileInputStream(file);
            try { int read = 0; while (read < bytes.length) { int n = in.read(bytes, read, bytes.length - read); if (n < 0) break; read += n; } }
            finally { in.close(); }
            return new JSONObject(new String(bytes, "UTF-8"));
        } catch (Exception e) {
            return null;
        }
    }

    private void writeManifest(JSONObject manifest) throws Exception {
        root.mkdirs();
        File temp = new File(root, MANIFEST + ".tmp");
        FileOutputStream out = new FileOutputStream(temp);
        try { out.write(manifest.toString().getBytes("UTF-8")); } finally { out.close(); }
        if (!temp.renameTo(manifestFile())) throw new Exception("could not write the manifest");
    }

    /** True when every listed file is on disk at the size the manifest recorded. */
    private boolean complete(JSONObject manifest) {
        if (manifest == null) return false;
        JSONArray files = manifest.optJSONArray("files");
        if (files == null || files.length() == 0) return false;
        for (int i = 0; i < files.length(); i++) {
            JSONObject entry = files.optJSONObject(i);
            if (entry == null) return false;
            File file = modelFile(entry.optString("path", ""));
            if (file == null || !file.isFile() || file.length() != entry.optLong("size", -1)) return false;
        }
        return manifest.optBoolean("complete", false);
    }

    private long bytesOnDisk(JSONObject manifest) {
        long sum = 0;
        if (manifest == null) return 0;
        JSONArray files = manifest.optJSONArray("files");
        if (files == null) return 0;
        for (int i = 0; i < files.length(); i++) {
            JSONObject entry = files.optJSONObject(i);
            if (entry == null) continue;
            File file = modelFile(entry.optString("path", ""));
            if (file != null && file.isFile()) sum += file.length();
        }
        return sum;
    }

    JSONObject snapshot() {
        JSONObject out = new JSONObject();
        try {
            JSONObject manifest = readManifest();
            boolean installed = complete(manifest);
            out.put("installed", installed);
            out.put("bytes", installed ? bytesOnDisk(manifest) : 0);
            out.put("total", manifest == null ? 0 : manifest.optLong("total", 0));
            out.put("files", manifest == null ? 0 : manifest.optJSONArray("files") == null ? 0 : manifest.optJSONArray("files").length());
            out.put("totalFiles", out.optInt("files"));
            out.put("downloading", downloading);
            out.put("done", downloading ? done : 0);
            out.put("speed", downloading ? speed : 0);
            out.put("error", error);
        } catch (Exception e) {
            try { out.put("error", String.valueOf(e)); } catch (Exception ignored) { }
        }
        return out;
    }

    void cancel() { cancelled = true; }

    /** Downloads the whole snapshot, resuming whatever is already on disk. */
    void download() {
        if (downloading) return;
        downloading = true;
        cancelled = false;
        error = "";
        speed = 0;
        done = 0;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    fetch();
                } catch (Exception e) {
                    error = cancelled ? "" : describe(e);
                    Log.e(TAG, "download failed", e);
                } finally {
                    downloading = false;
                    speed = 0;
                }
            }
        }, "model-download").start();
    }

    private String describe(Exception e) {
        String message = e.getMessage();
        return message == null ? e.getClass().getSimpleName() : message;
    }

    private void fetch() throws Exception {
        root.mkdirs();
        JSONObject manifest = readManifest();
        if (complete(manifest)) return;

        JSONArray files = manifest == null ? null : manifest.optJSONArray("files");
        if (files == null || files.length() == 0) {
            manifest = listing();
            files = manifest.getJSONArray("files");
            writeManifest(manifest);
        }

        filesTotal = files.length();
        total = manifest.optLong("total", 0);
        long base = 0;
        completedBytes = 0;
        for (int i = 0; i < files.length(); i++) {
            JSONObject entry = files.getJSONObject(i);
            File target = modelFile(entry.getString("path"));
            if (target == null) throw new Exception("bad path " + entry.getString("path"));
            long size = entry.getLong("size");
            if (!(target.isFile() && target.length() == size)) {
                downloadFile(entry.getString("path"), size);
            }
            base += size;
            done = base;
            filesDone = i + 1;
            if (cancelled) return;
        }

        manifest.put("complete", true);
        writeManifest(manifest);
        done = total;
    }

    /** The repository file list, fetched once and kept: sizes are what prove a file is complete. */
    private JSONObject listing() throws Exception {
        String url = "https://huggingface.co/api/models/" + REPO + "/tree/main?recursive=true";
        JSONArray tree = new JSONArray(fetchText(url));
        JSONArray files = new JSONArray();
        long sum = 0;
        for (int i = 0; i < tree.length(); i++) {
            JSONObject node = tree.getJSONObject(i);
            if (!"file".equals(node.optString("type"))) continue;
            String path = node.getString("path");
            if (path.equals(MANIFEST) || path.endsWith("/" + MANIFEST)) continue;
            long size = node.optLong("size", -1);
            if (size <= 0) continue;
            JSONObject entry = new JSONObject();
            entry.put("path", path);
            entry.put("size", size);
            files.put(entry);
            sum += size;
        }
        if (files.length() == 0) throw new Exception("the repository listing came back empty");
        JSONObject manifest = new JSONObject();
        manifest.put("repo", REPO);
        manifest.put("revision", "main");
        manifest.put("total", sum);
        manifest.put("files", files);
        manifest.put("complete", false);
        total = sum;
        return manifest;
    }

    private String fetchText(String url) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(20000);
        connection.setReadTimeout(30000);
        connection.setRequestProperty("Accept", "application/json");
        try {
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("listing HTTP " + code);
            InputStream in = connection.getInputStream();
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[65536];
            int read;
            while ((read = in.read(chunk)) > 0) buffer.write(chunk, 0, read);
            in.close();
            return new String(buffer.toByteArray(), "UTF-8");
        } finally {
            connection.disconnect();
        }
    }

    private void downloadFile(String path, long size) throws Exception {
        File target = modelFile(path);
        if (target == null) throw new Exception("bad path " + path);
        File parent = target.getParentFile();
        if (parent != null) parent.mkdirs();
        File part = new File(target.getPath() + ".part");
        long have = part.isFile() ? part.length() : 0;
        if (have > size) { part.delete(); have = 0; }
        if (size > 0 && have == size) {
            if (!part.renameTo(target)) throw new Exception("could not finish " + path);
            return;
        }

        String url = "https://huggingface.co/" + REPO + "/resolve/main/" + path;
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(20000);
        connection.setReadTimeout(60000);
        if (have > 0) connection.setRequestProperty("Range", "bytes=" + have + "-");
        long lastTick = System.currentTimeMillis();
        long lastBytes = have;
        try {
            int code = connection.getResponseCode();
            if (code == 416) { part.delete(); throw new Exception("range rejected for " + path); }
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code + " for " + path);
            boolean appending = code == 206 && have > 0;
            if (!appending) have = 0;
            InputStream in = connection.getInputStream();
            FileOutputStream out = new FileOutputStream(part, appending);
            try {
                byte[] chunk = new byte[262144];
                int read;
                while ((read = in.read(chunk)) > 0) {
                    if (cancelled) return;
                    out.write(chunk, 0, read);
                    have += read;
                    done = completedBytes + have;
                    long now = System.currentTimeMillis();
                    if (now - lastTick >= 500) {
                        speed = (have - lastBytes) / ((now - lastTick) / 1000.0);
                        lastTick = now;
                        lastBytes = have;
                    }
                }
            } finally {
                out.close();
                in.close();
            }
            if (have != size) throw new Exception("stopped at " + have + " of " + size + " for " + path);
            if (!part.renameTo(target)) throw new Exception("could not finish " + path);
            completedBytes += size;
            done = completedBytes;
        } finally {
            connection.disconnect();
        }
    }

    private File pendingImage;

    String beginImage() {
        gallery.mkdirs();
        String id = String.valueOf(System.currentTimeMillis());
        pendingImage = new File(gallery, id + ".png.part");
        try {
            FileOutputStream out = new FileOutputStream(pendingImage);
            out.close();
            return id;
        } catch (Exception e) {
            pendingImage = null;
            return "ERR " + describe(e);
        }
    }

    String appendImage(String base64) {
        if (pendingImage == null || base64 == null || base64.length() > 1200000) return "ERR chunk";
        try {
            byte[] bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT);
            FileOutputStream out = new FileOutputStream(pendingImage, true);
            try { out.write(bytes); } finally { out.close(); }
            return "OK";
        } catch (Exception e) {
            return "ERR " + describe(e);
        }
    }

    String endImage(String prompt, int width, int height) {
        if (pendingImage == null) return "ERR missing";
        String name = pendingImage.getName();
        String id = name.substring(0, name.length() - 9);
        File target = new File(gallery, id + ".png");
        if (!pendingImage.renameTo(target)) return "ERR rename";
        pendingImage = null;
        writeMeta(id, prompt, width, height);
        return "OK " + id;
    }

    File galleryFile(String id) {
        if (id == null || !id.matches("[0-9]{6,20}")) return null;
        return new File(gallery, id + ".png");
    }

    JSONArray listImages() {
        JSONArray out = new JSONArray();
        File[] files = gallery.listFiles();
        if (files == null) return out;
        List<File> pngs = new ArrayList<File>();
        for (File file : files) if (file.getName().endsWith(".png")) pngs.add(file);
        java.util.Collections.sort(pngs, new java.util.Comparator<File>() {
            @Override public int compare(File a, File b) { return b.getName().compareTo(a.getName()); }
        });
        for (File png : pngs) {
            String id = png.getName().substring(0, png.getName().length() - 4);
            JSONObject item = new JSONObject();
            try {
                item.put("id", id);
                item.put("ts", Long.parseLong(id));
                String prompt = "";
                int width = 0;
                int height = 0;
                File meta = new File(gallery, id + ".json");
                if (meta.isFile()) {
                    byte[] bytes = new byte[(int) meta.length()];
                    FileInputStream in = new FileInputStream(meta);
                    try { in.read(bytes); } finally { in.close(); }
                    JSONObject saved = new JSONObject(new String(bytes, "UTF-8"));
                    prompt = saved.optString("prompt", "");
                    width = saved.optInt("w", 0);
                    height = saved.optInt("h", 0);
                }
                item.put("prompt", prompt);
                item.put("w", width);
                item.put("h", height);
            } catch (Exception e) {
                Log.w(TAG, "bad gallery entry " + id, e);
            }
            out.put(item);
        }
        return out;
    }

    void writeMeta(String id, String prompt, int width, int height) {
        try {
            JSONObject meta = new JSONObject();
            meta.put("prompt", prompt == null ? "" : prompt);
            meta.put("w", width);
            meta.put("h", height);
            FileOutputStream out = new FileOutputStream(new File(gallery, id + ".json"));
            try { out.write(meta.toString().getBytes("UTF-8")); } finally { out.close(); }
        } catch (Exception e) {
            Log.w(TAG, "meta failed", e);
        }
    }

    /** Copies a result into the phone's Downloads so it shows up in the gallery app, no permission. */
    String export(String id) {
        File source = galleryFile(id);
        if (source == null || !source.isFile()) return "ERR missing";
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, "bonsai-" + id + ".png");
            values.put(MediaStore.Downloads.MIME_TYPE, "image/png");
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri target = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (target == null) return "ERR target";
            OutputStream out = context.getContentResolver().openOutputStream(target);
            if (out == null) return "ERR stream";
            InputStream in = new FileInputStream(source);
            try {
                byte[] chunk = new byte[65536];
                int read;
                while ((read = in.read(chunk)) > 0) out.write(chunk, 0, read);
            } finally {
                in.close();
                out.close();
            }
            ContentValues doneValues = new ContentValues();
            doneValues.put(MediaStore.Downloads.IS_PENDING, 0);
            context.getContentResolver().update(target, doneValues, null, null);
            return "OK";
        } catch (Exception e) {
            Log.e(TAG, "export failed", e);
            return "ERR " + describe(e);
        }
    }

}
