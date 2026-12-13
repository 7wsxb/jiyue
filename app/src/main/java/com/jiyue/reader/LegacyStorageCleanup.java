package com.jiyue.reader;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;

import java.util.Map;

/** Releases the grants recorded by the public-library feature in 0.4.1 and 0.4.2. */
final class LegacyStorageCleanup {
    private static final int ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION
            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;

    private LegacyStorageCleanup() { }

    static synchronized void run(Context app) {
        SharedPreferences location = app.getSharedPreferences("bookStorage", Context.MODE_PRIVATE);
        String tree = location.getString("tree", "");
        if (!tree.isEmpty()) release(app, tree, ACCESS);
        if (!location.getAll().isEmpty()) location.edit().clear().apply();

        SharedPreferences origins = app.getSharedPreferences("local_book_origins", Context.MODE_PRIVATE);
        Map<String, ?> records = origins.getAll();
        for (Map.Entry<String, ?> entry : records.entrySet()) {
            String key = entry.getKey();
            if (key.startsWith("owned.") && entry.getValue() instanceof Integer) {
                int modes = (Integer) entry.getValue() & ACCESS;
                if (modes != 0) release(app, key.substring("owned.".length()), modes);
            }
        }
        if (!records.isEmpty()) origins.edit().clear().apply();
    }

    private static void release(Context app, String uri, int modes) {
        try {
            app.getContentResolver().releasePersistableUriPermission(Uri.parse(uri), modes);
        } catch (SecurityException | IllegalArgumentException ignored) {
            // The grant may already have been revoked before the app was updated.
        }
    }
}
