package com.grabbit.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.PrintWriter;
import java.io.StringWriter;

/** Remembers the last crash so it can be shown (and copied) the next time the app opens. */
public final class CrashLog {
    private static boolean installed = false;

    private CrashLog() { }

    public static synchronized void install(Context ctx) {
        if (installed) return;
        installed = true;
        final Context app = ctx.getApplicationContext();
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread t, Throwable e) {
                try {
                    store(app, "Thread " + t.getName() + "\n" + trace(e));
                } catch (Throwable ignored) { }
                if (prev != null) prev.uncaughtException(t, e);
            }
        });
    }

    public static String trace(Throwable e) {
        StringWriter sw = new StringWriter();
        e.printStackTrace(new PrintWriter(sw));
        String s = sw.toString();
        return s.length() > 3500 ? s.substring(0, 3500) : s;
    }

    public static void store(Context ctx, String text) {
        SharedPreferences p = ctx.getSharedPreferences("crash", Context.MODE_PRIVATE);
        String ver = "?";
        try { ver = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName; } catch (Throwable ignored) { }
        p.edit().putString("last", "v" + ver + " " + new java.util.Date() + "\n" + text).commit();
    }

    public static String last(Context ctx) {
        return ctx.getSharedPreferences("crash", Context.MODE_PRIVATE).getString("last", "");
    }

    public static void clear(Context ctx) {
        ctx.getSharedPreferences("crash", Context.MODE_PRIVATE).edit().remove("last").apply();
    }
}
