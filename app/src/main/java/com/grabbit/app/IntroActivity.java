package com.grabbit.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.VideoView;

/** 15-second animated intro (10 s video + 5 s title). Skippable. */
public class IntroActivity extends Activity {

    private static final int BG = Color.parseColor("#ECECEC");
    private static final long OUTRO_AT_MS = 10000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean done = false;
    private TextView title;
    private TextView tagline;
    private VideoView video;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (!getSharedPreferences("settings", MODE_PRIVATE).getBoolean("intro", true)) {
            goMain();
            return;
        }
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);

        float d = getResources().getDisplayMetrics().density;

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);

        video = new VideoView(this);
        FrameLayout.LayoutParams vlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER);
        root.addView(video, vlp);

        // title + tagline, revealed during the last 5 seconds
        LinearLayout outro = new LinearLayout(this);
        outro.setOrientation(LinearLayout.VERTICAL);
        outro.setGravity(Gravity.CENTER_HORIZONTAL);

        title = new TextView(this);
        title.setText("Grabbit");
        title.setTextColor(Color.parseColor("#2B2150"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 46);
        title.setTypeface(Typeface.create("sans-serif-black", Typeface.NORMAL));
        title.setAlpha(0f);
        title.setGravity(Gravity.CENTER);

        tagline = new TextView(this);
        tagline.setText("Paste. Grab. Save.");
        tagline.setTextColor(Color.parseColor("#6B6785"));
        tagline.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        tagline.setLetterSpacing(0.08f);
        tagline.setAlpha(0f);
        tagline.setGravity(Gravity.CENTER);
        tagline.setPadding(0, (int) (6 * d), 0, 0);

        outro.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        outro.addView(tagline, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        final FrameLayout.LayoutParams olp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        root.addView(outro, olp);
        // the video is a 720x1280 canvas fitted to the screen width; its picture ends at ~66% of the canvas.
        // Put the title right under the picture, centered.
        final View rootRef = root;
        final float dens = d;
        final LinearLayout outroRef = outro;
        root.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int btm, int ol, int ot, int or, int ob) {
                int w = r - l;
                int h = btm - t;
                if (w <= 0 || h <= 0) return;
                float canvasH = w * 1280f / 720f;
                float canvasTop = (h - canvasH) / 2f;
                int top = (int) (canvasTop + canvasH * 0.675f + 18 * dens);
                if (olp.topMargin != top) {
                    olp.topMargin = top;
                    outroRef.setLayoutParams(olp);
                }
            }
        });

        setContentView(root);

        video.setVideoURI(Uri.parse("android.resource://" + getPackageName() + "/" + R.raw.intro));
        video.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override public void onPrepared(MediaPlayer mp) {
                mp.setLooping(false);
                video.start();
                handler.postDelayed(showOutro, OUTRO_AT_MS);
            }
        });
        video.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override public void onCompletion(MediaPlayer mp) { goMain(); }
        });
        video.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer mp, int what, int extra) {
                goMain();
                return true;
            }
        });
        // safety net: never get stuck on the intro
        handler.postDelayed(new Runnable() {
            @Override public void run() { goMain(); }
        }, 17000);
    }

    private final Runnable showOutro = new Runnable() {
        @Override public void run() {
            float d = getResources().getDisplayMetrics().density;
            title.setTranslationY(18 * d);
            title.animate().alpha(1f).translationY(0f).setDuration(1100).start();
            tagline.setTranslationY(14 * d);
            tagline.animate().alpha(1f).translationY(0f).setStartDelay(500).setDuration(1000).start();
        }
    };

    private void goMain() {
        if (done) return;
        done = true;
        handler.removeCallbacksAndMessages(null);
        startActivity(new Intent(this, MainActivity.class));
        finish();
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
    }

    @Override
    public void onBackPressed() { /* no skipping: the intro always plays */ }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (video != null) video.stopPlayback();
        super.onDestroy();
    }
}
