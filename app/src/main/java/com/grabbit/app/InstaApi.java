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
            long wait = lastAuthedCall + 1200 + RNG.nextInt(1500) - now;
            if (wait > 0) {
                try { Thread.sleep(wait); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            lastAuthedCall = System.currentTimeMillis();
        }
    }

    /** Short trace of the last anonymous request, shown in error details so problems can be diagnosed. */
    private static volatile String lastDebug = "";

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
    private static final Map<String, String> USER_ID_CACHE = new HashMap<>();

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
    }

    public synchronized void clearSession() {
        prefs.edit().clear().apply();
        cookieCache = "";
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
        boolean authed = useCookies && isLoggedIn();
        gate(authed);
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(25000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", UA);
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
        if (authed) {
            String ck = cookies();
            c.setRequestProperty("Cookie", ck);
            String t = cookieValue(ck, "csrftoken");
            if (t != null) c.setRequestProperty("X-CSRFToken", t);
        }
        try {
            Resp r = new Resp();
            r.code = c.getResponseCode();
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
        Resp r = request(BASE + path, true, true);
        if (r.code == 404) throw NOT_FOUND;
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
                default: throw BAD_LINK;
            }
        }

        Matcher m = URL_IN_TEXT.matcher(s);
        String url;
        if (m.find()) {
            url = m.group();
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
        if (first.matches("[A-Za-z0-9._]{1,30}")) return profile(first);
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

    /**
     * Public posts/reels are read WITHOUT any account first (Instagram's public embed page).
     * Only if that fails, and you are logged in, the account is used.
     */
    private JSONObject post(String code) throws Exception {
        try {
            JSONObject a = postAnonymous(code);
            if (a != null && a.getJSONArray("items").length() > 0) return a;
        } catch (ApiException e) {
            if (e.code.equals("cooldown") || e.code.equals("limit")) throw e;
        } catch (IOException | JSONException ignored) { }
        if (!isLoggedIn()) {
            throw E("anon_failed", "anon: " + lastDebug);
        }
        return postApi(code);
    }

    private JSONObject postAnonymous(String code) throws Exception {
        String safe = code.length() > 11 ? code.substring(0, 11) : code;
        Resp r = request(BASE + "/p/" + safe + "/embed/captioned/", false, false);
        if (r.code != 200 || r.finalUrl.contains("/accounts/login")) return null;
        String html = r.body;

        JSONObject sm = embedMedia(html);
        lastDebug = lastDebug + " json=" + (sm != null ? "yes" : "no") + " len=" + html.length();
        JSONArray items = new JSONArray();
        String owner = "instagram";
        String caption = "";
        String ownerPic = "";
        boolean isVideo = false;

        if (sm != null) {
            JSONObject ow = sm.optJSONObject("owner");
            if (ow != null) {
                owner = ow.optString("username", owner);
                ownerPic = ow.optString("profile_pic_url", "");
            }
            JSONObject cp = sm.optJSONObject("edge_media_to_caption");
            JSONArray ce = cp == null ? null : cp.optJSONArray("edges");
            if (ce != null && ce.length() > 0) {
                JSONObject n0 = ce.getJSONObject(0).optJSONObject("node");
                if (n0 != null) caption = n0.optString("text", "");
            }
            isVideo = sm.optBoolean("is_video");
            collectGql(sm, owner + "_" + safe, items, new int[]{0});
        } else {
            // last resort: the page's <img> (works for single photos only)
            if (html.contains("EmbeddedMediaVideo") || html.contains("video_url")) return null;
            Matcher im = Pattern.compile("class=\"EmbeddedMediaImage\"[^>]*?src=\"([^\"]+)\"").matcher(html);
            if (!im.find()) return null;
            String u = im.group(1).replace("&amp;", "&");
            Matcher om = Pattern.compile("class=\"UsernameText\"[^>]*>([^<]+)<").matcher(html);
            if (om.find()) owner = om.group(1).trim();
            JSONObject o = new JSONObject();
            o.put("id", owner + "_" + safe + "_1");
            o.put("kind", "image");
            o.put("url", u);
            o.put("thumb", u);
            o.put("name", owner + "_" + safe + "_1.jpg");
            items.put(o);
        }
        if (items.length() == 0) return null;

        JSONObject out = new JSONObject();
        out.put("type", isVideo ? "reel" : "post");
        out.put("title", "@" + owner);
        out.put("owner", owner);
        out.put("ownerPic", ownerPic);
        out.put("caption", caption);
        out.put("items", items);
        out.put("anonymous", true);
        out.put("link", "https://www.instagram.com/p/" + safe + "/");
        return out;
    }

    /** Finds the shortcode_media JSON inside the embed page (two known layouts). */
    private static JSONObject embedMedia(String html) {
        try {
            Matcher m = Pattern.compile("\"contextJSON\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(html);
            if (m.find()) {
                String inner = new JSONObject("{\"v\":\"" + m.group(1) + "\"}").getString("v");
                JSONObject ctx = new JSONObject(inner);
                JSONObject gql = ctx.optJSONObject("gql_data");
                JSONObject sm = gql == null ? null : gql.optJSONObject("shortcode_media");
                if (sm == null) sm = ctx.optJSONObject("shortcode_media");
                if (sm != null) return sm;
            }
        } catch (Exception ignored) { }
        try {
            int i = html.indexOf("__additionalDataLoaded('extra',");
            if (i >= 0) {
                String rest = html.substring(i + "__additionalDataLoaded('extra',".length());
                Object v = new org.json.JSONTokener(rest).nextValue();
                if (v instanceof JSONObject) {
                    JSONObject ex = (JSONObject) v;
                    JSONObject sm = ex.optJSONObject("shortcode_media");
                    if (sm == null) {
                        JSONObject g = ex.optJSONObject("graphql");
                        if (g != null) sm = g.optJSONObject("shortcode_media");
                    }
                    if (sm != null) return sm;
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    private void collectGql(JSONObject node, String base, JSONArray out, int[] n) throws JSONException {
        JSONObject side = node.optJSONObject("edge_sidecar_to_children");
        if (side != null) {
            JSONArray edges = side.optJSONArray("edges");
            if (edges != null) {
                for (int i = 0; i < edges.length(); i++) {
                    JSONObject child = edges.getJSONObject(i).optJSONObject("node");
                    if (child != null) collectGql(child, base, out, n);
                }
                return;
            }
        }
        String video = node.optBoolean("is_video") ? node.optString("video_url", "") : "";
        String img = node.optString("display_url", "");
        String url = !video.isEmpty() ? video : img;
        if (url.isEmpty()) return;
        n[0]++;
        JSONObject o = new JSONObject();
        o.put("id", base + "_" + n[0]);
        o.put("kind", !video.isEmpty() ? "video" : "image");
        o.put("url", url);
        o.put("thumb", img.isEmpty() ? url : img);
        o.put("name", base + "_" + n[0] + (!video.isEmpty() ? ".mp4" : ".jpg"));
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
            for (int i = 0; i < car.length(); i++) collect(car.getJSONObject(i), base, out, n);
            return;
        }
        n[0]++;
        JSONObject iv = media.optJSONObject("image_versions2");
        JSONArray vids = media.optJSONArray("video_versions");
        JSONObject o = new JSONObject();
        boolean video = vids != null && vids.length() > 0;
        String url = video ? vids.getJSONObject(0).optString("url")
                : bestImage(iv);
        if (url == null || url.isEmpty()) return;
        o.put("id", base + "_" + n[0]);
        o.put("kind", video ? "video" : "image");
        o.put("url", url);
        o.put("thumb", thumb(iv, url));
        o.put("name", base + "_" + n[0] + (video ? ".mp4" : ".jpg"));
        out.put(o);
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
        // try full-size picture
        try {
            JSONObject info = get("/api/v1/users/" + id + "/info/");
            JSONObject uu = info.optJSONObject("user");
            JSONObject hd = uu == null ? null : uu.optJSONObject("hd_profile_pic_url_info");
            if (hd != null && !hd.optString("url").isEmpty()) pic = hd.optString("url");
        } catch (Exception ignored) { }

        JSONArray items = new JSONArray();
        JSONObject it = new JSONObject();
        it.put("id", username + "_profile");
        it.put("kind", "image");
        it.put("url", pic);
        it.put("thumb", pic);
        it.put("name", username + "_profile.jpg");
        items.put(it);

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
        out.put("isPrivate", u.optBoolean("is_private"));
        JSONObject fb = u.optJSONObject("edge_followed_by");
        out.put("followers", fb == null ? 0 : fb.optInt("count"));
        out.put("items", items);
        out.put("actions", actions);
        out.put("link", "https://www.instagram.com/" + username + "/");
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
