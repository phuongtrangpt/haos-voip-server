package vn.vietphuong.voip;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class PhoneBook extends SQLiteOpenHelper {
    static final class Contact {
        final String number;
        final String name;
        final String avatar;

        Contact(String number, String name, String avatar) {
            this.number = number;
            this.name = name;
            this.avatar = avatar;
        }
    }

    static final class CallEntry {
        final String number;
        final boolean incoming;
        final long time;
        final long seconds;
        final String status;

        CallEntry(Cursor row) {
            number = row.getString(0);
            incoming = row.getInt(1) == 1;
            time = row.getLong(2);
            seconds = row.getLong(3);
            status = row.getString(4);
        }
    }

    /** Một tệp trong đoạn chat. Mã tệp trùng mã tin; bảng messages giữ dòng chữ hiển thị. */
    static final class FileEntry {
        final String id;
        final String peer;
        final boolean incoming;
        final String name;
        final String mime;
        final long size;
        final String key;
        final String state;
        final int doneChunks;
        final String path;
        final String detail;
        final long created;
        final int offers;
        final long offeredAt;
        final long neededAt;
        final boolean allowMetered;
        final boolean reported;

        private FileEntry(Cursor row) {
            id = row.getString(0);
            peer = row.getString(1);
            incoming = row.getInt(2) != 0;
            name = row.getString(3);
            mime = row.getString(4);
            size = row.getLong(5);
            key = row.getString(6);
            state = row.getString(7);
            doneChunks = row.getInt(8);
            path = row.getString(9);
            detail = row.getString(10);
            created = row.getLong(11);
            offers = row.getInt(12);
            offeredAt = row.getLong(13);
            neededAt = row.getLong(14);
            allowMetered = row.getInt(15) != 0;
            reported = row.getInt(16) != 0;
        }
    }

    private static final String FILE_COLUMNS = "id, peer, incoming, name, mime, size, key, state, done_chunks, path,"
            + " detail, created, offers, offered_at, needed_at, allow_metered, reported";
    private static PhoneBook shared;

    /** Bản dùng chung cho phần chạy ngoài Activity; sống suốt tiến trình nên không ai được đóng. */
    static synchronized PhoneBook shared(Context context) {
        if (shared == null) shared = new PhoneBook(context.getApplicationContext());
        return shared;
    }

    PhoneBook(Context context) {
        super(context, "phonebook.db", null, 6);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE contacts (number TEXT PRIMARY KEY, name TEXT NOT NULL, avatar TEXT NOT NULL)");
        db.execSQL("CREATE TABLE calls (id INTEGER PRIMARY KEY, number TEXT NOT NULL,"
                + " incoming INTEGER NOT NULL, time INTEGER NOT NULL, seconds INTEGER NOT NULL, status TEXT NOT NULL, event_key TEXT UNIQUE)");
        createMessages(db);
        createFiles(db);
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 5) {
            db.execSQL("ALTER TABLE contacts RENAME TO local_contacts");
            db.execSQL("CREATE TABLE contacts (number TEXT PRIMARY KEY, name TEXT NOT NULL, avatar TEXT NOT NULL)");
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE calls ADD COLUMN event_key TEXT");
            db.execSQL("CREATE UNIQUE INDEX call_events ON calls (event_key)");
        }
        if (oldVersion < 2) createMessages(db);
        else if (oldVersion < 3) db.execSQL("ALTER TABLE messages ADD COLUMN status TEXT NOT NULL DEFAULT 'sent'");
        db.execSQL("CREATE INDEX IF NOT EXISTS message_threads ON messages (peer, time)");
        if (oldVersion < 6) createFiles(db);
    }

    private void createFiles(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE files (id TEXT PRIMARY KEY, peer TEXT NOT NULL, incoming INTEGER NOT NULL,"
                + " name TEXT NOT NULL, mime TEXT NOT NULL, size INTEGER NOT NULL, key TEXT NOT NULL,"
                + " state TEXT NOT NULL, done_chunks INTEGER NOT NULL DEFAULT 0, path TEXT NOT NULL DEFAULT '',"
                + " detail TEXT NOT NULL DEFAULT '', created INTEGER NOT NULL, updated INTEGER NOT NULL,"
                + " offers INTEGER NOT NULL DEFAULT 0, offered_at INTEGER NOT NULL DEFAULT 0,"
                + " needed_at INTEGER NOT NULL DEFAULT 0, allow_metered INTEGER NOT NULL DEFAULT 0,"
                + " reported INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE INDEX file_peers ON files (peer)");
    }

    private void createMessages(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE messages (id TEXT PRIMARY KEY, peer TEXT NOT NULL,"
                + " incoming INTEGER NOT NULL, time INTEGER NOT NULL, body TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'sent')");
        db.execSQL("CREATE INDEX IF NOT EXISTS message_threads ON messages (peer, time)");
    }

    boolean saveMessage(String id, String peer, boolean incoming, String body) {
        return saveMessage(id, peer, incoming, body, "sent");
    }

    boolean saveMessage(String id, String peer, boolean incoming, String body, String status) {
        ContentValues value = new ContentValues();
        value.put("id", id);
        value.put("peer", peer);
        value.put("incoming", incoming ? 1 : 0);
        value.put("time", System.currentTimeMillis());
        value.put("body", body);
        value.put("status", status);
        return getWritableDatabase().insertWithOnConflict("messages", null, value,
                SQLiteDatabase.CONFLICT_IGNORE) != -1;
    }

    void markMessage(String id, String status) {
        ContentValues value = new ContentValues();
        value.put("status", status);
        getWritableDatabase().update("messages", value, "id = ?", new String[]{id});
    }

    /** Tiến trình trước chết giữa chừng: tin chữ đang gửi và tệp đang chép không còn ai lo tiếp. */
    void failInterrupted(long before) {
        SQLiteDatabase db = getWritableDatabase();
        db.execSQL("UPDATE messages SET status = 'failed' WHERE status = 'pending' AND time < ?",
                new Object[]{before});
        db.execSQL("UPDATE files SET state = 'failed', detail = 'Chưa chép xong, hãy chọn lại tệp'"
                + " WHERE state = 'preparing' AND created < ?", new Object[]{before});
    }

    /**
     * Thêm tệp cùng dòng tin của nó. Trả false khi mã đã có. Tin cùng mã từng được lưu như chữ thường
     * (bản ứng dụng cũ) thì chuyển thành tệp.
     */
    boolean saveFile(String id, String peer, boolean incoming, String name, String mime, long size, String key,
                     String state) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            String body = FileOffer.label(name, mime);
            boolean fresh = saveMessage(id, peer, incoming, body);
            if (!fresh) {
                ContentValues text = new ContentValues();
                text.put("body", body);
                if (file(id) != null || db.update("messages", text, "id = ? AND peer = ? AND incoming = ?",
                        new String[]{id, peer, incoming ? "1" : "0"}) == 0) return false;
            }
            long now = System.currentTimeMillis();
            ContentValues value = new ContentValues();
            value.put("id", id);
            value.put("peer", peer);
            value.put("incoming", incoming ? 1 : 0);
            value.put("name", name);
            value.put("mime", mime);
            value.put("size", size);
            value.put("key", key);
            value.put("state", state);
            value.put("created", now);
            value.put("updated", now);
            db.insertOrThrow("files", null, value);
            db.setTransactionSuccessful();
            return fresh;
        } finally {
            db.endTransaction();
        }
    }

    FileEntry file(String id) {
        try (Cursor row = getReadableDatabase().rawQuery(
                "SELECT " + FILE_COLUMNS + " FROM files WHERE id = ?", new String[]{id})) {
            return row.moveToFirst() ? new FileEntry(row) : null;
        }
    }

    Map<String, FileEntry> files(String peer) {
        Map<String, FileEntry> files = new HashMap<>();
        try (Cursor rows = getReadableDatabase().rawQuery(
                "SELECT " + FILE_COLUMNS + " FROM files WHERE peer = ?", new String[]{peer})) {
            while (rows.moveToNext()) {
                FileEntry entry = new FileEntry(rows);
                files.put(entry.id, entry);
            }
        }
        return files;
    }

    /** Các tệp còn dở có thể tự chạy tiếp, cũ trước. */
    List<FileEntry> unfinishedFiles(long since) {
        List<FileEntry> files = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT " + FILE_COLUMNS + " FROM files WHERE created > ?"
                + " AND (state IN ('queued', 'active', 'waiting', 'paused', 'metered')"
                + " OR (state = 'done' AND incoming = 1 AND reported = 0)) ORDER BY created, id",
                new String[]{Long.toString(since)})) {
            while (rows.moveToNext()) files.add(new FileEntry(rows));
        }
        return files;
    }

    /** Cập nhật một phần dòng tệp; false khi tệp đã bị người dùng xóa. */
    boolean updateFile(String id, ContentValues value) {
        value.put("updated", System.currentTimeMillis());
        return getWritableDatabase().update("files", value, "id = ?", new String[]{id}) > 0;
    }

    void updateBody(String id, String body) {
        ContentValues value = new ContentValues();
        value.put("body", body);
        getWritableDatabase().update("messages", value, "id = ?", new String[]{id});
    }

    void deleteFile(String id) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("files", "id = ?", new String[]{id});
            db.delete("messages", "id = ?", new String[]{id});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    Cursor messages(String peer) {
        return getReadableDatabase().rawQuery("SELECT incoming, body, time, status, id FROM"
                + " (SELECT incoming, body, time, status, id, rowid AS message_row FROM messages WHERE peer = ?"
                + " ORDER BY time DESC, rowid DESC LIMIT 100) ORDER BY time, message_row", new String[]{peer});
    }

    Cursor threads() {
        return getReadableDatabase().rawQuery(
                "SELECT peer, body, time, id FROM messages AS latest WHERE rowid ="
                + " (SELECT rowid FROM messages WHERE peer = latest.peer ORDER BY time DESC, rowid DESC LIMIT 1)"
                + " ORDER BY time DESC, rowid DESC", null);
    }

    Cursor incomingSince(long time) {
        return getReadableDatabase().rawQuery("SELECT peer, time FROM messages WHERE incoming = 1 AND time > ?",
                new String[]{Long.toString(time)});
    }

    List<Contact> contacts() {
        List<Contact> contacts = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().rawQuery(
                "SELECT number, name, avatar FROM contacts ORDER BY name COLLATE NOCASE, number", null)) {
            while (rows.moveToNext()) contacts.add(new Contact(rows.getString(0), rows.getString(1), rows.getString(2)));
        }
        return contacts;
    }

    Contact contact(String number) {
        try (Cursor row = getReadableDatabase().rawQuery(
                "SELECT number, name, avatar FROM contacts WHERE number = ?", new String[]{number})) {
            return row.moveToFirst() ? new Contact(row.getString(0), row.getString(1), row.getString(2)) : null;
        }
    }

    /** Tên hiển thị của máy lẻ: tên trong danh bạ, không có thì "Máy lẻ N". */
    String nameOf(String number) {
        Contact contact = contact(number);
        return contact == null ? "Máy lẻ " + number : contact.name;
    }

    void replaceContacts(List<Contact> contacts) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("contacts", null, null);
            for (Contact contact : contacts) {
                ContentValues values = new ContentValues();
                values.put("number", contact.number);
                values.put("name", contact.name);
                values.put("avatar", contact.avatar);
                db.insertOrThrow("contacts", null, values);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    List<CallEntry> history() {
        List<CallEntry> calls = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().rawQuery(
                "SELECT number, incoming, time, seconds, status FROM calls ORDER BY time DESC, id DESC LIMIT 200", null)) {
            while (rows.moveToNext()) calls.add(new CallEntry(rows));
        }
        return calls;
    }

    void log(String number, boolean incoming, long time, long seconds, String status) {
        writeCall(number, incoming, time, seconds, status, null);
    }

    boolean logMissed(String id, String number, long time) {
        return writeCall(number, true, time, 0, CallOutcome.BUSY_MISSED, id);
    }

    private boolean writeCall(String number, boolean incoming, long time, long seconds,
                              String status, String pushedId) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues values = new ContentValues();
        values.put("number", number == null ? "" : number);
        values.put("incoming", incoming ? 1 : 0);
        values.put("time", time);
        values.put("seconds", seconds);
        values.put("status", status);
        values.put("event_key", pushedId);
        db.beginTransaction();
        try {
            if (db.insertWithOnConflict("calls", null, values, SQLiteDatabase.CONFLICT_IGNORE) == -1) return false;
            db.execSQL("DELETE FROM calls WHERE id NOT IN (SELECT id FROM calls ORDER BY time DESC, id DESC LIMIT 200)");
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }
}
