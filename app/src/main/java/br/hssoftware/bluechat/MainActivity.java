package br.hssoftware.bluechat;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class  MainActivity extends AppCompatActivity {
    private final List<BluetoothDevice> pairedDevices = new ArrayList<>();
    private LinearLayout pairedDevicesList;
    private TextView emptyState;
    private TextView bluetoothStatus;
    private EditText searchField;
    private BluetoothAdapter bluetoothAdapter;

    private final ActivityResultLauncher<String> bluetoothPermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) {
                    continueAfterBluetoothPermission();
                } else {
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

        pairedDevicesList = findViewById(R.id.paired_devices_list);
        emptyState = findViewById(R.id.empty_state);
        bluetoothStatus = findViewById(R.id.bluetooth_status);
        searchField = findViewById(R.id.search_field);
        Button refreshButton = findViewById(R.id.refresh_button);

        BluetoothManager bluetoothManager = getSystemService(BluetoothManager.class);
        bluetoothAdapter = bluetoothManager == null ? null : bluetoothManager.getAdapter();

        refreshButton.setOnClickListener(view -> checkBluetoothPermission());
        searchField.addTextChangedListener(new TextWatcher() {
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

        checkBluetoothPermission();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (hasBluetoothPermission()) {
            loadPairedDevices();
        }
    }

    private void checkBluetoothPermission() {
        if (bluetoothAdapter == null) {
            bluetoothStatus.setText(R.string.bluetooth_not_available);
            showEmptyState(R.string.bluetooth_not_available_detail);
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
            pairedDevicesList.removeAllViews();
            emptyState.setVisibility(View.VISIBLE);
            emptyState.setText(R.string.bluetooth_disabled_detail);
            findViewById(R.id.enable_bluetooth_button).setVisibility(View.VISIBLE);
            findViewById(R.id.enable_bluetooth_button).setOnClickListener(view ->
                    startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)));
            return;
        }

        bluetoothStatus.setText(R.string.bluetooth_ready);
        findViewById(R.id.enable_bluetooth_button).setVisibility(View.GONE);
        Set<BluetoothDevice> bondedDevices = bluetoothAdapter.getBondedDevices();
        pairedDevices.clear();
        if (bondedDevices != null) {
            pairedDevices.addAll(bondedDevices);
        }
        Collections.sort(pairedDevices, (left, right) ->
                safeDeviceName(left).compareToIgnoreCase(safeDeviceName(right)));
        renderPairedDevices(searchField.getText().toString());
    }

    private void renderPairedDevices(String query) {
        if (pairedDevicesList == null || emptyState == null) {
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
            row.setOnClickListener(view -> {
                Intent intent = new Intent(this, ChatActivity.class);
                intent.putExtra(ChatActivity.EXTRA_DEVICE_NAME, name);
                intent.putExtra(ChatActivity.EXTRA_DEVICE_ADDRESS, address);
                startActivity(intent);
            });
            pairedDevicesList.addView(row);
            visibleCount++;
        }

        if (visibleCount == 0) {
            emptyState.setVisibility(View.VISIBLE);
            emptyState.setText(pairedDevices.isEmpty()
                    ? getString(R.string.no_paired_devices)
                    : getString(R.string.no_search_results));
        } else {
            emptyState.setVisibility(View.GONE);
        }
    }

    @SuppressLint("MissingPermission")
    private String safeDeviceName(BluetoothDevice device) {
        String name = device.getName();
        return name == null || name.trim().isEmpty()
                ? getString(R.string.unnamed_device)
                : name.trim();
    }

    private void showEmptyState(int messageResource) {
        pairedDevices.clear();
        renderPairedDevices("");
        emptyState.setVisibility(View.VISIBLE);
        emptyState.setText(messageResource);
    }

    private void showBluetoothPermissionRequired() {
        bluetoothStatus.setText(R.string.bluetooth_permission_required);
        showEmptyState(R.string.bluetooth_permission_detail);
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
        if (bluetoothAdapter == null || !hasBluetoothPermission()) {
            return;
        }
        Intent serviceIntent = new Intent(this, BluetoothForegroundService.class);
        ContextCompat.startForegroundService(this, serviceIntent);
    }
}
