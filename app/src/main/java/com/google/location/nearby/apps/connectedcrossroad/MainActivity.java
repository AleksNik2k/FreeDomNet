package com.google.location.nearby.apps.connectedcrossroad;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.CallSuper;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.view.GravityCompat;
import androidx.drawerlayout.widget.DrawerLayout;

import android.util.Log;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.gms.nearby.Nearby;
import com.google.android.gms.nearby.connection.ConnectionsClient;

import java.util.ArrayList;

/**
 * Activity controlling the Message Board
 */
public class MainActivity extends AppCompatActivity {

    private static final String TAG = "connectedcrossroad";
    //private static final String LATENCY = "latency_tag";

    private static final String[] LEGACY_REQUIRED_PERMISSIONS =
            new String[]{
                    Manifest.permission.BLUETOOTH,
                    Manifest.permission.BLUETOOTH_ADMIN,
                    Manifest.permission.ACCESS_WIFI_STATE,
                    Manifest.permission.CHANGE_WIFI_STATE,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.INTERNET,
            };

    private static final String[] MODERN_REQUIRED_PERMISSIONS =
            new String[]{
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.NEARBY_WIFI_DEVICES,
                    Manifest.permission.ACCESS_WIFI_STATE,
                    Manifest.permission.CHANGE_WIFI_STATE,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.INTERNET,
            };

