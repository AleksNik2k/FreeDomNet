package com.google.location.nearby.apps.connectedcrossroad;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.IBinder;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.RemoteInput;

import com.google.android.gms.nearby.Nearby;
import com.google.android.gms.nearby.connection.ConnectionsClient;

public final class ManetService extends Service {

    static final String ACTION_START = "freedomnet.action.START_MANET";
    static final String ACTION_STOP = "freedomnet.action.STOP_MANET";
    static final String ACTION_QUICK_REPLY =
            "freedomnet.action.QUICK_REPLY";
    static final String EXTRA_PEER_ADDRESS = "peer_address";
    static final String EXTRA_REPLY_TEXT = "reply_text";
    static final String EXTRA_NOTIFICATION_ID = "notification_id";
    static final String ACTION_CHAT_CHANGED =
            "freedomnet.action.CHAT_CHANGED";
    static final String ACTION_NETWORK_STATUS =
            "freedomnet.action.NETWORK_STATUS";
    static final String EXTRA_NETWORK_STATUS = "network_status";

    private static final String CHANNEL_MANET = "manet_core";
    private static final String CHANNEL_MESSAGES = "manet_messages";
    private static final int FOREGROUND_ID = 1001;
    private static volatile ManetService instance;

    private AODVNetwork network;
    private ChatStore chatStore;
    private E2eeCrypto crypto;

