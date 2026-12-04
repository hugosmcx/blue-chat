package br.hssoftware.bluechat;

public class Conversation {
    private final String deviceAddress;
    private final String deviceName;
    private final String lastMessageType;
    private final String lastMessageBody;

    Conversation(
            String deviceAddress,
            String deviceName,
            String lastMessageType,
            String lastMessageBody) {
        this.deviceAddress = deviceAddress;
        this.deviceName = deviceName;
        this.lastMessageType = lastMessageType;
        this.lastMessageBody = lastMessageBody;
    }

    public String getDeviceAddress() {
        return deviceAddress;
    }

    public String getDeviceName() {
        return deviceName;
    }

    public String getLastMessageType() {
        return lastMessageType;
    }

    public String getLastMessageBody() {
        return lastMessageBody;
    }
}
