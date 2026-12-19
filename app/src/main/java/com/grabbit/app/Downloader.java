package com.grabbit.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Saves a remote image/video into the phone gallery (Pictures/Grabbit or Movies/Grabbit). */
public class Downloader {

    private static final String FOLDER = "Grabbit";

    public static String save(Context ctx, String urlStr, String name, boolean video, String sub) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", InstaApi.UA);
        c.setRequestProperty("Referer", "https://www.instagram.com/");
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            long expected = c.getContentLengthLong(); // -1 when unknown (e.g. compressed)
            InputStream in = c.getInputStream();
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    return saveScoped(ctx, in, name, video, sub, expected);
                } else {
                    return saveLegacy(ctx, in, name, video, sub, expected);
                }
            } finally {
                in.close();
            }
        } finally {
            c.disconnect();
        }
    }

    private static String saveScoped(Context ctx, InputStream in, String name, boolean video, String sub, long expected) throws IOException {
        ContentResolver cr = ctx.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, video ? "video/mp4" : "image/jpeg");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH,
                (video ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_PICTURES) + "/" + FOLDER + subPath(sub));
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri collection = video
                ? MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                : MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        Uri uri = cr.insert(collection, v);
        if (uri == null) throw new IOException("MediaStore insert failed");
        try {
            OutputStream os = cr.openOutputStream(uri);
            if (os == null) throw new IOException("cannot open output");
            try {
                long got = copy(in, os);
                if (expected > 0 && got != expected) throw new IOException("incomplete download (" + got + "/" + expected + " bytes)");
            } finally {
                os.close();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, done, null, null);
            return uri.toString();
        } catch (IOException | RuntimeException e) {
            cr.delete(uri, null, null);
            throw e;
        }
    }

    private static String saveLegacy(Context ctx, InputStream in, String name, boolean video, String sub, long expected) throws IOException {
        File dir = new File(Environment.getExternalStoragePublicDirectory(
                video ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_PICTURES), FOLDER + subPath(sub));
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("cannot create folder");
        File f = new File(dir, name);
        int i = 1;
        while (f.exists()) {
            int dot = name.lastIndexOf('.');
            if (dot < 0) dot = name.length();
            f = new File(dir, name.substring(0, dot) + "_" + (i++) + name.substring(dot));
        }
        OutputStream os = new FileOutputStream(f);
        boolean ok = false;
        try {
            long got = copy(in, os);
            if (expected > 0 && got != expected) throw new IOException("incomplete download (" + got + "/" + expected + " bytes)");
            ok = true;
        } finally {
            os.close();
            if (!ok) f.delete();
        }
        final String[] out = {null};
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        MediaScannerConnection.scanFile(ctx, new String[]{f.getAbsolutePath()}, null,
                new MediaScannerConnection.OnScanCompletedListener() {
                    @Override public void onScanCompleted(String path, Uri uri) {
                        if (uri != null) out[0] = uri.toString();
                        latch.countDown();
                    }
                });
        try { latch.await(4, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        return out[0] == null ? "" : out[0];
    }

    private static long copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[16384];
        int n;
        long total = 0;
        while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); total += n; }
        out.flush();
        return total;
    }

    private static String subPath(String sub) {
        if (sub == null) return "";
        String c = sub.replaceAll("[^A-Za-z0-9._-]", "");
        return c.isEmpty() ? "" : "/" + c;
    }

    /** Copies the audio track of a saved video into Music/Grabbit (as .m4a). Returns the new uri or "". */
    public static String extractAudio(Context ctx, String videoUri, String name) throws IOException {
        android.media.MediaExtractor ex = new android.media.MediaExtractor();
        File tmp = new File(ctx.getCacheDir(), "aud_" + System.nanoTime() + ".m4a");
        try {
            ex.setDataSource(ctx, Uri.parse(videoUri), null);
            int track = -1;
            android.media.MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                android.media.MediaFormat f = ex.getTrackFormat(i);
                String m = f.getString(android.media.MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) { track = i; fmt = f; break; }
            }
            if (track < 0) throw new IOException("This video has no audio");
            ex.selectTrack(track);
            android.media.MediaMuxer mx = new android.media.MediaMuxer(tmp.getAbsolutePath(),
                    android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int out = mx.addTrack(fmt);
            mx.start();
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(1 << 18);
            android.media.MediaCodec.BufferInfo bi = new android.media.MediaCodec.BufferInfo();
            while (true) {
                buf.clear();
                int n = ex.readSampleData(buf, 0);
                if (n < 0) break;
                bi.offset = 0;
                bi.size = n;
                bi.presentationTimeUs = ex.getSampleTime();
                bi.flags = ex.getSampleFlags();
                mx.writeSampleData(out, buf, bi);
                ex.advance();
            }
            mx.stop();
            mx.release();
            String base = name.replaceAll("[^A-Za-z0-9._-]", "");
            if (base.isEmpty()) base = "audio";
            InputStream in = new java.io.FileInputStream(tmp);
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentResolver cr = ctx.getContentResolver();
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, base + ".m4a");
                    v.put(MediaStore.MediaColumns.MIME_TYPE, "audio/mp4");
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/" + FOLDER);
                    Uri uri = cr.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
                    if (uri == null) throw new IOException("insert failed");
                    OutputStream os = cr.openOutputStream(uri);
                    if (os == null) throw new IOException("cannot open output");
                    try { copy(in, os); } finally { os.close(); }
                    return uri.toString();
                } else {
                    File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), FOLDER);
                    if (!dir.exists() && !dir.mkdirs()) throw new IOException("cannot create folder");
                    File f = new File(dir, base + ".m4a");
                    OutputStream os = new FileOutputStream(f);
                    try { copy(in, os); } finally { os.close(); }
                    MediaScannerConnection.scanFile(ctx, new String[]{f.getAbsolutePath()}, null, null);
                    return Uri.fromFile(f).toString();
                }
            } finally {
                in.close();
            }
        } finally {
            ex.release();
            tmp.delete();
        }
    }

    /** Size in bytes of a remote file (HEAD request), or -1. */
    public static long remoteSize(String urlStr) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(urlStr).openConnection();
            c.setRequestMethod("HEAD");
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setRequestProperty("User-Agent", InstaApi.UA);
            c.setRequestProperty("Referer", "https://www.instagram.com/");
            if (c.getResponseCode() != 200) return -1;
            return c.getContentLengthLong();
        } catch (Exception e) {
            return -1;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Saves a small text file (caption) into Documents/Grabbit. */
    public static void saveText(Context ctx, String name, String text) throws IOException {
        byte[] data = text.getBytes("UTF-8");
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = ctx.getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, name.endsWith(".json") ? "application/json" : "text/plain");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOCUMENTS + "/" + FOLDER);
            Uri uri = cr.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
            if (uri == null) throw new IOException("insert failed");
            OutputStream os = cr.openOutputStream(uri);
            if (os == null) throw new IOException("cannot open output");
            try { os.write(data); } finally { os.close(); }
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), FOLDER);
            if (!dir.exists() && !dir.mkdirs()) throw new IOException("cannot create folder");
            File f = new File(dir, name);
            OutputStream os = new FileOutputStream(f);
            try { os.write(data); } finally { os.close(); }
        }
    }
}
