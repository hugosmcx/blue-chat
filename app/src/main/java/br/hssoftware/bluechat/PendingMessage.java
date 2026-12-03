package br.hssoftware.bluechat;

import java.util.UUID;

public class PendingMessage {
    private final String type;
    private final String body;
    private final String audioPath;
    private final long audioDurationMs;
    private final long audioSizeBytes;
    private final UUID messageId;

    PendingMessage(
            String type,
            String body,
            String audioPath,
            long audioDurationMs,
            long audioSizeBytes,
            UUID messageId) {
        this.type = type;
        this.body = body;
        this.audioPath = audioPath;
        this.audioDurationMs = audioDurationMs;
        this.audioSizeBytes = audioSizeBytes;
        this.messageId = messageId;
    }

    public String getType() {
        return type;
    }

    public String getBody() {
        return body;
    }

    public String getAudioPath() {
        return audioPath;
    }

    public long getAudioDurationMs() {
        return audioDurationMs;
    }

    public long getAudioSizeBytes() {
        return audioSizeBytes;
    }

    public UUID getMessageId() {
        return messageId;
    }

    public boolean isAudio() {
        return "audio".equals(type);
    }
}