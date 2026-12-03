package br.hssoftware.bluechat;

import android.content.ContentValues;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.List;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class DBHelperAudioTest {
    private static final String DATABASE_NAME = "bluechat_audio_test.db";
    private static final String DEVICE_ADDRESS = "00:11:22:33:44:55";

    private Context context;

    @Before
    public void setUp() {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        context.deleteDatabase(DATABASE_NAME);
    }

    @After
    public void tearDown() {
        context.deleteDatabase(DATABASE_NAME);
    }

    @Test
    public void audioMessagesAppearInHistoryButNotInOutgoingTextQueue() {
        DBHelper dbHelper = new DBHelper(context, DATABASE_NAME);
        UUID audioId = UUID.randomUUID();
        UUID textId = UUID.randomUUID();
        String audioPath = "audio-messages/" + audioId + ".m4a";

        dbHelper.storeLocalAudioMessage(
                DEVICE_ADDRESS, "Paired device", audioId, audioPath, 8_000, 24_000);
        dbHelper.enqueueOutgoingMessage(
                DEVICE_ADDRESS, "Paired device", "text message", textId);

        List<ChatMessage> messages = dbHelper.getMessagesForDevice(DEVICE_ADDRESS);
        assertEquals(2, messages.size());
        ChatMessage audioMessage = null;
        for (ChatMessage message : messages) {
            if ("audio".equals(message.getType())) {
                audioMessage = message;
            }
        }
        assertNotNull(audioMessage);
        assertEquals("audio", audioMessage.getType());
        assertEquals(audioPath, audioMessage.getAudioPath());
        assertEquals(8_000, audioMessage.getAudioDurationMs());
        assertEquals(24_000, audioMessage.getAudioSizeBytes());
        assertEquals("draft", audioMessage.getStatus());

        List<PendingMessageGroup> pendingGroups = dbHelper.getPendingMessageGroups();
        assertEquals(1, pendingGroups.size());
        assertEquals(1, pendingGroups.get(0).getMessages().size());
        assertEquals(textId, pendingGroups.get(0).getMessages().get(0).getMessageId());

        assertEquals(audioPath, dbHelper.deleteAudioMessage(DEVICE_ADDRESS, audioId));
        assertEquals(1, dbHelper.getMessagesForDevice(DEVICE_ADDRESS).size());
        dbHelper.close();
    }

    @Test
    public void queuedAudioIncludesItsTransferMetadataInPendingGroups() {
        DBHelper dbHelper = new DBHelper(context, DATABASE_NAME);
        UUID audioId = UUID.randomUUID();
        String audioPath = "audio-messages/" + audioId + ".m4a";
        dbHelper.storeLocalAudioMessage(
                DEVICE_ADDRESS, "Paired device", audioId, audioPath, 8_000, 24_000);

        assertTrue(dbHelper.enqueueAudioMessage(DEVICE_ADDRESS, audioId));
        assertFalse(dbHelper.enqueueAudioMessage(DEVICE_ADDRESS, audioId));

        List<PendingMessageGroup> pendingGroups = dbHelper.getPendingMessageGroups();
        assertEquals(1, pendingGroups.size());
        assertEquals(1, pendingGroups.get(0).getMessages().size());
        PendingMessage pendingMessage = pendingGroups.get(0).getMessages().get(0);
        assertTrue(pendingMessage.isAudio());
        assertEquals(audioId, pendingMessage.getMessageId());
        assertEquals(audioPath, pendingMessage.getAudioPath());
        assertEquals(8_000, pendingMessage.getAudioDurationMs());
        assertEquals(24_000, pendingMessage.getAudioSizeBytes());

        dbHelper.close();
    }

    @Test
    public void receivedAudioIsPersistedAndRecognizedForRetransmission() {
        DBHelper dbHelper = new DBHelper(context, DATABASE_NAME);
        UUID audioId = UUID.randomUUID();
        String audioPath = "audio-messages/" + audioId + ".m4a";

        assertTrue(dbHelper.storeIncomingAudioMessage(
                DEVICE_ADDRESS, "Paired device", audioId, audioPath, 8_000, 24_000));
        assertFalse(dbHelper.storeIncomingAudioMessage(
                DEVICE_ADDRESS, "Paired device", audioId, audioPath, 8_000, 24_000));
        assertTrue(dbHelper.hasMatchingIncomingAudioMessage(
                DEVICE_ADDRESS, audioId, 8_000, 24_000));

        List<ChatMessage> messages = dbHelper.getMessagesForDevice(DEVICE_ADDRESS);
        assertEquals(1, messages.size());
        assertEquals("audio", messages.get(0).getType());
        assertEquals("incoming", messages.get(0).getDirection());
        assertEquals("delivered", messages.get(0).getStatus());
        dbHelper.close();
    }

    @Test
    public void versionTwoTextMessagesArePreservedByMigration() {
        SQLiteDatabase oldDatabase = context.openOrCreateDatabase(
                DATABASE_NAME, Context.MODE_PRIVATE, null);
        oldDatabase.execSQL("CREATE TABLE conversations ("
                + "device_address TEXT PRIMARY KEY NOT NULL, "
                + "device_name TEXT NOT NULL, "
                + "updated_at INTEGER NOT NULL DEFAULT 0)");
        oldDatabase.execSQL("CREATE TABLE messages ("
                + "_id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "device_address TEXT NOT NULL, "
                + "message_uuid TEXT NOT NULL UNIQUE, "
                + "body TEXT NOT NULL, "
                + "direction TEXT NOT NULL CHECK (direction IN ('incoming', 'outgoing')), "
                + "status TEXT NOT NULL CHECK (status IN ('pending', 'sent', 'delivered', 'failed')), "
                + "created_at INTEGER NOT NULL, "
                + "FOREIGN KEY (device_address) REFERENCES conversations(device_address) "
                + "ON DELETE CASCADE)");
        ContentValues conversation = new ContentValues();
        conversation.put("device_address", DEVICE_ADDRESS);
        conversation.put("device_name", "Paired device");
        conversation.put("updated_at", 1);
        oldDatabase.insertOrThrow("conversations", null, conversation);

        UUID messageId = UUID.randomUUID();
        ContentValues message = new ContentValues();
        message.put("device_address", DEVICE_ADDRESS);
        message.put("message_uuid", messageId.toString());
        message.put("body", "existing message");
        message.put("direction", "outgoing");
        message.put("status", "pending");
        message.put("created_at", 2);
        oldDatabase.insertOrThrow("messages", null, message);
        oldDatabase.setVersion(2);
        oldDatabase.close();

        DBHelper dbHelper = new DBHelper(context, DATABASE_NAME);
        List<ChatMessage> messages = dbHelper.getMessagesForDevice(DEVICE_ADDRESS);
        assertEquals(1, messages.size());
        ChatMessage migratedMessage = messages.get(0);
        assertEquals(messageId, migratedMessage.getMessageId());
        assertEquals("text", migratedMessage.getType());
        assertEquals("existing message", migratedMessage.getBody());
        assertNull(migratedMessage.getAudioPath());
        assertEquals(1, dbHelper.getPendingMessageGroups().size());
        dbHelper.close();
    }
}
