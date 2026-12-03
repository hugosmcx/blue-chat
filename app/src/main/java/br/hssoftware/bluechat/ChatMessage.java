package br.hssoftware.bluechat;

import java.util.UUID;

public class ChatMessage {
    private final UUID messageId;
    private final String type;
    private final String body;
    private final String audioPath;
    private final long audioDurationMs;
    private final long audioSizeBytes;
    private final String direction;
    private final String status;
    private final long createdAt;

    ChatMessage(
            UUID messageId,
            String type,
            String body,
            String audioPath,
            long audioDurationMs,
            long audioSizeBytes,
            String direction,
            String status,
            long createdAt) {
        this.messageId = messageId;
        this.type = type;
        this.body = body;
        this.audioPath = audioPath;
        this.audioDurationMs = audioDurationMs;
        this.audioSizeBytes = audioSizeBytes;
        this.direction = direction;
        this.status = status;
        this.createdAt = createdAt;
    }

    public UUID getMessageId() {
        return messageId;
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

    public String getDirection() {
        return direction;
    }

    public String getStatus() {
        return status;
    }

    public long getCreatedAt() {
        return createdAt;
    }
}
