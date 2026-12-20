package com.grabbit.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Talks to Instagram's web API using the session cookies obtained from the in-app login.
 * Everything is read-only: it only fetches media the logged-in account is allowed to see.
 */
public class InstaApi {

    public static class ApiException extends Exception {
        public final String code;
        public ApiException(String code, String msg) { super(msg); this.code = code; }
    }

    static final String UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/124.0.0.0 Mobile Safari/537.36";
    private static final String APP_ID = "936619743392459";
    private static final String ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    private static final String BASE = "https://www.instagram.com";

    // Error codes (the UI translates them). The text is an English fallback.
    private static ApiException E(String code, String msg) { return new ApiException(code, msg); }
    private static final ApiException NEED_LOGIN = E("login", "Log in to Instagram to download this content");
    private static final ApiException NOT_FOUND = E("notfound", "Content not found. It may be deleted, or the account is private and you don't follow it");
    private static final ApiException RATE = E("rate", "Instagram is limiting requests. Try again in a few minutes");
    private static final ApiException BAD_LINK = E("badlink", "This Instagram link wasn't recognized");

    // ---- account safety: slow, polite, and it stops by itself when Instagram pushes back ----
    private static final Object LOCK = new Object();
    private static final java.util.ArrayDeque<Long> HOURLY = new java.util.ArrayDeque<>();
    private static final java.util.Random RNG = new java.util.Random();
    private static long lastAuthedCall = 0;
    private static long cooldownUntil = 0;
    private static final int MAX_AUTHED_PER_HOUR = 60;
    private static final long COOLDOWN_MS = 15L * 60 * 1000;

