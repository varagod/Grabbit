package com.grabbit.app;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Opens the real Instagram login page. When the session cookie appears it is saved and
 * used by the downloader so private accounts you follow can be fetched.
 */
public class LoginActivity extends Activity {

    private WebView web;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean finished = false;

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (finished) return;
            checkCookies();
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0B0A14"));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        int pad = (int) (14 * getResources().getDisplayMetrics().density);
        bar.setPadding(pad, pad, pad, pad);

        TextView close = new TextView(this);
        close.setText("✕");
        close.setTextColor(Color.WHITE);
        close.setTextSize(20);
        close.setPadding(0, 0, pad, 0);
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setResult(RESULT_CANCELED); finish(); }
        });

        TextView title = new TextView(this);
        title.setText("Log in to Instagram");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17);
        title.setTypeface(Typeface.DEFAULT_BOLD);

        bar.addView(close);
        bar.addView(title);
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView hint = new TextView(this);
        hint.setText("If Instagram shows a security check (\"confirm you're not a robot\", code by SMS/email), finish it here and don't close this page. "
                + "Use the same internet/VPN you normally use for Instagram.\n"
                + "اگر اینستاگرام تأیید هویت یا «ربات نیستم» خواست، همین‌جا کامل کن و صفحه را نبند. با همان اینترنت/VPN همیشگی وارد شو.");
        hint.setTextColor(Color.parseColor("#B8B5CC"));
        hint.setTextSize(12);
        hint.setPadding(pad, 0, pad, pad / 2);
        root.addView(hint, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setUserAgentString(InstaApi.UA);
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(web, true);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail d) {
                setResult(RESULT_CANCELED);
                finish();
                return true; // don't let a crashed page kill the app
            }
        });
        root.addView(web, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        // fresh login every time (also acts as account switch)
        cm.removeAllCookies(null);
        cm.flush();
        web.loadUrl("https://www.instagram.com/accounts/login/");
        handler.postDelayed(poll, 1500);
    }

    private void checkCookies() {
        String ck = CookieManager.getInstance().getCookie("https://www.instagram.com");
        if (ck == null) return;
        if (ck.contains("sessionid=") && ck.contains("ds_user_id=")) {
            finished = true;
            final String cookies = ck;
            String uid = "";
            for (String p : ck.split(";")) {
                String t = p.trim();
                if (t.startsWith("ds_user_id=")) uid = t.substring("ds_user_id=".length());
            }
            final String userId = uid;
            new Thread(new Runnable() {
                @Override public void run() {
                    InstaApi api = new InstaApi(LoginActivity.this);
                    api.saveSession(cookies, "");
                    String name = api.fetchUsername(userId);
                    api.saveSession(cookies, name.isEmpty() ? ("id " + userId) : name);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            setResult(RESULT_OK);
                            finish();
                        }
                    });
                }
            }).start();
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (web != null) { web.destroy(); }
        super.onDestroy();
    }
}
