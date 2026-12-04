package br.hssoftware.bluechat;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class DBHelper extends SQLiteOpenHelper {
    private static final String DATABASE_NAME = "bluechat.db";
    private static final int DATABASE_VERSION = 3;

    public DBHelper(Context context) {
        this(context, DATABASE_NAME);
    }

    DBHelper(Context context, String databaseName) {
        super(context, databaseName, null, DATABASE_VERSION);
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        db.setForeignKeyConstraintsEnabled(true);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE conversations ("
                + "device_address TEXT PRIMARY KEY NOT NULL, "
                + "device_name TEXT NOT NULL, "
                + "updated_at INTEGER NOT NULL DEFAULT 0)");

        createMessagesTable(db, "messages");

        db.execSQL("CREATE INDEX index_messages_device_created "
                + "ON messages(device_address, created_at)");

        db.execSQL("CREATE INDEX index_messages_pending_device "
                + "ON messages(message_type, status, device_address, created_at)");
    }

    private static void createMessagesTable(SQLiteDatabase db, String tableName) {
        db.execSQL("CREATE TABLE " + tableName + " ("
                + "_id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "device_address TEXT NOT NULL, "
                + "message_uuid TEXT NOT NULL UNIQUE, "
                + "message_type TEXT NOT NULL CHECK (message_type IN ('text', 'audio')), "
                + "body TEXT NOT NULL DEFAULT '', "
                + "audio_path TEXT, "
                + "audio_duration_ms INTEGER, "
                + "audio_size_bytes INTEGER, "
                + "direction TEXT NOT NULL CHECK (direction IN ('incoming', 'outgoing')), "
                + "status TEXT NOT NULL CHECK (status IN ('draft', 'pending', 'sent', 'delivered', 'failed')), "
                + "created_at INTEGER NOT NULL, "
                + "CHECK ((message_type = 'text' AND audio_path IS NULL "
                + "AND audio_duration_ms IS NULL AND audio_size_bytes IS NULL) "
                + "OR (message_type = 'audio' AND body = '' AND audio_path IS NOT NULL "
                + "AND audio_duration_ms > 0 AND audio_size_bytes > 0)), "
                + "CHECK (status != 'draft' OR (direction = 'outgoing' "
                + "AND message_type = 'audio')), "
                + "FOREIGN KEY (device_address) REFERENCES conversations(device_address) "
                + "ON DELETE CASCADE)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE messages ADD COLUMN message_uuid TEXT");
            List<Long> messageIds = new ArrayList<>();
            try (Cursor cursor = db.query("messages", new String[]{"_id"},
                    null, null, null, null, null)) {
                while (cursor.moveToNext()) {
                    messageIds.add(cursor.getLong(0));
                }
            }
            for (Long messageId : messageIds) {
                ContentValues values = new ContentValues();
                values.put("message_uuid", UUID.randomUUID().toString());
                db.update("messages", values, "_id = ?",
                        new String[]{Long.toString(messageId)});
            }
            db.execSQL("CREATE UNIQUE INDEX index_messages_uuid ON messages(message_uuid)");
        }
        if (oldVersion < 3) {
            createMessagesTable(db, "messages_v3");
            db.execSQL("INSERT INTO messages_v3 "
                    + "(_id, device_address, message_uuid, message_type, body, direction, status, created_at) "
                    + "SELECT _id, device_address, message_uuid, 'text', body, direction, status, created_at "
                    + "FROM messages");
            db.execSQL("DROP TABLE messages");
            db.execSQL("ALTER TABLE messages_v3 RENAME TO messages");
            db.execSQL("CREATE INDEX index_messages_device_created "
                    + "ON messages(device_address, created_at)");
            db.execSQL("CREATE INDEX index_messages_pending_device "
                    + "ON messages(message_type, status, device_address, created_at)");
        }
    }

    public synchronized void enqueueOutgoingMessage(
            String deviceAddress, String deviceName, String body, UUID messageId) {
        MessageFrame.text(messageId, body);
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ensureConversation(db, deviceAddress, deviceName);
            ContentValues message = new ContentValues();
            message.put("device_address", deviceAddress);
            message.put("message_uuid", messageId.toString());
            message.put("message_type", "text");
            message.put("body", body);
            message.put("direction", "outgoing");
            message.put("status", "pending");
            message.put("created_at", System.currentTimeMillis());
            db.insertOrThrow("messages", null, message);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public synchronized boolean storeIncomingMessage(
            String deviceAddress, String deviceName, UUID messageId, String body) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ensureConversation(db, deviceAddress, deviceName);
            try (Cursor cursor = db.query("messages", new String[]{"_id"},
                    "message_uuid = ?", new String[]{messageId.toString()},
                    null, null, null, "1")) {
                if (cursor.moveToFirst()) {
                    db.setTransactionSuccessful();
                    return false;
                }
            }

            ContentValues message = new ContentValues();
            message.put("device_address", deviceAddress);
            message.put("message_uuid", messageId.toString());
            message.put("message_type", "text");
            message.put("body", body);
            message.put("direction", "incoming");
            message.put("status", "delivered");
            message.put("created_at", System.currentTimeMillis());
            db.insertOrThrow("messages", null, message);
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }

    public synchronized void storeLocalAudioMessage(
            String deviceAddress,
            String deviceName,
            UUID messageId,
            String relativePath,
            long durationMs,
            long sizeBytes) {
        if (relativePath == null || !relativePath.startsWith("audio-messages/")
                || relativePath.contains("..")
                || durationMs <= 0 || durationMs > 120_000L
                || sizeBytes <= 0 || sizeBytes > 2L * 1024L * 1024L) {
            throw new IllegalArgumentException("Invalid local audio message metadata");
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ensureConversation(db, deviceAddress, deviceName);
            ContentValues message = new ContentValues();
            message.put("device_address", deviceAddress);
            message.put("message_uuid", messageId.toString());
            message.put("message_type", "audio");
            message.put("body", "");
            message.put("audio_path", relativePath);
            message.put("audio_duration_ms", durationMs);
            message.put("audio_size_bytes", sizeBytes);
            message.put("direction", "outgoing");
            message.put("status", "draft");
            message.put("created_at", System.currentTimeMillis());
            db.insertOrThrow("messages", null, message);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public synchronized boolean enqueueAudioMessage(String deviceAddress, UUID messageId) {
        ContentValues values = new ContentValues();
        values.put("status", "pending");
        int updated = getWritableDatabase().update("messages", values,
                "device_address = ? AND message_uuid = ? AND message_type = 'audio' "
                        + "AND direction = 'outgoing' AND status = 'draft'",
                new String[]{deviceAddress, messageId.toString()});
        return updated == 1;
    }

    public synchronized boolean hasMatchingIncomingAudioMessage(
            String deviceAddress, UUID messageId, long durationMs, long sizeBytes) {
        return matchesExistingIncomingAudioMessage(
                getReadableDatabase(), deviceAddress, messageId, durationMs, sizeBytes);
    }

    public synchronized boolean storeIncomingAudioMessage(
            String deviceAddress,
            String deviceName,
            UUID messageId,
            String relativePath,
            long durationMs,
            long sizeBytes) {
        if (relativePath == null || !relativePath.startsWith("audio-messages/")
                || relativePath.contains("..")
                || durationMs <= 0 || durationMs > MessageFrame.MAX_AUDIO_DURATION_MS
                || sizeBytes <= 0 || sizeBytes > MessageFrame.MAX_AUDIO_SIZE_BYTES) {
            throw new IllegalArgumentException("Invalid incoming audio message metadata");
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ensureConversation(db, deviceAddress, deviceName);
            if (matchesExistingIncomingAudioMessage(
                    db, deviceAddress, messageId, durationMs, sizeBytes)) {
                db.setTransactionSuccessful();
                return false;
            }

            ContentValues message = new ContentValues();
            message.put("device_address", deviceAddress);
            message.put("message_uuid", messageId.toString());
            message.put("message_type", "audio");
            message.put("body", "");
            message.put("audio_path", relativePath);
            message.put("audio_duration_ms", durationMs);
            message.put("audio_size_bytes", sizeBytes);
            message.put("direction", "incoming");
            message.put("status", "delivered");
            message.put("created_at", System.currentTimeMillis());
            db.insertOrThrow("messages", null, message);
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }

    public synchronized List<PendingMessageGroup> getPendingMessageGroups() {
        Map<String, List<PendingMessage>> messagesByDevice = new LinkedHashMap<>();
        try (Cursor cursor = getReadableDatabase().query("messages",
                new String[]{"device_address", "message_type", "body", "audio_path",
                        "audio_duration_ms", "audio_size_bytes", "message_uuid"},
                "direction = 'outgoing' "
                        + "AND status IN ('pending', 'sent')",
                null, null, null, "device_address, created_at, _id")) {
            while (cursor.moveToNext()) {
                String address = cursor.getString(0);
                List<PendingMessage> messages = messagesByDevice.get(address);
                if (messages == null) {
                    messages = new ArrayList<>();
                    messagesByDevice.put(address, messages);
                }
                messages.add(new PendingMessage(
                        cursor.getString(1),
                        cursor.getString(2),
                        cursor.getString(3),
                        cursor.isNull(4) ? 0 : cursor.getLong(4),
                        cursor.isNull(5) ? 0 : cursor.getLong(5),
                        UUID.fromString(cursor.getString(6))));
            }
        }

        List<PendingMessageGroup> groups = new ArrayList<>();
        for (Map.Entry<String, List<PendingMessage>> entry : messagesByDevice.entrySet()) {
            groups.add(new PendingMessageGroup(entry.getKey(), entry.getValue()));
        }
        return groups;
    }

    public synchronized List<ChatMessage> getMessagesForDevice(String deviceAddress) {
        List<ChatMessage> messages = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query("messages",
                new String[]{"message_uuid", "message_type", "body", "audio_path",
                        "audio_duration_ms", "audio_size_bytes", "direction", "status",
                        "created_at"},
                "device_address = ?", new String[]{deviceAddress},
                null, null, "created_at, _id")) {
            while (cursor.moveToNext()) {
                messages.add(new ChatMessage(
                        UUID.fromString(cursor.getString(0)),
                        cursor.getString(1),
                        cursor.getString(2),
                        cursor.getString(3),
                        cursor.isNull(4) ? 0 : cursor.getLong(4),
                        cursor.isNull(5) ? 0 : cursor.getLong(5),
                        cursor.getString(6),
                        cursor.getString(7),
                        cursor.getLong(8)));
            }
        }
        return messages;
    }

    public synchronized List<Conversation> getConversations() {
        List<Conversation> conversations = new ArrayList<>();
        String sql = "SELECT c.device_address, c.device_name, m.message_type, m.body "
                + "FROM conversations c "
                + "LEFT JOIN messages m ON m._id = ("
                + "SELECT _id FROM messages WHERE device_address = c.device_address "
                + "ORDER BY created_at DESC, _id DESC LIMIT 1) "
                + "ORDER BY MAX(COALESCE(m.created_at, 0), c.updated_at) DESC, "
                + "c.device_name COLLATE NOCASE";
        try (Cursor cursor = getReadableDatabase().rawQuery(sql, null)) {
            while (cursor.moveToNext()) {
                conversations.add(new Conversation(
                        cursor.getString(0),
                        cursor.getString(1),
                        cursor.isNull(2) ? null : cursor.getString(2),
                        cursor.isNull(3) ? null : cursor.getString(3)));
            }
        }
        return conversations;
    }

    public synchronized void createOrUpdateConversation(
            String deviceAddress, String deviceName) {
        ensureConversation(getWritableDatabase(), deviceAddress, deviceName);
    }

    public synchronized List<String> deleteConversation(String deviceAddress) {
        SQLiteDatabase db = getWritableDatabase();
        List<String> audioPaths = new ArrayList<>();
        db.beginTransaction();
        try {
            try (Cursor cursor = db.query("messages", new String[]{"audio_path"},
                    "device_address = ? AND message_type = 'audio' AND audio_path IS NOT NULL",
                    new String[]{deviceAddress}, null, null, null)) {
                while (cursor.moveToNext()) {
                    audioPaths.add(cursor.getString(0));
                }
            }
            db.delete("conversations", "device_address = ?", new String[]{deviceAddress});
            db.setTransactionSuccessful();
            return audioPaths;
        } finally {
            db.endTransaction();
        }
    }

    public synchronized String deleteAudioMessage(String deviceAddress, UUID messageId) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            String relativePath = null;
            try (Cursor cursor = db.query("messages", new String[]{"audio_path"},
                    "device_address = ? AND message_uuid = ? AND message_type = 'audio'",
                    new String[]{deviceAddress, messageId.toString()},
                    null, null, null, "1")) {
                if (cursor.moveToFirst()) {
                    relativePath = cursor.getString(0);
                }
            }
            if (relativePath != null) {
                db.delete("messages",
                        "device_address = ? AND message_uuid = ? AND message_type = 'audio'",
                        new String[]{deviceAddress, messageId.toString()});
            }
            db.setTransactionSuccessful();
            return relativePath;
        } finally {
            db.endTransaction();
        }
    }

    public synchronized void markMessageSent(UUID messageId) {
        updateMessageStatus(messageId, "sent");
    }

    public synchronized void markMessageDelivered(String deviceAddress, UUID messageId) {
        ContentValues values = new ContentValues();
        values.put("status", "delivered");
        getWritableDatabase().update("messages", values,
                "message_uuid = ? AND device_address = ?",
                new String[]{messageId.toString(), deviceAddress});
    }

    public synchronized void markMessageFailed(UUID messageId) {
        updateMessageStatus(messageId, "failed");
    }

    private void updateMessageStatus(UUID messageId, String status) {
        ContentValues values = new ContentValues();
        values.put("status", status);
        getWritableDatabase().update("messages", values, "message_uuid = ?",
                new String[]{messageId.toString()});
    }

    private static void ensureConversation(
            SQLiteDatabase db, String deviceAddress, String deviceName) {
        ContentValues conversation = new ContentValues();
        conversation.put("device_address", deviceAddress);
        conversation.put("device_name", deviceName);
        conversation.put("updated_at", System.currentTimeMillis());
        db.insertWithOnConflict("conversations", null, conversation,
                SQLiteDatabase.CONFLICT_IGNORE);
        db.update("conversations", conversation, "device_address = ?",
                new String[]{deviceAddress});
    }

    private static boolean matchesExistingIncomingAudioMessage(
            SQLiteDatabase db,
            String deviceAddress,
            UUID messageId,
            long durationMs,
            long sizeBytes) {
        try (Cursor cursor = db.query("messages",
                new String[]{"device_address", "message_type", "direction",
                        "audio_duration_ms", "audio_size_bytes"},
                "message_uuid = ?", new String[]{messageId.toString()},
                null, null, null, "1")) {
            if (!cursor.moveToFirst()) {
                return false;
            }
            boolean matchingMessage = deviceAddress.equals(cursor.getString(0))
                    && "audio".equals(cursor.getString(1))
                    && "incoming".equals(cursor.getString(2))
                    && !cursor.isNull(3) && cursor.getLong(3) == durationMs
                    && !cursor.isNull(4) && cursor.getLong(4) == sizeBytes;
            if (!matchingMessage) {
                throw new IllegalStateException(
                        "Incoming audio UUID conflicts with an existing message");
            }
            return true;
        }
    }
}
