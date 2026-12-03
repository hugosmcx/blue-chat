package br.hssoftware.bluechat;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.SQLException;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import java.io.IOException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class BluetoothForegroundService extends Service {
    public static final String ACTION_MESSAGES_CHANGED =
            "br.hssoftware.bluechat.action.MESSAGES_CHANGED";
    public static final String EXTRA_DEVICE_ADDRESS =
            "br.hssoftware.bluechat.extra.DEVICE_ADDRESS";
    public static final int MESSAGE_NOTIFICATION_ID = 2;

    private static final String TAG = "BlueChatBluetooth";
    private static final String CHANNEL_ID = "bluechat_bluetooth";
    private static final String MESSAGE_CHANNEL_ID = "bluechat_messages";
    private static final int NOTIFICATION_ID = 1;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int ACK_TIMEOUT_MS = 15_000;
    private static final long RETRY_DELAY_MS = 5_000;
    private static final UUID SERVICE_UUID =
            UUID.fromString("d9bce3f0-5d5a-4a0f-8b5a-42aef1ed8e01");

    private final Set<BluetoothSocket> activeSockets = ConcurrentHashMap.newKeySet();
    private final Set<UUID> activeIncomingAudioTransfers = ConcurrentHashMap.newKeySet();
    private volatile boolean stopping;
    private volatile BluetoothServerSocket serverSocket;

    private DBHelper dbHelper;
    private BluetoothAdapter bluetoothAdapter;
    private ExecutorService acceptExecutor;
    private ExecutorService connectionExecutor;
    private ScheduledExecutorService dispatchExecutor;

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        startForeground(NOTIFICATION_ID, buildNotification());

        dbHelper = new DBHelper(this);
        acceptExecutor = Executors.newSingleThreadExecutor();
        connectionExecutor = Executors.newCachedThreadPool();
        dispatchExecutor = Executors.newSingleThreadScheduledExecutor();

        BluetoothManager bluetoothManager = getSystemService(BluetoothManager.class);
        bluetoothAdapter = bluetoothManager == null ? null : bluetoothManager.getAdapter();
        if (bluetoothAdapter == null) {
            Log.e(TAG, "Bluetooth is not available on this device");
            return;
        }
        if (!hasBluetoothPermission()) {
            Log.e(TAG, "Bluetooth connect permission is not granted");
            return;
        }

        acceptExecutor.execute(this::acceptConnections);
        dispatchExecutor.scheduleWithFixedDelay(
                this::dispatchPendingMessages, 2, RETRY_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        stopping = true;
        closeQuietly(serverSocket);
        for (BluetoothSocket socket : activeSockets) {
            closeQuietly(socket);
        }
        if (acceptExecutor != null) {
            acceptExecutor.shutdownNow();
        }
        if (connectionExecutor != null) {
            connectionExecutor.shutdownNow();
        }
        if (dispatchExecutor != null) {
            dispatchExecutor.shutdownNow();
        }
        if (dbHelper != null) {
            dbHelper.close();
        }
        super.onDestroy();
    }

    @SuppressLint("MissingPermission")
    private void acceptConnections() {
        while (!stopping) {
            BluetoothServerSocket listener = null;
            try {
                if (!hasBluetoothPermission()) {
                    Log.e(TAG, "Bluetooth connect permission was revoked");
                    return;
                }
                listener = bluetoothAdapter.listenUsingRfcommWithServiceRecord(
                        getString(R.string.app_name), SERVICE_UUID);
                serverSocket = listener;
                while (!stopping) {
                    BluetoothSocket socket = listener.accept();
                    if (stopping) {
                        closeQuietly(socket);
                        break;
                    }
                    activeSockets.add(socket);
                    try {
                        connectionExecutor.execute(() -> handleIncomingConnection(socket));
                    } catch (RejectedExecutionException exception) {
                        activeSockets.remove(socket);
                        closeQuietly(socket);
                    }
                }
            } catch (IOException exception) {
                if (!stopping) {
                    Log.e(TAG, "RFCOMM listener failed; it will be restarted", exception);
                }
            } catch (SecurityException exception) {
                Log.e(TAG, "Bluetooth permission denied while listening", exception);
                return;
            } finally {
                if (serverSocket == listener) {
                    serverSocket = null;
                }
                closeQuietly(listener);
            }

            if (!stopping) {
                sleepBeforeRetry();
            }
        }
    }

    private void handleIncomingConnection(BluetoothSocket socket) {
        IncomingAudioTransfer audioTransfer = new IncomingAudioTransfer();
        try (BluetoothSocket connection = socket;
             InputStream input = connection.getInputStream();
             OutputStream output = connection.getOutputStream()) {
            BluetoothDevice remoteDevice = connection.getRemoteDevice();
            if (remoteDevice.getBondState() != BluetoothDevice.BOND_BONDED) {
                Log.w(TAG, "Rejected RFCOMM connection from an unpaired device");
                return;
            }
            String deviceAddress = remoteDevice.getAddress();
            String deviceName = getRemoteDeviceName(remoteDevice, deviceAddress);
            MessageFrame frame;
            while (!stopping && (frame = MessageFrame.readFrom(input)) != null) {
                handleFrame(frame, deviceAddress, deviceName, output, audioTransfer);
            }
        } catch (IOException exception) {
            if (!stopping) {
                Log.w(TAG, "Incoming RFCOMM connection ended with an error", exception);
            }
        } catch (SecurityException exception) {
            Log.e(TAG, "Bluetooth permission denied while receiving a message", exception);
        } catch (SQLException exception) {
            Log.e(TAG, "Could not persist an incoming message", exception);
        } finally {
            clearIncomingAudioTransfer(audioTransfer);
            activeSockets.remove(socket);
        }
    }

    private void dispatchPendingMessages() {
        if (stopping || bluetoothAdapter == null || !hasBluetoothPermission()) {
            return;
        }

        List<PendingMessageGroup> groups;
        try {
            groups = dbHelper.getPendingMessageGroups();
        } catch (SQLException exception) {
            Log.e(TAG, "Could not read the outgoing message queue", exception);
            return;
        }

        for (PendingMessageGroup group : groups) {
            if (stopping) {
                return;
            }
            try {
                sendPendingMessages(group);
            } catch (IOException exception) {
                Log.w(TAG, "Could not deliver messages to " + group.getDeviceAddress(), exception);
            } catch (SQLException exception) {
                Log.e(TAG, "Could not update outgoing message state", exception);
            } catch (SecurityException exception) {
                Log.e(TAG, "Bluetooth permission denied while sending messages", exception);
                return;
            } catch (IllegalArgumentException exception) {
                Log.e(TAG, "Invalid Bluetooth device address in outgoing queue", exception);
            }
        }
    }

    @SuppressLint("MissingPermission")
    private void sendPendingMessages(PendingMessageGroup group) throws IOException {
        if (!hasBluetoothPermission()) {
            throw new SecurityException("Bluetooth connect permission is not granted");
        }

        BluetoothDevice device = bluetoothAdapter.getRemoteDevice(group.getDeviceAddress());
        if (device.getBondState() != BluetoothDevice.BOND_BONDED) {
            throw new IOException("Cannot send to a device that is not paired");
        }
        BluetoothSocket socket = device.createRfcommSocketToServiceRecord(SERVICE_UUID);
        IncomingAudioTransfer audioTransfer = new IncomingAudioTransfer();
        activeSockets.add(socket);
        try (BluetoothSocket connection = socket) {
            connectWithTimeout(connection);
            try (InputStream input = connection.getInputStream();
                 OutputStream output = connection.getOutputStream()) {
                String deviceName = getRemoteDeviceName(device, group.getDeviceAddress());
                for (PendingMessage message : group.getMessages()) {
                    if (stopping) {
                        return;
                    }
                    try {
                        if (message.isAudio()) {
                            sendPendingAudioMessage(message, output);
                        } else {
                            MessageFrame frame = MessageFrame.text(
                                    message.getMessageId(), message.getBody());
                            writeFrame(output, frame);
                        }
                        dbHelper.markMessageSent(message.getMessageId());
                        notifyMessagesChanged(group.getDeviceAddress());
                        awaitAcknowledgement(input, output, message, group.getDeviceAddress(),
                                deviceName, audioTransfer);
                    } catch (PermanentMessageException exception) {
                        dbHelper.markMessageFailed(message.getMessageId());
                        notifyMessagesChanged(group.getDeviceAddress());
                        Log.e(TAG, "Outgoing message cannot be sent: "
                                + message.getMessageId(), exception);
                    }
                }
            }
        } finally {
            clearIncomingAudioTransfer(audioTransfer);
            activeSockets.remove(socket);
        }
    }

    private void sendPendingAudioMessage(PendingMessage message, OutputStream output)
            throws IOException {
        File audioFile;
        try {
            audioFile = resolveAudioFile(message.getAudioPath());
        } catch (IOException exception) {
            throw new PermanentMessageException("Audio file path is invalid", exception);
        }
        if (!audioFile.isFile() || audioFile.length() != message.getAudioSizeBytes()
                || audioFile.length() <= 0
                || audioFile.length() > MessageFrame.MAX_AUDIO_SIZE_BYTES) {
            throw new PermanentMessageException("Audio file is missing or has changed");
        }

        byte[] sha256;
        try {
            sha256 = calculateSha256(audioFile);
        } catch (IOException exception) {
            throw new PermanentMessageException("Could not read the audio file", exception);
        }
        MessageFrame startFrame;
        try {
            long durationMs = message.getAudioDurationMs();
            if (durationMs <= 0 || durationMs > MessageFrame.MAX_AUDIO_DURATION_MS) {
                throw new IllegalArgumentException("Audio duration is invalid");
            }
            startFrame = MessageFrame.audioStart(message.getMessageId(),
                    (int) durationMs, message.getAudioSizeBytes(), sha256);
        } catch (IllegalArgumentException exception) {
            throw new PermanentMessageException("Audio metadata is invalid", exception);
        }
        writeFrame(output, startFrame);

        long bytesSent = 0;
        int sequence = 0;
        byte[] buffer = new byte[MessageFrame.AUDIO_CHUNK_DATA_BYTES];
        MessageDigest streamedDigest;
        try {
            streamedDigest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new PermanentMessageException("SHA-256 is not available", exception);
        }
        FileInputStream source;
        try {
            source = new FileInputStream(audioFile);
        } catch (IOException exception) {
            throw new PermanentMessageException("Could not open the audio file", exception);
        }
        try (FileInputStream input = source) {
            while (true) {
                int count;
                try {
                    count = input.read(buffer);
                } catch (IOException exception) {
                    throw new PermanentMessageException(
                            "Could not read the audio file", exception);
                }
                if (count == -1) {
                    break;
                }
                if (count == 0) {
                    continue;
                }
                byte[] chunk = Arrays.copyOf(buffer, count);
                streamedDigest.update(buffer, 0, count);
                writeFrame(output, MessageFrame.audioChunk(
                        message.getMessageId(), sequence++, chunk));
                bytesSent += count;
            }
        }
        if (bytesSent != message.getAudioSizeBytes()
                || !MessageDigest.isEqual(sha256, streamedDigest.digest())) {
            throw new PermanentMessageException("Audio file changed during transfer");
        }
        writeFrame(output, MessageFrame.audioEnd(message.getMessageId()));
    }

    private File resolveAudioFile(String relativePath) throws IOException {
        if (relativePath == null || !relativePath.startsWith("audio-messages/")
                || relativePath.contains("..")) {
            throw new IOException("Invalid audio path");
        }
        File root = new File(getFilesDir(), "audio-messages").getCanonicalFile();
        File audioFile = new File(getFilesDir(), relativePath).getCanonicalFile();
        if (!audioFile.getPath().startsWith(root.getPath() + File.separator)) {
            throw new IOException("Audio path is outside the private audio directory");
        }
        return audioFile;
    }

    private static byte[] calculateSha256(File file) throws IOException {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IOException("SHA-256 is not available", exception);
        }
        byte[] buffer = new byte[8192];
        try (FileInputStream input = new FileInputStream(file)) {
            int count;
            while ((count = input.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
            }
        }
        return digest.digest();
    }

    private static void writeFrame(OutputStream output, MessageFrame frame) throws IOException {
        output.write(frame.encode());
        output.flush();
    }

    private void beginIncomingAudioTransfer(
            MessageFrame frame, String deviceAddress, IncomingAudioTransfer transfer)
            throws IOException {
        clearIncomingAudioTransfer(transfer);
        MessageFrame.AudioMetadata metadata = frame.getAudioMetadata();
        UUID messageId = frame.getMessageId();
        try {
            transfer.duplicate = dbHelper.hasMatchingIncomingAudioMessage(
                    deviceAddress, messageId, metadata.getDurationMs(), metadata.getSizeBytes());
        } catch (IllegalStateException exception) {
            throw new IOException("Incoming audio ID conflicts with existing history", exception);
        }
        try {
            transfer.digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IOException("SHA-256 is not available", exception);
        }
        if (!activeIncomingAudioTransfers.add(messageId)) {
            throw new IOException("An audio transfer with this ID is already active");
        }

        transfer.messageId = messageId;
        transfer.durationMs = metadata.getDurationMs();
        transfer.sizeBytes = metadata.getSizeBytes();
        transfer.expectedSha256 = metadata.getSha256();
        transfer.reserved = true;
        if (!transfer.duplicate) {
            File directory = new File(getFilesDir(), "audio-messages");
            if (!directory.isDirectory() && !directory.mkdirs()) {
                throw new IOException("Could not create the audio message directory");
            }
            transfer.temporaryFile = new File(directory,
                    messageId + "." + UUID.randomUUID() + ".tmp");
            transfer.output = new FileOutputStream(transfer.temporaryFile, false);
        }
    }

    private void receiveAudioChunk(MessageFrame frame, IncomingAudioTransfer transfer)
            throws IOException {
        requireActiveTransfer(frame, transfer);
        if (frame.getAudioChunkSequence() != transfer.nextSequence) {
            throw new IOException("Audio chunk sequence is out of order");
        }
        byte[] data = frame.getAudioChunkData();
        if (transfer.bytesReceived + data.length > transfer.sizeBytes) {
            throw new IOException("Audio transfer exceeds its declared size");
        }
        transfer.digest.update(data);
        if (!transfer.duplicate) {
            transfer.output.write(data);
        }
        transfer.bytesReceived += data.length;
        transfer.nextSequence++;
    }

    private void finishIncomingAudioTransfer(
            MessageFrame frame,
            String deviceAddress,
            String deviceName,
            OutputStream output,
            IncomingAudioTransfer transfer) throws IOException {
        requireActiveTransfer(frame, transfer);
        if (transfer.bytesReceived != transfer.sizeBytes
                || !MessageDigest.isEqual(transfer.digest.digest(), transfer.expectedSha256)) {
            throw new IOException("Audio transfer failed size or SHA-256 validation");
        }

        boolean isNewMessage = false;
        if (!transfer.duplicate) {
            transfer.output.close();
            transfer.output = null;
            File completedFile = new File(
                    getFilesDir(), "audio-messages/" + transfer.messageId + ".m4a");
            if (completedFile.exists() && !completedFile.delete()) {
                throw new IOException("Could not replace an incomplete audio file");
            }
            if (!transfer.temporaryFile.renameTo(completedFile)) {
                throw new IOException("Could not finalize the received audio file");
            }
            transfer.temporaryFile = null;
            try {
                isNewMessage = dbHelper.storeIncomingAudioMessage(
                        deviceAddress,
                        deviceName,
                        transfer.messageId,
                        "audio-messages/" + transfer.messageId + ".m4a",
                        transfer.durationMs,
                        transfer.sizeBytes);
            } catch (RuntimeException exception) {
                if (!completedFile.delete()) {
                    Log.e(TAG, "Could not remove audio file after database insert failure");
                }
                throw exception;
            }
            if (!isNewMessage && completedFile.exists() && !completedFile.delete()) {
                Log.e(TAG, "Could not remove duplicate received audio file");
            }
        }

        UUID messageId = transfer.messageId;
        clearIncomingAudioTransfer(transfer);
        if (isNewMessage) {
            notifyMessagesChanged(deviceAddress);
            showIncomingMessageNotification(
                    deviceAddress, deviceName, getString(R.string.audio_received_notification));
        }
        writeFrame(output, MessageFrame.acknowledgement(messageId));
    }

    private static void requireActiveTransfer(
            MessageFrame frame, IncomingAudioTransfer transfer) throws IOException {
        if (transfer.messageId == null || !transfer.messageId.equals(frame.getMessageId())) {
            throw new IOException("Audio frame does not match the active transfer");
        }
    }

    private void clearIncomingAudioTransfer(IncomingAudioTransfer transfer) {
        if (transfer.output != null) {
            try {
                transfer.output.close();
            } catch (IOException exception) {
                Log.w(TAG, "Could not close temporary incoming audio file", exception);
            }
            transfer.output = null;
        }
        if (transfer.temporaryFile != null) {
            if (transfer.temporaryFile.exists() && !transfer.temporaryFile.delete()) {
                Log.w(TAG, "Could not remove incomplete incoming audio file");
            }
            transfer.temporaryFile = null;
        }
        if (transfer.reserved) {
            activeIncomingAudioTransfers.remove(transfer.messageId);
        }
        transfer.messageId = null;
        transfer.digest = null;
        transfer.expectedSha256 = null;
        transfer.bytesReceived = 0;
        transfer.nextSequence = 0;
        transfer.durationMs = 0;
        transfer.sizeBytes = 0;
        transfer.duplicate = false;
        transfer.reserved = false;
    }

    private void connectWithTimeout(BluetoothSocket socket) throws IOException {
        Future<Void> connection = connectionExecutor.submit(() -> {
            socket.connect();
            return null;
        });
        try {
            connection.get(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException exception) {
            connection.cancel(true);
            closeQuietly(socket);
            throw new IOException("Timed out connecting to the Bluetooth device", exception);
        } catch (InterruptedException exception) {
            connection.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while connecting to the Bluetooth device",
                    exception);
        } catch (ExecutionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            if (cause instanceof SecurityException) {
                throw (SecurityException) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new IOException("Failed while connecting to the Bluetooth device", cause);
        }
    }

    private void awaitAcknowledgement(
            InputStream input,
            OutputStream output,
            PendingMessage message,
            String deviceAddress,
            String deviceName,
            IncomingAudioTransfer audioTransfer) throws IOException {
        Future<Void> acknowledgement = connectionExecutor.submit(() -> {
            while (!stopping) {
                MessageFrame response = MessageFrame.readFrom(input);
                if (response == null) {
                    throw new IOException("Connection closed before the message was acknowledged");
                }
                if (response.getType() == MessageFrame.Type.ACK
                        && response.getMessageId().equals(message.getMessageId())) {
                    dbHelper.markMessageDelivered(deviceAddress, message.getMessageId());
                    notifyMessagesChanged(deviceAddress);
                    return null;
                }
                handleFrame(response, deviceAddress, deviceName, output, audioTransfer);
            }
            throw new IOException("Service stopped while waiting for an acknowledgement");
        });
        try {
            acknowledgement.get(ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException exception) {
            acknowledgement.cancel(true);
            throw new IOException("Timed out waiting for message acknowledgement", exception);
        } catch (InterruptedException exception) {
            acknowledgement.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for message acknowledgement",
                    exception);
        } catch (ExecutionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            if (cause instanceof SQLException) {
                throw (SQLException) cause;
            }
            if (cause instanceof SecurityException) {
                throw (SecurityException) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new IOException("Failed while reading the acknowledgement", cause);
        }
    }

    private void handleFrame(
            MessageFrame frame,
            String deviceAddress,
            String deviceName,
            OutputStream output,
            IncomingAudioTransfer audioTransfer) throws IOException {
        switch (frame.getType()) {
            case TEXT:
                boolean isNewMessage = dbHelper.storeIncomingMessage(
                        deviceAddress, deviceName, frame.getMessageId(), frame.getText());
                notifyMessagesChanged(deviceAddress);
                if (isNewMessage) {
                    showIncomingMessageNotification(
                            deviceAddress, deviceName, frame.getText());
                }
                writeFrame(output, MessageFrame.acknowledgement(frame.getMessageId()));
                break;
            case ACK:
                dbHelper.markMessageDelivered(deviceAddress, frame.getMessageId());
                notifyMessagesChanged(deviceAddress);
                break;
            case ERROR:
                Log.w(TAG, "Remote device returned protocol error "
                        + frame.getErrorCode() + " for message " + frame.getMessageId());
                break;
            case AUDIO_START:
                beginIncomingAudioTransfer(frame, deviceAddress, audioTransfer);
                break;
            case AUDIO_CHUNK:
                receiveAudioChunk(frame, audioTransfer);
                break;
            case AUDIO_END:
                finishIncomingAudioTransfer(
                        frame, deviceAddress, deviceName, output, audioTransfer);
                break;
            default:
                throw new IOException("Unsupported frame type");
        }
    }

    private void notifyMessagesChanged(String deviceAddress) {
        Intent intent = new Intent(ACTION_MESSAGES_CHANGED);
        intent.setPackage(getPackageName());
        intent.putExtra(EXTRA_DEVICE_ADDRESS, deviceAddress);
        sendBroadcast(intent);
    }

    private void showIncomingMessageNotification(
            String deviceAddress, String deviceName, String messageBody) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "Incoming message notification skipped: permission not granted");
            return;
        }

        NotificationManagerCompat notificationManager = NotificationManagerCompat.from(this);
        if (!notificationManager.areNotificationsEnabled()) {
            Log.w(TAG, "Incoming message notification skipped: notifications are disabled");
            return;
        }

        Intent conversationIntent = new Intent(this, ChatActivity.class);
        conversationIntent.putExtra(ChatActivity.EXTRA_DEVICE_NAME, deviceName);
        conversationIntent.putExtra(ChatActivity.EXTRA_DEVICE_ADDRESS, deviceAddress);
        conversationIntent.setData(Uri.parse(
                "bluechat://conversation/" + Uri.encode(deviceAddress)));
        PendingIntent contentIntent = PendingIntent.getActivity(
                this,
                0,
                conversationIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification notification = new NotificationCompat.Builder(this, MESSAGE_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_bluetooth)
                .setContentTitle(deviceName)
                .setContentText(messageBody)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(messageBody))
                .setContentIntent(contentIntent)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build();
        try {
            notificationManager.notify(
                    deviceAddress, MESSAGE_NOTIFICATION_ID, notification);
        } catch (SecurityException exception) {
            Log.e(TAG, "Notification permission was revoked before posting", exception);
        }
    }

    @SuppressLint("MissingPermission")
    private String getRemoteDeviceName(BluetoothDevice device, String fallback) {
        if (!hasBluetoothPermission()) {
            return fallback;
        }
        String name = device.getName();
        return name == null || name.trim().isEmpty() ? fallback : name.trim();
    }

    private boolean hasBluetoothPermission() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || ContextCompat.checkSelfPermission(
                this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private void sleepBeforeRetry() {
        try {
            Thread.sleep(RETRY_DELAY_MS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(BluetoothServerSocket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException exception) {
                Log.w(TAG, "Could not close RFCOMM server socket", exception);
            }
        }
    }

    private static void closeQuietly(BluetoothSocket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException exception) {
                Log.w(TAG, "Could not close RFCOMM socket", exception);
            }
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }

        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.bluetooth_service_channel),
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.bluetooth_service_channel_description));
        NotificationChannel messageChannel = new NotificationChannel(
                MESSAGE_CHANNEL_ID,
                getString(R.string.bluetooth_message_channel),
                NotificationManager.IMPORTANCE_DEFAULT);
        messageChannel.setDescription(
                getString(R.string.bluetooth_message_channel_description));
        NotificationManager notificationManager = getSystemService(NotificationManager.class);
        if (notificationManager != null) {
            notificationManager.createNotificationChannel(channel);
            notificationManager.createNotificationChannel(messageChannel);
        }
    }

    private Notification buildNotification() {
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_bluetooth)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.bluetooth_service_notification))
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build();
    }

    private static final class IncomingAudioTransfer {
        private UUID messageId;
        private long durationMs;
        private long sizeBytes;
        private long bytesReceived;
        private int nextSequence;
        private byte[] expectedSha256;
        private MessageDigest digest;
        private File temporaryFile;
        private FileOutputStream output;
        private boolean duplicate;
        private boolean reserved;
    }

    private static final class PermanentMessageException extends IOException {
        private PermanentMessageException(String message) {
            super(message);
        }

        private PermanentMessageException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