    public static void start(Context context) {
        Intent intent = new Intent(context, ManetService.class);
        intent.setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createNotificationChannels();
        try {
            crypto = new E2eeCrypto(this);
            chatStore = new ChatStore(this, crypto);
        } catch (Exception e) {
            stopSelf();
            return;
        }
        startNetwork();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopNetwork();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_QUICK_REPLY.equals(intent.getAction())) {
            handleQuickReply(intent);
            return START_STICKY;
        }
        if (network == null) {
            startNetwork();
        }
        startForeground(FOREGROUND_ID, createForegroundNotification());
        return START_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        stopNetwork();
        if (chatStore != null) {
            chatStore.close();
        }
        instance = null;
        super.onDestroy();
    }

    static boolean isRunning() {
        return instance != null;
    }

    static ManetService getInstance() {
        return instance;
    }

    AODVNetwork getNetwork() {
        return network;
    }

    private void startNetwork() {
        if (network != null) {
            return;
        }
        if (!hasRequiredNearbyPermissions()) {
            stopForeground(false);
            return;
        }
        ConnectionsClient connections = Nearby.getConnectionsClient(this);
        SharedPreferences preferences =
                getSharedPreferences("connected_crossroad_prefs", MODE_PRIVATE);
        int address = preferences.getInt("address", 0);
        String nickname = preferences.getString("nickname", "");
        String uid = preferences.getString("uid", "");
        if (address <= 0) {
            address = 1 + new java.security.SecureRandom()
                    .nextInt(Short.MAX_VALUE);
            preferences.edit().putInt("address", address).apply();
        }
        network = new AODVNetwork(connections,
                new AODVNetwork.NetworkListener() {
                    @Override
                    public void onDataReceived(short fromAddress, String payload) {
                        handleIncomingPayload(fromAddress, payload);
                    }

                    @Override
                    public void onPeersChanged() {
                        NotificationManager manager =
                                (NotificationManager) getSystemService(
                                        Context.NOTIFICATION_SERVICE);
                        if (manager != null) {
                            manager.notify(FOREGROUND_ID,
                                    createForegroundNotification());
                        }
                    }

                    @Override
                    public void onNetworkError(String message) {
                        Intent status = new Intent(ACTION_NETWORK_STATUS);
                        status.putExtra(EXTRA_NETWORK_STATUS, message);
                        sendBroadcast(status);
                    }

                    @Override
                    public void onAddressConflict(short address) {
                        SharedPreferences prefs =
                                getSharedPreferences(
                                        "connected_crossroad_prefs", MODE_PRIVATE);
                        java.security.SecureRandom random =
                                new java.security.SecureRandom();
                        short replacement;
                        do {
                            replacement = (short) (1
                                    + random.nextInt(Short.MAX_VALUE));
                        } while (replacement == address);
                        prefs.edit().putInt("address",
                                (int) replacement).apply();
                        network.setAddress(replacement);
                    }
                });
        network.setAddress((short) address);
        network.setNickname(nickname.isEmpty()
                ? "User_" + address : nickname);
        network.start();
    }

    private void stopNetwork() {
        if (network != null) {
            network.stop();
            network = null;
        }
    }

    private boolean hasRequiredNearbyPermissions() {
        String[] permissions;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions = new String[]{
                    android.Manifest.permission.BLUETOOTH_SCAN,
                    android.Manifest.permission.BLUETOOTH_ADVERTISE,
                    android.Manifest.permission.BLUETOOTH_CONNECT,
                    android.Manifest.permission.NEARBY_WIFI_DEVICES,
                    android.Manifest.permission.ACCESS_FINE_LOCATION
            };
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions = new String[]{
                    android.Manifest.permission.BLUETOOTH_SCAN,
                    android.Manifest.permission.BLUETOOTH_ADVERTISE,
                    android.Manifest.permission.BLUETOOTH_CONNECT,
                    android.Manifest.permission.ACCESS_FINE_LOCATION
            };
        } else {
            permissions = new String[]{
                    android.Manifest.permission.BLUETOOTH,
                    android.Manifest.permission.BLUETOOTH_ADMIN,
                    android.Manifest.permission.ACCESS_FINE_LOCATION
            };
        }
        for (String permission : permissions) {
            if (androidx.core.content.ContextCompat.checkSelfPermission(
                    this, permission)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    private void handleIncomingPayload(short fromAddress, String payload) {
        String[] fields = ChatProtocol.parse(payload);
        if (fields == null || fields.length < 3) {
            return;
        }
        if ("M".equals(fields[1])) {
            handleEncryptedMessage(fromAddress, fields);
        } else if ("A".equals(fields[1])) {
            handleAcknowledgement(fromAddress, fields);
        } else if ("K".equals(fields[1])) {
            handleKeyAnnouncement(fromAddress, fields);
        } else if ("S".equals(fields[1])) {
            handleStatus(fields);
        } else if ("R".equals(fields[1])) {
            handleReaction(fromAddress, fields);
        } else if ("E".equals(fields[1])) {
            handleEdit(fromAddress, fields);
        } else if ("D".equals(fields[1])) {
            chatStore.deleteMessage(fields[2], true);
        } else if ("T".equals(fields[1])) {
            handleTyping(fields);
        } else if ("G".equals(fields[1])) {
            handleGroup(fields);
        } else if ("I".equals(fields[1])) {
            handleMedia(fromAddress, fields);
        }
    }

    private void handleKeyAnnouncement(short fromAddress, String[] fields) {
        if (fields.length != 5) {
            return;
        }
        try {
            E2eeCrypto.validatePublicKey(fields[2]);
            String nickname = ChatProtocol.decodeName(fields[3]);
            SharedPreferences local =
                    getSharedPreferences("connected_crossroad_prefs", MODE_PRIVATE);
            String localUid = local.getString("uid", "");
            if (!fields[4].isEmpty() && fields[4].equals(localUid)) {
                String existing = getSharedPreferences(
                        "manet_peer_keys", MODE_PRIVATE)
                        .getString("peer_" + fromAddress, null);
                if (existing == null || !existing.equals(fields[2])) {
                    java.security.SecureRandom random =
                            new java.security.SecureRandom();
                    String replacement;
                    do {
                        replacement = String.format(
                                java.util.Locale.US, "%09d",
                                100_000_000
                                        + random.nextInt(900_000_000));
                    } while (replacement.equals(localUid));
                    local.edit().putString("uid", replacement).apply();
                    localUid = replacement;
                }
                return;
            }
            SharedPreferences keys =
                    getSharedPreferences("manet_peer_keys", MODE_PRIVATE);
            String existing = keys.getString("peer_" + fromAddress, null);
            if (existing != null && !existing.equals(fields[2])) {
                return;
            }
            keys.edit().putString("peer_" + fromAddress, fields[2]).apply();
            getSharedPreferences("manet_peer_uids", MODE_PRIVATE).edit()
                    .putString("uid_" + fields[4], String.valueOf(fromAddress))
                    .putString("address_" + fromAddress, fields[4])
                    .apply();
            chatStore.saveContact(fromAddress, nickname,
                    fields[4], System.currentTimeMillis());
            String localNickname = local.getString("nickname", "User");
            network.sendMessage(fromAddress,
                    ChatProtocol.keyAnnouncement(
                            crypto.getPublicKey(), localNickname, localUid));
            notifyChatChanged();
        } catch (Exception ignored) {
        }
    }

    private void handleEncryptedMessage(short fromAddress, String[] fields) {
        if (fields.length != 4 || network == null) {
            return;
        }
        String peerKey = getSharedPreferences(
                "manet_peer_keys", MODE_PRIVATE)
                .getString("peer_" + fromAddress, null);
        if (peerKey == null) {
            return;
        }
        try {
            byte[] ciphertext = android.util.Base64.decode(
                    fields[3], android.util.Base64.DEFAULT);
            SharedPreferences prefs =
                    getSharedPreferences("connected_crossroad_prefs", MODE_PRIVATE);
            short localAddress = (short) prefs.getInt("address", 0);
            byte[] plaintext = crypto.decrypt(
                    localAddress, fromAddress, peerKey, fields[2], ciphertext);
            String body = ChatProtocol.decodeText(plaintext);
            long now = System.currentTimeMillis();
            chatStore.saveContact(fromAddress,
                    getContactName(fromAddress),
                    getPeerUid(fromAddress), now);
            chatStore.saveMessage(new ChatMessage(
                    fields[2], fromAddress, body, now, false, true));
            String proof = crypto.createAcknowledgement(
                    localAddress, fromAddress, peerKey, fields[2]);
            network.sendMessage(fromAddress,
                    ChatProtocol.acknowledgement(fields[2], proof));
            notifyChatChanged();
            showMessageNotification(fromAddress, body);
        } catch (Exception ignored) {
        }
    }

    private void handleStatus(String[] fields) {
        if (fields.length != 5) {
            return;
        }
        try {
            String body = ChatProtocol.decodeText(
                    android.util.Base64.decode(fields[3],
                            android.util.Base64.DEFAULT));
            chatStore.saveStatus(fields[2], fields[4],
                    "UID " + fields[4], body, System.currentTimeMillis());
            notifyChatChanged();
        } catch (Exception ignored) {
        }
    }

    private void handleEdit(short fromAddress, String[] fields) {
        if (fields.length != 4) {
            return;
        }
        String peerKey = getSharedPreferences(
                "manet_peer_keys", MODE_PRIVATE)
                .getString("peer_" + fromAddress, null);
        if (peerKey == null) {
            return;
        }
        try {
            SharedPreferences prefs =
                    getSharedPreferences("connected_crossroad_prefs", MODE_PRIVATE);
            short localAddress = (short) prefs.getInt("address", 0);
            byte[] encrypted = android.util.Base64.decode(
                    fields[3], android.util.Base64.DEFAULT);
            byte[] plaintext = crypto.decrypt(
                    localAddress, fromAddress, peerKey, fields[2], encrypted);
            chatStore.editIncomingMessage(fields[2], fromAddress,
                    ChatProtocol.decodeText(plaintext));
            notifyChatChanged();
        } catch (Exception ignored) {
        }
    }

    private void handleReaction(short fromAddress, String[] fields) {
        if (fields.length != 4) {
            return;
        }
        try {
            String reaction = ChatProtocol.decodeText(
                    android.util.Base64.decode(fields[3],
                            android.util.Base64.DEFAULT));
            chatStore.setReaction(fields[2], fromAddress, reaction);
            notifyChatChanged();
        } catch (Exception ignored) {
        }
    }

    private void handleTyping(String[] fields) {
        if (fields.length != 4) {
            return;
        }
        notifyChatChanged();
    }

    private void handleGroup(String[] fields) {
        if (fields.length != 7) {
            return;
        }
        notifyChatChanged();
    }

    private void handleMedia(short fromAddress, String[] fields) {
        if (fields.length != 5) {
            return;
        }
        chatStore.saveMessage(new ChatMessage(
                fields[2], fromAddress,
                "Media message",
                System.currentTimeMillis(), false, true));
        notifyChatChanged();
        showMessageNotification(fromAddress, "Media message");
    }


    private void handleAcknowledgement(short fromAddress, String[] fields) {
        if (fields.length != 4) {
            return;
        }
        String peerKey = getSharedPreferences(
                "manet_peer_keys", MODE_PRIVATE)
                .getString("peer_" + fromAddress, null);
        if (peerKey == null) {
            return;
        }
        try {
            short localAddress = (short) getSharedPreferences(
                    "connected_crossroad_prefs", MODE_PRIVATE)
                    .getInt("address", 0);
            if (crypto.verifyAcknowledgement(
                    localAddress, fromAddress, peerKey,
                    fields[2], fields[3])) {
                chatStore.markDelivered(fields[2], fromAddress);
                notifyChatChanged();
            }
        } catch (Exception ignored) {
        }
    }

    private void handleQuickReply(Intent intent) {
        android.os.Bundle remoteResults =
                androidx.core.app.RemoteInput.getResultsFromIntent(intent);
        if (remoteResults != null) {
            CharSequence text = remoteResults.getCharSequence(EXTRA_REPLY_TEXT);
            if (text != null) {
                intent.putExtra(EXTRA_REPLY_TEXT, text.toString());
            }
        }
        if (network == null) {
            return;
        }
        short peerAddress = (short) intent.getIntExtra(EXTRA_PEER_ADDRESS, 0);
        String reply = intent.getStringExtra(EXTRA_REPLY_TEXT);
        if (peerAddress <= 0 || reply == null || reply.trim().isEmpty()) {
            return;
        }
        String peerKey = getSharedPreferences(
                "manet_peer_keys", MODE_PRIVATE)
                .getString("peer_" + peerAddress, null);
        if (peerKey == null) {
            return;
        }
        try {
            SharedPreferences prefs =
                    getSharedPreferences("connected_crossroad_prefs", MODE_PRIVATE);
            short localAddress = (short) prefs.getInt("address", 0);
            String messageId = ChatProtocol.newMessageId();
            byte[] plaintext = ChatProtocol.encodeText(reply);
            byte[] encrypted = crypto.encrypt(
                    localAddress, peerAddress, peerKey, messageId, plaintext);
            chatStore.saveMessage(new ChatMessage(
                    messageId, peerAddress, reply,
                    System.currentTimeMillis(), true, false));
            network.sendMessage(peerAddress,
                    ChatProtocol.message(messageId, encrypted));
            notifyChatChanged();
            int notificationId = intent.getIntExtra(
                    EXTRA_NOTIFICATION_ID, peerAddress);
            NotificationManager manager =
                    (NotificationManager) getSystemService(
                            Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.cancel(notificationId);
            }
        } catch (Exception ignored) {
        }
    }

    private String getContactName(short address) {
        for (ChatStore.Contact contact : chatStore.getContacts()) {
            if (contact.address == address) {
                return contact.nickname;
            }
        }
        return "Device #" + address;
    }

    private String getPeerUid(short address) {
        return getSharedPreferences("manet_peer_uids", MODE_PRIVATE)
                .getString("address_" + address, "");
    }

    private void notifyChatChanged() {
        sendBroadcast(new Intent(ACTION_CHAT_CHANGED));
    }

    private void createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationManager manager =
                (NotificationManager) getSystemService(
                        Context.NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        NotificationChannel manet = new NotificationChannel(
                CHANNEL_MANET, "MANET network",
                NotificationManager.IMPORTANCE_LOW);
        manet.setShowBadge(false);
        manager.createNotificationChannel(manet);
        manager.createNotificationChannel(new NotificationChannel(
                CHANNEL_MESSAGES, "Messages",
                NotificationManager.IMPORTANCE_HIGH));
    }

    private Notification createForegroundNotification() {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent content = PendingIntent.getActivity(
                this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        int peers = network == null ? 0 : network.getDiscoveredPeers().size();
        return new NotificationCompat.Builder(this, CHANNEL_MANET)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("FreeDomNet MANET")
                .setContentText("Active · " + peers + " nearby peers")
                .setContentIntent(content)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }

    private void showMessageNotification(short peerAddress, String body) {
        Intent open = new Intent(this, MainActivity.class);
        open.putExtra("open_peer_address", (int) peerAddress);
        PendingIntent content = PendingIntent.getActivity(
                this, (int) peerAddress, open,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        Intent replyIntent = new Intent(this, ManetService.class);
        replyIntent.setAction(ACTION_QUICK_REPLY);
        replyIntent.putExtra(EXTRA_PEER_ADDRESS, (int) peerAddress);
        PendingIntent reply = PendingIntent.getService(
                this, (int) peerAddress, replyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_MUTABLE);
        RemoteInput remoteInput = new RemoteInput.Builder(EXTRA_REPLY_TEXT)
                .setLabel("Reply")
                .build();
        NotificationCompat.Action action =
                new NotificationCompat.Action.Builder(
                        android.R.drawable.ic_menu_send,
                        "Reply", reply)
                        .addRemoteInput(remoteInput)
                        .build();
        Notification notification =
                new NotificationCompat.Builder(this, CHANNEL_MESSAGES)
                        .setSmallIcon(android.R.drawable.ic_dialog_email)
                        .setContentTitle(getContactName(peerAddress))
                        .setContentText(body)
                        .setContentIntent(content)
                        .setAutoCancel(true)
                        .addAction(action)
                        .build();
        NotificationManager manager =
                (NotificationManager) getSystemService(
                        Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify((int) peerAddress, notification);
        }
    }
}
