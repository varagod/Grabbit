package com.grabbit.app;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public class MainActivity extends Activity {

    private static final int REQ_LOGIN = 11;
    private static final int REQ_PERM = 12;
    private static final int REQ_BROWSE = 13;
    private static final int REQ_EXPORT = 14;
    private static final int REQ_IMPORT = 15;
    private static final int REQ_UNLOCK = 16;
    private boolean pendingPaste = false;
    private boolean unlocked = false;
    private boolean unlockPending = false;
    private long lastBg = 0;
    private String pendingExport = "";

    private WebView web;
    private InstaApi api;
    private SharedPreferences settings;
    private final ExecutorService apiPool = Executors.newCachedThreadPool();
    private ThreadPoolExecutor dlPool;
    private String pendingShared = "";
    private String lastClip = "";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        CrashLog.install(this);
        getWindow().setStatusBarColor(Color.parseColor("#0B0A14"));
        getWindow().setNavigationBarColor(Color.parseColor("#0B0A14"));
        getWindow().getDecorView().setSystemUiVisibility(0);

        api = new InstaApi(this);
        InstaApi.setWebScraper(new InstaApi.WebScraper() {
            @Override public String scrape(String url) { return scrapeWithWebView(url); }
        });
        settings = getSharedPreferences("settings", MODE_PRIVATE);
        InstaApi.quality = settings.getInt("quality", 0);
        dlPool = newPool(settings.getInt("concurrency", 2));

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0B0A14"));
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setAllowContentAccess(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return true; // the UI never navigates away
            }

            @Override
            public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail d) {
                // The WebView's renderer died (usually low memory). Rebuild the page instead of crashing the app.
                CrashLog.store(MainActivity.this, "WebView renderer gone (crashed=" + d.didCrash() + ")");
                runOnUiThread(new Runnable() { @Override public void run() { recreate(); } });
                return true;
            }
        });
        setContentView(web);
        if (lockEnabled()) web.setVisibility(View.INVISIBLE);
        web.loadUrl("file:///android_asset/index.html");

        handleIntent(getIntent());

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_PERM + 100);
        }
        if (Build.VERSION.SDK_INT < 29
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_PERM);
        }
    }

    private ThreadPoolExecutor newPool(int n) {
        n = Math.max(1, Math.min(5, n));
        return new ThreadPoolExecutor(n, n, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
        if (!pendingShared.isEmpty()) {
            callJs("__shared", pendingShared);
            pendingShared = "";
        }
    }

    private void handleIntent(Intent i) {
        if (i == null) return;
        if ("com.grabbit.app.PASTE".equals(i.getAction())) pendingPaste = true;
        if (Intent.ACTION_SEND.equals(i.getAction())) {
            String t = i.getStringExtra(Intent.EXTRA_TEXT);
            if (t != null) pendingShared = t;
        } else if (Intent.ACTION_VIEW.equals(i.getAction()) && i.getDataString() != null) {
            pendingShared = i.getDataString(); // an Instagram link opened with Grabbit
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            if (pendingPaste) {
                pendingPaste = false;
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    ClipData d = cm == null ? null : cm.getPrimaryClip();
                    if (d != null && d.getItemCount() > 0 && d.getItemAt(0).getText() != null) {
                        callJs("__shared", d.getItemAt(0).getText().toString());
                    }
                } catch (Exception ignored) { }
            } else {
                pushClip();
            }
        }
    }

    private void pushClip() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        try {
            if (cm != null && cm.hasPrimaryClip()) {
                ClipData d = cm.getPrimaryClip();
                if (d != null && d.getItemCount() > 0 && d.getItemAt(0).getText() != null) {
                    String t = d.getItemAt(0).getText().toString();
                    if (!t.equals(lastClip)) {
                        lastClip = t;
                        callJs("__clip", t);
                    }
                }
            }
        } catch (Exception ignored) { }
    }

    private boolean lockEnabled() {
        return settings != null && settings.getBoolean("applock", false);
    }

    /** Asks for the phone's fingerprint / PIN / pattern when the app lock is on. */
    private void requireUnlock() {
        if (!lockEnabled()) { unlocked = true; web.setVisibility(View.VISIBLE); return; }
        if (unlockPending) return; // the lock screen is already showing (onStart runs again when it closes)
        if (unlocked && System.currentTimeMillis() - lastBg < 60000) return;
        android.app.KeyguardManager km = (android.app.KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        Intent i = km == null ? null : km.createConfirmDeviceCredentialIntent("Grabbit", null);
        if (i == null) { unlocked = true; web.setVisibility(View.VISIBLE); return; } // phone has no screen lock
        unlocked = false;
        web.setVisibility(View.INVISIBLE);
        unlockPending = true;
        try {
            startActivityForResult(i, REQ_UNLOCK);
        } catch (Exception e) {
            unlockPending = false;
            unlocked = true;
            web.setVisibility(View.VISIBLE);
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        lastBg = System.currentTimeMillis();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (web != null) requireUnlock();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_UNLOCK) {
            unlockPending = false;
            if (res == RESULT_OK) {
                unlocked = true;
                lastBg = System.currentTimeMillis();
                web.setVisibility(View.VISIBLE);
            } else {
                finishAffinity();
            }
            return;
        }
        if (req == REQ_LOGIN) {
            callJs("__state", stateJson());
        } else if (req == REQ_EXPORT && res == RESULT_OK && data != null && data.getData() != null) {
            try {
                java.io.OutputStream os = getContentResolver().openOutputStream(data.getData(), "wt");
                if (os != null) {
                    try { os.write(pendingExport.getBytes("UTF-8")); } finally { os.close(); }
                    toastMsg("History saved");
                }
            } catch (Exception e) {
                toastMsg("Couldn't save: " + e.getMessage());
            }
            pendingExport = "";
        } else if (req == REQ_IMPORT && res == RESULT_OK && data != null && data.getData() != null) {
            try {
                java.io.InputStream in = getContentResolver().openInputStream(data.getData());
                if (in != null) {
                    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n, total = 0;
                    try {
                        while ((n = in.read(buf)) > 0) {
                            total += n;
                            if (total > 5 * 1024 * 1024) throw new java.io.IOException("file too large");
                            bo.write(buf, 0, n);
                        }
                    } finally { in.close(); }
                    callJs("__import", bo.toString("UTF-8"));
                }
            } catch (Exception e) {
                toastMsg("Couldn't read the file: " + e.getMessage());
            }
        } else if (req == REQ_BROWSE && res == RESULT_OK && data != null) {
            String u = data.getStringExtra("url");
            if (u != null && !u.isEmpty()) callJs("__shared", u);
        }
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.__back ? window.__back() : false", new android.webkit.ValueCallback<String>() {
            @Override public void onReceiveValue(String v) {
                if (!"true".equals(v)) finish();
            }
        });
    }

    @Override
    protected void onDestroy() {
        apiPool.shutdownNow();
        dlPool.shutdown();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ helpers

    private static final String EXTRACT_JS =
            "(function(){var v=[],im=[];"
            + "document.querySelectorAll('video').forEach(function(e){var s=e.currentSrc||e.src;"
            + "if(!s){var so=e.querySelector('source');s=so&&so.src}"
            + "if(s&&s.indexOf('blob:')!==0&&v.indexOf(s)<0)v.push(s)});"
            + "document.querySelectorAll('img').forEach(function(e){var s=e.currentSrc||e.src;"
            + "if(s&&(e.naturalWidth>=300||e.width>=300)&&/cdninstagram|fbcdn/.test(s)&&im.indexOf(s)<0)im.push(s)});"
            + "var o=document.querySelector('.UsernameText,.Username');"
            + "var cap='';var ce=document.querySelector('.Caption');"
            + "if(ce){var cl=ce.cloneNode(true);cl.querySelectorAll('.CaptionUsername,.CaptionComments,.CaptionTimestamp').forEach(function(x){x.remove()});cap=cl.textContent;}"
            + "return JSON.stringify({v:v,i:im,o:o?o.textContent:'',c:cap});})()";

    /** Renders a page in a hidden browser and returns {"v":[videos],"i":[images],"o":"user"} or null. */
    private String scrapeWithWebView(final String pageUrl) {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final String[] result = {null};
        final WebView[] holder = new WebView[1];
        final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
        runOnUiThread(new Runnable() {
            @Override public void run() {
                final WebView w = new WebView(MainActivity.this);
                holder[0] = w;
                WebSettings ws = w.getSettings();
                ws.setJavaScriptEnabled(true);
                ws.setDomStorageEnabled(true);
                ws.setMediaPlaybackRequiresUserGesture(true);
                ws.setUserAgentString(InstaApi.UA);
                final Runnable poll = new Runnable() {
                    int tries = 0;
                    @Override public void run() {
                        if (result[0] != null) { latch.countDown(); return; }
                        if (tries++ > 14) {
                            w.evaluateJavascript("(function(){return location.pathname+'|'+document.title+'|'+(document.body?document.body.innerText.replace(/\\s+/g,' ').slice(0,70):'')})()",
                                new android.webkit.ValueCallback<String>() {
                                    @Override public void onReceiveValue(String v) { InstaApi.webInfo = v == null ? "" : v; latch.countDown(); }
                                });
                            return;
                        }
                        final Runnable self = this;
                        w.evaluateJavascript(EXTRACT_JS, new android.webkit.ValueCallback<String>() {
                            @Override public void onReceiveValue(String value) {
                                try {
                                    Object o = new org.json.JSONTokener(value).nextValue();
                                    if (o instanceof String) {
                                        JSONObject j = new JSONObject((String) o);
                                        if (j.optJSONArray("v").length() > 0 || j.optJSONArray("i").length() > 0) {
                                            result[0] = (String) o;
                                            latch.countDown();
                                            return;
                                        }
                                    }
                                } catch (Exception ignored) { }
                                ui.postDelayed(self, 700);
                            }
                        });
                    }
                };
                final boolean[] started = {false};
                w.setWebViewClient(new WebViewClient() {
                    @Override public void onPageFinished(WebView v, String u) {
                        if (!started[0]) { started[0] = true; ui.postDelayed(poll, 800); }
                    }
                    @Override public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail d) {
                        // the page crashed its renderer: give up on this page instead of taking the whole app down
                        InstaApi.webInfo = "renderer crashed";
                        latch.countDown();
                        return true;
                    }
                });
                w.loadUrl(pageUrl);
            }
        });
        try {
            latch.await(16, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        runOnUiThread(new Runnable() {
            @Override public void run() {
                ui.removeCallbacksAndMessages(null);
                if (holder[0] != null) {
                    holder[0].stopLoading();
                    holder[0].destroy();
                }
            }
        });
        return result[0];
    }

    /** Instagram "share" links redirect to the real post. A hidden WebView follows that exactly like a browser. */
    private String resolveShareWithWebView(final String shareUrl) {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final String[] result = {null};
        final WebView[] holder = new WebView[1];
        runOnUiThread(new Runnable() {
            @Override public void run() {
                WebView w = new WebView(MainActivity.this);
                holder[0] = w;
                WebSettings ws = w.getSettings();
                ws.setJavaScriptEnabled(true);
                ws.setDomStorageEnabled(true);
                ws.setUserAgentString(InstaApi.UA);
                w.setWebViewClient(new WebViewClient() {
                    private void check(String u) {
                        if (u == null) return;
                        String r = InstaApi.unwrapNext(u);
                        if (InstaApi.looksResolved(r)) {
                            result[0] = r;
                            latch.countDown();
                        }
                    }
                    @Override public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail d) {
                        latch.countDown();
                        return true;
                    }
                    @Override public void onPageStarted(WebView v, String u, android.graphics.Bitmap f) { check(u); }
                    @Override public void doUpdateVisitedHistory(WebView v, String u, boolean reload) { check(u); }
                    @Override public void onPageFinished(WebView v, String u) { check(u); }
                });
                w.loadUrl(shareUrl);
            }
        });
        try {
            latch.await(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (holder[0] != null) {
                    holder[0].stopLoading();
                    holder[0].destroy();
                }
            }
        });
        return result[0];
    }

    private String stateJson() {
        try {
            return new JSONObject()
                    .put("loggedIn", api.isLoggedIn())
                    .put("username", api.username())
                    .put("expired", InstaApi.expired)
                    .toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    private void toastMsg(final String m) {
        runOnUiThread(new Runnable() {
            @Override public void run() { Toast.makeText(MainActivity.this, m, Toast.LENGTH_SHORT).show(); }
        });
    }

    private boolean jsAlive() {
        return web != null && !isDestroyed() && !isFinishing();
    }

    private static final Object ORPHAN_LOCK = new Object();

    /** A download finished while the page was gone (app closed): remember it so the history gets it on the next start. */
    private void storeOrphan(String uri, boolean video, String thumb, JSONObject meta) {
        try {
            synchronized (ORPHAN_LOCK) {
                android.content.SharedPreferences p = getSharedPreferences("orphans", MODE_PRIVATE);
                JSONArray a = new JSONArray(p.getString("list", "[]"));
                JSONObject o = new JSONObject();
                o.put("u", uri);
                o.put("k", video ? "video" : "image");
                if (thumb != null && !thumb.isEmpty()) o.put("t", thumb);
                if (meta != null) o.put("m", meta);
                a.put(o);
                while (a.length() > 60) a.remove(0);
                p.edit().putString("list", a.toString()).apply();
            }
        } catch (Exception ignored) { }
    }

    private void callJs(final String fn, final String... args) {
        StringBuilder sb = new StringBuilder("window.").append(fn).append("&&window.").append(fn).append("(");
        for (int i = 0; i < args.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(JSONObject.quote(args[i] == null ? "" : args[i]));
        }
        sb.append(")");
        final String js = sb.toString();
        runOnUiThread(new Runnable() {
            @Override public void run() {
                try {
                    if (web != null && !isDestroyed()) web.evaluateJavascript(js, null);
                } catch (Exception ignored) { }
            }
        });
    }

    /** Files this app saved live in the media store; refuse any other content:// address coming from the page. */
    private static boolean mediaUri(String u) {
        return u != null && u.startsWith("content://media/");
    }

    private static String err(String code, String msg) {
        try {
            return new JSONObject().put("ok", false).put("code", code).put("error", msg).toString();
        } catch (Exception e) {
            return "{\"ok\":false}";
        }
    }

    // ------------------------------------------------------------------ JS bridge

    private class Bridge {

        @JavascriptInterface
        public String getState() { return stateJson(); }

        @JavascriptInterface
        public String pendingShared() {
            String s = pendingShared;
            pendingShared = "";
            return s;
        }

        @JavascriptInterface
        public void login() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    startActivityForResult(new Intent(MainActivity.this, LoginActivity.class), REQ_LOGIN);
                }
            });
        }

        @JavascriptInterface
        public void logout() {
            api.clearSession();
            android.webkit.CookieManager.getInstance().removeAllCookies(null);
            callJs("__state", stateJson());
        }

        @JavascriptInterface
        public int getConcurrency() { return settings.getInt("concurrency", 2); }

        @JavascriptInterface
        public void setConcurrency(int n) {
            n = Math.max(1, Math.min(5, n));
            settings.edit().putInt("concurrency", n).apply();
            ThreadPoolExecutor old = dlPool;
            dlPool = newPool(n);
            old.shutdown();
        }

        @JavascriptInterface
        public String getVersion() {
            try {
                return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public boolean getIntro() { return settings.getBoolean("intro", true); }

        @JavascriptInterface
        public void setIntro(boolean on) { settings.edit().putBoolean("intro", on).apply(); }

        @JavascriptInterface
        public void resolve(final String reqId, final String input) {
            apiPool.execute(new Runnable() {
                @Override public void run() {
                    String out;
                    try {
                        String in = input;
                        if (in != null && in.contains("/share/")) {
                            java.util.regex.Matcher sm = java.util.regex.Pattern
                                    .compile("https?://[^\\s]*instagram\\.com/share/[^\\s]+").matcher(in);
                            if (sm.find()) {
                                String resolved = resolveShareWithWebView(sm.group());
                                if (resolved != null) in = resolved;
                            }
                        }
                        JSONObject d = api.resolve(in);
                        out = new JSONObject().put("ok", true).put("data", d).toString();
                    } catch (InstaApi.ApiException e) {
                        out = err(e.code, e.getMessage());
                        if ("expired".equals(e.code)) callJs("__state", stateJson());
                    } catch (java.io.IOException e) {
                        out = err("network", "Network error. Check your internet / VPN");
                    } catch (Throwable e) {
                        CrashLog.store(MainActivity.this, "resolve(" + input + ")\n" + CrashLog.trace(e));
                        out = err("generic", String.valueOf(e));
                    }
                    callJs("__res", reqId, out);
                }
            });
        }

        /** items: [{id,url,name,kind}] */
        @JavascriptInterface
        public void download(String itemsJson) {
            final java.util.List<JSONObject> list = new java.util.ArrayList<>();
            try {
                JSONArray arr = new JSONArray(itemsJson);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject it = arr.getJSONObject(i);
                    it.getString("id"); it.getString("url"); it.getString("name"); // must exist
                    list.add(it);
                }
            } catch (Exception e) {
                toast("Couldn't start the download");
                return;
            }
            if (list.isEmpty()) return;
            DlService.add(getApplicationContext(), list.size());
            for (final JSONObject it : list) {
                final String id = it.optString("id");
                callJs("__dl", id, "queued", "");
                try {
                    dlPool.execute(new Runnable() {
                        @Override public void run() {
                            callJs("__dl", id, "start", "");
                            try {
                                boolean vid = "video".equals(it.optString("kind"));
                                String saved = Downloader.save(MainActivity.this, it.getString("url"),
                                        it.getString("name"), vid, it.optString("sub", ""));
                                boolean alive = jsAlive();
                                callJs("__dl", id, "done", saved == null ? "" : saved);
                                if (saved != null && !saved.isEmpty()) {
                                    JSONObject info = Downloader.inspect(MainActivity.this, saved, vid);
                                    callJs("__fileinfo", id, info.toString());
                                    if (!alive || !jsAlive()) storeOrphan(saved, vid, info.optString("t"), it.optJSONObject("m"));
                                }
                                DlService.report(getApplicationContext(), true);
                            } catch (Throwable e) {
                                callJs("__dl", id, "error", String.valueOf(e.getMessage()));
                                DlService.report(getApplicationContext(), false);
                            }
                        }
                    });
                } catch (java.util.concurrent.RejectedExecutionException e) {
                    callJs("__dl", id, "error", "busy, try again");
                    DlService.report(getApplicationContext(), false);
                }
            }
        }

        /** Files that finished downloading while the app was closed (see storeOrphan). */
        @JavascriptInterface
        public String takeOrphans() {
            synchronized (ORPHAN_LOCK) {
                android.content.SharedPreferences p = getSharedPreferences("orphans", MODE_PRIVATE);
                String s = p.getString("list", "[]");
                p.edit().remove("list").apply();
                return s;
            }
        }

        @JavascriptInterface
        public void copy(String text) {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                lastClip = text;
                cm.setPrimaryClip(ClipData.newPlainText("link", text));
            }
        }

        @JavascriptInterface
        public void toast(final String msg) {
            runOnUiThread(new Runnable() {
                @Override public void run() { Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show(); }
            });
        }

        @JavascriptInterface
        public void share(String text) {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_TEXT, text);
            startActivity(Intent.createChooser(i, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }

        @JavascriptInterface
        public void openUrl(String url) {
            if (url == null || !url.startsWith("https://")) return;
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception ignored) { }
        }

        /** Shows a downloaded file (content:// uri) in the gallery / video player. */
        @JavascriptInterface
        public void openFile(final String uri, final String kind) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        if (!mediaUri(uri)) throw new IllegalArgumentException();
                        Uri u = Uri.parse(uri);
                        Intent i = new Intent(Intent.ACTION_VIEW);
                        i.setDataAndType(u, "video".equals(kind) ? "video/*" : "image/*");
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(i);
                    } catch (Exception e) {
                        toast("File not found (maybe deleted)");
                    }
                }
            });
        }

        /** Opens the Instagram web page inside the app (with a "Grab this" button). */
        @JavascriptInterface
        public void browse(final String url) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    Intent i = new Intent(MainActivity.this, BrowserActivity.class);
                    i.putExtra("url", url);
                    startActivityForResult(i, REQ_BROWSE);
                }
            });
        }

        @JavascriptInterface
        public String getCrash() { return CrashLog.last(MainActivity.this); }

        @JavascriptInterface
        public void clearCrash() { CrashLog.clear(MainActivity.this); }

        @JavascriptInterface
        public void setQuality(int q) { InstaApi.quality = Math.max(0, Math.min(2, q)); settings.edit().putInt("quality", InstaApi.quality).apply(); }

        @JavascriptInterface
        public int getQuality() { return InstaApi.quality; }

        @JavascriptInterface
        public void setAppLock(boolean on) { settings.edit().putBoolean("applock", on).apply(); }

        @JavascriptInterface
        public boolean getAppLock() { return settings.getBoolean("applock", false); }

        /** Deletes files this app saved (content:// uris). Returns how many were removed. */
        @JavascriptInterface
        public int deleteFiles(String urisJson) {
            int n = 0;
            try {
                JSONArray a = new JSONArray(urisJson);
                for (int i = 0; i < a.length(); i++) {
                    try {
                        if (!mediaUri(a.getString(i))) continue;
                        if (getContentResolver().delete(Uri.parse(a.getString(i)), null, null) > 0) n++;
                    } catch (Exception ignored) { }
                }
            } catch (Exception ignored) { }
            return n;
        }

        @JavascriptInterface
        public void shareFile(final String uri, final String kind) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        if (!mediaUri(uri)) throw new IllegalArgumentException();
                        Intent i = new Intent(Intent.ACTION_SEND);
                        i.setType("video".equals(kind) ? "video/*" : "image/*");
                        i.putExtra(Intent.EXTRA_STREAM, Uri.parse(uri));
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(Intent.createChooser(i, "Share"));
                    } catch (Exception e) {
                        toast("File not found (maybe deleted)");
                    }
                }
            });
        }

        /** Saves only the sound of a downloaded video as .m4a in Music/Grabbit. */
        @JavascriptInterface
        public void extractAudio(final String uri, final String name) {
            apiPool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        if (!mediaUri(uri)) throw new IllegalArgumentException("not a saved video");
                        String u = Downloader.extractAudio(MainActivity.this, uri, name);
                        toastMsg(u.isEmpty() ? "Couldn't save the audio" : "Audio saved to Music/Grabbit");
                    } catch (Exception e) {
                        toastMsg("Audio: " + e.getMessage());
                    }
                }
            });
        }

        /** items: [{id,url}] -> callback __sizes({id: bytes}) */
        @JavascriptInterface
        public void headSizes(final String itemsJson) {
            apiPool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        JSONArray a = new JSONArray(itemsJson);
                        JSONObject out = new JSONObject();
                        for (int i = 0; i < a.length() && i < 40; i++) {
                            JSONObject it = a.getJSONObject(i);
                            long sz = Downloader.remoteSize(it.getString("url"));
                            if (sz > 0) out.put(it.getString("id"), sz);
                        }
                        callJs("__sizes", out.toString());
                    } catch (Exception ignored) { }
                }
            });
        }

        @JavascriptInterface
        public void saveCaption(final String name, final String text) {
            apiPool.execute(new Runnable() {
                @Override public void run() {
                    try { Downloader.saveText(MainActivity.this, name, text); } catch (Exception ignored) { }
                }
            });
        }

        @JavascriptInterface
        public void exportHistory(final String json, final String fileName) {
            pendingExport = json == null ? "" : json;
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("application/json");
                    i.putExtra(Intent.EXTRA_TITLE, fileName);
                    startActivityForResult(i, REQ_EXPORT);
                }
            });
        }

        @JavascriptInterface
        public void importHistory() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    startActivityForResult(i, REQ_IMPORT);
                }
            });
        }

        @JavascriptInterface
        public void openGallery() {
            try {
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setType("image/*");
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Exception e) {
                toast("Pictures/Grabbit  ·  Movies/Grabbit");
            }
        }

        @JavascriptInterface
        public void ready() {
            lastClip = "";
            runOnUiThread(new Runnable() {
                @Override public void run() { pushClip(); }
            });
            if (!pendingShared.isEmpty()) {
                callJs("__shared", pendingShared);
                pendingShared = "";
            }
        }
    }
}
