package br.hssoftware.bluechat;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

public final class MessageFrame {
    public static final int VERSION = 1;
    public static final int HEADER_SIZE = 24;
    public static final int MAX_PAYLOAD_BYTES = 4096;
    public static final int AUDIO_CHUNK_DATA_BYTES = MAX_PAYLOAD_BYTES - Integer.BYTES;
    public static final long MAX_AUDIO_SIZE_BYTES = 2L * 1024L * 1024L;
    public static final int MAX_AUDIO_DURATION_MS = 120_000;

    private static final byte MAGIC_FIRST = 0x42;
    private static final byte MAGIC_SECOND = 0x43;
    private static final int PAYLOAD_LENGTH_OFFSET = 20;
    private static final int AUDIO_START_PAYLOAD_SIZE = 1 + Integer.BYTES * 2 + 32;
    private static final int AUDIO_CODEC_AAC_MP4 = 1;

    private final Type type;
    private final UUID messageId;
    private final byte[] payload;

    private MessageFrame(Type type, UUID messageId, byte[] payload) throws IOException {
        if (type == null || messageId == null || payload == null) {
            throw new IllegalArgumentException("Frame fields must not be null");
        }
        validatePayload(type, payload);
        this.type = type;
        this.messageId = messageId;
        this.payload = payload.clone();
    }