    private static void gate(boolean authed) throws ApiException {
        long wait;
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            if (authed && now < cooldownUntil) {
                throw E("cooldown", "Paused for " + ((cooldownUntil - now) / 60000 + 1)
                        + " min to protect your account after Instagram asked to slow down");
            }
            if (!authed) return;
            while (!HOURLY.isEmpty() && now - HOURLY.peekFirst() > 3600000L) HOURLY.pollFirst();
            if (HOURLY.size() >= MAX_AUTHED_PER_HOUR) {
                throw E("limit", "Hourly safety limit reached. Wait a little before the next request");
            }
            HOURLY.addLast(now);
            long slot = Math.max(now, lastAuthedCall + 1200 + RNG.nextInt(1500));
            lastAuthedCall = slot;
            wait = slot - now;
        }
        if (wait > 0) {
            try { Thread.sleep(wait); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    /** Short trace of the last anonymous request, shown in error details so problems can be diagnosed. */
    private static volatile String lastDebug = "";
    /** Set by MainActivity when the hidden browser found nothing: final path, title, first words. */
    public static volatile String webInfo = "";
    /** true after Instagram refused the saved login (the page then offers to log in again) */
    public static volatile boolean expired = false;

    private static String shortUrl(String u) {
        if (u == null) return "";
        u = u.replaceFirst("^https?://(www\\.)?", "");
        return u.length() > 70 ? u.substring(0, 70) + "…" : u;
    }

    /** logged-out redirect  /accounts/login/?next=%2Freel%2FABC%2F  ->  https://www.instagram.com/reel/ABC/ */
    static String unwrapNext(String url) {
        try {
            int n = url.indexOf("next=");
            if (n > 0 && url.contains("accounts/login")) {
                String nx = URLDecoder.decode(url.substring(n + 5).split("&")[0], "UTF-8");
                if (nx.startsWith("/")) return BASE + nx;
            }
        } catch (Exception ignored) { }
        return url;
    }

    static boolean looksResolved(String url) {
        if (url == null) return false;
        String p = url.replaceFirst("^https?://[^/]+", "");
        return p.startsWith("/p/") || p.startsWith("/reel/") || p.startsWith("/reels/")
                || p.startsWith("/tv/") || p.startsWith("/stories/") || p.matches("^/[^/]+/(p|reel)/.*");
    }

    private static void startCooldown() {
        synchronized (LOCK) { cooldownUntil = System.currentTimeMillis() + COOLDOWN_MS; }
    }

    private final SharedPreferences prefs;
    private static String cookieCache = null;
    private static final Map<String, String> USER_ID_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    public InstaApi(Context ctx) {
        prefs = ctx.getSharedPreferences("session", Context.MODE_PRIVATE);
        if (prefs.contains("cookies")) prefs.edit().remove("cookies").apply(); // old plaintext storage
    }

    // ------------------------------------------------------------------ session (encrypted)

    public synchronized String cookies() {
        if (cookieCache == null) {
            String enc = prefs.getString("cookies_enc", "");
            cookieCache = enc.isEmpty() ? "" : SecureStore.decrypt(enc);
        }
        return cookieCache;
    }

    public boolean isLoggedIn() {
        String c = cookies();
        return c.contains("sessionid=") && c.contains("ds_user_id=");
    }

    public String username() { return prefs.getString("username", ""); }

    public synchronized void saveSession(String cookies, String username) {
        String enc = SecureStore.encrypt(cookies);
        if (enc.isEmpty()) { cookieCache = ""; return; } // can't store safely -> don't store
        prefs.edit().putString("cookies_enc", enc).putString("username", username).apply();
        cookieCache = cookies;
        expired = false;
    }

    public synchronized void clearSession() {
        prefs.edit().clear().apply();
        cookieCache = "";
        expired = false;
    }

    private static String cookieValue(String cookies, String name) {
        for (String part : cookies.split(";")) {
            String p = part.trim();
            if (p.startsWith(name + "=")) return p.substring(name.length() + 1);
        }
        return null;
    }

    /** Best-effort lookup of the logged-in username. */
    public String fetchUsername(String userId) {
        try {
            JSONObject r = get("/api/v1/users/" + userId + "/info/");
            JSONObject u = r.optJSONObject("user");
            if (u != null) return u.optString("username", "");
        } catch (Exception ignored) { }
        return "";
    }

    // ------------------------------------------------------------------ http

    private static String readAll(InputStream is) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
        is.close();
        return bo.toString("UTF-8");
    }

    /** Result of a request: body text + final URL after redirects. */
    private static class Resp { int code; String body; String finalUrl; }

    private Resp request(String urlStr, boolean useCookies, boolean apiHeaders) throws IOException, ApiException {
        return request(urlStr, useCookies, apiHeaders, UA);
    }

    private Resp request(String urlStr, boolean useCookies, boolean apiHeaders, String ua) throws IOException, ApiException {
        return request(urlStr, useCookies, apiHeaders, ua, true);
    }

    private Resp request(String urlStr, boolean useCookies, boolean apiHeaders, String ua, boolean jar) throws IOException, ApiException {
        return request(urlStr, useCookies, apiHeaders, ua, jar, 0);
    }

    private Resp request(String urlStr, boolean useCookies, boolean apiHeaders, String ua, boolean jar, int depth) throws IOException, ApiException {
        boolean authed = useCookies && isLoggedIn();
        gate(authed);
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(25000);
        c.setInstanceFollowRedirects(!authed); // with the account we follow redirects ourselves (see below)
        c.setRequestProperty("User-Agent", ua);
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
        if (apiHeaders) {
            c.setRequestProperty("X-IG-App-ID", APP_ID);
            c.setRequestProperty("X-ASBD-ID", "129477");
            c.setRequestProperty("X-IG-WWW-Claim", "0");
            c.setRequestProperty("X-Requested-With", "XMLHttpRequest");
            c.setRequestProperty("Accept", "*/*");
            c.setRequestProperty("Referer", BASE + "/");
        } else {
            c.setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*;q=0.8");
        }
        if (!authed && jar) {
            String aj = anonCookies();
            if (!aj.isEmpty()) c.setRequestProperty("Cookie", aj);
        }
        if (authed) {
            String ck = cookies();
            c.setRequestProperty("Cookie", ck);
            String t = cookieValue(ck, "csrftoken");
            if (t != null) c.setRequestProperty("X-CSRFToken", t);
        }
        try {
            Resp r = new Resp();
            r.code = c.getResponseCode();
            if (authed && r.code >= 300 && r.code < 400) {
                String loc = c.getHeaderField("Location");
                if (loc != null && depth < 4) {
                    URL nu = new URL(c.getURL(), loc);
                    String h = nu.getHost();
                    if (!"https".equals(nu.getProtocol()) || h == null
                            || !(h.equals("instagram.com") || h.endsWith(".instagram.com"))) {
                        throw E("http", "Blocked a redirect away from Instagram");
                    }
                    c.disconnect();
                    return request(nu.toString(), useCookies, apiHeaders, ua, jar, depth + 1);
                }
            }
            r.finalUrl = c.getURL().toString();
            InputStream is = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            r.body = is == null ? "" : readAll(is);
            if (!authed) lastDebug = "HTTP " + r.code + " " + shortUrl(r.finalUrl);
            if (r.code == 429) {
                if (authed) startCooldown();
                throw RATE;
            }
            if (authed && (r.body.contains("checkpoint_required") || r.body.contains("\"spam\":true")
                    || r.body.contains("Please wait a few minutes"))) {
                startCooldown();
                throw E("cooldown", "Instagram asked to slow down or verify your account. Open the Instagram app and confirm it's you, then wait ~15 minutes");
            }
            return r;
        } finally {
            c.disconnect();
        }
    }

    private JSONObject get(String path) throws IOException, ApiException {
        boolean wasLoggedIn = isLoggedIn();
        Resp r = request(BASE + path, true, true);
        if (r.code == 404) throw NOT_FOUND;
        if (wasLoggedIn && (r.code == 401 || r.body.contains("login_required") || r.body.contains("\"require_login\":true"))) {
            expired = true;
            throw E("expired", "Your Instagram login has expired. Log in again");
        }
        if (r.code == 401 || r.code == 403 || r.body.contains("login_required")) throw NEED_LOGIN;
        if (r.code >= 400) throw E("http", "Instagram error (" + r.code + ")");
        try {
            JSONObject o = new JSONObject(r.body);
            if ("fail".equals(o.optString("status")) && o.has("message")) {
                String m = o.optString("message");
                if (m.contains("login")) throw NEED_LOGIN;
                throw E("http", m);
            }
            return o;
        } catch (JSONException e) {
            throw NEED_LOGIN; // HTML instead of JSON = not logged in / blocked
        }
    }

    // ------------------------------------------------------------------ resolve

    private static final Pattern URL_IN_TEXT =
            Pattern.compile("(https?://)?(www\\.)?(instagram\\.com|instagr\\.am)/[^\\s]+", Pattern.CASE_INSENSITIVE);

    private static String sanitize(String in) {
        if (in == null) return "";
        return in.replaceAll("[\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]", "").trim();
    }

    /** Entry point: link / username / ig:// pseudo link  ->  JSON describing downloadable items. */
    public JSONObject resolve(String input) throws Exception {
        String s = sanitize(input);
        if (s.isEmpty()) throw BAD_LINK;

        if (s.startsWith("ig://")) {
            String rest = s.substring(5);
            int i = rest.indexOf('/');
            if (i < 0) throw BAD_LINK;
            String kind = rest.substring(0, i);
            String val = rest.substring(i + 1);
            switch (kind) {
                case "stories": return userStories(val, null);
                case "highlights": return userHighlights(val);
                case "highlight": return highlightItems(val);
                case "profile": return profile(val);
                case "posts": return morePosts(val);
                default: throw BAD_LINK;
            }
        }

        Matcher m = URL_IN_TEXT.matcher(s);
        String url;
        if (m.find()) {
            url = m.group().replaceAll("[)\\]}>.,;:!?\"'\u060C\u061B\u00BB]+$", "");
            if (!url.startsWith("http")) url = "https://" + url;
        } else if (s.matches("@?[A-Za-z0-9._]{1,30}")) {
            return profile(s.replace("@", ""));
        } else {
            throw BAD_LINK;
        }

        // strip query/fragment
        String clean = url;
        int q = clean.indexOf('?'); if (q > 0) clean = clean.substring(0, q);
        int h = clean.indexOf('#'); if (h > 0) clean = clean.substring(0, h);
        String path = clean.replaceFirst("^https?://[^/]+", "");
        List<String> segs = new ArrayList<>();
        for (String x : path.split("/")) if (!x.isEmpty()) segs.add(x);
        if (segs.isEmpty()) throw BAD_LINK;

        // share links (instagram.com/share/p/XXXX, /share/reel/XXXX, /s/XXXX) -> follow the redirect (no account used)
        if (segs.get(0).equals("share") || segs.get(0).equals("s")) {
            return resolve(followShare(clean));
        }

        if (segs.get(0).equals("stories")) {
            if (segs.size() >= 3 && segs.get(1).equals("highlights")) return highlightItems("highlight:" + segs.get(2));
            if (segs.size() >= 2) return userStories(segs.get(1), segs.size() >= 3 ? segs.get(2) : null);
        }

        for (int i = 0; i < segs.size() - 1; i++) {
            String k = segs.get(i);
            if (k.equals("p") || k.equals("reel") || k.equals("reels") || k.equals("tv")) {
                return post(segs.get(i + 1));
            }
        }

        String first = segs.get(0);
        java.util.Set<String> notProfiles = new java.util.HashSet<>(java.util.Arrays.asList(
                "explore", "accounts", "direct", "reels", "reel", "p", "tv", "stories", "share", "s", "about",
                "legal", "privacy", "web", "developer", "directory", "challenge", "emails", "session", "oauth"));
        if (!notProfiles.contains(first.toLowerCase()) && first.matches("[A-Za-z0-9._]{1,30}")) return profile(first);
        throw BAD_LINK;
    }

    private String followShare(String shareUrl) throws Exception {
        Resp r = request(shareUrl, false, false);
        String f = unwrapNext(r.finalUrl);
        if (looksResolved(f)) return f;
        // fall back to the page's canonical / og:url tag
        Matcher cm = Pattern.compile("(?:rel=\"canonical\"\\s+href|property=\"og:url\"\\s+content)=\"([^\"]+)\"").matcher(r.body);
        if (cm.find()) {
            String c = unwrapNext(cm.group(1).replace("&amp;", "&"));
            if (looksResolved(c)) return c;
        }
        throw E("badlink", "share link not resolved: " + lastDebug);
    }

    // ------------------------------------------------------------------ posts / reels

    static String shortcodeToId(String code) {
        if (code.length() > 11) code = code.substring(0, 11);
        BigInteger id = BigInteger.ZERO;
        BigInteger b64 = BigInteger.valueOf(64);
        for (char ch : code.toCharArray()) {
            int idx = ALPHABET.indexOf(ch);
            if (idx < 0) idx = 0;
            id = id.multiply(b64).add(BigInteger.valueOf(idx));
        }
        return id.toString();
    }

    /** Lets the app run a hidden WebView (a real browser) to read a page. Set by MainActivity. */
    public interface WebScraper { String scrape(String url); }
    private static volatile WebScraper scraper;
    public static void setWebScraper(WebScraper s) { scraper = s; }

    /**
     * Public posts/reels are read WITHOUT any account first:
     *   1. Instagram's public embed page   2. the normal page    3. the page as a link-preview bot sees it (og: tags)
     *   4. a hidden browser that renders the embed page.
     * Only if all fail, and you are logged in, the account is used.
     */
    private JSONObject post(String code) throws Exception {
        try {
            JSONObject a = postAnonymous(code);
            if (a != null && a.getJSONArray("items").length() > 0) {
                if (!a.optBoolean("partial") || !isLoggedIn()) return a;
                // preview-only result may miss photos: with an account, ask for the complete post
                try {
                    return postApi(code);
                } catch (ApiException e) {
                    if (e.code.equals("cooldown") || e.code.equals("limit")) throw e;
                    return a;
                } catch (Exception e) {
                    return a;
                }
            }
        } catch (ApiException e) {
            if (e.code.equals("cooldown") || e.code.equals("limit")) throw e;
        } catch (IOException | JSONException ignored) { }
        if (!isLoggedIn()) {
            throw E("anon_failed", "anon: " + lastDebug);
        }
        return postApi(code);
    }

    private static final String BOT_UA = "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)";
    private static final String TW_UA = "Twitterbot/1.0";
    private static final String TG_UA = "TelegramBot (like TwitterBot)";
    private static final String WA_UA = "WhatsApp/2.23.20.0 A";
    private static final String APP_UA = "Instagram 300.0.0.29.110 Android (33/13; 420dpi; 1080x2400; samsung; SM-S918B; dm3q; qcom; en_US; 520000000)";

    // ---- anonymous cookies (mid / csrftoken ...): no account involved; helps pages load fully
    private static volatile String anonJar = "";
    private static volatile long anonJarAt = 0;
    private static String anonCookies() {
        long now = System.currentTimeMillis();
        if (now - anonJarAt < 30 * 60 * 1000L) return anonJar;
        anonJarAt = now;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(BASE + "/").openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(12000);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
            c.getResponseCode();
            java.util.List<String> sc = c.getHeaderFields().get("Set-Cookie");
            StringBuilder sb = new StringBuilder();
            if (sc != null) for (String h : sc) {
                String kv = h.split(";", 2)[0].trim();
                String name = kv.split("=", 2)[0];
                if (name.equals("mid") || name.equals("csrftoken") || name.equals("ig_did")
                        || name.equals("datr") || name.equals("ig_nrcb")) {
                    if (sb.length() > 0) sb.append("; ");
                    sb.append(kv);
                }
            }
            anonJar = sb.toString();
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
        return anonJar;
    }

    /** 0 = best, 1 = medium, 2 = small. Set from the app settings. */
    public static volatile int quality = 0;

    private static String flags(String h) {
        StringBuilder f = new StringBuilder("[");
        String[][] keys = {{"contextJSON", "ctx"}, {"xdt_shortcode_media", "xdt"}, {"shortcode_media", "sm"},
                {"video_versions", "vv"}, {"image_versions2", "iv"}, {"display_url", "du"},
                {"og:video", "ogv"}, {"og:image", "ogi"}, {"application/json", "sjs"},
                {"Log in", "LI"}, {"isn't available", "NA"}, {"Restricted", "RS"}, {"age", "AG"}};
        for (String[] k : keys) if (h.contains(k[0])) f.append(k[1]).append(' ');
        return f.append("]").toString();
    }

    private JSONObject postAnonymous(String code) throws Exception {
        String safe = code.length() > 11 ? code.substring(0, 11) : code;
        String[] pages = {BASE + "/p/" + safe + "/embed/captioned/", BASE + "/p/" + safe + "/", BASE + "/p/" + safe + "/",
                BASE + "/p/" + safe + "/", BASE + "/p/" + safe + "/", BASE + "/p/" + safe + "/",
                BASE + "/reel/" + safe + "/", BASE + "/p/" + safe + "/"};
        String[] uas = {UA, UA, BOT_UA, TW_UA, TG_UA, WA_UA, BOT_UA, APP_UA};
        StringBuilder dbg = new StringBuilder();
        JSONObject best = null; // incomplete result (link preview / screen scrape): keep looking for a full one
        boolean videoHint = false;
        final long t0 = System.currentTimeMillis();
        for (int k = 0; k < pages.length; k++) {
            if (System.currentTimeMillis() - t0 > 50000) { dbg.append("time-budget | "); break; }
            Resp r;
            try {
                if (k > 0) { try { Thread.sleep(350); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); } }
                r = request(pages[k], false, false, uas[k], k != 0);
            } catch (ApiException e) {
                dbg.append(k).append(':').append(e.code).append(" | ");
                if ("rate".equals(e.code)) break; // Instagram is throttling this connection: stop hammering it
                continue;
            } catch (IOException e) {
                dbg.append(k).append(":io | ");
                continue;
            }
            boolean login = r.finalUrl.contains("/accounts/login");
            dbg.append(k).append(':').append(r.code).append(login ? "L" : "").append(" len=")
                    .append(r.body.length()).append(' ').append(flags(r.body)).append(" | ");
            if (r.code != 200 || login) continue;
            if (looksVideo(r.body)) videoHint = true;
            JSONObject out = fromHtml(r.body, safe);
            if (out != null) {
                if (!out.optBoolean("partial")) { lastDebug = dbg.toString(); return out; }
                best = better(best, out);
            }
        }
        // hidden browser: renders the embed page like Chrome and reads the real <video>/<img>
        WebScraper sc = scraper;
        if (sc != null) {
            String js = sc.scrape(BASE + "/p/" + safe + "/embed/captioned/");
            dbg.append("web:").append(js == null ? "none " + webInfo : "got");
            if (js != null) {
                JSONObject out = fromScrape(js, safe);
                if (out != null) best = better(best, out);
            }
        }
        // Only a small cropped link-preview picture was found: ask for the full-size first photo
        if (best != null && best.optBoolean("partial")) {
            try {
                JSONArray bi = best.getJSONArray("items");
                boolean coverOnly = bi.length() == 1 && "image".equals(bi.getJSONObject(0).optString("kind"));
                if (coverOnly && videoHint) {
                    // the post is a video but Instagram only gave its cover picture
                    best.put("videoCover", true);
                    dbg.append("vid:cover ");
                } else if (bi.length() == 1 && "image".equals(bi.getJSONObject(0).optString("kind"))) {
                    String full = mediaFull(safe);
                    if (full != null) {
                        bi.getJSONObject(0).put("url", full);
                        best.put("fullFirst", true);
                        dbg.append("full:ok ");
                    } else {
                        best.put("lowres", true);
                        dbg.append("full:no ");
                    }
                }
            } catch (Exception ignored) { }
        }
        lastDebug = dbg.toString();
        return best;
    }

