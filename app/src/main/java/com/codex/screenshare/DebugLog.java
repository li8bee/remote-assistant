package com.codex.screenshare;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public final class DebugLog {
    private static final String TAG = "ScreenShare";
    private static File file;

    public static void init(Context context) {
        if (!BuildConfig.DEBUG) return;
        file = new File(context.getFilesDir(), "debug.log");
        write(context, "---- app start ----");
    }

    public static void i(Context context, String message) {
        if (!BuildConfig.DEBUG) return;
        Log.i(TAG, message);
        write(context, "INFO  " + message);
    }

    public static void e(Context context, String message, Throwable error) {
        if (!BuildConfig.DEBUG) return;
        String safe = message + " | " + error.getClass().getSimpleName();
        Log.e(TAG, safe);
        write(context, "ERROR " + safe);
    }

    private static synchronized void write(Context context, String message) {
        try {
            if (file == null) file = new File(context.getFilesDir(), "debug.log");
            String line = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                    .format(new Date()) + " " + message + "\n";
            try (FileOutputStream output = new FileOutputStream(file, file.length() < 131072)) {
                output.write(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
            Log.e(TAG, "Cannot write debug log", ignored);
        }
    }
}
