package br.hssoftware.bluechat;

import java.util.ArrayList;
import java.util.List;

public class PendingMessageGroup {
    private final String deviceAddress;
    private final List<PendingMessage> messages;

    PendingMessageGroup(String deviceAddress, List<PendingMessage> messages) {
        this.deviceAddress = deviceAddress;
        this.messages = new ArrayList<>(messages);
    }

    public String getDeviceAddress() {
        return deviceAddress;
    }

    public List<PendingMessage> getMessages() {
        return new ArrayList<>(messages);
    }
}