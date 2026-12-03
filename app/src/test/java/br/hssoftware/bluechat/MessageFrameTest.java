package br.hssoftware.bluechat;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.UUID;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

public class MessageFrameTest {
    private static final UUID MESSAGE_ID =
            UUID.fromString("c2da42e6-62fd-4ee9-a66e-47bfadbc2ab8");

    @Test
    public void textFrameRoundTripsUtf8AndMessageId() throws Exception {
        MessageFrame original = MessageFrame.text(MESSAGE_ID, "Olá, BlueChat 👋");

        MessageFrame decoded = MessageFrame.decode(original.encode());

        assertEquals(MessageFrame.Type.TEXT, decoded.getType());
        assertEquals(MESSAGE_ID, decoded.getMessageId());
        assertEquals("Olá, BlueChat 👋", decoded.getText());
    }

    @Test
    public void acknowledgementUsesSameIdAndNoPayload() throws Exception {
        MessageFrame decoded = MessageFrame.decode(MessageFrame.acknowledgement(MESSAGE_ID).encode());

        assertEquals(MessageFrame.Type.ACK, decoded.getType());
        assertEquals(MESSAGE_ID, decoded.getMessageId());
        assertArrayEquals(new byte[0], decoded.getPayload());
    }

    @Test
    public void readFromHandlesShortReadsAndConsecutiveFrames() throws Exception {
        byte[] firstFrame = MessageFrame.text(MESSAGE_ID, "primeira").encode();
        byte[] secondFrame = MessageFrame.acknowledgement(MESSAGE_ID).encode();
        ByteArrayOutputStream combined = new ByteArrayOutputStream();
        combined.write(firstFrame);
        combined.write(secondFrame);

        InputStream input = new ShortReadInputStream(combined.toByteArray(), 3);

        assertEquals("primeira", MessageFrame.readFrom(input).getText());
        assertEquals(MessageFrame.Type.ACK, MessageFrame.readFrom(input).getType());
        assertNull(MessageFrame.readFrom(input));
    }

    @Test
    public void rejectsPayloadAboveMaximumBeforeReadingIt() {
        byte[] header = new byte[MessageFrame.HEADER_SIZE];
        ByteBuffer buffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN);
        buffer.put((byte) 0x42);
        buffer.put((byte) 0x43);
        buffer.put((byte) MessageFrame.VERSION);
        buffer.put((byte) 0x01);
        buffer.position(4);
        buffer.putLong(MESSAGE_ID.getMostSignificantBits());
        buffer.putLong(MESSAGE_ID.getLeastSignificantBits());
        buffer.putInt(MessageFrame.MAX_PAYLOAD_BYTES + 1);

        assertThrows(IOException.class, () -> MessageFrame.decode(header));
    }

    @Test
    public void rejectsTruncatedPayload() {
        byte[] encoded = MessageFrame.text(MESSAGE_ID, "texto").encode();
        byte[] truncated = new byte[encoded.length - 1];
        System.arraycopy(encoded, 0, truncated, 0, truncated.length);

        assertThrows(EOFException.class, () -> MessageFrame.decode(truncated));
    }

    @Test
    public void rejectsTextLargerThanLimit() {
        String text = new String(new char[MessageFrame.MAX_PAYLOAD_BYTES + 1]).replace('\0', 'a');

        assertThrows(IllegalArgumentException.class, () -> MessageFrame.text(MESSAGE_ID, text));
    }

    @Test
    public void acceptsTextAtMaximumPayloadSize() throws Exception {
        String text = new String(new char[MessageFrame.MAX_PAYLOAD_BYTES]).replace('\0', 'a');

        byte[] encoded = MessageFrame.text(MESSAGE_ID, text).encode();

        assertEquals(MessageFrame.HEADER_SIZE + MessageFrame.MAX_PAYLOAD_BYTES, encoded.length);
        assertEquals(text, MessageFrame.decode(encoded).getText());
    }

    @Test
    public void audioTransferFramesRoundTripMetadataAndChunkSequence() throws Exception {
        byte[] sha256 = new byte[32];
        Arrays.fill(sha256, (byte) 0x5A);
        MessageFrame start = MessageFrame.decode(
                MessageFrame.audioStart(MESSAGE_ID, 8_000, 24_000, sha256).encode());
        MessageFrame.AudioMetadata metadata = start.getAudioMetadata();
        byte[] chunkData = new byte[]{1, 2, 3, 4};
        MessageFrame chunk = MessageFrame.decode(
                MessageFrame.audioChunk(MESSAGE_ID, 7, chunkData).encode());
        MessageFrame end = MessageFrame.decode(MessageFrame.audioEnd(MESSAGE_ID).encode());

        assertEquals(MessageFrame.Type.AUDIO_START, start.getType());
        assertEquals(8_000, metadata.getDurationMs());
        assertEquals(24_000, metadata.getSizeBytes());
        assertArrayEquals(sha256, metadata.getSha256());
        assertEquals(MessageFrame.Type.AUDIO_CHUNK, chunk.getType());
        assertEquals(7, chunk.getAudioChunkSequence());
        assertArrayEquals(chunkData, chunk.getAudioChunkData());
        assertEquals(MessageFrame.Type.AUDIO_END, end.getType());
    }

    @Test
    public void audioTransferFactoriesRejectInvalidLimitsAndEmptyChunks() {
        byte[] sha256 = new byte[32];

        assertThrows(IllegalArgumentException.class,
                () -> MessageFrame.audioStart(MESSAGE_ID, 0, 100, sha256));
        assertThrows(IllegalArgumentException.class,
                () -> MessageFrame.audioStart(MESSAGE_ID, 1,
                        MessageFrame.MAX_AUDIO_SIZE_BYTES + 1, sha256));
        assertThrows(IllegalArgumentException.class,
                () -> MessageFrame.audioChunk(MESSAGE_ID, 0, new byte[0]));
    }

    private static final class ShortReadInputStream extends ByteArrayInputStream {
        private final int maxBytesPerRead;

        private ShortReadInputStream(byte[] data, int maxBytesPerRead) {
            super(data);
            this.maxBytesPerRead = maxBytesPerRead;
        }

        @Override
        public synchronized int read(byte[] buffer, int offset, int length) {
            return super.read(buffer, offset, Math.min(length, maxBytesPerRead));
        }
    }
}
