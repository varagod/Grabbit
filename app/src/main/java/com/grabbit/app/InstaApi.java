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
        public ApiException(String m) { super(m); }
    }

    static final String UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/124.0.0.0 Mobile Safari/537.36";
    private static final String APP_ID = "936619743392459";
    private static final String ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    private static final String BASE = "https://www.instagram.com";

    private static final String MSG_LOGIN = "برای این محتوا باید وارد اینستاگرام شوی (تنظیمات ← ورود)";
    private static final String MSG_NOTFOUND = "محتوا پیدا نشد؛ شاید حذف شده یا پیج پرایوت است و تو فالوش نکرده‌ای";
    private static final String MSG_RATE = "اینستاگرام موقتاً محدود کرده؛ چند دقیقه بعد دوباره امتحان کن";
    private static final String MSG_BADLINK = "این لینک اینستاگرام شناخته نشد";

    private final SharedPreferences prefs;
    private static final Map<String, String> USER_ID_CACHE = new HashMap<>();

    public InstaApi(Context ctx) {
        prefs = ctx.getSharedPreferences("session", Context.MODE_PRIVATE);
    }

    // ------------------------------------------------------------------ session

    public String cookies() { return prefs.getString("cookies", ""); }

    public boolean isLoggedIn() {
        String c = cookies();
        return c.contains("sessionid=") && c.contains("ds_user_id=");
    }

    public String username() { return prefs.getString("username", ""); }

    public void saveSession(String cookies, String username) {
        prefs.edit().putString("cookies", cookies).putString("username", username).apply();
    }

    public void clearSession() {
        prefs.edit().clear().apply();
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

    private String httpGet(String urlStr, boolean followShareRedirect) throws IOException, ApiException {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(25000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("X-IG-App-ID", APP_ID);
        c.setRequestProperty("X-ASBD-ID", "129477");
        c.setRequestProperty("X-IG-WWW-Claim", "0");
        c.setRequestProperty("X-Requested-With", "XMLHttpRequest");
        c.setRequestProperty("Accept", "*/*");
        c.setRequestProperty("Referer", BASE + "/");
        String ck = cookies();
        if (!ck.isEmpty()) {
            c.setRequestProperty("Cookie", ck);
            String t = cookieValue(ck, "csrftoken");
            if (t != null) c.setRequestProperty("X-CSRFToken", t);
        }
        try {
            int code = c.getResponseCode();
            if (followShareRedirect) {
                return c.getURL().toString();
            }
            InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String body = is == null ? "" : readAll(is);
            if (code == 429) throw new ApiException(MSG_RATE);
            if (code == 404) throw new ApiException(MSG_NOTFOUND);
            if (code == 401 || code == 403
                    || body.contains("login_required") || body.contains("checkpoint_required")) {
                throw new ApiException(MSG_LOGIN);
            }
            if (code >= 400) throw new ApiException("خطای اینستاگرام (" + code + ")");
            return body;
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream is) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
        is.close();
        return bo.toString("UTF-8");
    }

    private JSONObject get(String path) throws IOException, ApiException {
        String body = httpGet(BASE + path, false);
        try {
            JSONObject o = new JSONObject(body);
            if ("fail".equals(o.optString("status")) && o.has("message")) {
                String m = o.optString("message");
                if (m.contains("login")) throw new ApiException(MSG_LOGIN);
                throw new ApiException(m);
            }
            return o;
        } catch (JSONException e) {
            // HTML answer = not logged in / blocked
            throw new ApiException(MSG_LOGIN);
        }
    }

    // ------------------------------------------------------------------ resolve

    private static final Pattern URL_IN_TEXT =
            Pattern.compile("(https?://)?(www\\.)?(instagram\\.com|instagr\\.am)/[^\\s]+", Pattern.CASE_INSENSITIVE);

    /** Entry point: link / username / ig:// pseudo link  ->  JSON describing downloadable items. */
    public JSONObject resolve(String input) throws Exception {
        String s = input == null ? "" : input.trim();
        if (s.isEmpty()) throw new ApiException(MSG_BADLINK);

        if (s.startsWith("ig://")) {
            String rest = s.substring(5);
            int i = rest.indexOf('/');
            String kind = rest.substring(0, i);
            String val = rest.substring(i + 1);
            switch (kind) {
                case "stories": return userStories(val, null);
                case "highlights": return userHighlights(val);
                case "highlight": return highlightItems(val);
                case "profile": return profile(val);
                default: throw new ApiException(MSG_BADLINK);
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
            throw new ApiException(MSG_BADLINK);
        }

        // strip query/fragment
        String clean = url;
        int q = clean.indexOf('?'); if (q > 0) clean = clean.substring(0, q);
        int h = clean.indexOf('#'); if (h > 0) clean = clean.substring(0, h);
        String path = clean.replaceFirst("^https?://[^/]+", "");
        List<String> segs = new ArrayList<>();
        for (String x : path.split("/")) if (!x.isEmpty()) segs.add(x);
        if (segs.isEmpty()) throw new ApiException(MSG_BADLINK);

        // share links (instagram.com/share/p/XXXX) -> follow redirect
        if (segs.get(0).equals("share") || segs.get(0).equals("s")) {
            String finalUrl = httpGet(clean, true);
            if (finalUrl.equals(clean) || finalUrl.contains("/share/")) throw new ApiException(MSG_BADLINK);
            return resolve(finalUrl);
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
        throw new ApiException(MSG_BADLINK);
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

    private JSONObject post(String code) throws Exception {
        JSONObject r = get("/api/v1/media/" + shortcodeToId(code) + "/info/");
        JSONArray arr = r.optJSONArray("items");
        if (arr == null || arr.length() == 0) throw new ApiException(MSG_NOTFOUND);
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
        if (user == null) throw new ApiException(MSG_NOTFOUND);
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
        if (!isLoggedIn()) throw new ApiException(MSG_LOGIN);
        String uid = userId(username);
        JSONObject reel = reelItems(uid);
        JSONArray src = reel == null ? null : reel.optJSONArray("items");
        if (src == null || src.length() == 0) throw new ApiException("الان استوری فعالی وجود ندارد");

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
        if (!isLoggedIn()) throw new ApiException(MSG_LOGIN);
        String uid = userId(username);
        JSONObject r = get("/api/v1/highlights/" + uid + "/highlights_tray/");
        JSONArray tray = r.optJSONArray("tray");
        if (tray == null || tray.length() == 0) throw new ApiException("این پیج هایلایتی ندارد");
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
        if (!isLoggedIn()) throw new ApiException(MSG_LOGIN);
        if (!id.startsWith("highlight:")) id = "highlight:" + id;
        JSONObject reel = reelItems(id);
        JSONArray src = reel == null ? null : reel.optJSONArray("items");
        if (src == null || src.length() == 0) throw new ApiException(MSG_NOTFOUND);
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
