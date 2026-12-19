package com.grabbit.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Shows an Instagram page (profile, post, stories...) inside the app.
 * Uses the same login as the rest of the app (shared WebView cookies).
 * "Grab this" sends the page address back to Grabbit, which downloads it.
 */
public class BrowserActivity extends Activity {

    private WebView web;
    private TextView title;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        final int pad = (int) (14 * getResources().getDisplayMetrics().density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0B0A14"));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(pad, pad, pad, pad);

        TextView close = new TextView(this);
        close.setText("✕");
        close.setTextColor(Color.WHITE);
        close.setTextSize(20);
        close.setPadding(0, 0, pad, 0);
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setResult(RESULT_CANCELED); finish(); }
        });

        title = new TextView(this);
        title.setTextColor(Color.WHITE);
        title.setTextSize(15);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);

        bar.addView(close);
        bar.addView(title);
        root.addView(bar, new LinearLayout.LayoutParams(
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
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                String host = r.getUrl().getHost();
                // stay on Instagram; ignore anything else (ads, external links)
                return host == null || !(host.equals("instagram.com") || host.endsWith(".instagram.com"));
            }
            @Override public void onPageFinished(WebView v, String u) { showTitle(u); }
            @Override public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail d) {
                setResult(RESULT_CANCELED);
                finish();
                return true; // don't let a crashed page kill the app
            }
        });
        // keep this browser signed in with the same account the app uses (cookies can be cleared by a cancelled login)
        try {
            InstaApi api = new InstaApi(this);
            String have = cm.getCookie("https://www.instagram.com");
            if (api.isLoggedIn() && (have == null || !have.contains("sessionid="))) {
                for (String part : api.cookies().split(";")) {
                    String p = part.trim();
                    if (!p.isEmpty()) cm.setCookie("https://www.instagram.com", p + "; Domain=.instagram.com; Path=/; Secure");
                }
                cm.flush();
            }
        } catch (Exception ignored) { }
        root.addView(web, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        Button grab = new Button(this);
        grab.setText("⬇  Grab this page");
        grab.setAllCaps(false);
        grab.setTextColor(Color.WHITE);
        grab.setTextSize(16);
        grab.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{Color.parseColor("#FF8A3D"), Color.parseColor("#F0306E"), Color.parseColor("#7B2FF7")});
        g.setCornerRadius(pad * 2);
        grab.setBackground(g);
        grab.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String u = web.getUrl();
                if (u == null || !u.contains("instagram.com")) return;
                Intent r = new Intent();
                r.putExtra("url", u);
                setResult(RESULT_OK, r);
                finish();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (54 * getResources().getDisplayMetrics().density));
        lp.setMargins(pad, pad / 2, pad, pad);
        root.addView(grab, lp);

        setContentView(root);

        String url = getIntent().getStringExtra("url");
        if (url == null || !url.startsWith("https://")) url = "https://www.instagram.com/";
        showTitle(url);
        web.loadUrl(url);
    }

    private void showTitle(String u) {
        if (u == null) return;
        Uri p = Uri.parse(u);
        String path = p.getPath() == null ? "" : p.getPath();
        title.setText("instagram.com" + path);
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (web != null) { web.stopLoading(); web.destroy(); }
        super.onDestroy();
    }
}
