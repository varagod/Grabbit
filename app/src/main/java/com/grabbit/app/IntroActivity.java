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
    private TextView skip;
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

        tagline = new TextView(this);
        tagline.setText("Paste. Grab. Save.");
        tagline.setTextColor(Color.parseColor("#6B6785"));
        tagline.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        tagline.setLetterSpacing(0.08f);
        tagline.setAlpha(0f);
        tagline.setPadding(0, (int) (6 * d), 0, 0);

        outro.addView(title);
        outro.addView(tagline);
        FrameLayout.LayoutParams olp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        olp.bottomMargin = (int) (110 * d);
        root.addView(outro, olp);

        // skip button
        skip = new TextView(this);
        skip.setText("Skip  ›");
        skip.setTextColor(Color.parseColor("#2B2150"));
        skip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        skip.setTypeface(Typeface.DEFAULT_BOLD);
        skip.setPadding((int) (16 * d), (int) (9 * d), (int) (16 * d), (int) (9 * d));
        GradientDrawable pill = new GradientDrawable();
        pill.setColor(Color.parseColor("#33000000"));
        pill.setCornerRadius(40 * d);
        pill.setColor(Color.parseColor("#1F2B2150"));
        skip.setBackground(pill);
        skip.setAlpha(0f);
        skip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { goMain(); }
        });
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        slp.topMargin = (int) (44 * d);
        slp.rightMargin = (int) (18 * d);
        root.addView(skip, slp);

        setContentView(root);

        video.setVideoURI(Uri.parse("android.resource://" + getPackageName() + "/" + R.raw.intro));
        video.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override public void onPrepared(MediaPlayer mp) {
                mp.setLooping(false);
                video.start();
                handler.postDelayed(showOutro, OUTRO_AT_MS);
                skip.animate().alpha(1f).setStartDelay(800).setDuration(400).start();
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
    public void onBackPressed() { goMain(); }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (video != null) video.stopPlayback();
        super.onDestroy();
    }
}
