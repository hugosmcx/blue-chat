package br.hssoftware.bluechat;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.SQLException;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {
    private static final String TAG = "BlueChatMain";

    private final List<BluetoothDevice> pairedDevices = new ArrayList<>();
    private LinearLayout conversationList;
    private TextView emptyState;
    private TextView bluetoothStatus;
    private BluetoothAdapter bluetoothAdapter;
    private DBHelper dbHelper;
    private ExecutorService databaseExecutor;
    private BottomSheetDialog newConversationDialog;
    private LinearLayout pairedDevicesList;
    private TextView pairedDevicesEmptyState;
    private EditText deviceSearchField;
    private MaterialButton enableBluetoothButton;
    private boolean pendingNewConversation;

    private final ActivityResultLauncher<String> bluetoothPermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) {
                    continueAfterBluetoothPermission();
                } else {
                    pendingNewConversation = false;
                    showBluetoothPermissionRequired();
                }
            });

    private final ActivityResultLauncher<String> notificationPermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(),
                    granted -> startBluetoothService());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.enableEdgeToEdge(getWindow());
        WindowInsetsControllerCompat systemBarsController =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        systemBarsController.setAppearanceLightStatusBars(true);
        systemBarsController.setAppearanceLightNavigationBars(true);
        setContentView(R.layout.activity_main);

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main), (view, insets) -> {
            Insets systemBars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars()
                            | WindowInsetsCompat.Type.displayCutout());
            view.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom);
            return insets;
        });

        conversationList = findViewById(R.id.conversation_list);
        emptyState = findViewById(R.id.empty_state);
        bluetoothStatus = findViewById(R.id.bluetooth_status);
        findViewById(R.id.new_conversation_button)
                .setOnClickListener(view -> onNewConversationClicked());

        BluetoothManager bluetoothManager = getSystemService(BluetoothManager.class);
        bluetoothAdapter = bluetoothManager == null ? null : bluetoothManager.getAdapter();
        dbHelper = new DBHelper(this);
        databaseExecutor = Executors.newSingleThreadExecutor();
        checkBluetoothPermission();
    }

    @Override
    protected void onResume() {
        super.onResume();
        renderConversations();
        if (hasBluetoothPermission()) {
            loadPairedDevices();
        }
    }

    @Override
    protected void onDestroy() {
        if (databaseExecutor != null && dbHelper != null) {
            databaseExecutor.execute(dbHelper::close);
            databaseExecutor.shutdown();
        }
        super.onDestroy();
    }

    private void onNewConversationClicked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasBluetoothPermission()) {
            pendingNewConversation = true;
            checkBluetoothPermission();
            return;
        }
        showNewConversationSheet();
    }

    private void checkBluetoothPermission() {
        if (bluetoothAdapter == null) {
            bluetoothStatus.setText(R.string.bluetooth_not_available);
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasBluetoothPermission()) {
            bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT);
            return;
        }

        continueAfterBluetoothPermission();
    }

    private boolean hasBluetoothPermission() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    @SuppressLint("MissingPermission")
    private void loadPairedDevices() {
        if (bluetoothAdapter == null || !hasBluetoothPermission()) {
            return;
        }

        if (!bluetoothAdapter.isEnabled()) {
            bluetoothStatus.setText(R.string.bluetooth_disabled);
            pairedDevices.clear();
            renderPairedDevices("");
            return;
        }

        bluetoothStatus.setText(R.string.bluetooth_ready);
        Set<BluetoothDevice> bondedDevices = bluetoothAdapter.getBondedDevices();
        pairedDevices.clear();
        if (bondedDevices != null) {
            pairedDevices.addAll(bondedDevices);
        }
        Collections.sort(pairedDevices, (left, right) ->
                safeDeviceName(left).compareToIgnoreCase(safeDeviceName(right)));
        String query = deviceSearchField == null ? "" : deviceSearchField.getText().toString();
        renderPairedDevices(query);
    }

    private void showNewConversationSheet() {
        if (newConversationDialog != null && newConversationDialog.isShowing()) {
            return;
        }

        View sheet = LayoutInflater.from(this)
                .inflate(R.layout.dialog_new_conversation, null, false);
        int sheetHeight = (int) (getResources().getDisplayMetrics().heightPixels * 0.8f);
        sheet.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, sheetHeight));

        newConversationDialog = new BottomSheetDialog(this);
        newConversationDialog.setContentView(sheet);
        pairedDevicesList = sheet.findViewById(R.id.paired_devices_list);
        pairedDevicesEmptyState = sheet.findViewById(R.id.paired_devices_empty_state);
        deviceSearchField = sheet.findViewById(R.id.search_field);
        enableBluetoothButton = sheet.findViewById(R.id.enable_bluetooth_button);

        sheet.findViewById(R.id.refresh_button).setOnClickListener(view -> {
            if (hasBluetoothPermission()) {
                loadPairedDevices();
            } else {
                checkBluetoothPermission();
            }
        });
        enableBluetoothButton.setOnClickListener(view ->
                startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)));
        deviceSearchField.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
                renderPairedDevices(text.toString());
            }

            @Override
            public void afterTextChanged(Editable text) {
            }
        });
        newConversationDialog.setOnShowListener(dialog -> {
            View bottomSheet = newConversationDialog.findViewById(
                    com.google.android.material.R.id.design_bottom_sheet);
            if (bottomSheet != null) {
                BottomSheetBehavior<View> behavior = BottomSheetBehavior.from(bottomSheet);
                behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
                behavior.setSkipCollapsed(true);
            }
        });
        newConversationDialog.setOnDismissListener(dialog -> {
            pairedDevicesList = null;
            pairedDevicesEmptyState = null;
            deviceSearchField = null;
            enableBluetoothButton = null;
        });
        renderPairedDevices("");
        newConversationDialog.show();
        if (hasBluetoothPermission()) {
            loadPairedDevices();
        }
    }

    private void renderPairedDevices(String query) {
        if (pairedDevicesList == null || pairedDevicesEmptyState == null) {
            return;
        }

        pairedDevicesList.removeAllViews();
        String normalizedQuery = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        int visibleCount = 0;
        LayoutInflater inflater = LayoutInflater.from(this);
        for (BluetoothDevice device : pairedDevices) {
            String name = safeDeviceName(device);
            String address = device.getAddress();
            if (!name.toLowerCase(Locale.ROOT).contains(normalizedQuery)
                    && !address.toLowerCase(Locale.ROOT).contains(normalizedQuery)) {
                continue;
            }

            View row = inflater.inflate(R.layout.item_paired_device, pairedDevicesList, false);
            TextView initial = row.findViewById(R.id.device_initial);
            TextView deviceName = row.findViewById(R.id.device_name);
            TextView deviceAddress = row.findViewById(R.id.device_address);
            initial.setText(name.substring(0, 1).toUpperCase(Locale.ROOT));
            deviceName.setText(name);
            deviceAddress.setText(address);
            row.setOnClickListener(view -> startConversation(name, address));
            pairedDevicesList.addView(row);
            visibleCount++;
        }

        if (visibleCount == 0) {
            pairedDevicesEmptyState.setVisibility(View.VISIBLE);
            if (bluetoothAdapter == null) {
                pairedDevicesEmptyState.setText(R.string.bluetooth_not_available_detail);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    && !hasBluetoothPermission()) {
                pairedDevicesEmptyState.setText(R.string.bluetooth_permission_detail);
            } else if (!bluetoothAdapter.isEnabled()) {
                pairedDevicesEmptyState.setText(R.string.bluetooth_disabled_detail);
            } else {
                pairedDevicesEmptyState.setText(pairedDevices.isEmpty()
                        ? getString(R.string.no_paired_devices)
                        : getString(R.string.no_search_results));
            }
        } else {
            pairedDevicesEmptyState.setVisibility(View.GONE);
        }

        if (enableBluetoothButton != null) {
            enableBluetoothButton.setVisibility(bluetoothAdapter != null
                    && hasBluetoothPermission() && !bluetoothAdapter.isEnabled()
                    ? View.VISIBLE : View.GONE);
        }
    }

    private void startConversation(String name, String address) {
        Intent intent = new Intent(this, ChatActivity.class);
        intent.putExtra(ChatActivity.EXTRA_DEVICE_NAME, name);
        intent.putExtra(ChatActivity.EXTRA_DEVICE_ADDRESS, address);
        if (newConversationDialog != null) {
            newConversationDialog.dismiss();
        }
        startActivity(intent);
    }

    @SuppressLint("MissingPermission")
    private String safeDeviceName(BluetoothDevice device) {
        String name = device.getName();
        return name == null || name.trim().isEmpty()
                ? getString(R.string.unnamed_device)
                : name.trim();
    }

    private void renderConversations() {
        if (conversationList == null || emptyState == null || dbHelper == null) {
            return;
        }

        conversationList.removeAllViews();
        List<Conversation> conversations = dbHelper.getConversations();
        if (conversations.isEmpty()) {
            emptyState.setVisibility(View.VISIBLE);
            return;
        }

        emptyState.setVisibility(View.GONE);
        LayoutInflater inflater = LayoutInflater.from(this);
        for (Conversation conversation : conversations) {
            View row = inflater.inflate(R.layout.item_conversation, conversationList, false);
            TextView initial = row.findViewById(R.id.device_initial);
            TextView name = row.findViewById(R.id.device_name);
            TextView preview = row.findViewById(R.id.conversation_preview);
            String deviceName = conversation.getDeviceName();
            initial.setText(deviceName.substring(0, 1).toUpperCase(Locale.ROOT));
            name.setText(deviceName);
            if (conversation.getLastMessageType() == null) {
                preview.setText(R.string.conversation_no_messages);
            } else if ("audio".equals(conversation.getLastMessageType())) {
                preview.setText(R.string.conversation_audio_preview);
            } else {
                preview.setText(conversation.getLastMessageBody());
            }
            row.setOnClickListener(view ->
                    startConversation(deviceName, conversation.getDeviceAddress()));
            row.setOnLongClickListener(view -> {
                confirmDeleteConversation(conversation);
                return true;
            });
            conversationList.addView(row);
        }
    }

    private void confirmDeleteConversation(Conversation conversation) {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.delete_conversation_title)
                .setMessage(getString(
                        R.string.delete_conversation_confirmation,
                        conversation.getDeviceName()))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.delete, (dialog, which) ->
                        deleteConversation(conversation))
                .show();
    }

    private void deleteConversation(Conversation conversation) {
        databaseExecutor.execute(() -> {
            try {
                List<String> audioPaths =
                        dbHelper.deleteConversation(conversation.getDeviceAddress());
                boolean audioCleanupFailed = false;
                for (String audioPath : audioPaths) {
                    try {
                        File audioFile = getAudioFile(audioPath);
                        if (audioFile.exists() && !audioFile.delete()) {
                            Log.e(TAG, "Could not delete audio file " + audioPath);
                            audioCleanupFailed = true;
                        }
                    } catch (IOException exception) {
                        Log.e(TAG, "Could not resolve audio file " + audioPath, exception);
                        audioCleanupFailed = true;
                    }
                }

                boolean showCleanupWarning = audioCleanupFailed;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    renderConversations();
                    if (showCleanupWarning) {
                        Toast.makeText(
                                this,
                                R.string.conversation_audio_cleanup_failed,
                                Toast.LENGTH_LONG).show();
                    }
                });
            } catch (SQLException exception) {
                Log.e(TAG, "Could not delete conversation", exception);
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(
                                this,
                                R.string.conversation_delete_failed,
                                Toast.LENGTH_SHORT).show();
                    }
                });
            }
        });
    }

    private File getAudioFile(String relativePath) throws IOException {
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

    private void showBluetoothPermissionRequired() {
        bluetoothStatus.setText(R.string.bluetooth_permission_required);
        pairedDevices.clear();
        renderPairedDevices("");
    }

    private void continueAfterBluetoothPermission() {
        loadPairedDevices();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            boolean alreadyRequested = getPreferences(MODE_PRIVATE)
                    .getBoolean("notification_permission_requested", false);
            if (!alreadyRequested) {
                getPreferences(MODE_PRIVATE).edit()
                        .putBoolean("notification_permission_requested", true)
                        .apply();
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS);
                return;
            }
        }
        startBluetoothService();
    }

    private void startBluetoothService() {
        if (bluetoothAdapter != null && hasBluetoothPermission()) {
            Intent serviceIntent = new Intent(this, BluetoothForegroundService.class);
            ContextCompat.startForegroundService(this, serviceIntent);
        }
        if (pendingNewConversation) {
            pendingNewConversation = false;
            showNewConversationSheet();
        }
    }
}