    /** /p/CODE/media/?size=l redirects to the full-size first photo of public posts (when Instagram still allows it). */
    private static String mediaFull(String code) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(BASE + "/p/" + code + "/media/?size=l").openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(12000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", UA);
            int rc = c.getResponseCode();
            String ct = c.getContentType();
            String fu = c.getURL().toString();
            boolean cdn = fu.contains("cdninstagram.com") || fu.contains("fbcdn.net");
            if (rc == 200 && cdn && ct != null && ct.startsWith("image/")) return fu;
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
        return null;
    }

    private static JSONObject better(JSONObject a, JSONObject b) throws JSONException {
        if (a == null) return b;
        return score(b) > score(a) ? b : a;
    }

    /** More items win; then a real video beats a still cover; then an uncropped picture beats a square crop. */
    private static int score(JSONObject o) {
        try {
            JSONArray it = o.getJSONArray("items");
            int sc = it.length() * 100;
            for (int i = 0; i < it.length(); i++) {
                JSONObject x = it.getJSONObject(i);
                if ("video".equals(x.optString("kind"))) sc += 20;
                else if (!isCropUrl(x.optString("url"))) sc += 5;
            }
            return sc;
        } catch (Exception e) {
            return 0;
        }
    }

    /** Instagram marks cropped / tiny square renditions in the CDN link (stp=c0.80.640.640a…, s640x640, s150x150). */
    private static boolean isCropUrl(String u) {
        if (u == null) return false;
        int i = u.indexOf("stp=");
        if (i < 0) return false;
        int e = u.indexOf('&', i);
        String stp = e < 0 ? u.substring(i) : u.substring(i, e);
        return Pattern.compile("c\\d+\\.\\d+\\.\\d+\\.\\d+").matcher(stp).find()
                || Pattern.compile("s(\\d+)x\\1").matcher(stp).find();
    }