    public static MessageFrame text(UUID messageId, String text) {
        if (text == null) {
            throw new IllegalArgumentException("Text must not be null");
        }
        try {
            ByteBuffer encodedText = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(text));
            byte[] payload = new byte[encodedText.remaining()];
            encodedText.get(payload);
            return create(Type.TEXT, messageId, payload);
        } catch (CharacterCodingException exception) {
            throw new IllegalArgumentException("Text is not valid Unicode", exception);
        }
    }

    public static MessageFrame acknowledgement(UUID messageId) {
        return create(Type.ACK, messageId, new byte[0]);
    }

    public static MessageFrame error(UUID messageId, ErrorCode errorCode) {
        if (errorCode == null) {
            throw new IllegalArgumentException("Error code must not be null");
        }
        return create(Type.ERROR, messageId, new byte[]{(byte) errorCode.code});
    }

    public static MessageFrame audioStart(
            UUID messageId, int durationMs, long sizeBytes, byte[] sha256) {
        if (sha256 == null || sha256.length != 32
                || durationMs <= 0 || durationMs > MAX_AUDIO_DURATION_MS
                || sizeBytes <= 0 || sizeBytes > MAX_AUDIO_SIZE_BYTES) {
            throw new IllegalArgumentException("Invalid audio transfer metadata");
        }
        ByteBuffer payload = ByteBuffer.allocate(AUDIO_START_PAYLOAD_SIZE)
                .order(ByteOrder.BIG_ENDIAN);
        payload.put((byte) AUDIO_CODEC_AAC_MP4);
        payload.putInt(durationMs);
        payload.putInt((int) sizeBytes);
        payload.put(sha256);
        return create(Type.AUDIO_START, messageId, payload.array());
    }

    public static MessageFrame audioChunk(UUID messageId, int sequence, byte[] data) {
        if (sequence < 0 || data == null || data.length == 0
                || data.length > AUDIO_CHUNK_DATA_BYTES) {
            throw new IllegalArgumentException("Invalid audio chunk");
        }
        ByteBuffer payload = ByteBuffer.allocate(Integer.BYTES + data.length)
                .order(ByteOrder.BIG_ENDIAN);
        payload.putInt(sequence);
        payload.put(data);
        return create(Type.AUDIO_CHUNK, messageId, payload.array());
    }

    public static MessageFrame audioEnd(UUID messageId) {
        return create(Type.AUDIO_END, messageId, new byte[0]);
    }

    public Type getType() {
        return type;
    }

    public UUID getMessageId() {
        return messageId;
    }

    public byte[] getPayload() {
        return payload.clone();
    }

    public String getText() {
        if (type != Type.TEXT) {
            throw new IllegalStateException("Frame does not contain text");
        }
        return new String(payload, StandardCharsets.UTF_8);
    }

    public ErrorCode getErrorCode() {
        if (type != Type.ERROR) {
            throw new IllegalStateException("Frame is not an error");
        }
        ErrorCode errorCode = ErrorCode.fromCode(payload[0] & 0xFF);
        if (errorCode == null) {
            throw new IllegalStateException("Frame contains an invalid error code");
        }
        return errorCode;
    }

    public AudioMetadata getAudioMetadata() {
        if (type != Type.AUDIO_START) {
            throw new IllegalStateException("Frame does not contain audio metadata");
        }
        ByteBuffer buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN);
        buffer.get();
        int durationMs = buffer.getInt();
        long sizeBytes = Integer.toUnsignedLong(buffer.getInt());
        byte[] sha256 = new byte[32];
        buffer.get(sha256);
        return new AudioMetadata(durationMs, sizeBytes, sha256);
    }

    public int getAudioChunkSequence() {
        if (type != Type.AUDIO_CHUNK) {
            throw new IllegalStateException("Frame does not contain an audio chunk");
        }
        return ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).getInt();
    }

    public byte[] getAudioChunkData() {
        if (type != Type.AUDIO_CHUNK) {
            throw new IllegalStateException("Frame does not contain an audio chunk");
        }
        return Arrays.copyOfRange(payload, Integer.BYTES, payload.length);
    }

    public byte[] encode() {
        ByteBuffer frame = ByteBuffer.allocate(HEADER_SIZE + payload.length)
                .order(ByteOrder.BIG_ENDIAN);
        frame.put(MAGIC_FIRST);
        frame.put(MAGIC_SECOND);
        frame.put((byte) VERSION);
        frame.put((byte) type.code);
        frame.putLong(messageId.getMostSignificantBits());
        frame.putLong(messageId.getLeastSignificantBits());
        frame.putInt(payload.length);
        frame.put(payload);
        return frame.array();
    }

    public static MessageFrame decode(byte[] encodedFrame) throws IOException {
        if (encodedFrame == null) {
            throw new IllegalArgumentException("Encoded frame must not be null");
        }
        ByteArrayInputStream input = new ByteArrayInputStream(encodedFrame);
        MessageFrame frame = readFrom(input);
        if (frame == null) {
            throw new EOFException("Frame is empty");
        }
        if (input.available() != 0) {
            throw new IOException("Trailing bytes after frame");
        }
        return frame;
    }

    public static MessageFrame readFrom(InputStream input) throws IOException {
        if (input == null) {
            throw new IllegalArgumentException("Input stream must not be null");
        }

        byte[] header = new byte[HEADER_SIZE];
        int firstByte = input.read();
        if (firstByte == -1) {
            return null;
        }
        header[0] = (byte) firstByte;
        readFully(input, header, 1, HEADER_SIZE - 1);

        if (header[0] != MAGIC_FIRST || header[1] != MAGIC_SECOND) {
            throw new IOException("Invalid frame magic");
        }
        int version = header[2] & 0xFF;
        if (version != VERSION) {
            throw new IOException("Unsupported protocol version: " + version);
        }
        Type type = Type.fromCode(header[3] & 0xFF);

        ByteBuffer headerBuffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN);
        UUID messageId = new UUID(headerBuffer.getLong(4), headerBuffer.getLong(12));
        long payloadLength = Integer.toUnsignedLong(headerBuffer.getInt(PAYLOAD_LENGTH_OFFSET));
        if (payloadLength > MAX_PAYLOAD_BYTES) {
            throw new IOException("Payload exceeds the maximum size");
        }

        byte[] payload = new byte[(int) payloadLength];
        readFully(input, payload, 0, payload.length);
        return new MessageFrame(type, messageId, payload);
    }

    private static MessageFrame create(Type type, UUID messageId, byte[] payload) {
        try {
            return new MessageFrame(type, messageId, payload);
        } catch (IOException exception) {
            throw new IllegalArgumentException(exception.getMessage(), exception);
        }
    }

    private static void validatePayload(Type type, byte[] payload) throws IOException {
        if (payload.length > MAX_PAYLOAD_BYTES) {
            throw new IOException("Payload exceeds the maximum size");
        }
        switch (type) {
            case TEXT:
                if (payload.length == 0) {
                    throw new IOException("Text payload must not be empty");
                }
                try {
                    StandardCharsets.UTF_8.newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(payload));
                } catch (CharacterCodingException exception) {
                    throw new IOException("Text payload is not valid UTF-8", exception);
                }
                break;
            case ACK:
                if (payload.length != 0) {
                    throw new IOException("ACK payload must be empty");
                }
                break;
            case ERROR:
                if (payload.length != 1) {
                    throw new IOException("Error payload must contain one error code");
                }
                if (ErrorCode.fromCode(payload[0] & 0xFF) == null) {
                    throw new IOException("Unknown error code: " + (payload[0] & 0xFF));
                }
                break;
            case AUDIO_START:
                if (payload.length != AUDIO_START_PAYLOAD_SIZE) {
                    throw new IOException("Audio metadata has an invalid size");
                }
                ByteBuffer metadata = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN);
                if ((metadata.get() & 0xFF) != AUDIO_CODEC_AAC_MP4) {
                    throw new IOException("Unsupported audio codec");
                }
                int durationMs = metadata.getInt();
                long sizeBytes = Integer.toUnsignedLong(metadata.getInt());
                if (durationMs <= 0 || durationMs > MAX_AUDIO_DURATION_MS
                        || sizeBytes <= 0 || sizeBytes > MAX_AUDIO_SIZE_BYTES) {
                    throw new IOException("Audio metadata exceeds allowed limits");
                }
                break;
            case AUDIO_CHUNK:
                if (payload.length <= Integer.BYTES) {
                    throw new IOException("Audio chunk data is empty");
                }
                int sequence = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).getInt();
                if (sequence < 0) {
                    throw new IOException("Audio chunk sequence is invalid");
                }
                break;
            case AUDIO_END:
                if (payload.length != 0) {
                    throw new IOException("Audio end frame must be empty");
                }
                break;
            default:
                throw new IOException("Unsupported message type");
        }
    }

    private static void readFully(InputStream input, byte[] target, int offset, int length)
            throws IOException {
        int bytesRead = 0;
        while (bytesRead < length) {
            int count = input.read(target, offset + bytesRead, length - bytesRead);
            if (count < 0) {
                throw new EOFException("Incomplete frame");
            }
            if (count == 0) {
                int nextByte = input.read();
                if (nextByte < 0) {
                    throw new EOFException("Incomplete frame");
                }
                target[offset + bytesRead] = (byte) nextByte;
                bytesRead++;
            } else {
                bytesRead += count;
            }
        }
    }

    public enum Type {
        TEXT(0x01),
        ACK(0x02),
        ERROR(0x03),
        AUDIO_START(0x04),
        AUDIO_CHUNK(0x05),
        AUDIO_END(0x06);

        private final int code;

        Type(int code) {
            this.code = code;
        }

        private static Type fromCode(int code) throws IOException {
            for (Type type : values()) {
                if (type.code == code) {
                    return type;
                }
            }
            throw new IOException("Unknown message type: " + code);
        }
    }

    public enum ErrorCode {
        UNSUPPORTED_MESSAGE(0x01),
        INVALID_PAYLOAD(0x02),
        MESSAGE_TOO_LARGE(0x03),
        INTERNAL_ERROR(0x04);

        private final int code;

        ErrorCode(int code) {
            this.code = code;
        }

        private static ErrorCode fromCode(int code) {
            for (ErrorCode errorCode : values()) {
                if (errorCode.code == code) {
                    return errorCode;
                }
            }
            return null;
        }
    }

    public static final class AudioMetadata {
        private final int durationMs;
        private final long sizeBytes;
        private final byte[] sha256;

        private AudioMetadata(int durationMs, long sizeBytes, byte[] sha256) {
            this.durationMs = durationMs;
            this.sizeBytes = sizeBytes;
            this.sha256 = sha256;
        }

        public int getDurationMs() {
            return durationMs;
        }

        public long getSizeBytes() {
            return sizeBytes;
        }

        public byte[] getSha256() {
            return sha256.clone();
        }
    }
}
