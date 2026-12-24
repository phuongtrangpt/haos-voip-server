package vn.vietphuong.voip;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.util.ArrayList;
import java.util.List;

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

    PhoneBook(Context context) {
        super(context, "phonebook.db", null, 5);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE contacts (number TEXT PRIMARY KEY, name TEXT NOT NULL, avatar TEXT NOT NULL)");
        db.execSQL("CREATE TABLE calls (id INTEGER PRIMARY KEY, number TEXT NOT NULL,"
                + " incoming INTEGER NOT NULL, time INTEGER NOT NULL, seconds INTEGER NOT NULL, status TEXT NOT NULL, event_key TEXT UNIQUE)");
        createMessages(db);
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