    private static boolean looksVideo(String h) {
        return h.contains("\"og:type\" content=\"video") || h.contains("\"is_video\":true")
                || h.contains("video_versions") || h.contains("\"video_url\"");
    }

    private JSONObject wrap(String owner, String ownerPic, String caption, JSONArray items, boolean video, String code) throws JSONException {
        JSONObject out = new JSONObject();
        out.put("type", video ? "reel" : "post");
        out.put("title", "@" + owner);
        out.put("owner", owner);
        out.put("ownerPic", ownerPic);
        out.put("caption", caption);
        out.put("items", items);
        out.put("anonymous", true);
        out.put("link", "https://www.instagram.com/p/" + code + "/");
        return out;
    }

    /** Result of the hidden-browser scrape: {"v":[videoUrls],"i":[imageUrls],"o":"username"} */
    private JSONObject fromScrape(String json, String code) {
        try {
            JSONObject o = new JSONObject(json);
            JSONArray v = o.optJSONArray("v");
            JSONArray im = o.optJSONArray("i");
            String owner = o.optString("o", "").trim().replace("@", "");
            if (owner.isEmpty()) owner = "instagram";
            String poster = (im != null && im.length() > 0) ? im.getString(0) : "";
            JSONArray items = new JSONArray();
            if (v != null && v.length() > 0) {
                for (int i = 0; i < v.length(); i++) {
                    String u = v.getString(i);
                    JSONObject it = new JSONObject();
                    it.put("id", owner + "_" + code + "_" + (i + 1));
                    it.put("kind", "video");
                    it.put("url", u);
                    it.put("thumb", poster.isEmpty() ? u : poster);
                    it.put("name", owner + "_" + code + "_" + (i + 1) + ".mp4");
                    items.put(it);
                }
            } else if (im != null) {
                for (int i = 0; i < im.length(); i++) {
                    String u = im.getString(i);
                    JSONObject it = new JSONObject();
                    it.put("id", owner + "_" + code + "_" + (i + 1));
                    it.put("kind", "image");
                    it.put("url", u);
                    it.put("thumb", u);
                    it.put("name", owner + "_" + code + "_" + (i + 1) + ".jpg");
                    items.put(it);
                }
            }
            if (items.length() == 0) return null;
            return wrap(owner, "", o.optString("c", "").trim(), items, v != null && v.length() > 0, code).put("partial", true);
        } catch (Exception e) {
            return null;
        }
    }

