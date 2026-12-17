package com.jiyue.reader;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.io.InputStream;

/** A retained import reports to the currently resumed screen only. */
final class SourceFileJob extends Thread {
    interface Listener { void finished(NovelSearch.ImportResult result, String error); }
    private final Context app;
    private final Uri uri;
    private Listener listener;
    private boolean finished, delivered;
    private String error;
    private NovelSearch.ImportResult result;

    SourceFileJob(Context app, Uri uri) {
        super("jiyue-source-import");
        this.app = app.getApplicationContext();
        this.uri = uri;
    }

    @Override public void run() {
        try (InputStream in = app.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("无法读取所选文件，请重新选择。");
            String json = SourceImportText.read(in);
            if (!isInterrupted()) result = NovelSearch.importSources(app, json);
        } catch (SecurityException e) {
            error = "无法访问所选文件，请重新选择。";
        } catch (IOException | IllegalArgumentException e) {
            error = e.getLocalizedMessage();
        } catch (RuntimeException e) {
            error = "无法读取或保存书源，请重试。";
        }
        new Handler(Looper.getMainLooper()).post(() -> {
            finished = true;
            deliver();
        });
    }

    void attach(Listener target) {
        if (delivered) return;
        listener = target;
        deliver();
    }

    void detach() { listener = null; }

    private void deliver() {
        if (!finished || listener == null) return;
        Listener target = listener;
        listener = null;
        delivered = true;
        target.finished(result, error == null && result == null ? "无法读取所选书源文件。" : error);
    }
}
