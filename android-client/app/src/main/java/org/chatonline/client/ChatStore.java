package org.chatonline.client;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Account-scoped cache. The sync cursor is committed together with its page. */
final class ChatStore extends SQLiteOpenHelper {
    static final class Outgoing {
        final String id, peer, text, asset;
        final long group;
        final boolean failed, attempted;
        Outgoing(String id, String peer, long group, String text) {
            this(id,peer,group,text,false,"",false);
        }
        Outgoing(String id, String peer, long group, String text, boolean failed, String asset, boolean attempted) {
            this.id = id;
            this.peer = peer;
            this.group = group;
            this.text = text;
            this.failed = failed;
            this.asset = asset;
            this.attempted = attempted;
        }
    }

    static final class InboxState {
        String draft = "";
        final List<Outgoing> outgoing = new ArrayList<>();
    }

    ChatStore(Context context) { super(context, "chat-cache.db", null, 6); }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE events(scope TEXT NOT NULL,id INTEGER NOT NULL,frame TEXT NOT NULL,"
                + "PRIMARY KEY(scope,id))");
        db.execSQL("CREATE TABLE cursors(scope TEXT PRIMARY KEY,cursor INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE outbox(scope TEXT NOT NULL,intent TEXT NOT NULL,peer TEXT NOT NULL,"
                + "room INTEGER NOT NULL,body TEXT NOT NULL,failed INTEGER NOT NULL DEFAULT 0,"
                + "asset TEXT NOT NULL DEFAULT '',"
                + "attempted INTEGER NOT NULL DEFAULT 0,"
                + "PRIMARY KEY(scope,intent))");
        db.execSQL("CREATE TABLE drafts(scope TEXT NOT NULL,conversation TEXT NOT NULL,body TEXT NOT NULL,"
                + "PRIMARY KEY(scope,conversation))");
        createHiddenTable(db);
        createPinsTable(db);
        createMutesTable(db);
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) createHiddenTable(db);
        if (oldVersion < 3) db.execSQL("ALTER TABLE outbox ADD COLUMN asset TEXT NOT NULL DEFAULT ''");
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE outbox ADD COLUMN attempted INTEGER NOT NULL DEFAULT 0");
            // Older clients did not record whether an existing intent had been handed off.
            db.execSQL("UPDATE outbox SET attempted=1");
        }
        if (oldVersion < 5) createPinsTable(db);
        if (oldVersion < 6) createMutesTable(db);
    }

    private static void createHiddenTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE hidden(scope TEXT NOT NULL,id INTEGER NOT NULL,PRIMARY KEY(scope,id))");
    }

    private static void createPinsTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE pinned(scope TEXT NOT NULL,conversation TEXT NOT NULL,"
                + "PRIMARY KEY(scope,conversation))");
    }

    private static void createMutesTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE muted(scope TEXT NOT NULL,conversation TEXT NOT NULL,"
                + "PRIMARY KEY(scope,conversation))");
    }

    Set<String> pins(String scope) {
        return conversationFlags("pinned", scope);
    }

    Set<String> mutes(String scope) {
        return conversationFlags("muted", scope);
    }

    private Set<String> conversationFlags(String table, String scope) {
        Set<String> keys = new LinkedHashSet<>();
        try (Cursor rows = getReadableDatabase().rawQuery(
                "SELECT conversation FROM " + table + " WHERE scope=?", new String[]{scope})) {
            while (rows.moveToNext()) keys.add(rows.getString(0));
        }
        return keys;
    }

    void pin(String scope, String key, boolean enabled) {
        setConversationFlag("pinned", scope, key, enabled);
    }

    void mute(String scope, String key, boolean enabled) {
        setConversationFlag("muted", scope, key, enabled);
    }

    private void setConversationFlag(String table, String scope, String key, boolean enabled) {
        SQLiteDatabase db = getWritableDatabase();
        if (enabled) db.execSQL("INSERT OR IGNORE INTO " + table + " VALUES(?,?)", new Object[]{scope,key});
        else db.delete(table, "scope=? AND conversation=?", new String[]{scope,key});
    }

    void hide(String scope, long id) {
        getWritableDatabase().execSQL("INSERT OR IGNORE INTO hidden VALUES(?,?)",new Object[]{scope,id});
    }

    java.util.Set<Long> hidden(String scope) {
        java.util.Set<Long> ids = new java.util.HashSet<>();
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT id FROM hidden WHERE scope=?",new String[]{scope})) {
            while (rows.moveToNext()) ids.add(rows.getLong(0));
        }
        return ids;
    }

    static String conversation(String peer, long group) { return group > 0 ? "g:" + group : "d:" + peer; }

    Map<String, InboxState> inbox(String scope) {
        Map<String, InboxState> states = new LinkedHashMap<>();
        // One statement reads drafts and the outbox from a consistent snapshot.
        try (Cursor rows = getReadableDatabase().rawQuery(
                "SELECT NULL AS intent,'' AS peer,0 AS room,body,0 AS failed,"
                        + "'' AS asset,0 AS attempted,conversation,0 AS position FROM drafts WHERE scope=? "
                        + "UNION ALL SELECT intent,peer,room,body,failed,asset,attempted,NULL,rowid FROM outbox WHERE scope=? "
                        + "ORDER BY position", new String[]{scope, scope})) {
            while (rows.moveToNext()) {
                if (rows.isNull(0)) {
                    String body = rows.getString(3);
                    if (!body.trim().isEmpty())
                        states.computeIfAbsent(rows.getString(7), key -> new InboxState()).draft = body;
                } else {
                    Outgoing item = readOutgoing(rows);
                    states.computeIfAbsent(conversation(item.peer, item.group), key -> new InboxState())
                            .outgoing.add(item);
                }
            }
        }
        return states;
    }

    String draft(String scope, String peer, long group) {
        try (Cursor row = getReadableDatabase().rawQuery(
                "SELECT body FROM drafts WHERE scope=? AND conversation=?",
                new String[]{scope, conversation(peer, group)})) {
            return row.moveToFirst() ? row.getString(0) : "";
        }
    }

    void draft(String scope, String peer, long group, String text) {
        getWritableDatabase().execSQL("INSERT OR REPLACE INTO drafts VALUES(?,?,?)",
                new Object[]{scope, conversation(peer, group), text});
    }

    Outgoing queue(String scope, String peer, long group, String text, boolean clearDraft) {
        return queue(scope,peer,group,text,clearDraft,"");
    }

    Outgoing queue(String scope, String peer, long group, String text, boolean clearDraft, String asset) {
        String id = UUID.randomUUID().toString();
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.execSQL("INSERT INTO outbox(scope,intent,peer,room,body,asset) VALUES(?,?,?,?,?,?)",
                    new Object[]{scope, id, peer, group, text, asset});
            if (clearDraft) db.execSQL("DELETE FROM drafts WHERE scope=? AND conversation=?",
                    new Object[]{scope, conversation(peer, group)});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return new Outgoing(id,peer,group,text,false,asset,false);
    }

    Outgoing next(String scope) {
        try (Cursor row = getReadableDatabase().rawQuery(
                "SELECT intent,peer,room,body,failed,asset,attempted FROM outbox "
                        + "WHERE scope=? AND failed=0 ORDER BY rowid LIMIT 1",
                new String[]{scope})) {
            return row.moveToFirst() ? readOutgoing(row) : null;
        }
    }

    private static Outgoing readOutgoing(Cursor row) {
        return new Outgoing(row.getString(0), row.getString(1), row.getLong(2), row.getString(3),
                row.getInt(4) != 0, row.getString(5), row.getInt(6) != 0);
    }

    boolean beginAttempt(String scope, Outgoing item) {
        ContentValues values = new ContentValues();
        values.put("attempted", 1);
        return getWritableDatabase().update("outbox", values, "scope=? AND intent=? AND failed=0",
                new String[]{scope, item.id}) == 1;
    }

    boolean removeQueued(String scope, Outgoing item) {
        return getWritableDatabase().delete("outbox", "scope=? AND intent=? AND attempted=?",
                new String[]{scope, item.id, item.attempted ? "1" : "0"}) == 1;
    }

    void failed(String scope, Outgoing item) {
        getWritableDatabase().execSQL("UPDATE outbox SET failed=1 WHERE scope=? AND intent=?",
                new Object[]{scope,item.id});
    }

    List<Outgoing> queued(String scope, String peer, long group) {
        List<Outgoing> items = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().rawQuery(
                "SELECT intent,peer,room,body,failed,asset,attempted FROM outbox "
                        + "WHERE scope=? AND peer=? AND room=? ORDER BY rowid",
                new String[]{scope,peer,Long.toString(group)})) {
            while (rows.moveToNext()) items.add(readOutgoing(rows));
        }
        return items;
    }

    boolean retry(String scope, Outgoing item) {
        ContentValues values = new ContentValues();
        values.put("failed", 0);
        return getWritableDatabase().update("outbox", values, "scope=? AND intent=? AND failed=1",
                new String[]{scope, item.id}) == 1;
    }

    long cursor(String scope) {
        try (Cursor row = getReadableDatabase().rawQuery(
                "SELECT cursor FROM cursors WHERE scope=?", new String[]{scope})) {
            return row.moveToFirst() ? row.getLong(0) : 0;
        }
    }

    List<JSONObject> recent(String scope) {
        List<JSONObject> events = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().rawQuery(
                "SELECT frame FROM (SELECT id,frame FROM events WHERE scope=? ORDER BY id DESC LIMIT 1000) "
                        + "ORDER BY id", new String[]{scope})) {
            while (rows.moveToNext()) events.add(new JSONObject(rows.getString(0)));
        } catch (JSONException e) {
            throw new IllegalStateException("Invalid cached event",e);
        }
        return events;
    }

    void page(String scope, JSONArray events, long position) throws JSONException {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (int i = 0; i < events.length(); ++i) save(db, scope, events.getJSONObject(i));
            db.execSQL("INSERT OR REPLACE INTO cursors VALUES(?,?)", new Object[]{scope,position});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    void event(String scope, JSONObject event) throws JSONException {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            save(db, scope, event);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    private void save(SQLiteDatabase db, String scope, JSONObject event) throws JSONException {
        long id = event.optLong("id");
        if ("retracted".equals(event.optString("event"))) {
            id = event.getLong("target_id");
            JSONObject tombstone = new JSONObject(event.toString());
            tombstone.put("id",id);
            tombstone.put("event",event.optLong("group_id") > 0 ? "group_message" : "message");
            tombstone.put("retracted",true);
            tombstone.put("text","消息已撤回");
            event = tombstone;
        }
        if (id <= 0) return;
        ContentValues values = new ContentValues();
        values.put("scope", scope);
        values.put("id", id);
        values.put("frame", event.toString());
        if (event.optBoolean("retracted")) {
            if (db.insertWithOnConflict("events",null,values,SQLiteDatabase.CONFLICT_REPLACE) == -1)
                throw new android.database.SQLException("Tombstone cache write failed");
        } else db.execSQL("INSERT OR IGNORE INTO events(scope,id,frame) VALUES(?,?,?)",
                        new Object[]{scope,id,event.toString()});
        String intent = event.optString("client_msg_id");
        if (!intent.isEmpty()) db.delete("outbox", "scope=? AND intent=?", new String[]{scope,intent});
    }

}