    /** Try every known layout inside a downloaded page. */
    private JSONObject fromHtml(String html, String code) {
        try {
            JSONObject media = null;
            for (JSONObject cand : jsonCandidates(html)) {
                media = findMedia(cand, code);
                if (media != null) break;
            }
            if (media != null) {
                JSONArray items = new JSONArray();
                String owner = "instagram", ownerPic = "", caption = "";
                boolean api = media.has("image_versions2") || media.has("video_versions") || media.has("carousel_media");
                JSONObject ow = media.optJSONObject("owner");
                if (ow == null) ow = media.optJSONObject("user");
                if (ow != null) {
                    owner = ow.optString("username", owner);
                    ownerPic = ow.optString("profile_pic_url", "");
                }
                if (api) {
                    JSONObject cp = media.optJSONObject("caption");
                    if (cp != null) caption = cp.optString("text", "");
                    collect(media, owner + "_" + code, items, new int[]{0});
                } else {
                    JSONObject cp = media.optJSONObject("edge_media_to_caption");
                    JSONArray ce = cp == null ? null : cp.optJSONArray("edges");
                    if (ce != null && ce.length() > 0) {
                        JSONObject n0 = ce.getJSONObject(0).optJSONObject("node");
                        if (n0 != null) caption = n0.optString("text", "");
                    }
                    collectGql(media, owner + "_" + code, items, new int[]{0});
                }
                if (items.length() > 0) {
                    boolean vid = false;
                    for (int i = 0; i < items.length(); i++) if ("video".equals(items.getJSONObject(i).optString("kind"))) vid = true;
                    return wrap(owner, ownerPic, caption, items, vid, code);
                }
            }
        } catch (Exception ignored) { }
        try {
            return fromOg(html, code);
        } catch (Exception e) {
            return null;
        }
    }

    // ---- JSON blocks inside a page -------------------------------------------------

