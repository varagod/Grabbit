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

    public static String save(Context ctx, String urlStr, String name, boolean video) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", InstaApi.UA);
        c.setRequestProperty("Referer", "https://www.instagram.com/");
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            InputStream in = c.getInputStream();
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    return saveScoped(ctx, in, name, video);
                } else {
                    return saveLegacy(ctx, in, name, video);
                }
            } finally {
                in.close();
            }
        } finally {
            c.disconnect();
        }
    }

    private static String saveScoped(Context ctx, InputStream in, String name, boolean video) throws IOException {
        ContentResolver cr = ctx.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, video ? "video/mp4" : "image/jpeg");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH,
                (video ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_PICTURES) + "/" + FOLDER);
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
                copy(in, os);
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

    private static String saveLegacy(Context ctx, InputStream in, String name, boolean video) throws IOException {
        File dir = new File(Environment.getExternalStoragePublicDirectory(
                video ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_PICTURES), FOLDER);
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("cannot create folder");
        File f = new File(dir, name);
        int i = 1;
        while (f.exists()) {
            int dot = name.lastIndexOf('.');
            f = new File(dir, name.substring(0, dot) + "_" + (i++) + name.substring(dot));
        }
        OutputStream os = new FileOutputStream(f);
        try {
            copy(in, os);
        } finally {
            os.close();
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

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        out.flush();
    }

    /** Saves a small text file (caption) into Documents/Grabbit. */
    public static void saveText(Context ctx, String name, String text) throws IOException {
        byte[] data = text.getBytes("UTF-8");
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = ctx.getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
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
