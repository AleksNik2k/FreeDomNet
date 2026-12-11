package com.google.location.nearby.apps.connectedcrossroad;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

final class ChatStore extends SQLiteOpenHelper {

    private static final String DATABASE_NAME = "manet_messenger.db";
    private static final int DATABASE_VERSION = 7;
    private final E2eeCrypto crypto;

    ChatStore(Context context, E2eeCrypto crypto) {
        super(context, DATABASE_NAME, null, DATABASE_VERSION);
        this.crypto = crypto;
    }

    @Override
    public void onCreate(SQLiteDatabase database) {
        database.execSQL("CREATE TABLE contacts ("
                + "address INTEGER PRIMARY KEY, uid TEXT NOT NULL DEFAULT '', "
                + "nickname TEXT NOT NULL, last_seen INTEGER NOT NULL, "
                + "pinned INTEGER NOT NULL DEFAULT 0, archived INTEGER NOT NULL DEFAULT 0, "
                + "favorite INTEGER NOT NULL DEFAULT 0)");
        database.execSQL("CREATE TABLE messages ("
                + "id TEXT PRIMARY KEY, peer_address INTEGER NOT NULL, body TEXT NOT NULL, "
                + "timestamp INTEGER NOT NULL, outgoing INTEGER NOT NULL, delivered INTEGER NOT NULL, "
                + "unread INTEGER NOT NULL DEFAULT 0, reaction TEXT NOT NULL DEFAULT '', "
                + "deleted INTEGER NOT NULL DEFAULT 0, edited INTEGER NOT NULL DEFAULT 0, "
                + "reply_to TEXT NOT NULL DEFAULT '')");
        database.execSQL("CREATE INDEX messages_peer_time ON messages(peer_address, timestamp)");
        database.execSQL("CREATE TABLE statuses ("
                + "id TEXT PRIMARY KEY, uid TEXT NOT NULL, nickname TEXT NOT NULL, "
                + "body TEXT NOT NULL, timestamp INTEGER NOT NULL)");
        database.execSQL("CREATE TABLE groups ("
                + "id TEXT PRIMARY KEY, name TEXT NOT NULL, members TEXT NOT NULL, "
                + "created_at INTEGER NOT NULL)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase database, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            database.execSQL(
                    "ALTER TABLE messages ADD COLUMN unread INTEGER NOT NULL DEFAULT 0");
            database.execSQL(
                    "ALTER TABLE contacts ADD COLUMN uid TEXT NOT NULL DEFAULT ''");
        }
        if (oldVersion < 3) {
            database.execSQL("CREATE TABLE IF NOT EXISTS statuses ("
                    + "id TEXT PRIMARY KEY, uid TEXT NOT NULL, nickname TEXT NOT NULL, "
                    + "body TEXT NOT NULL, timestamp INTEGER NOT NULL)");
        }
        if (oldVersion < 4) {
            database.execSQL(
                    "ALTER TABLE messages ADD COLUMN reaction TEXT NOT NULL DEFAULT ''");
        }
        if (oldVersion < 5) {
            database.execSQL("CREATE TABLE IF NOT EXISTS groups ("
                    + "id TEXT PRIMARY KEY, name TEXT NOT NULL, members TEXT NOT NULL, "
                    + "created_at INTEGER NOT NULL)");
        }
        if (oldVersion < 6) {
            database.execSQL(
                    "ALTER TABLE contacts ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0");
            database.execSQL(
                    "ALTER TABLE contacts ADD COLUMN archived INTEGER NOT NULL DEFAULT 0");
            database.execSQL(
                    "ALTER TABLE contacts ADD COLUMN favorite INTEGER NOT NULL DEFAULT 0");
        }
        if (oldVersion < 7) {
            database.execSQL(
                    "ALTER TABLE messages ADD COLUMN deleted INTEGER NOT NULL DEFAULT 0");
            database.execSQL(
                    "ALTER TABLE messages ADD COLUMN edited INTEGER NOT NULL DEFAULT 0");
            database.execSQL(
                    "ALTER TABLE messages ADD COLUMN reply_to TEXT NOT NULL DEFAULT ''");
        }
    }

    synchronized void saveContact(short address, String nickname, long seenAt) {
        saveContact(address, nickname, "", seenAt);
    }

    synchronized void saveContact(short address, String nickname, String uid, long seenAt) {
        ContentValues values = new ContentValues();
        values.put("address", address);
        values.put("uid", uid == null ? "" : uid);
        values.put("nickname", nickname == null || nickname.trim().isEmpty()
                ? "Device #" + address : nickname);
        values.put("last_seen", seenAt);
        getWritableDatabase().insertWithOnConflict(
                "contacts", null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }

    synchronized void migrateAddress(String uid, short newAddress, String nickname) {
        if (uid == null || uid.isEmpty()) {
            return;
        }
        SQLiteDatabase database = getWritableDatabase();
        database.beginTransaction();
        try {
            try (Cursor cursor = database.query(
                    "contacts", new String[]{"address"},
                    "uid = ?", new String[]{uid},
                    null, null, null, "1")) {
                if (cursor.moveToFirst()) {
                    short oldAddress = (short) cursor.getInt(0);
                    if (oldAddress != newAddress) {
                        database.execSQL(
                                "UPDATE messages SET peer_address = ? "
                                        + "WHERE peer_address = ?",
                                new Object[]{(int) newAddress, (int) oldAddress});
                    }
                }
            }
            ContentValues values = new ContentValues();
            values.put("address", newAddress);
            values.put("uid", uid);
            values.put("nickname", nickname);
            values.put("last_seen", System.currentTimeMillis());
            database.delete("contacts", "address = ?",
                    new String[]{String.valueOf(newAddress)});
            if (database.update("contacts", values, "uid = ?", new String[]{uid}) == 0) {
                database.insert("contacts", null, values);
            }
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
    }

    synchronized List<Contact> getContacts() {
        List<Contact> contacts = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query(
                "contacts",
                new String[]{"address", "uid", "nickname", "last_seen",
                        "pinned", "archived", "favorite"},
                "archived = 0", null, null, null,
                "pinned DESC, last_seen DESC")) {
            while (cursor.moveToNext()) {
                short address = (short) cursor.getInt(0);
                contacts.add(new Contact(
                        address,
                        cursor.getString(2),
                        cursor.getLong(3),
                        cursor.getString(1),
                        getLastMessageBody(address),
                        getUnreadCount(address),
                        cursor.getInt(4) != 0,
                        cursor.getInt(5) != 0,
                        cursor.getInt(6) != 0));
            }
        }
        return contacts;
    }

    synchronized boolean saveMessage(ChatMessage message) {
        ContentValues values = new ContentValues();
        values.put("id", message.id);
        values.put("peer_address", message.peerAddress);
        try {
            values.put("body", crypto.encryptLocal(message.body));
        } catch (Exception e) {
            throw new IllegalStateException("Unable to encrypt local message history", e);
        }
        values.put("timestamp", message.timestamp);
        values.put("outgoing", message.outgoing ? 1 : 0);
        values.put("delivered", message.delivered ? 1 : 0);
        values.put("unread", !message.outgoing ? 1 : 0);
        values.put("reaction", message.reaction);
        values.put("deleted", message.deleted ? 1 : 0);
        values.put("edited", message.edited ? 1 : 0);
        values.put("reply_to", message.replyToId);
        return getWritableDatabase().insertWithOnConflict(
                "messages", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1;
    }

    synchronized List<ChatMessage> getMessages(short peerAddress) {
        List<ChatMessage> messages = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query(
                "messages",
                new String[]{"id", "peer_address", "body", "timestamp", "outgoing",
                        "delivered", "reaction", "deleted", "edited", "reply_to"},
                "peer_address = ?", new String[]{String.valueOf(peerAddress)},
                null, null, "timestamp ASC")) {
            while (cursor.moveToNext()) {
                messages.add(new ChatMessage(
                        cursor.getString(0),
                        (short) cursor.getInt(1),
                        cursor.getInt(7) != 0
                                ? "This message was deleted"
                                : decryptBody(cursor.getString(2)),
                        cursor.getLong(3),
                        cursor.getInt(4) != 0,
                        cursor.getInt(5) != 0,
                        cursor.getString(6),
                        cursor.getInt(7) != 0,
                        cursor.getInt(8) != 0,
                        cursor.getString(9)));
            }
        }
        return messages;
    }

    synchronized List<ChatMessage> getPendingMessages() {
        List<ChatMessage> messages = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query(
                "messages",
                new String[]{"id", "peer_address", "body", "timestamp", "outgoing",
                        "delivered", "reaction", "deleted", "edited", "reply_to"},
                "outgoing = 1 AND delivered = 0", null,
                null, null, "timestamp ASC")) {
            while (cursor.moveToNext()) {
                messages.add(new ChatMessage(
                        cursor.getString(0),
                        (short) cursor.getInt(1),
                        decryptBody(cursor.getString(2)),
                        cursor.getLong(3),
                        true,
                        false,
                        cursor.getString(6)));
            }
        }
        return messages;
    }

    synchronized void markDelivered(String messageId, short peerAddress) {
        ContentValues values = new ContentValues();
        values.put("delivered", 1);
        getWritableDatabase().update("messages", values,
                "id = ? AND peer_address = ? AND outgoing = 1",
                new String[]{messageId, String.valueOf(peerAddress)});
    }

    synchronized void markRead(short peerAddress) {
        ContentValues values = new ContentValues();
        values.put("unread", 0);
        getWritableDatabase().update("messages", values,
                "peer_address = ? AND unread = 1",
                new String[]{String.valueOf(peerAddress)});
    }

    synchronized void setReaction(String messageId, short peerAddress, String reaction) {
        ContentValues values = new ContentValues();
        values.put("reaction", reaction);
        getWritableDatabase().update("messages", values,
                "id = ?", new String[]{messageId});
    }

    synchronized void setChatPinned(short address, boolean pinned) {
        ContentValues values = new ContentValues();
        values.put("pinned", pinned ? 1 : 0);
        getWritableDatabase().update("contacts", values,
                "address = ?", new String[]{String.valueOf(address)});
    }

    synchronized void setChatArchived(short address, boolean archived) {
        ContentValues values = new ContentValues();
        values.put("archived", archived ? 1 : 0);
        getWritableDatabase().update("contacts", values,
                "address = ?", new String[]{String.valueOf(address)});
    }

    synchronized void setChatFavorite(short address, boolean favorite) {
        ContentValues values = new ContentValues();
        values.put("favorite", favorite ? 1 : 0);
        getWritableDatabase().update("contacts", values,
                "address = ?", new String[]{String.valueOf(address)});
    }

    synchronized List<Contact> getFavorites() {
        List<Contact> favorites = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query(
                "contacts",
                new String[]{"address", "uid", "nickname", "last_seen",
                        "pinned", "archived", "favorite"},
                "favorite = 1 AND archived = 0", null, null, null,
                "pinned DESC, last_seen DESC")) {
            while (cursor.moveToNext()) {
                short address = (short) cursor.getInt(0);
                favorites.add(new Contact(
                        address, cursor.getString(2), cursor.getLong(3),
                        cursor.getString(1), getLastMessageBody(address),
                        getUnreadCount(address), cursor.getInt(4) != 0,
                        cursor.getInt(5) != 0, true));
            }
        }
        return favorites;
    }

    synchronized void editMessage(String messageId, String newBody) {
        try {
            ContentValues values = new ContentValues();
            values.put("body", crypto.encryptLocal(newBody));
            values.put("edited", 1);
            getWritableDatabase().update("messages", values,
                    "id = ? AND outgoing = 1",
                    new String[]{messageId});
        } catch (Exception e) {
            throw new IllegalStateException("Unable to edit message", e);
        }
    }

    synchronized void editIncomingMessage(String messageId, short peerAddress,
                                          String newBody) {
        try {
            ContentValues values = new ContentValues();
            values.put("body", crypto.encryptLocal(newBody));
            values.put("edited", 1);
            getWritableDatabase().update("messages", values,
                    "id = ? AND peer_address = ?",
                    new String[]{messageId, String.valueOf(peerAddress)});
        } catch (Exception e) {
            throw new IllegalStateException("Unable to import edited message", e);
        }
    }

    synchronized void deleteMessage(String messageId, boolean forEveryone) {
        if (forEveryone) {
            ContentValues values = new ContentValues();
            values.put("deleted", 1);
            values.put("body", "");
            getWritableDatabase().update("messages", values,
                    "id = ?", new String[]{messageId});
        } else {
            getWritableDatabase().delete("messages",
                    "id = ?", new String[]{messageId});
        }
    }

    synchronized void deleteChat(short address) {
        SQLiteDatabase database = getWritableDatabase();
        database.beginTransaction();
        try {
            database.delete("messages", "peer_address = ?",
                    new String[]{String.valueOf(address)});
            database.delete("contacts", "address = ?",
                    new String[]{String.valueOf(address)});
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
    }

    synchronized void saveGroup(String id, String name, String members) {
        ContentValues values = new ContentValues();
        values.put("id", id);
        values.put("name", name);
        values.put("members", members);
        values.put("created_at", System.currentTimeMillis());
        getWritableDatabase().insertWithOnConflict(
                "groups", null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }

    synchronized void saveStatus(String id, String uid, String nickname,
                                 String body, long timestamp) {
        ContentValues values = new ContentValues();
        values.put("id", id);
        values.put("uid", uid);
        values.put("nickname", nickname);
        values.put("body", body);
        values.put("timestamp", timestamp);
        getWritableDatabase().insertWithOnConflict(
                "statuses", null, values, SQLiteDatabase.CONFLICT_REPLACE);
        getWritableDatabase().delete(
                "statuses", "timestamp < ?",
                new String[]{String.valueOf(
                        System.currentTimeMillis() - 24L * 60L * 60L * 1000L)});
    }

    private String getLastMessageBody(short peerAddress) {
        try (Cursor cursor = getReadableDatabase().query(
                "messages",
                new String[]{"body", "deleted"},
                "peer_address = ?",
                new String[]{String.valueOf(peerAddress)},
                null, null, "timestamp DESC", "1")) {
            if (cursor.moveToFirst()) {
                if (cursor.getInt(1) != 0) {
                    return "This message was deleted";
                }
                return decryptBody(cursor.getString(0));
            }
        }
        return null;
    }

    private int getUnreadCount(short peerAddress) {
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT COUNT(*) FROM messages "
                        + "WHERE peer_address = ? AND outgoing = 0 AND unread = 1",
                new String[]{String.valueOf(peerAddress)})) {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        }
    }

    synchronized List<Status> getStatuses() {
        List<Status> statuses = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query(
                "statuses",
                new String[]{"id", "uid", "nickname", "body", "timestamp"},
                "timestamp >= ?",
                new String[]{String.valueOf(
                        System.currentTimeMillis() - 24L * 60L * 60L * 1000L)},
                null, null, "timestamp DESC")) {
            while (cursor.moveToNext()) {
                statuses.add(new Status(
                        cursor.getString(0),
                        cursor.getString(1),
                        cursor.getString(2),
                        cursor.getString(3),
                        cursor.getLong(4)));
            }
        }
        return statuses;
    }

    private String decryptBody(String encryptedBody) {
        try {
            return crypto.decryptLocal(encryptedBody);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to decrypt local message history", e);
        }
    }

    synchronized String exportHistory() {
        JSONArray messages = new JSONArray();
        try (Cursor cursor = getReadableDatabase().query(
                "messages",
                new String[]{"id", "peer_address", "body", "timestamp", "outgoing", "delivered", "reaction"},
                null, null, null, null, "timestamp ASC")) {
            while (cursor.moveToNext()) {
                try {
                    JSONObject message = new JSONObject();
                    message.put("id", cursor.getString(0));
                    message.put("peerAddress", cursor.getShort(1));
                    message.put("body", decryptBody(cursor.getString(2)));
                    message.put("timestamp", cursor.getLong(3));
                    message.put("outgoing", cursor.getInt(4) != 0);
                    message.put("delivered", cursor.getInt(5) != 0);
                    message.put("reaction", cursor.getString(6));
                    messages.put(message);
                } catch (Exception ignored) {
                }
            }
        }
        return messages.toString();
    }

    synchronized void importHistory(String history) {
        try {
            JSONArray messages = new JSONArray(history);
            SQLiteDatabase database = getWritableDatabase();
            database.beginTransaction();
            try {
                for (int i = 0; i < messages.length(); i++) {
                    JSONObject message = messages.getJSONObject(i);
                    saveMessage(new ChatMessage(
                            message.getString("id"),
                            (short) message.getInt("peerAddress"),
                            message.getString("body"),
                            message.getLong("timestamp"),
                            message.getBoolean("outgoing"),
                            message.getBoolean("delivered"),
                            message.optString("reaction", "")));
                }
                database.setTransactionSuccessful();
            } finally {
                database.endTransaction();
            }
        } catch (Exception e) {
            throw new IllegalStateException("Unable to import chat history", e);
        }
    }

    static final class Contact {
        final short address;
        final String nickname;
        final long lastSeen;
        final String uid;
        final String lastMessage;
        final int unreadCount;
        final boolean pinned;
        final boolean archived;
        final boolean favorite;

        Contact(short address, String nickname, long lastSeen,
                String uid, String lastMessage, int unreadCount,
                boolean pinned, boolean archived, boolean favorite) {
            this.address = address;
            this.nickname = nickname;
            this.lastSeen = lastSeen;
            this.uid = uid;
            this.lastMessage = lastMessage;
            this.unreadCount = unreadCount;
            this.pinned = pinned;
            this.archived = archived;
            this.favorite = favorite;
        }
    }

    static final class Status {
        final String id;
        final String uid;
        final String nickname;
        final String body;
        final long timestamp;

        Status(String id, String uid, String nickname,
               String body, long timestamp) {
            this.id = id;
            this.uid = uid;
            this.nickname = nickname;
            this.body = body;
            this.timestamp = timestamp;
        }
    }
}