    private static List<JSONObject> jsonCandidates(String html) {
        List<JSONObject> out = new ArrayList<>();
        // (a) embed layout: "contextJSON":"{...escaped json...}"
        try {
            int i = html.indexOf("\"contextJSON\"");
            if (i >= 0) {
                int q = html.indexOf('"', html.indexOf(':', i) + 1);
                if (q > 0) {
                    int j = q + 1;
                    int len = html.length();
                    while (j < len) {
                        char c = html.charAt(j);
                        if (c == '\\') j += 2;
                        else if (c == '"') break;
                        else j++;
                    }
                    String raw = html.substring(q + 1, Math.min(j, len));
                    String inner = new JSONObject("{\"v\":\"" + raw + "\"}").getString("v");
                    out.add(new JSONObject(inner));
                }
            }
        } catch (Exception ignored) { }
        // (b) older embed layout
        try {
            String key = "__additionalDataLoaded('extra',";
            int i = html.indexOf(key);
            if (i >= 0) {
                Object v = new org.json.JSONTokener(html.substring(i + key.length())).nextValue();
                if (v instanceof JSONObject) out.add((JSONObject) v);
            }
        } catch (Exception ignored) { }
        // (c) <script type="application/json"> data blocks of the normal page
        try {
            int pos = 0, count = 0;
            while (count < 60) {
                int s0 = html.indexOf("<script type=\"application/json\"", pos);
                if (s0 < 0) break;
                int gt = html.indexOf('>', s0);
                int end = html.indexOf("</script>", gt);
                if (gt < 0 || end < 0) break;
                String body = html.substring(gt + 1, end);
                pos = end + 9;
                count++;
                if (body.contains("video_versions") || body.contains("image_versions2")
                        || body.contains("display_url") || body.contains("shortcode_media")) {
                    try {
                        Object v = new org.json.JSONTokener(body).nextValue();
                        if (v instanceof JSONObject) out.add((JSONObject) v);
                    } catch (Exception ignored) { }
                }
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** Depth-first search for the media object that belongs to this shortcode. */
    private static JSONObject findMedia(Object node, String code) {
        JSONObject[] fallback = {null};
        JSONObject hit = dfs(node, code, fallback, 0);
        return hit != null ? hit : fallback[0];
    }

    private static JSONObject dfs(Object node, String code, JSONObject[] fallback, int depth) {
        if (depth > 40) return null;
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            for (String k : new String[]{"xdt_shortcode_media", "shortcode_media"}) {
                JSONObject sm = o.optJSONObject(k);
                if (sm != null) return sm;
            }
            boolean media = o.has("image_versions2") || o.has("video_versions") || o.has("carousel_media");
            if (media) {
                String c = o.optString("code", "");
                if (c.equals(code)) return o;
                if (c.isEmpty() && fallback[0] == null && (o.has("pk") || o.has("id"))) fallback[0] = o;
            }
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                Object ch = o.opt(it.next());
                if (ch instanceof JSONObject || ch instanceof JSONArray) {
                    JSONObject r = dfs(ch, code, fallback, depth + 1);
                    if (r != null) return r;
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) {
                Object ch = a.opt(i);
                if (ch instanceof JSONObject || ch instanceof JSONArray) {
                    JSONObject r = dfs(ch, code, fallback, depth + 1);
                    if (r != null) return r;
                }
            }
        }
        return null;
    }

    // ---- link-preview (Open Graph) fallback -----------------------------------------

    private static String unescapeHtml(String s) {
        return s.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&#x27;", "'")
                .replace("&#x2F;", "/").replace("&lt;", "<").replace("&gt;", ">");
    }

    private static String metaContent(String html, String prop) {
        Matcher m = Pattern.compile("<meta\\s+[^>]*>").matcher(html);
        while (m.find()) {
            String tag = m.group();
            if (tag.contains("\"" + prop + "\"") || tag.contains("'" + prop + "'")) {
                Matcher c = Pattern.compile("content=(?:\"([^\"]*)\"|'([^']*)')").matcher(tag);
                if (c.find()) return unescapeHtml(c.group(1) != null ? c.group(1) : c.group(2));
            }
        }
        return "";
    }

    /** og:title looks like  Name on Instagram: "caption"  ; og:description like  12 likes - user on date: "caption" */
    private static String ogCaption(String title, String desc) {
        for (String src : new String[]{title, desc}) {
            if (src == null) continue;
            Matcher m = Pattern.compile("(?s):\\s*[\"\u201C](.*)[\"\u201D]\\.?\\s*$").matcher(src);
            if (m.find()) return m.group(1).trim();
        }
        return "";
    }

    private JSONObject fromOg(String html, String code) throws JSONException {
        String video = metaContent(html, "og:video:secure_url");
        if (video.isEmpty()) video = metaContent(html, "og:video");
        String image = metaContent(html, "og:image");
        if (video.isEmpty() && image.isEmpty()) return null;
        String title = metaContent(html, "og:title");
        String owner = "instagram";
        Matcher t = Pattern.compile("^(.*?)\\s+on Instagram").matcher(title);
        if (t.find() && !t.group(1).trim().isEmpty()) owner = t.group(1).trim().replace(" ", "_");
        JSONArray items = new JSONArray();
        JSONObject it = new JSONObject();
        boolean isVideo = !video.isEmpty();
        it.put("id", owner + "_" + code + "_1");
        it.put("kind", isVideo ? "video" : "image");
        it.put("url", isVideo ? video : image);
        it.put("thumb", image.isEmpty() ? video : image);
        it.put("name", owner + "_" + code + "_1" + (isVideo ? ".mp4" : ".jpg"));
        items.put(it);
        return wrap(owner, "", ogCaption(title, metaContent(html, "og:description")), items, isVideo, code).put("partial", true);
    }

    private void collectGql(JSONObject node, String base, JSONArray out, int[] n) throws JSONException {
        JSONObject side = node.optJSONObject("edge_sidecar_to_children");
        if (side != null) {
            JSONArray edges = side.optJSONArray("edges");
            if (edges != null) {
                for (int i = 0; i < edges.length(); i++) {
                    JSONObject child = edges.getJSONObject(i).optJSONObject("node");
                    if (child != null) {
                        if (!child.has("taken_at_timestamp") && node.has("taken_at_timestamp")) {
                            child.put("taken_at_timestamp", node.optLong("taken_at_timestamp"));
                        }
                        collectGql(child, base, out, n);
                    }
                }
                return;
            }
        }
        String video = node.optBoolean("is_video") ? node.optString("video_url", "") : "";
        String img = node.optString("display_url", "");
        String url = !video.isEmpty() ? video : img;
        if (url.isEmpty()) return;
        String small = node.optString("thumbnail_src", "");
        n[0]++;
        JSONObject o = new JSONObject();
        o.put("id", base + "_" + n[0]);
        o.put("kind", !video.isEmpty() ? "video" : "image");
        o.put("url", url);
        o.put("thumb", !small.isEmpty() ? small : (img.isEmpty() ? url : img));
        o.put("name", base + "_" + n[0] + (!video.isEmpty() ? ".mp4" : ".jpg"));
        long gts = node.optLong("taken_at_timestamp");
        if (gts > 0) o.put("ts", gts);
        out.put(o);
    }

    private JSONObject postApi(String code) throws Exception {
        JSONObject r = get("/api/v1/media/" + shortcodeToId(code) + "/info/");
        JSONArray arr = r.optJSONArray("items");
        if (arr == null || arr.length() == 0) throw NOT_FOUND;
        JSONObject media = arr.getJSONObject(0);

        String owner = ownerOf(media, "instagram");
        JSONArray items = new JSONArray();
        collect(media, owner + "_" + code, items, new int[]{0});

        JSONObject out = new JSONObject();
        out.put("type", media.optInt("media_type") == 2 ? "reel" : "post");
        out.put("title", "@" + owner);
        out.put("owner", owner);
        out.put("ownerPic", ownerPic(media));
        JSONObject cap = media.optJSONObject("caption");
        out.put("caption", cap == null ? "" : cap.optString("text", ""));
        out.put("items", items);
        out.put("link", "https://www.instagram.com/p/" + code + "/");
        return out;
    }

    private static String ownerOf(JSONObject media, String fallback) {
        JSONObject u = media.optJSONObject("user");
        if (u == null) u = media.optJSONObject("owner");
        return u == null ? fallback : u.optString("username", fallback);
    }

    private static String ownerPic(JSONObject media) {
        JSONObject u = media.optJSONObject("user");
        return u == null ? "" : u.optString("profile_pic_url", "");
    }

    private void collect(JSONObject media, String base, JSONArray out, int[] n) throws JSONException {
        JSONArray car = media.optJSONArray("carousel_media");
        if (car != null && car.length() > 0) {
            long ts0 = media.optLong("taken_at");
            for (int i = 0; i < car.length(); i++) {
                JSONObject ch = car.getJSONObject(i);
                if (!ch.has("taken_at") && ts0 > 0) ch.put("taken_at", ts0);
                collect(ch, base, out, n);
            }
            return;
        }
        n[0]++;
        JSONObject iv = media.optJSONObject("image_versions2");
        JSONArray vids = media.optJSONArray("video_versions");
        JSONObject o = new JSONObject();
        boolean video = vids != null && vids.length() > 0;
        String url = video ? pickVideo(vids) : pickImage(iv);
        if (url == null || url.isEmpty()) return;
        o.put("id", base + "_" + n[0]);
        o.put("kind", video ? "video" : "image");
        o.put("url", url);
        o.put("thumb", thumb(iv, url));
        o.put("name", base + "_" + n[0] + (video ? ".mp4" : ".jpg"));
        long ts = media.optLong("taken_at");
        if (ts > 0) o.put("ts", ts);
        out.put(o);
    }

    private static String pickVideo(JSONArray vids) {
        int n = vids.length();
        int idx = quality == 0 ? 0 : (quality == 1 ? n / 2 : n - 1);
        return vids.optJSONObject(Math.max(0, Math.min(n - 1, idx))).optString("url");
    }

    private static String pickImage(JSONObject iv) {
        if (quality == 0 || iv == null) return bestImage(iv);
        JSONArray c = iv.optJSONArray("candidates");
        if (c == null || c.length() == 0) return "";
        int target = quality == 1 ? 720 : 320;
        String pick = null;
        int bd = Integer.MAX_VALUE;
        for (int i = 0; i < c.length(); i++) {
            JSONObject x = c.optJSONObject(i);
            if (x == null) continue;
            int d = Math.abs(x.optInt("width") - target);
            if (d < bd) { bd = d; pick = x.optString("url"); }
        }
        return pick != null ? pick : bestImage(iv);
    }

    private static String bestImage(JSONObject iv) {
        if (iv == null) return "";
        JSONArray c = iv.optJSONArray("candidates");
        if (c == null || c.length() == 0) return "";
        JSONObject best = null;
        int bw = -1;
        for (int i = 0; i < c.length(); i++) {
            JSONObject x = c.optJSONObject(i);
            if (x != null && x.optInt("width") > bw) { bw = x.optInt("width"); best = x; }
        }
        return best == null ? "" : best.optString("url");
    }

    private static String thumb(JSONObject iv, String fallback) {
        if (iv == null) return fallback;
        JSONArray c = iv.optJSONArray("candidates");
        if (c == null || c.length() == 0) return fallback;
        String pick = null;
        int pw = Integer.MAX_VALUE;
        for (int i = 0; i < c.length(); i++) {
            JSONObject x = c.optJSONObject(i);
            if (x == null) continue;
            int w = x.optInt("width");
            if (w >= 300 && w < pw) { pw = w; pick = x.optString("url"); }
        }
        return pick != null ? pick : bestImage(iv);
    }

    // ------------------------------------------------------------------ profile / stories / highlights

    private JSONObject webProfile(String username) throws Exception {
        JSONObject r = get("/api/v1/users/web_profile_info/?username=" + URLEncoder.encode(username, "UTF-8"));
        JSONObject data = r.optJSONObject("data");
        JSONObject user = data == null ? null : data.optJSONObject("user");
        if (user == null) throw NOT_FOUND;
        USER_ID_CACHE.put(username.toLowerCase(), user.optString("id"));
        return user;
    }

    private String userId(String username) throws Exception {
        String c = USER_ID_CACHE.get(username.toLowerCase());
        if (c != null && !c.isEmpty()) return c;
        return webProfile(username).optString("id");
    }

    private JSONObject profile(String username) throws Exception {
        JSONObject u = webProfile(username);
        String id = u.optString("id");
        String pic = u.optString("profile_pic_url_hd", u.optString("profile_pic_url"));
        boolean priv = u.optBoolean("is_private");
        // full-size picture (needs the account)
        if (isLoggedIn()) {
            try {
                JSONObject info = get("/api/v1/users/" + id + "/info/");
                JSONObject uu = info.optJSONObject("user");
                JSONObject hd = uu == null ? null : uu.optJSONObject("hd_profile_pic_url_info");
                if (hd != null && !hd.optString("url").isEmpty()) pic = hd.optString("url");
            } catch (ApiException e) {
                if (e.code.equals("cooldown") || e.code.equals("limit")) throw e;
            } catch (Exception ignored) { }
        }

        JSONArray items = new JSONArray();
        JSONObject it = new JSONObject();
        it.put("id", username + "_profile");
        it.put("kind", "image");
        it.put("url", pic);
        it.put("thumb", pic);
        it.put("label", "profile");
        it.put("name", username + "_profile.jpg");
        items.put(it);

        String next = "";
        boolean viaFeed = false;
        if (isLoggedIn() && !id.isEmpty()) {
            try {
                JSONObject f = get("/api/v1/feed/user/" + id + "/?count=12");
                next = appendFeed(f, username, items);
                viaFeed = true;
            } catch (ApiException e) {
                if (e.code.equals("cooldown") || e.code.equals("limit")) throw e;
            } catch (Exception ignored) { }
        }
        if (!viaFeed) {
            // first posts that come with the public profile data
            JSONObject tm = u.optJSONObject("edge_owner_to_timeline_media");
            JSONArray edges = tm == null ? null : tm.optJSONArray("edges");
            if (edges != null) {
                for (int i = 0; i < edges.length(); i++) {
                    JSONObject node = edges.getJSONObject(i).optJSONObject("node");
                    if (node != null) {
                        collectGql(node, username + "_" + node.optString("shortcode", String.valueOf(i)), items, new int[]{0});
                    }
                }
            }
        }

        JSONArray actions = new JSONArray();
        actions.put(new JSONObject().put("label", "stories").put("url", "ig://stories/" + username));
        actions.put(new JSONObject().put("label", "highlights").put("url", "ig://highlights/" + username));

        JSONObject out = new JSONObject();
        out.put("type", "profile");
        out.put("title", "@" + username);
        out.put("owner", username);
        out.put("ownerPic", pic);
        out.put("fullName", u.optString("full_name"));
        out.put("caption", u.optString("biography"));
        out.put("isPrivate", priv);
        out.put("loggedIn", isLoggedIn());
        JSONObject fb = u.optJSONObject("edge_followed_by");
        out.put("followers", fb == null ? 0 : fb.optInt("count"));
        out.put("items", items);
        out.put("next", next);
        out.put("actions", actions);
        out.put("link", "https://www.instagram.com/" + username + "/");
        return out;
    }

    private String appendFeed(JSONObject f, String username, JSONArray items) throws JSONException {
        JSONArray arr = f.optJSONArray("items");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject m = arr.getJSONObject(i);
                String code = m.optString("code", m.optString("pk", String.valueOf(i)));
                collect(m, username + "_" + code, items, new int[]{0});
            }
        }
        return f.optBoolean("more_available") ? f.optString("next_max_id", "") : "";
    }

