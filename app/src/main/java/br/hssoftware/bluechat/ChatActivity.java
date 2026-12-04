package br.hssoftware.bluechat;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.SQLException;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.format.DateFormat;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.textfield.TextInputEditText;

import java.io.File;
import java.io.IOException;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class ChatActivity extends AppCompatActivity {
    public static final String EXTRA_DEVICE_NAME = "br.hssoftware.bluechat.DEVICE_NAME";
    public static final String EXTRA_DEVICE_ADDRESS = "br.hssoftware.bluechat.DEVICE_ADDRESS";

    private static final String TAG = "BlueChatConversation";
    private static final long MAX_AUDIO_DURATION_MS = 120_000L;
    private static final long MAX_AUDIO_FILE_SIZE_BYTES = 2L * 1024L * 1024L;
    private static final int AUDIO_BIT_RATE = 24_000;
    private static final int AUDIO_SAMPLE_RATE = 16_000;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable recordingTimer = new Runnable() {
        @Override
        public void run() {
            if (!isRecording) {
                return;
            }
            long elapsed = SystemClock.elapsedRealtime() - recordingStartedAt;
            if (elapsed >= MAX_AUDIO_DURATION_MS) {
                stopAudioRecording();
                return;
            }
            audioDraftStatus.setText(getString(
                    R.string.audio_recording_status, formatDuration(elapsed)));
            mainHandler.postDelayed(this, 250);
        }
    };

    private final BroadcastReceiver messagesChangedReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String changedDevice = intent.getStringExtra(
                    BluetoothForegroundService.EXTRA_DEVICE_ADDRESS);
            if (deviceAddress.equals(changedDevice)) {
                refreshMessages();
            }
        }
    };

    private final ActivityResultLauncher<String> microphonePermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) {
                    startAudioRecording();
                } else {
                    Toast.makeText(
                            this,
                            R.string.audio_microphone_permission_denied,
                            Toast.LENGTH_SHORT).show();
                }
            });

    private String deviceAddress;
    private String conversationDeviceName;
    private boolean receiverRegistered;
    private DBHelper dbHelper;
    private ExecutorService databaseExecutor;
    private LinearLayout messageList;
    private LinearLayout emptyState;
    private ScrollView messagesScroll;
    private TextInputEditText messageInput;
    private LinearLayout messageComposerRow;
    private LinearLayout audioPreviewPanel;
    private MaterialButton sendButton;
    private TextView audioDraftStatus;
    private MaterialButton audioRecordButton;
    private MaterialButton cancelAudioRecordingButton;
    private ImageButton audioPreviewPlayButton;
    private MaterialButton audioPreviewSendButton;
    private MaterialButton audioPreviewDeleteButton;
    private ImageButton activeAudioPlayButton;
    private ChatMessage audioDraftMessage;
    private UUID audioDraftMessageId;
    private UUID playingAudioMessageId;
    private File recordingTempFile;
    private File recordingFinalFile;
    private UUID recordingMessageId;
    private String recordingRelativePath;
    private MediaRecorder audioRecorder;
    private MediaPlayer audioPlayer;
    private long recordingStartedAt;
    private boolean audioPlayerPrepared;
    private boolean isRecording;
    private boolean isSavingAudio;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.enableEdgeToEdge(getWindow());
        WindowInsetsControllerCompat systemBarsController =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        systemBarsController.setAppearanceLightStatusBars(true);
        systemBarsController.setAppearanceLightNavigationBars(true);
        setContentView(R.layout.activity_chat);

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.chat_root), (view, insets) -> {
            Insets systemBars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars()
                            | WindowInsetsCompat.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
            view.setPadding(
                    systemBars.left,
                    systemBars.top,
                    systemBars.right,
                    Math.max(systemBars.bottom, ime.bottom));
            return insets;
        });

        String deviceName = getIntent().getStringExtra(EXTRA_DEVICE_NAME);
        deviceAddress = getIntent().getStringExtra(EXTRA_DEVICE_ADDRESS);
        if (deviceName == null || deviceAddress == null) {
            finish();
            return;
        }
        conversationDeviceName = deviceName;

        TextView title = findViewById(R.id.chat_title);
        TextView subtitle = findViewById(R.id.chat_subtitle);
        title.setText(deviceName);
        subtitle.setText(deviceAddress);
        findViewById(R.id.back_button).setOnClickListener(view -> finish());

        messageList = findViewById(R.id.chat_message_list);
        emptyState = findViewById(R.id.chat_empty_state);
        messagesScroll = findViewById(R.id.chat_messages_scroll);
        messageInput = findViewById(R.id.message_input);
        messageComposerRow = findViewById(R.id.message_composer_row);
        audioPreviewPanel = findViewById(R.id.audio_preview_panel);
        sendButton = findViewById(R.id.send_message_button);
        audioDraftStatus = findViewById(R.id.audio_draft_status);
        audioRecordButton = findViewById(R.id.audio_record_button);
        cancelAudioRecordingButton = findViewById(R.id.cancel_audio_recording_button);
        audioPreviewPlayButton = findViewById(R.id.audio_preview_play_button);
        audioPreviewSendButton = findViewById(R.id.audio_preview_send_button);
        audioPreviewDeleteButton = findViewById(R.id.audio_preview_delete_button);

        sendButton.setOnClickListener(view -> onComposerActionClicked(deviceName));
        messageInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
                updateMessageActionButton(text);
            }

            @Override
            public void afterTextChanged(Editable text) {
            }
        });
        audioRecordButton.setOnClickListener(view -> stopAudioRecording());
        cancelAudioRecordingButton.setOnClickListener(view -> cancelAudioRecording());
        audioPreviewPlayButton.setOnClickListener(view -> {
            if (audioDraftMessage != null) {
                toggleAudioPlayback(audioDraftMessage, audioPreviewPlayButton);
            }
        });
        audioPreviewSendButton.setOnClickListener(view -> {
            if (audioDraftMessage != null) {
                enqueueAudioMessage(audioDraftMessage, audioPreviewSendButton);
            }
        });
        audioPreviewDeleteButton.setOnClickListener(view -> {
            if (audioDraftMessage != null) {
                confirmDeleteAudioMessage(audioDraftMessage);
            }
        });
        updateMessageActionButton(messageInput.getText());
        renderAudioComposer();

        dbHelper = new DBHelper(this);
        databaseExecutor = Executors.newSingleThreadExecutor();
        databaseExecutor.execute(() ->
                dbHelper.createOrUpdateConversation(deviceAddress, conversationDeviceName));
        importLegacyAudioDraft();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (databaseExecutor == null) {
            return;
        }
        ContextCompat.registerReceiver(
                this,
                messagesChangedReceiver,
                new IntentFilter(BluetoothForegroundService.ACTION_MESSAGES_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED);
        receiverRegistered = true;
        NotificationManagerCompat.from(this).cancel(
                deviceAddress, BluetoothForegroundService.MESSAGE_NOTIFICATION_ID);
        refreshMessages();
    }

    @Override
    protected void onStop() {
        if (receiverRegistered) {
            unregisterReceiver(messagesChangedReceiver);
            receiverRegistered = false;
        }
        cancelAudioRecording();
        releaseAudioPlayer();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (databaseExecutor != null && dbHelper != null) {
            databaseExecutor.execute(dbHelper::close);
            databaseExecutor.shutdown();
        }
        super.onDestroy();
    }

    private void onAudioRecordButtonClicked() {
        if (isRecording) {
            stopAudioRecording();
            return;
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            startAudioRecording();
        } else {
            microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO);
        }
    }

    private void onComposerActionClicked(String deviceName) {
        CharSequence text = messageInput.getText();
        if (text != null && !text.toString().trim().isEmpty()) {
            enqueueMessage(deviceName);
        } else {
            onAudioRecordButtonClicked();
        }
    }

    private void updateMessageActionButton(CharSequence text) {
        if (sendButton == null) {
            return;
        }
        boolean hasText = text != null && !text.toString().trim().isEmpty();
        sendButton.setIconResource(hasText ? R.drawable.ic_send : R.drawable.ic_microphone);
        sendButton.setContentDescription(getString(
                hasText ? R.string.send_message : R.string.audio_record));
    }

    private void renderAudioComposer() {
        if (audioPreviewPanel == null || messageComposerRow == null) {
            return;
        }
        boolean hasAudioPreview = isRecording || isSavingAudio || audioDraftMessage != null;
        messageComposerRow.setVisibility(hasAudioPreview ? View.GONE : View.VISIBLE);
        audioPreviewPanel.setVisibility(hasAudioPreview ? View.VISIBLE : View.GONE);
        if (!hasAudioPreview) {
            return;
        }

        if (isSavingAudio) {
            audioDraftStatus.setText(R.string.audio_saving);
        } else if (audioDraftMessage != null) {
            audioDraftStatus.setText(getString(
                    R.string.audio_saved_status,
                    formatDuration(audioDraftMessage.getAudioDurationMs())));
        }
        audioRecordButton.setVisibility(isRecording ? View.VISIBLE : View.GONE);
        cancelAudioRecordingButton.setVisibility(isRecording ? View.VISIBLE : View.GONE);
        audioPreviewPlayButton.setVisibility(
                audioDraftMessage != null ? View.VISIBLE : View.GONE);
        audioPreviewSendButton.setVisibility(
                audioDraftMessage != null ? View.VISIBLE : View.GONE);
        audioPreviewDeleteButton.setVisibility(
                audioDraftMessage != null ? View.VISIBLE : View.GONE);
        audioPreviewPlayButton.setEnabled(audioDraftMessage != null);
        audioPreviewSendButton.setEnabled(audioDraftMessage != null);
        audioPreviewDeleteButton.setEnabled(audioDraftMessage != null);
    }

    @SuppressWarnings("deprecation")
    private void startAudioRecording() {
        if (isFinishing() || isDestroyed() || isRecording) {
            return;
        }
        InputMethodManager inputMethodManager =
                (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (inputMethodManager != null && messageInput.getWindowToken() != null) {
            inputMethodManager.hideSoftInputFromWindow(messageInput.getWindowToken(), 0);
        }
        messageInput.clearFocus();
        releaseAudioPlayer();

        File directory = getAudioMessagesDirectory();
        if (!directory.exists() && !directory.mkdirs()) {
            Toast.makeText(this, R.string.audio_file_save_failed, Toast.LENGTH_SHORT).show();
            return;
        }

        recordingMessageId = UUID.randomUUID();
        recordingRelativePath = "audio-messages/" + recordingMessageId + ".m4a";
        recordingFinalFile = new File(directory, recordingMessageId + ".m4a");
        recordingTempFile = new File(directory, "recording-" + recordingMessageId + ".tmp");
        MediaRecorder recorder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                ? new MediaRecorder(this)
                : new MediaRecorder();
        audioRecorder = recorder;
        try {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioChannels(1);
            recorder.setAudioSamplingRate(AUDIO_SAMPLE_RATE);
            recorder.setAudioEncodingBitRate(AUDIO_BIT_RATE);
            recorder.setOutputFile(recordingTempFile.getAbsolutePath());
            recorder.setMaxDuration((int) MAX_AUDIO_DURATION_MS);
            recorder.setMaxFileSize(MAX_AUDIO_FILE_SIZE_BYTES);
            recorder.setOnInfoListener((mediaRecorder, what, extra) -> {
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED
                        || what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) {
                    stopAudioRecording();
                }
            });
            recorder.setOnErrorListener((mediaRecorder, what, extra) -> {
                Log.e(TAG, "Audio recorder error: " + what + ", " + extra);
                cancelAudioRecording();
                if (!isFinishing() && !isDestroyed()) {
                    Toast.makeText(
                            this, R.string.audio_recording_failed, Toast.LENGTH_SHORT).show();
                }
            });
            recorder.prepare();
            recorder.start();
            isRecording = true;
            isSavingAudio = false;
            audioDraftMessage = null;
            audioDraftMessageId = null;
            recordingStartedAt = SystemClock.elapsedRealtime();
            audioDraftStatus.setText(getString(
                    R.string.audio_recording_status, formatDuration(0)));
            renderAudioComposer();
            mainHandler.post(recordingTimer);
        } catch (RuntimeException | IOException exception) {
            Log.e(TAG, "Could not start audio recording", exception);
            cancelAudioRecording();
            Toast.makeText(this, R.string.audio_recording_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private void stopAudioRecording() {
        if (!isRecording || audioRecorder == null) {
            return;
        }
        isRecording = false;
        mainHandler.removeCallbacks(recordingTimer);
        long elapsed = Math.min(
                SystemClock.elapsedRealtime() - recordingStartedAt, MAX_AUDIO_DURATION_MS);
        audioDraftMessageId = recordingMessageId;
        audioDraftMessage = null;
        isSavingAudio = true;
        audioDraftStatus.setText(R.string.audio_saving);
        renderAudioComposer();
        MediaRecorder recorder = audioRecorder;
        audioRecorder = null;
        boolean recordingCompleted = false;
        try {
            recorder.stop();
            recordingCompleted = recordingTempFile != null
                    && recordingTempFile.isFile()
                    && recordingTempFile.length() > 0
                    && recordingTempFile.length() <= MAX_AUDIO_FILE_SIZE_BYTES;
        } catch (RuntimeException exception) {
            Log.w(TAG, "Audio recording was too short or could not be finalized", exception);
        } finally {
            recorder.release();
        }

        if (!recordingCompleted || recordingFinalFile == null
                || !recordingTempFile.renameTo(recordingFinalFile)) {
            deleteRecordingTempFile();
            clearRecordingFiles();
            audioDraftMessageId = null;
            isSavingAudio = false;
            renderAudioComposer();
            Toast.makeText(this, R.string.audio_recording_failed, Toast.LENGTH_SHORT).show();
            return;
        }

        deleteRecordingTempFile();
        persistLocalAudioMessage(elapsed, recordingFinalFile.length());
    }

    private void cancelAudioRecording() {
        if (!isRecording && audioRecorder == null) {
            return;
        }
        mainHandler.removeCallbacks(recordingTimer);
        isRecording = false;
        if (audioRecorder != null) {
            audioRecorder.release();
            audioRecorder = null;
        }
        deleteRecordingTempFile();
        clearRecordingFiles();
        audioDraftMessage = null;
        audioDraftMessageId = null;
        isSavingAudio = false;
        renderAudioComposer();
    }

    private void deleteRecordingTempFile() {
        if (recordingTempFile != null && recordingTempFile.exists()
                && !recordingTempFile.delete()) {
            Log.w(TAG, "Could not delete incomplete audio recording");
        }
        recordingTempFile = null;
    }

    private void clearRecordingFiles() {
        recordingFinalFile = null;
        recordingMessageId = null;
        recordingRelativePath = null;
    }

    private void persistLocalAudioMessage(long durationMs, long sizeBytes) {
        UUID messageId = recordingMessageId;
        String relativePath = recordingRelativePath;
        File audioFile = recordingFinalFile;
        clearRecordingFiles();
        databaseExecutor.execute(() -> {
            try {
                dbHelper.storeLocalAudioMessage(
                        deviceAddress,
                        conversationDeviceName,
                        messageId,
                        relativePath,
                        durationMs,
                        sizeBytes);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    audioDraftMessage = new ChatMessage(
                            messageId,
                            "audio",
                            "",
                            relativePath,
                            durationMs,
                            sizeBytes,
                            "outgoing",
                            "draft",
                            System.currentTimeMillis());
                    audioDraftMessageId = messageId;
                    isSavingAudio = false;
                    renderAudioComposer();
                    refreshMessages();
                });
            } catch (SQLException | IllegalArgumentException exception) {
                Log.e(TAG, "Could not save local audio message metadata", exception);
                if (audioFile.exists() && !audioFile.delete()) {
                    Log.e(TAG, "Could not remove audio file after database insert failure");
                }
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    audioDraftMessageId = null;
                    audioDraftMessage = null;
                    isSavingAudio = false;
                    renderAudioComposer();
                    Toast.makeText(this, R.string.audio_file_save_failed, Toast.LENGTH_SHORT)
                            .show();
                });
            }
        });
    }

    private void importLegacyAudioDraft() {
        File legacyFile = getLegacyAudioDraftFile(deviceAddress);
        if (!legacyFile.isFile() || legacyFile.length() == 0) {
            return;
        }
        databaseExecutor.execute(() -> {
            long durationMs = getAudioDuration(legacyFile);
            long sizeBytes = legacyFile.length();
            if (durationMs <= 0 || durationMs > MAX_AUDIO_DURATION_MS
                    || sizeBytes > MAX_AUDIO_FILE_SIZE_BYTES) {
                Log.w(TAG, "Skipping invalid legacy local audio draft");
                return;
            }

            File directory = getAudioMessagesDirectory();
            if (!directory.exists() && !directory.mkdirs()) {
                Log.e(TAG, "Could not create audio message directory for legacy draft");
                return;
            }
            UUID messageId = UUID.randomUUID();
            File migratedFile = new File(directory, messageId + ".m4a");
            if (!legacyFile.renameTo(migratedFile)) {
                Log.e(TAG, "Could not move legacy audio draft into message storage");
                return;
            }
            String relativePath = "audio-messages/" + messageId + ".m4a";
            try {
                dbHelper.storeLocalAudioMessage(
                        deviceAddress,
                        conversationDeviceName,
                        messageId,
                        relativePath,
                        durationMs,
                        sizeBytes);
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        refreshMessages();
                    }
                });
            } catch (SQLException | IllegalArgumentException exception) {
                Log.e(TAG, "Could not import legacy local audio draft", exception);
                if (!migratedFile.renameTo(legacyFile)) {
                    Log.e(TAG, "Could not restore the legacy audio draft");
                }
            }
        });
    }

    private long getAudioDuration(File audioFile) {
        MediaMetadataRetriever metadataRetriever = new MediaMetadataRetriever();
        try {
            metadataRetriever.setDataSource(audioFile.getAbsolutePath());
            String duration = metadataRetriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION);
            return duration == null ? 0 : Long.parseLong(duration);
        } catch (RuntimeException exception) {
            Log.w(TAG, "Could not read local audio duration", exception);
            return 0;
        } finally {
            try {
                metadataRetriever.release();
            } catch (IOException exception) {
                Log.w(TAG, "Could not release audio metadata reader", exception);
            }
        }
    }

    private File getAudioMessagesDirectory() {
        return new File(getFilesDir(), "audio-messages");
    }

    private File getLegacyAudioDraftFile(String address) {
        String safeAddress = address.replaceAll("[^A-Za-z0-9._-]", "_");
        return new File(new File(getFilesDir(), "audio-drafts/" + safeAddress), "draft.m4a");
    }

    private File getAudioFile(String relativePath) throws IOException {
        if (relativePath == null || !relativePath.startsWith("audio-messages/")
                || relativePath.contains("..")) {
            throw new IOException("Invalid local audio path");
        }
        File root = getFilesDir().getCanonicalFile();
        File audioFile = new File(root, relativePath).getCanonicalFile();
        if (!audioFile.getPath().startsWith(root.getPath() + File.separator)) {
            throw new IOException("Audio path escapes app-private storage");
        }
        return audioFile;
    }

    private void toggleAudioPlayback(ChatMessage message, ImageButton playButton) {
        if (audioPlayer != null && message.getMessageId().equals(playingAudioMessageId)) {
            if (!audioPlayerPrepared) {
                return;
            }
            try {
                if (audioPlayer.isPlaying()) {
                    audioPlayer.pause();
                    setAudioPlaybackButtonState(playButton, false);
                } else {
                    audioPlayer.start();
                    setAudioPlaybackButtonState(playButton, true);
                }
            } catch (IllegalStateException exception) {
                Log.w(TAG, "Could not toggle local audio playback", exception);
                releaseAudioPlayer();
                Toast.makeText(this, R.string.audio_playback_failed, Toast.LENGTH_SHORT).show();
            }
            return;
        }

        releaseAudioPlayer();
        final File audioFile;
        try {
            audioFile = getAudioFile(message.getAudioPath());
        } catch (IOException exception) {
            Log.e(TAG, "Invalid local audio message path", exception);
            Toast.makeText(this, R.string.audio_playback_failed, Toast.LENGTH_SHORT).show();
            return;
        }
        if (!audioFile.isFile()) {
            Toast.makeText(this, R.string.audio_playback_failed, Toast.LENGTH_SHORT).show();
            return;
        }

        MediaPlayer player = new MediaPlayer();
        audioPlayer = player;
        playingAudioMessageId = message.getMessageId();
        activeAudioPlayButton = playButton;
        audioPlayerPrepared = false;
        playButton.setEnabled(false);
        try {
            player.setDataSource(audioFile.getAbsolutePath());
            player.setOnPreparedListener(preparedPlayer -> {
                if (audioPlayer != preparedPlayer || isFinishing() || isDestroyed()) {
                    return;
                }
                audioPlayerPrepared = true;
                playButton.setEnabled(true);
                preparedPlayer.start();
                setAudioPlaybackButtonState(playButton, true);
            });
            player.setOnCompletionListener(completedPlayer -> releaseAudioPlayer());
            player.setOnErrorListener((failedPlayer, what, extra) -> {
                Log.e(TAG, "Audio playback error: " + what + ", " + extra);
                releaseAudioPlayer();
                Toast.makeText(this, R.string.audio_playback_failed, Toast.LENGTH_SHORT).show();
                return true;
            });
            player.prepareAsync();
        } catch (IOException | IllegalStateException exception) {
            Log.e(TAG, "Could not prepare local audio playback", exception);
            releaseAudioPlayer();
            Toast.makeText(this, R.string.audio_playback_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private void releaseAudioPlayer() {
        if (audioPlayer != null) {
            audioPlayer.release();
            audioPlayer = null;
        }
        audioPlayerPrepared = false;
        playingAudioMessageId = null;
        if (activeAudioPlayButton != null) {
            setAudioPlaybackButtonState(activeAudioPlayButton, false);
            activeAudioPlayButton.setEnabled(true);
            activeAudioPlayButton = null;
        }
    }

    private void setAudioPlaybackButtonState(ImageButton button, boolean playing) {
        button.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        button.setColorFilter(ContextCompat.getColor(this, R.color.blue));
        button.setContentDescription(getString(
                playing ? R.string.audio_pause : R.string.audio_play));
    }

    private void confirmDeleteAudioMessage(ChatMessage message) {
        new MaterialAlertDialogBuilder(this)
                .setMessage(R.string.audio_delete_confirmation)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.audio_delete, (dialog, which) ->
                        deleteAudioMessage(message))
                .show();
    }

    private void deleteAudioMessage(ChatMessage message) {
        if (message.getMessageId().equals(playingAudioMessageId)) {
            releaseAudioPlayer();
        }
        databaseExecutor.execute(() -> {
            try {
                String relativePath = dbHelper.deleteAudioMessage(
                        deviceAddress, message.getMessageId());
                boolean cleanupFailed = false;
                if (relativePath != null) {
                    File file = getAudioFile(relativePath);
                    if (file.exists() && !file.delete()) {
                        Log.e(TAG, "Could not delete local audio file " + relativePath);
                        cleanupFailed = true;
                    }
                }
                boolean showCleanupError = cleanupFailed;
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        if (showCleanupError) {
                            Toast.makeText(
                                    this, R.string.audio_delete_failed, Toast.LENGTH_SHORT).show();
                        }
                        refreshMessages();
                    }
                });
            } catch (SQLException | IOException exception) {
                Log.e(TAG, "Could not delete local audio message", exception);
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(this, R.string.audio_delete_failed, Toast.LENGTH_SHORT)
                                .show();
                    }
                });
            }
        });
    }

    private String formatDuration(long durationMs) {
        long totalSeconds = Math.max(0, durationMs / 1000);
        return String.format(
                Locale.ROOT, "%d:%02d", totalSeconds / 60, totalSeconds % 60);
    }

    private void enqueueMessage(String deviceName) {
        String body = messageInput.getText() == null
                ? ""
                : messageInput.getText().toString();
        if (body.trim().isEmpty()) {
            return;
        }

        sendButton.setEnabled(false);
        databaseExecutor.execute(() -> {
            try {
                dbHelper.enqueueOutgoingMessage(
                        deviceAddress, deviceName, body, UUID.randomUUID());
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    messageInput.setText("");
                    messageInput.setError(null);
                    sendButton.setEnabled(true);
                    refreshMessages();
                });
            } catch (IllegalArgumentException exception) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    messageInput.setError(getString(R.string.message_invalid));
                    sendButton.setEnabled(true);
                });
            } catch (SQLException exception) {
                Log.e(TAG, "Could not save outgoing message", exception);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    sendButton.setEnabled(true);
                    Toast.makeText(this, R.string.message_save_failed, Toast.LENGTH_SHORT).show();
                });
            }
        });
    }

    private void refreshMessages() {
        databaseExecutor.execute(() -> {
            try {
                List<ChatMessage> messages = dbHelper.getMessagesForDevice(deviceAddress);
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        displayMessages(messages);
                    }
                });
            } catch (SQLException exception) {
                Log.e(TAG, "Could not load conversation messages", exception);
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(
                                this, R.string.message_load_failed, Toast.LENGTH_SHORT).show();
                    }
                });
            }
        });
    }

    private void displayMessages(List<ChatMessage> messages) {
        releaseAudioPlayer();
        messageList.removeAllViews();
        boolean hasMessages = false;
        for (ChatMessage message : messages) {
            if (isOutgoingAudioDraft(message)) {
                continue;
            }
            hasMessages = true;
            addMessageBubble(message);
        }
        emptyState.setVisibility(hasMessages ? View.GONE : View.VISIBLE);
        messagesScroll.setVisibility(hasMessages ? View.VISIBLE : View.GONE);

        updateAudioDraft(messages);
        if (hasMessages) {
            messagesScroll.post(() -> messagesScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private boolean isOutgoingAudioDraft(ChatMessage message) {
        return "audio".equals(message.getType())
                && "outgoing".equals(message.getDirection())
                && "draft".equals(message.getStatus());
    }

    private void updateAudioDraft(List<ChatMessage> messages) {
        ChatMessage draft = null;
        if (audioDraftMessageId != null) {
            for (ChatMessage message : messages) {
                if (audioDraftMessageId.equals(message.getMessageId())
                        && "audio".equals(message.getType())
                        && "outgoing".equals(message.getDirection())
                        && "draft".equals(message.getStatus())) {
                    draft = message;
                    break;
                }
            }
        }

        if (draft == null && !isRecording && !isSavingAudio) {
            audioDraftMessageId = null;
            for (ChatMessage message : messages) {
                if ("audio".equals(message.getType())
                        && "outgoing".equals(message.getDirection())
                        && "draft".equals(message.getStatus())) {
                    draft = message;
                }
            }
        }

        audioDraftMessage = draft;
        if (draft != null) {
            audioDraftMessageId = draft.getMessageId();
            isSavingAudio = false;
        }
        renderAudioComposer();
    }

    private void addMessageBubble(ChatMessage message) {
        if ("audio".equals(message.getType())) {
            addAudioMessageBubble(message);
            return;
        }
        boolean outgoing = "outgoing".equals(message.getDirection());
        int alignment = outgoing ? Gravity.END : Gravity.START;
        int bubbleColor = ContextCompat.getColor(
                this, outgoing ? R.color.blue : R.color.white);
        int textColor = ContextCompat.getColor(
                this, outgoing ? R.color.white : R.color.ink);

        LinearLayout row = createMessageRow(alignment);
        LinearLayout bubble = new LinearLayout(this);
        bubble.setOrientation(LinearLayout.VERTICAL);
        bubble.setGravity(alignment);
        GradientDrawable background = new GradientDrawable();
        background.setColor(bubbleColor);
        background.setCornerRadius(dp(16));
        bubble.setBackground(background);
        bubble.setPadding(dp(12), dp(9), dp(12), dp(9));

        TextView body = new TextView(this);
        body.setText(message.getBody());
        body.setTextColor(textColor);
        body.setTextSize(15);
        body.setMaxWidth(getResources().getDisplayMetrics().widthPixels - dp(80));
        bubble.addView(body);

        TextView metadata = new TextView(this);
        metadata.setText(getMessageMetadata(message));
        metadata.setTextColor(ContextCompat.getColor(
                this, outgoing ? R.color.white : R.color.muted));
        metadata.setTextSize(11);
        LinearLayout.LayoutParams metadataParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        metadataParams.gravity = alignment;
        metadataParams.topMargin = dp(3);
        bubble.addView(metadata, metadataParams);
        row.addView(bubble);
    }

    private void addAudioMessageBubble(ChatMessage message) {
        boolean outgoing = "outgoing".equals(message.getDirection());
        int alignment = outgoing ? Gravity.END : Gravity.START;
        int bubbleColor = ContextCompat.getColor(
                this, outgoing ? R.color.blue_light : R.color.white);

        LinearLayout row = createMessageRow(alignment);
        LinearLayout bubble = new LinearLayout(this);
        bubble.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable background = new GradientDrawable();
        background.setColor(bubbleColor);
        background.setCornerRadius(dp(16));
        bubble.setBackground(background);
        bubble.setPadding(dp(12), dp(8), dp(12), dp(8));

        LinearLayout controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        controls.setOrientation(LinearLayout.HORIZONTAL);

        ImageView audioIcon = new ImageView(this);
        audioIcon.setImageResource(R.drawable.ic_audio);
        audioIcon.setColorFilter(ContextCompat.getColor(this, R.color.blue));
        audioIcon.setContentDescription(null);
        LinearLayout.LayoutParams audioIconParams = new LinearLayout.LayoutParams(
                dp(24), dp(24));
        audioIconParams.setMarginEnd(dp(8));
        controls.addView(audioIcon, audioIconParams);

        LinearLayout waveform = new LinearLayout(this);
        waveform.setGravity(Gravity.CENTER_VERTICAL);
        waveform.setOrientation(LinearLayout.HORIZONTAL);
        waveform.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        addWaveformBars(waveform);
        LinearLayout.LayoutParams waveformParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(28));
        waveformParams.setMarginEnd(dp(8));
        controls.addView(waveform, waveformParams);

        ImageButton playButton = new ImageButton(this);
        playButton.setBackgroundResource(R.drawable.bg_audio_play_button);
        playButton.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        playButton.setPadding(dp(12), dp(12), dp(12), dp(12));
        setAudioPlaybackButtonState(playButton, false);
        playButton.setOnClickListener(view -> toggleAudioPlayback(message, playButton));
        controls.addView(playButton, new LinearLayout.LayoutParams(dp(44), dp(44)));
        bubble.addView(controls);

        String time = DateFormat.getTimeFormat(this).format(new Date(message.getCreatedAt()));
        String duration = formatDuration(message.getAudioDurationMs());
        String metadata;
        if (outgoing && "draft".equals(message.getStatus())) {
            metadata = getString(
                    R.string.audio_draft_metadata_format,
                    getString(R.string.audio_local_only),
                    duration,
                    time);
        } else if (outgoing) {
            metadata = getString(
                    R.string.audio_status_metadata_format,
                    getString(getAudioStatusResource(message.getStatus())),
                    duration,
                    time);
        } else {
            metadata = getString(R.string.audio_message_metadata_format, duration, time);
        }
        TextView details = new TextView(this);
        details.setText(metadata);
        details.setTextColor(ContextCompat.getColor(
                this, outgoing ? R.color.ink : R.color.muted));
        details.setTextSize(11);
        bubble.addView(details);
        row.addView(bubble);
    }

    private void addWaveformBars(LinearLayout waveform) {
        int[] heightsDp = {8, 14, 20, 12, 24, 16, 10, 22, 14, 8};
        int barColor = ContextCompat.getColor(this, R.color.blue);
        for (int heightDp : heightsDp) {
            View bar = new View(this);
            GradientDrawable background = new GradientDrawable();
            background.setColor(barColor);
            background.setCornerRadius(dp(2));
            bar.setBackground(background);

            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    dp(3), dp(heightDp));
            params.setMarginEnd(dp(3));
            waveform.addView(bar, params);
        }
    }

    private LinearLayout createMessageRow(int alignment) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(alignment);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rowParams.bottomMargin = dp(12);
        messageList.addView(row, rowParams);
        return row;
    }

    private void enqueueAudioMessage(ChatMessage message, MaterialButton sendButton) {
        sendButton.setEnabled(false);
        databaseExecutor.execute(() -> {
            try {
                boolean queued = dbHelper.enqueueAudioMessage(
                        deviceAddress, message.getMessageId());
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    sendButton.setEnabled(true);
                    if (!queued) {
                        Log.w(TAG, "Audio message was not in draft state when enqueued");
                    }
                    refreshMessages();
                });
            } catch (SQLException exception) {
                Log.e(TAG, "Could not queue outgoing audio message", exception);
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        sendButton.setEnabled(true);
                        Toast.makeText(
                                this, R.string.audio_send_failed, Toast.LENGTH_SHORT).show();
                    }
                });
            }
        });
    }

    private int getAudioStatusResource(String status) {
        switch (status) {
            case "pending":
                return R.string.message_status_pending;
            case "sent":
                return R.string.message_status_sent;
            case "delivered":
                return R.string.message_status_delivered;
            default:
                return R.string.message_status_failed;
        }
    }

    private String getMessageMetadata(ChatMessage message) {
        String time = DateFormat.getTimeFormat(this).format(new Date(message.getCreatedAt()));
        if (!"outgoing".equals(message.getDirection())) {
            return time;
        }

        int statusResource;
        switch (message.getStatus()) {
            case "pending":
                statusResource = R.string.message_status_pending;
                break;
            case "sent":
                statusResource = R.string.message_status_sent;
                break;
            case "delivered":
                statusResource = R.string.message_status_delivered;
                break;
            default:
                statusResource = R.string.message_status_failed;
                break;
        }
        return getString(R.string.message_metadata_format, getString(statusResource), time);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
