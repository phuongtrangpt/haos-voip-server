package vn.vietphuong.voip;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;

/** Mốc đã đọc của từng đoạn chat, lưu ngoài SQLite để không đổi schema. */
final class ChatReads {
    private static final String NAME = "chat_reads";
    private static final String BASELINE = "baseline";

    private ChatReads() {
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    /** Tin đã có từ trước bản cập nhật không tính là chưa đọc. */
    static void initialize(Context context) {
        SharedPreferences preferences = preferences(context);
        if (!preferences.contains(BASELINE)) {
            preferences.edit().putLong(BASELINE, System.currentTimeMillis()).apply();
        }
    }

    static void markRead(Context context, String peer) {
        preferences(context).edit().putLong(peer, System.currentTimeMillis()).apply();
    }

    static int unread(Context context, PhoneBook book) {
        SharedPreferences preferences = preferences(context);
        long baseline = preferences.getLong(BASELINE, 0);
        int count = 0;
        try (Cursor rows = book.incomingSince(baseline)) {
            while (rows.moveToNext()) {
                if (rows.getLong(1) > preferences.getLong(rows.getString(0), 0)) count++;
            }
        }
        return count;
    }
}