    /** ig://posts/<username>/<cursor> : next page of a profile's posts (needs the account). */
    private JSONObject morePosts(String val) throws Exception {
        if (!isLoggedIn()) throw NEED_LOGIN;
        int i = val.indexOf('/');
        if (i < 0) throw BAD_LINK;
        String username = val.substring(0, i);
        String cursor = val.substring(i + 1);
        String uid = userId(username);
        JSONObject f = get("/api/v1/feed/user/" + uid + "/?count=12&max_id=" + URLEncoder.encode(cursor, "UTF-8"));
        JSONArray items = new JSONArray();
        String next = appendFeed(f, username, items);
        JSONObject out = new JSONObject();
        out.put("type", "posts");
        out.put("owner", username);
        out.put("items", items);
        out.put("next", next);
        return out;
    }

    private JSONObject reelItems(String reelId) throws Exception {
        JSONObject r = get("/api/v1/feed/reels_media/?reel_ids=" + URLEncoder.encode(reelId, "UTF-8"));
        JSONObject reel = null;
        JSONArray rm = r.optJSONArray("reels_media");
        if (rm != null && rm.length() > 0) reel = rm.getJSONObject(0);
        if (reel == null) {
            JSONObject reels = r.optJSONObject("reels");
            if (reels != null && reels.length() > 0) reel = reels.optJSONObject(reels.keys().next());
        }
        return reel;
    }