    private static String[] getRequiredPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return new String[]{
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.NEARBY_WIFI_DEVICES,
                    Manifest.permission.ACCESS_WIFI_STATE,
                    Manifest.permission.CHANGE_WIFI_STATE,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.INTERNET,
            };
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return MODERN_REQUIRED_PERMISSIONS;
        }
        return LEGACY_REQUIRED_PERMISSIONS;
    }

    private static final int REQUEST_CODE_REQUIRED_PERMISSIONS = 1;
    private static final short MAX_ADDRESS = 10;
    private static final String PREFS_NAME = "connected_crossroad_prefs";
    private static final String PREF_KEY_NICKNAME = "nickname";
    private static final String PREF_KEY_ADDRESS = "address";

    // Our handle to Nearby Connections
    private ConnectionsClient connectionsClient;

    //private Network network;
    private AODVNetwork network;

    private Button sendMessageButton;
    private Button setAddressButton;

    private DrawerLayout drawerLayout;
    private MaterialToolbar topAppBar;
    private ListView discoveredUsersList;
    private ArrayAdapter<String> discoveredUsersAdapter;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private TextView numConnectedText;
    private TextView deviceNameText;
    private TextView lastMessageTx;
    private TextView lastMessageRx;

    private EditText sendMessageText;
    private EditText sendAddressText;
    private EditText setAddressText;
    private String localNickname;

    private final Runnable discoveredUsersUpdater = new Runnable() {
        @Override
        public void run() {
            refreshDiscoveredUsers();
            uiHandler.postDelayed(this, 1000L);
        }
    };

    @Override
    protected void onCreate(@Nullable Bundle bundle) {

        super.onCreate(bundle);
        setContentView(R.layout.activity_main);

        drawerLayout = findViewById(R.id.drawerLayout);
        topAppBar = findViewById(R.id.topAppBar);
        discoveredUsersList = findViewById(R.id.discoveredUsersList);
        discoveredUsersAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_list_item_1,
                new ArrayList<String>());
        discoveredUsersList.setAdapter(discoveredUsersAdapter);
        discoveredUsersList.setOnItemClickListener((parent, view, position, id) -> {
            String selectedUser = discoveredUsersAdapter.getItem(position);
            if (selectedUser == null || selectedUser.equals(getString(R.string.no_users_found))) {
                return;
            }
            short address = network.findAddressByNickname(selectedUser);
            if (address == 0) {
                Toast.makeText(MainActivity.this, "This user does not have a valid address yet", Toast.LENGTH_SHORT).show();
                return;
            }
            sendAddressText.setText(String.valueOf(address));
            drawerLayout.closeDrawers();
        });

        setSupportActionBar(topAppBar);
        topAppBar.setNavigationOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                drawerLayout.openDrawer(GravityCompat.START);
            }
        });

        sendMessageButton = findViewById(R.id.sendMessageButton);
        setAddressButton = findViewById(R.id.setAddressButton);

        deviceNameText = findViewById(R.id.deviceName);
        numConnectedText = findViewById(R.id.numConnectionsText);
        lastMessageTx = findViewById(R.id.lastMessageTx);
        lastMessageRx = findViewById(R.id.lastMessageRx);

        sendMessageText = findViewById(R.id.editTextField);
        sendAddressText = findViewById(R.id.editAddressField);
        setAddressText = findViewById(R.id.setAddressField);

        sendMessageButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                String name = sendAddressText.getText().toString();
                short address = strToShort(name);
                if (address != 0) {
                    sendMessage(address, sendMessageText.getText().toString());
                }
            }
        });

        connectionsClient = Nearby.getConnectionsClient(this);
        network = new AODVNetwork(connectionsClient, numConnectedText, lastMessageRx);

        short autoAddress = getOrCreateUniqueAddress();
        network.setAddress(autoAddress);

        localNickname = getSavedNickname();
        if (localNickname == null || localNickname.trim().isEmpty()) {
            localNickname = "User_" + autoAddress;
        }
        setAddressText.setText(localNickname);
        network.setNickname(localNickname);
        deviceNameText.setText(String.format("User: %s", localNickname));

        setAddressButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                String nick = setAddressText.getText().toString().trim();
                if (nick.isEmpty()) {
                    Toast.makeText(MainActivity.this, "Nickname cannot be empty", Toast.LENGTH_SHORT).show();
                    return;
                }
                localNickname = nick;
                saveNickname(nick);
                network.setNickname(nick);
                network.refreshAdvertising();
                deviceNameText.setText(String.format("User: %s", nick));
                if (network != null) {
                    refreshDiscoveredUsers();
                }
            }
        });

        network.start();
        refreshDiscoveredUsers();
        uiHandler.post(discoveredUsersUpdater);

    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacks(discoveredUsersUpdater);
        super.onDestroy();
    }

    @Override
    protected void onStart() {

        super.onStart();

        String[] requiredPermissions = getRequiredPermissions();
        if (!hasPermissions(this, requiredPermissions)) {
            requestPermissions(requiredPermissions, REQUEST_CODE_REQUIRED_PERMISSIONS);
        }

    }

    @Override
    protected void onStop() {
        network.stop();
        super.onStop();
    }

    /**
     * Returns true if the app was granted all the permissions. Otherwise, returns false.
     */
    private static boolean hasPermissions(Context context, String... permissions) {
        for (String permission : permissions) {
            if (ContextCompat.checkSelfPermission(context, permission) !=
                    PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    /**
     * Handles user acceptance (or denial) of our permission request.
     */
    @CallSuper
    @Override
    public void onRequestPermissionsResult(
            int requestCode,
            @NonNull String[] permissions,
            @NonNull int[] grantResults)
    {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);

        if (requestCode != REQUEST_CODE_REQUIRED_PERMISSIONS) {
            return;
        }

        for (int grantResult : grantResults) {
            if (grantResult == PackageManager.PERMISSION_DENIED) {
                Toast.makeText(this, R.string.error_missing_permissions, Toast.LENGTH_LONG).show();
                finish();
                return;
            }
        }
        recreate();
    }

    private void refreshDiscoveredUsers() {
        ArrayList<String> discoveredUsers = network.getDiscoveredUsers();
        if (discoveredUsers.isEmpty()) {
            discoveredUsers.add(getString(R.string.no_users_found));
        }
        discoveredUsersAdapter.clear();
        discoveredUsersAdapter.addAll(discoveredUsers);
        discoveredUsersAdapter.notifyDataSetChanged();
    }

    private short getOrCreateUniqueAddress() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        short savedAddress = (short) prefs.getInt(PREF_KEY_ADDRESS, 0);
        if (savedAddress > 0 && savedAddress <= MAX_ADDRESS) {
            return savedAddress;
        }

        long seed = Math.abs(System.currentTimeMillis() ^ System.nanoTime());
        short generated = (short) ((seed % MAX_ADDRESS) + 1);
        prefs.edit().putInt(PREF_KEY_ADDRESS, generated).apply();
        return generated;
    }

    private String getSavedNickname() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        return prefs.getString(PREF_KEY_NICKNAME, "");
    }

    private void saveNickname(String nickname) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        prefs.edit().putString(PREF_KEY_NICKNAME, nickname).apply();
    }

    private void sendMessage(short id, String msg) {
        network.sendMessage(id, msg);
        Log.d(TAG, "sendMessage: Sent message");
        lastMessageTx.setText(String.format("%s: %s", id, msg));
    }

    //Ensure that string address is convertible to short address
    private short strToShort(String str) {
        short num = 0;
        try {
            short tmp = Short.parseShort(str);
            if (tmp > 0 && tmp <= MAX_ADDRESS) {
                num = tmp;
            } else {
                Toast.makeText(MainActivity.this, "Address out of range", Toast.LENGTH_SHORT).show();
            }
        } catch (NumberFormatException nfe) {
            Toast.makeText(MainActivity.this, "Address not number", Toast.LENGTH_SHORT).show();
        }
        return num;
    }

}