    private JSONObject userStories(String username, String onlyMediaId) throws Exception {
        if (!isLoggedIn()) throw NEED_LOGIN;
        String uid = userId(username);
        JSONObject reel = reelItems(uid);
        JSONArray src = reel == null ? null : reel.optJSONArray("items");
        if (src == null || src.length() == 0) throw E("nostory", "No active stories right now");

        JSONArray items = new JSONArray();
        int[] n = {0};
        for (int i = 0; i < src.length(); i++) {
            JSONObject st = src.getJSONObject(i);
            String pk = st.optString("pk", "");
            String id = st.optString("id", "");
            if (onlyMediaId != null && !onlyMediaId.equals(pk) && !id.startsWith(onlyMediaId + "_")) continue;
            collect(st, username + "_story_" + pk, items, n);
        }
        if (items.length() == 0 && onlyMediaId != null) {
            // requested story expired -> offer everything that is still up
            for (int i = 0; i < src.length(); i++) {
                JSONObject st = src.getJSONObject(i);
                collect(st, username + "_story_" + st.optString("pk"), items, n);
            }
        }
        JSONObject out = new JSONObject();
        out.put("type", "stories");
        out.put("title", "@" + username);
        out.put("owner", username);
        out.put("items", items);
        out.put("link", "https://www.instagram.com/stories/" + username + "/");
        return out;
    }

    private JSONObject userHighlights(String username) throws Exception {
        if (!isLoggedIn()) throw NEED_LOGIN;
        String uid = userId(username);
        JSONObject r = get("/api/v1/highlights/" + uid + "/highlights_tray/");
        JSONArray tray = r.optJSONArray("tray");
        if (tray == null || tray.length() == 0) throw E("nohl", "This account has no highlights");
        JSONArray items = new JSONArray();
        for (int i = 0; i < tray.length(); i++) {
            JSONObject t = tray.getJSONObject(i);
            JSONObject cover = t.optJSONObject("cover_media");
            String thumb = "";
            if (cover != null) {
                JSONObject cr = cover.optJSONObject("cropped_image_version");
                if (cr != null) thumb = cr.optString("url");
            }
            JSONObject o = new JSONObject();
            o.put("id", t.optString("id"));
            o.put("kind", "folder");
            o.put("thumb", thumb);
            o.put("label", t.optString("title"));
            o.put("next", "ig://highlight/" + t.optString("id"));
            items.put(o);
        }
        JSONObject out = new JSONObject();
        out.put("type", "highlights");
        out.put("title", "@" + username);
        out.put("owner", username);
        out.put("items", items);
        return out;
    }

    private JSONObject highlightItems(String id) throws Exception {
        if (!isLoggedIn()) throw NEED_LOGIN;
        if (!id.startsWith("highlight:")) id = "highlight:" + id;
        JSONObject reel = reelItems(id);
        JSONArray src = reel == null ? null : reel.optJSONArray("items");
        if (src == null || src.length() == 0) throw NOT_FOUND;
        JSONObject user = reel.optJSONObject("user");
        String owner = user == null ? "highlight" : user.optString("username", "highlight");
        String title = reel.optString("title", "");
        JSONArray items = new JSONArray();
        int[] n = {0};
        String safe = id.replace("highlight:", "");
        for (int i = 0; i < src.length(); i++) {
            collect(src.getJSONObject(i), owner + "_hl_" + safe + "_" + (i + 1), items, n);
        }
        JSONObject out = new JSONObject();
        out.put("type", "highlight");
        out.put("title", "@" + owner + (title.isEmpty() ? "" : " · " + title));
        out.put("owner", owner);
        out.put("items", items);
        return out;
    }
}
