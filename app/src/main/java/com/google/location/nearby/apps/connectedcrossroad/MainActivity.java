package com.google.location.nearby.apps.connectedcrossroad;

import android.Manifest;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Base64;
import android.util.Log;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.core.view.GravityCompat;
import androidx.drawerlayout.widget.DrawerLayout;

import com.google.android.gms.nearby.Nearby;
import com.google.android.gms.nearby.connection.ConnectionsClient;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class MainActivity extends AppCompatActivity {

    private static final int REQUEST_CODE_REQUIRED_PERMISSIONS = 1;
    private static final short MAX_ADDRESS = Short.MAX_VALUE;
    private static final String PREFS_NAME = "connected_crossroad_prefs";
    private static final String PREF_KEY_NICKNAME = "nickname";
    private static final String PREF_KEY_ADDRESS = "address";
    private static final String PREF_KEY_UID = "uid";
    private static final String PREFS_KEYS = "manet_peer_keys";
    private static final String PREFS_UIDS = "manet_peer_uids";
    private static final long KEY_ANNOUNCE_INTERVAL_MS = 60_000L;
    private static final long MESSAGE_RETRY_INTERVAL_MS = 15_000L;
    private static final String TAG = "connectedcrossroad";

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Map<String, Short> contactAddresses = new HashMap<>();
    private final Map<Short, Long> keyAnnouncementTimes = new HashMap<>();
    private final Map<Short, Long> contactUpdateTimes = new HashMap<>();
    private final Map<String, Long> messageRetryTimes = new HashMap<>();
    private long nextMessageRetryAt;

    private ChatStore chatStore;
    private E2eeCrypto crypto;
    private AODVNetwork network;
    private short localAddress;
    private String localUid;
    private String localNickname;
    private short selectedPeerAddress;
    private String replyToMessageId;

    private DrawerLayout drawerLayout;
    private MaterialToolbar toolbar;
    private TextView networkStatus;
    private TextView identityLabel;
    private TextView conversationTitle;
    private TextView conversationHint;
    private EditText nicknameInput;
    private EditText addressInput;
    private EditText messageInput;
    private ListView contactsList;
    private ListView messagesList;
    private ChatListAdapter contactsAdapter;
    private MessageAdapter messagesAdapter;
    private LinearLayout chatListPanel;
    private LinearLayout conversationPanel;
    private EditText chatSearch;
    private MaterialButton postStatusButton;
    private TextView chatsTab;
    private TextView updatesTab;
    private TextView favoritesTab;
    private String activeMainTab = "chats";
    private final BroadcastReceiver chatChangedReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshContactList();
            refreshStatusSummary();
            refreshConversation();
        }
    };
    private final BroadcastReceiver networkStatusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String status = intent.getStringExtra(
                    ManetService.EXTRA_NETWORK_STATUS);
            if (status != null && networkStatus != null) {
                networkStatus.setText(status);
            }
        }
    };
    private EditText statusInput;
    private TextView statusSummary;

    private final Runnable refreshRunnable = new Runnable() {
        @Override
        public void run() {
            if (network != null) {
                refreshPeers();
                refreshContactList();
                if (System.currentTimeMillis() >= nextMessageRetryAt) {
                    nextMessageRetryAt = System.currentTimeMillis() + MESSAGE_RETRY_INTERVAL_MS;
                    retryPendingMessages();
                }
            }
            uiHandler.postDelayed(this, 1500L);
        }
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        try {
            crypto = new E2eeCrypto(this);
            chatStore = new ChatStore(this, crypto);
        } catch (Exception e) {
            Toast.makeText(this, R.string.error_identity_init, Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        localAddress = getOrCreateAddress();
        boolean firstLogin = !getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .contains(PREF_KEY_UID);
        localUid = getOrCreateUid();
        localNickname = getSavedNickname();
        if (localNickname.trim().isEmpty()) {
            localNickname = "User_" + localAddress;
        }

        bindViews();
        configureContactsList();
        configureButtons();
        scheduleProfileBackup();
        refreshIdentity();
        refreshContactList();
        int notificationPeer = getIntent().getIntExtra(
                "open_peer_address", 0);
        if (notificationPeer > 0) {
            selectPeer((short) notificationPeer,
                    getContactName((short) notificationPeer));
        }
        if (firstLogin) {
            showFirstLoginUid();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        IntentFilter chatFilter =
                new IntentFilter(ManetService.ACTION_CHAT_CHANGED);
        IntentFilter networkFilter =
                new IntentFilter(ManetService.ACTION_NETWORK_STATUS);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(chatChangedReceiver, chatFilter,
                    Context.RECEIVER_NOT_EXPORTED);
            registerReceiver(networkStatusReceiver, networkFilter,
                    Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(chatChangedReceiver, chatFilter);
            registerReceiver(networkStatusReceiver, networkFilter);
        }
        String[] permissions = getRequiredPermissions();
        if (hasPermissions(this, permissions)) {
            ManetService.start(this);
            startNetwork();
        } else {
            requestPermissions(permissions, REQUEST_CODE_REQUIRED_PERMISSIONS);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(
                        this, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_CODE_REQUIRED_PERMISSIONS + 1);
        }
        uiHandler.removeCallbacks(refreshRunnable);
        uiHandler.post(refreshRunnable);
    }

    @Override
    protected void onStop() {
        uiHandler.removeCallbacks(refreshRunnable);
        try {
            unregisterReceiver(chatChangedReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        try {
            unregisterReceiver(networkStatusReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (chatStore != null) {
            chatStore.close();
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (conversationPanel != null && conversationPanel.getVisibility() == View.VISIBLE) {
            showChatList();
            return;
        }
        if (drawerLayout != null && drawerLayout.isDrawerOpen(GravityCompat.START)) {
            drawerLayout.closeDrawers();
            return;
        }
        super.onBackPressed();
    }

    private void bindViews() {
        drawerLayout = findViewById(R.id.drawerLayout);
        toolbar = findViewById(R.id.topAppBar);
        networkStatus = findViewById(R.id.networkStatus);
        identityLabel = findViewById(R.id.identityLabel);
        conversationTitle = findViewById(R.id.conversationTitle);
        conversationHint = findViewById(R.id.conversationHint);
        chatListPanel = findViewById(R.id.chatListPanel);
        conversationPanel = findViewById(R.id.conversationPanel);
        chatSearch = findViewById(R.id.chatSearch);
        statusInput = findViewById(R.id.statusInput);
        statusSummary = findViewById(R.id.statusSummary);
        postStatusButton = findViewById(R.id.postStatusButton);
        chatsTab = findViewById(R.id.chatsTab);
        updatesTab = findViewById(R.id.updatesTab);
        favoritesTab = findViewById(R.id.favoritesTab);
        nicknameInput = findViewById(R.id.nicknameInput);
        addressInput = findViewById(R.id.addressInput);
        messageInput = findViewById(R.id.messageInput);
        contactsList = findViewById(R.id.contactsList);
        messagesList = findViewById(R.id.messagesList);

        setSupportActionBar(toolbar);
        toolbar.setNavigationOnClickListener(view -> drawerLayout.openDrawer(GravityCompat.START));
        contactsAdapter = new ChatListAdapter(this);
        messagesAdapter = new MessageAdapter(this, new ArrayList<>());
        contactsList.setAdapter(contactsAdapter);
        messagesList.setAdapter(messagesAdapter);
    }

    private void configureContactsList() {
        chatsTab.setOnClickListener(view -> selectMainTab("chats"));
        updatesTab.setOnClickListener(view -> selectMainTab("updates"));
        favoritesTab.setOnClickListener(view -> selectMainTab("favorites"));
        selectMainTab("chats");
        contactsList.setOnItemClickListener((parent, view, position, id) -> {
            ChatStore.Contact contact = contactsAdapter.getItem(position);
            selectPeer(contact.address, contact.nickname);
        });
        contactsList.setOnItemLongClickListener((parent, view, position, id) -> {
            ChatStore.Contact contact = contactsAdapter.getItem(position);
            showChatActions(contact);
            return true;
        });
        messagesList.setOnItemLongClickListener((parent, view, position, id) -> {
            ChatMessage message = messagesAdapter.getItem(position);
            if (message == null) {
                return true;
            }
            showMessageActions(message);
            return true;
        });
        chatSearch.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                refreshContactList(s.toString());
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
    }

    private void configureButtons() {
        findViewById(R.id.saveNicknameButton).setOnClickListener(view -> saveNicknameFromInput());
        findViewById(R.id.addContactButton).setOnClickListener(view -> addContactByAddress());
        findViewById(R.id.sendButton).setOnClickListener(view -> sendCurrentMessage());
        findViewById(R.id.exportProfileButton).setOnClickListener(view -> exportProfile());
        findViewById(R.id.importProfileButton).setOnClickListener(view -> importProfile());
        findViewById(R.id.postStatusButton).setOnClickListener(view -> postStatus());
        findViewById(R.id.attachButton).setOnClickListener(view -> chooseMedia());
        findViewById(R.id.createGroupButton).setOnClickListener(view ->
                createGroup());
        messageInput.setOnEditorActionListener((view, actionId, event) -> {
            boolean isSendKey = event != null
                    && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN;
            if (actionId == EditorInfo.IME_ACTION_SEND || isSendKey) {
                sendCurrentMessage();
                return true;
            }
            return false;
        });
        messageInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (network != null && selectedPeerAddress > 0) {
                    network.sendMessage(selectedPeerAddress,
                            ChatProtocol.typing(localUid, !s.toString().trim().isEmpty()));
                }
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        findViewById(R.id.addChatButton).setOnClickListener(view ->
                drawerLayout.openDrawer(GravityCompat.START));
        findViewById(R.id.backToChats).setOnClickListener(view -> showChatList());
    }

    private void startNetwork() {
        if (network != null || isFinishing()) {
            return;
        }
        if (ManetService.isRunning()
                && ManetService.getInstance().getNetwork() != null) {
            network = ManetService.getInstance().getNetwork();
            networkStatus.setText(getString(R.string.network_starting));
            refreshIdentity();
            return;
        }
        ConnectionsClient connectionsClient = Nearby.getConnectionsClient(this);
        network = new AODVNetwork(connectionsClient, new AODVNetwork.NetworkListener() {
            @Override
            public void onDataReceived(short fromAddress, String payload) {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        handleIncomingPayload(fromAddress, payload);
                    }
                });
            }

            @Override
            public void onPeersChanged() {
                runOnUiThread(() -> {
                    if (network != null) {
                        refreshPeers();
                        refreshContactList();
                    }
                });
            }

            @Override
            public void onNetworkError(String message) {
                runOnUiThread(() -> {
                    if (network != null && !isFinishing() && !isDestroyed()) {
                        networkStatus.setText(getString(R.string.network_error, message));
                    }
                });
            }

            @Override
            public void onAddressConflict(short address) {
                runOnUiThread(() -> {
                    if (network == null || address != localAddress) {
                        return;
                    }
                    java.security.SecureRandom random =
                            new java.security.SecureRandom();
                    short replacement;
                    do {
                        replacement = (short) (1 + random.nextInt(MAX_ADDRESS));
                    } while (replacement == address);
                    localAddress = replacement;
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                            .putInt(PREF_KEY_ADDRESS, (int) replacement).apply();
                    network.setAddress(replacement);
                    refreshIdentity();
                    networkStatus.setText(getString(
                            R.string.address_reassigned, (int) replacement));
                });
            }
        });
        network.setAddress(localAddress);
        network.setNickname(localNickname);
        network.start();
        networkStatus.setText(getString(R.string.network_starting));
        refreshIdentity();
    }

    private void refreshPeers() {
        if (network == null) {
            return;
        }
        List<AODVNetwork.Peer> peers = network.getDiscoveredPeers();
        for (AODVNetwork.Peer peer : peers) {
            long now = System.currentTimeMillis();
            long lastContactUpdate = contactUpdateTimes.containsKey(peer.address)
                    ? contactUpdateTimes.get(peer.address) : 0L;
            if (now - lastContactUpdate >= 30_000L) {
                String peerUid = getSharedPreferences(PREFS_UIDS, MODE_PRIVATE)
                        .getString("address_" + peer.address, "");
                chatStore.saveContact(peer.address, peer.nickname, peerUid, now);
                contactUpdateTimes.put(peer.address, now);
            }
            long lastAnnouncement = keyAnnouncementTimes.containsKey(peer.address)
                    ? keyAnnouncementTimes.get(peer.address) : 0L;
            if (now - lastAnnouncement >= KEY_ANNOUNCE_INTERVAL_MS) {
                announceKeyIfNeeded(peer.address, false);
            }
        }
        networkStatus.setText(getString(R.string.network_status, peers.size()));
    }

    private void refreshContactList() {
        refreshContactList(chatSearch == null ? "" : chatSearch.getText().toString());
    }

    private void refreshContactList(String query) {
        List<ChatStore.Contact> savedContacts = chatStore.getContacts();
        contactAddresses.clear();
        List<ChatStore.Contact> filtered = new ArrayList<>();
        String needle = query == null ? "" : query.trim().toLowerCase(Locale.getDefault());
        for (ChatStore.Contact contact : savedContacts) {
            String nickname = contact.nickname == null || contact.nickname.trim().isEmpty()
                    ? getString(R.string.unknown_device) : contact.nickname;
            String label = String.format(Locale.getDefault(), "%s  |  #%d",
                    nickname, (int) contact.address);
            contactAddresses.put(label, contact.address);
            if (needle.isEmpty()
                    || nickname.toLowerCase(Locale.getDefault()).contains(needle)
                    || (contact.uid != null
                    && contact.uid.toLowerCase(Locale.getDefault()).contains(needle))
                    || String.valueOf(contact.address).contains(needle)) {
                filtered.add(contact);
            }
        }
        contactsAdapter.setContacts(filtered);
        refreshStatusSummary();
    }

    private void selectMainTab(String tab) {
        activeMainTab = tab;
        float selected = 1.0f;
        float unselected = 0.65f;
        chatsTab.setAlpha(tab.equals("chats") ? selected : unselected);
        updatesTab.setAlpha(tab.equals("updates") ? selected : unselected);
        favoritesTab.setAlpha(tab.equals("favorites") ? selected : unselected);
        if ("favorites".equals(tab)) {
            contactsAdapter.setContacts(chatStore.getFavorites());
            statusInput.setVisibility(View.GONE);
            postStatusButton.setVisibility(View.GONE);
            statusSummary.setText(R.string.favorites_tab);
            statusSummary.setVisibility(View.VISIBLE);
        } else if ("updates".equals(tab)) {
            contactsAdapter.setContacts(new ArrayList<>());
            statusInput.setVisibility(View.VISIBLE);
            postStatusButton.setVisibility(View.VISIBLE);
            refreshStatusSummary();
            statusSummary.setVisibility(View.VISIBLE);
        } else {
            statusInput.setVisibility(View.GONE);
            postStatusButton.setVisibility(View.GONE);
            statusSummary.setVisibility(View.GONE);
            refreshContactList();
        }
    }

    private void refreshStatusSummary() {
        if (statusSummary == null) {
            return;
        }
        List<ChatStore.Status> statuses = chatStore.getStatuses();
        if (statuses.isEmpty()) {
            statusSummary.setText(R.string.no_statuses);
        } else {
            ChatStore.Status latest = statuses.get(0);
            statusSummary.setText(getString(
                    R.string.status_summary, latest.nickname, latest.body));
        }
    }

    private void selectPeer(short address, String label) {
        selectedPeerAddress = address;
        String nickname = label == null || label.trim().isEmpty()
                ? getString(R.string.device_number, (int) address) : label;
        conversationTitle.setText(nickname);
        messagesAdapter.setPeerName(nickname);
        updateSecurityHint(address);
        drawerLayout.closeDrawers();
        chatListPanel.setVisibility(View.GONE);
        conversationPanel.setVisibility(View.VISIBLE);
        toolbar.setVisibility(View.GONE);
        chatStore.markRead(address);
        refreshConversation();
        announceKeyIfNeeded(address, true);
    }

    private void showChatList() {
        selectedPeerAddress = 0;
        conversationPanel.setVisibility(View.GONE);
        chatListPanel.setVisibility(View.VISIBLE);
        toolbar.setVisibility(View.VISIBLE);
        refreshContactList();
    }

    private void refreshConversation() {
        messagesAdapter.clear();
        if (selectedPeerAddress <= 0) {
            return;
        }
        chatStore.markRead(selectedPeerAddress);
        for (ChatMessage message : chatStore.getMessages(selectedPeerAddress)) {
            messagesAdapter.add(message);
        }
        messagesAdapter.notifyDataSetChanged();
        if (messagesAdapter.getCount() > 0) {
            messagesList.setSelection(messagesAdapter.getCount() - 1);
        }
    }

    private void handleIncomingPayload(short fromAddress, String payload) {
        String[] fields = ChatProtocol.parse(payload);
        if (fields == null || fields.length < 3) {
            return;
        }
        switch (fields[1]) {
            case "K":
                handleKeyAnnouncement(fromAddress, fields);
                break;
            case "M":
                handleEncryptedMessage(fromAddress, fields);
                break;
            case "A":
                handleAcknowledgement(fromAddress, fields);
                break;
            case "S":
                handleStatus(fields);
                break;
            case "R":
                handleReaction(fromAddress, fields);
                break;
            case "E":
                handleEdit(fromAddress, fields);
                break;
            case "D":
                handleDelete(fromAddress, fields);
                break;
            case "T":
                handleTyping(fields);
                break;
            case "G":
                handleGroup(fields);
                break;
            case "I":
                handleMedia(fromAddress, fields);
                break;
            default:
                break;
        }
    }

    private void handleKeyAnnouncement(short fromAddress, String[] fields) {
        if (fromAddress <= 0
                || (fields.length != 4 && fields.length != 5)
                || fields[2].isEmpty()) {
            return;
        }
        String uid = fields.length == 5 ? fields[4] : "";
        if (!uid.isEmpty() && !uid.matches("[0-9]{9}")) {
            return;
        }
        if (!uid.isEmpty() && uid.equals(localUid)) {
            String existingPublicKey = getPeerPublicKey(fromAddress);
            if (existingPublicKey == null || !existingPublicKey.equals(fields[2])) {
                Toast.makeText(this, R.string.duplicate_uid_detected,
                        Toast.LENGTH_LONG).show();
                localUid = getOrCreateUidAfterCollision();
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                        .putString(PREF_KEY_UID, localUid).apply();
                refreshIdentity();
            }
            return;
        }
        String remoteNickname;
        try {
            E2eeCrypto.validatePublicKey(fields[2]);
            remoteNickname = ChatProtocol.decodeName(fields[3]);
            if (remoteNickname.trim().isEmpty() || remoteNickname.length() > 32) {
                return;
            }
        } catch (Exception e) {
            Log.w(TAG, "Ignoring invalid peer identity announcement", e);
            return;
        }
        SharedPreferences keys = getSharedPreferences(PREFS_KEYS, MODE_PRIVATE);
        String existing = keys.getString(peerKeyName(fromAddress), null);
        if (existing != null && !existing.equals(fields[2])) {
            Toast.makeText(this, getString(R.string.identity_changed, (int) fromAddress),
                    Toast.LENGTH_LONG).show();
            return;
        }
        keys.edit().putString(peerKeyName(fromAddress), fields[2]).apply();
        if (!uid.isEmpty()) {
            SharedPreferences uidPrefs =
                    getSharedPreferences(PREFS_UIDS, MODE_PRIVATE);
            String previousAddress = uidPrefs.getString("uid_" + uid, null);
            if (previousAddress != null) {
                try {
                    short oldAddress = (short) Integer.parseInt(previousAddress);
                    if (oldAddress != fromAddress) {
                        chatStore.migrateAddress(uid, fromAddress, remoteNickname);
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            uidPrefs.edit()
                    .putString("uid_" + uid, String.valueOf(fromAddress))
                    .putString("address_" + fromAddress, uid)
                    .apply();
        }
        chatStore.saveContact(fromAddress, remoteNickname, uid,
                System.currentTimeMillis());
        if (existing == null) {
            announceKeyIfNeeded(fromAddress, true);
        }
        refreshContactList();
        if (selectedPeerAddress == fromAddress) {
            updateSecurityHint(fromAddress);
        }
    }

    private void handleEncryptedMessage(short fromAddress, String[] fields) {
        if (fromAddress <= 0 || fields.length != 4 || network == null
                || !isMessageId(fields[2])) {
            return;
        }
        String peerPublicKey = getPeerPublicKey(fromAddress);
        if (peerPublicKey == null) {
            announceKeyIfNeeded(fromAddress, true);
            return;
        }
        try {
            byte[] encrypted = Base64.decode(fields[3], Base64.DEFAULT);
            byte[] plaintext = crypto.decrypt(
                    localAddress, fromAddress, peerPublicKey, fields[2], encrypted);
            String body = ChatProtocol.decodeText(plaintext);
            if (body.getBytes(StandardCharsets.UTF_8).length > ChatProtocol.MAX_TEXT_BYTES) {
                return;
            }
            long now = System.currentTimeMillis();
            String uid = getSharedPreferences(PREFS_UIDS, MODE_PRIVATE)
                    .getString("address_" + fromAddress, "");
            chatStore.saveContact(fromAddress, getContactName(fromAddress), uid, now);
            chatStore.saveMessage(new ChatMessage(
                    fields[2], fromAddress, body, now, false, true));
            String proof = crypto.createAcknowledgement(
                    localAddress, fromAddress, peerPublicKey, fields[2]);
            network.sendMessage(fromAddress, ChatProtocol.acknowledgement(fields[2], proof));
            refreshContactList();
            if (selectedPeerAddress == fromAddress) {
                chatStore.markRead(fromAddress);
                refreshConversation();
            }
        } catch (Exception e) {
            Log.e(TAG, "Could not safely process encrypted message", e);
            Toast.makeText(this, R.string.error_processing_message, Toast.LENGTH_SHORT).show();
        }
    }

    private void handleStatus(String[] fields) {
        if (fields.length != 5) {
            return;
        }
        try {
            String body = ChatProtocol.decodeText(Base64.decode(
                    fields[3], Base64.DEFAULT));
            chatStore.saveStatus(
                    fields[2], fields[4],
                    getString(R.string.device_uid, fields[4]),
                    body, System.currentTimeMillis());
            refreshContactList();
        } catch (Exception ignored) {
        }
    }

    private void handleTyping(String[] fields) {
        if (fields.length != 4 || conversationHint == null
                || conversationTitle == null) {
            return;
        }
        if ("1".equals(fields[3]) && selectedPeerAddress > 0) {
            conversationHint.setText(R.string.typing_status);
        } else if (selectedPeerAddress > 0) {
            updateSecurityHint(selectedPeerAddress);
        }
    }

    private void handleGroup(String[] fields) {
        refreshContactList();
    }

    private void handleMedia(short fromAddress, String[] fields) {
        if (fields.length != 5) {
            return;
        }
        chatStore.saveMessage(new ChatMessage(
                fields[2], fromAddress, "Media message",
                System.currentTimeMillis(), false, true));
        refreshConversation();
        refreshContactList();
    }


    private void showMessageActions(ChatMessage message) {
        List<String> actions = new ArrayList<>();
        actions.add(getString(R.string.reply_message));
        actions.add(getString(R.string.react_message));
        if (message.outgoing && !message.deleted) {
            actions.add(getString(R.string.edit_message));
        }
        actions.add(getString(R.string.delete_message));
        new AlertDialog.Builder(this)
                .setItems(actions.toArray(new String[0]), (dialog, which) -> {
                    String action = actions.get(which);
                    if (action.equals(getString(R.string.reply_message))) {
                        replyToMessageId = message.id;
                        messageInput.setHint(getString(R.string.replying_hint));
                        messageInput.requestFocus();
                    } else if (action.equals(getString(R.string.react_message))) {
                        showReactionPicker(message);
                    } else if (action.equals(getString(R.string.edit_message))) {
                        showEditMessageDialog(message);
                    } else {
                        showDeleteMessageDialog(message);
                    }
                })
                .show();
    }

    private void showEditMessageDialog(ChatMessage message) {
        EditText input = new EditText(this);
        input.setText(message.body);
        new AlertDialog.Builder(this)
                .setTitle(R.string.edit_message)
                .setView(input)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    String body = input.getText().toString().trim();
                    if (!body.isEmpty()) {
                        chatStore.editMessage(message.id, body);
                        try {
                            String peerKey = getPeerPublicKey(message.peerAddress);
                            if (peerKey != null && network != null) {
                                byte[] encrypted = crypto.encrypt(
                                        localAddress, message.peerAddress, peerKey,
                                        message.id, ChatProtocol.encodeText(body));
                                network.sendMessage(message.peerAddress,
                                        ChatProtocol.edit(message.id, encrypted));
                            }
                        } catch (Exception ignored) {
                        }
                        refreshConversation();
                    }
                })
                .show();
    }

    private void showDeleteMessageDialog(ChatMessage message) {
        String[] options = message.outgoing
                ? new String[]{getString(R.string.delete_for_me),
                getString(R.string.delete_for_everyone)}
                : new String[]{getString(R.string.delete_for_me)};
        new AlertDialog.Builder(this)
                .setTitle(R.string.delete_message)
                .setItems(options, (dialog, which) -> {
                    boolean forEveryone = message.outgoing && which == 1;
                    chatStore.deleteMessage(message.id, forEveryone);
                    if (forEveryone && network != null) {
                        network.sendMessage(message.peerAddress,
                                ChatProtocol.delete(message.id));
                    }
                    refreshConversation();
                })
                .setOnDismissListener(dialog -> refreshConversation())
                .show();
    }

    private void showChatActions(ChatStore.Contact contact) {
        String[] actions = new String[]{
                contact.pinned ? getString(R.string.unpin_chat) : getString(R.string.pin_chat),
                contact.favorite ? getString(R.string.unfavorite_chat) : getString(R.string.favorite_chat),
                getString(R.string.archive_chat),
                getString(R.string.delete_chat)
        };
        new AlertDialog.Builder(this)
                .setTitle(contact.nickname)
                .setItems(actions, (dialog, which) -> {
                    switch (which) {
                        case 0:
                            chatStore.setChatPinned(contact.address, !contact.pinned);
                            break;
                        case 1:
                            chatStore.setChatFavorite(contact.address, !contact.favorite);
                            break;
                        case 2:
                            chatStore.setChatArchived(contact.address, true);
                            break;
                        case 3:
                            new AlertDialog.Builder(this)
                                    .setTitle(R.string.delete_chat)
                                    .setMessage(R.string.delete_chat_confirm)
                                    .setNegativeButton(android.R.string.cancel, null)
                                    .setPositiveButton(R.string.delete_chat,
                                            (confirm, button) -> chatStore.deleteChat(contact.address))
                                    .show();
                            break;
                    }
                    refreshContactList();
                })
                .show();
    }

    private void showReactionPicker(ChatMessage message) {
        String[] reactions = new String[]{"❤", "👍", "😂", "😮", "😢", "🙏"};
        new AlertDialog.Builder(this)
                .setTitle(R.string.choose_reaction)
                .setItems(reactions, (dialog, which) -> {
                    String reaction = reactions[which];
                    chatStore.setReaction(message.id, message.peerAddress, reaction);
                    if (network != null) {
                        network.sendMessage(message.peerAddress,
                                ChatProtocol.reaction(message.id, reaction));
                    }
                    refreshConversation();
                })
                .show();
    }

    private void handleEdit(short fromAddress, String[] fields) {
        if (fields.length != 4) {
            return;
        }
        String peerKey = getPeerPublicKey(fromAddress);
        if (peerKey == null) {
            return;
        }
        try {
            byte[] encrypted = Base64.decode(fields[3], Base64.DEFAULT);
            byte[] plaintext = crypto.decrypt(
                    localAddress, fromAddress, peerKey, fields[2], encrypted);
            chatStore.editIncomingMessage(fields[2], fromAddress,
                    ChatProtocol.decodeText(plaintext));
            if (selectedPeerAddress == fromAddress) {
                refreshConversation();
            }
        } catch (Exception ignored) {
        }
    }

    private void handleDelete(short fromAddress, String[] fields) {
        if (fields.length != 3) {
            return;
        }
        chatStore.deleteMessage(fields[2], true);
        if (selectedPeerAddress == fromAddress) {
            refreshConversation();
        }
    }

    private void handleReaction(short fromAddress, String[] fields) {
        if (fields.length != 4 || !isMessageId(fields[2])) {
            return;
        }
        try {
            String reaction = ChatProtocol.decodeText(
                    Base64.decode(fields[3], Base64.DEFAULT));
            if (reaction.length() > 8) {
                return;
            }
            chatStore.setReaction(fields[2], fromAddress, reaction);
            if (selectedPeerAddress == fromAddress) {
                refreshConversation();
            }
        } catch (Exception ignored) {
        }
    }

    private void handleAcknowledgement(short fromAddress, String[] fields) {
        if (fields.length != 4 || fromAddress <= 0 || !isMessageId(fields[2])) {
            return;
        }
        String peerPublicKey = getPeerPublicKey(fromAddress);
        if (peerPublicKey == null) {
            return;
        }
        try {
            if (!crypto.verifyAcknowledgement(
                    localAddress, fromAddress, peerPublicKey, fields[2], fields[3])) {
                return;
            }
        } catch (Exception e) {
            Log.w(TAG, "Ignoring invalid delivery acknowledgement", e);
            return;
        }
        chatStore.markDelivered(fields[2], fromAddress);
        if (selectedPeerAddress == fromAddress) {
            refreshConversation();
        }
    }

    private void sendCurrentMessage() {
        if (selectedPeerAddress <= 0) {
            Toast.makeText(this, R.string.select_chat_before_sending, Toast.LENGTH_SHORT).show();
            return;
        }
        String body = messageInput.getText().toString();
        if (body.trim().isEmpty()) {
            return;
        }
        byte[] plaintext = ChatProtocol.encodeText(body);
        if (plaintext.length > ChatProtocol.MAX_TEXT_BYTES) {
            Toast.makeText(this, R.string.message_too_long, Toast.LENGTH_SHORT).show();
            return;
        }
        if (network == null) {
            Toast.makeText(this, R.string.network_not_ready, Toast.LENGTH_SHORT).show();
            return;
        }
        String peerPublicKey = getPeerPublicKey(selectedPeerAddress);
        if (peerPublicKey == null) {
            Toast.makeText(this, R.string.waiting_for_secure_peer, Toast.LENGTH_SHORT).show();
            announceKeyIfNeeded(selectedPeerAddress, true);
            return;
        }
        String messageId = ChatProtocol.newMessageId();
        try {
            byte[] encrypted = crypto.encrypt(
                    localAddress, selectedPeerAddress, peerPublicKey, messageId, plaintext);
            ChatMessage message = new ChatMessage(
                    messageId, selectedPeerAddress, body, System.currentTimeMillis(),
                    true, false, "", false, false,
                    replyToMessageId == null ? "" : replyToMessageId);
            chatStore.saveMessage(message);
            network.sendMessage(selectedPeerAddress, ChatProtocol.message(messageId, encrypted));
            messageRetryTimes.put(messageId, System.currentTimeMillis());
            messageInput.setText("");
            replyToMessageId = null;
            messageInput.setHint(R.string.message_hint);
            refreshConversation();
        } catch (Exception e) {
            Toast.makeText(this, R.string.error_encrypting_message, Toast.LENGTH_LONG).show();
        }
    }

    private void announceKeyIfNeeded(short peerAddress, boolean force) {
        if (network == null || peerAddress <= 0 || peerAddress == localAddress) {
            return;
        }
        long now = System.currentTimeMillis();
        long lastSent = keyAnnouncementTimes.containsKey(peerAddress)
                ? keyAnnouncementTimes.get(peerAddress) : 0L;
        if (force || now - lastSent >= KEY_ANNOUNCE_INTERVAL_MS) {
            network.sendMessage(peerAddress,
                    ChatProtocol.keyAnnouncement(
                            crypto.getPublicKey(), localNickname, localUid));
            keyAnnouncementTimes.put(peerAddress, now);
        }
    }

    private void retryPendingMessages() {
        long now = System.currentTimeMillis();
        for (ChatMessage message : chatStore.getPendingMessages()) {
            long lastSent = messageRetryTimes.containsKey(message.id)
                    ? messageRetryTimes.get(message.id) : 0L;
            if (now - lastSent < MESSAGE_RETRY_INTERVAL_MS) {
                continue;
            }
            String peerPublicKey = getPeerPublicKey(message.peerAddress);
            if (peerPublicKey == null) {
                announceKeyIfNeeded(message.peerAddress, false);
                continue;
            }
            try {
                byte[] encrypted = crypto.encrypt(
                        localAddress, message.peerAddress, peerPublicKey, message.id,
                        ChatProtocol.encodeText(message.body));
                network.sendMessage(message.peerAddress,
                        ChatProtocol.message(message.id, encrypted));
                messageRetryTimes.put(message.id, now);
            } catch (Exception e) {
                Log.e(TAG, "Could not retry encrypted message " + message.id, e);
            }
        }
    }

    private void updateSecurityHint(short peerAddress) {
        String peerPublicKey = getPeerPublicKey(peerAddress);
        if (peerPublicKey == null) {
            conversationHint.setText(R.string.waiting_for_secure_peer);
            return;
        }
        try {
            conversationHint.setText(getString(R.string.conversation_fingerprint,
                    E2eeCrypto.fingerprint(peerPublicKey)));
        } catch (Exception e) {
            Log.w(TAG, "Could not calculate peer key fingerprint", e);
            conversationHint.setText(R.string.conversation_secure_hint);
        }
    }

    private static boolean isMessageId(String messageId) {
        return messageId != null && messageId.matches(
                "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    }

    private void addContactByAddress() {
        String uid = addressInput.getText().toString().trim();
        if (!uid.matches("[0-9]{9}") || uid.equals(localUid)) {
            Toast.makeText(this, R.string.invalid_peer_uid, Toast.LENGTH_SHORT).show();
            return;
        }
        String addressValue = getSharedPreferences(PREFS_UIDS, MODE_PRIVATE)
                .getString("uid_" + uid, null);
        if (addressValue == null) {
            Toast.makeText(this, R.string.waiting_for_uid, Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            int address = Integer.parseInt(addressValue);
            chatStore.saveContact((short) address,
                    getString(R.string.device_uid, uid), uid,
                    System.currentTimeMillis());
            addressInput.setText("");
            selectPeer((short) address, getString(R.string.device_uid, uid));
            hideKeyboard(addressInput);
            refreshContactList();
        } catch (NumberFormatException e) {
            Toast.makeText(this, R.string.invalid_peer_uid, Toast.LENGTH_SHORT).show();
        }
    }

    private void showFirstLoginUid() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.first_login_title)
                .setMessage(getString(R.string.first_login_message, localUid))
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void exportProfile() {
        EditText password = new EditText(this);
        password.setHint(R.string.profile_password_hint);
        password.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        new AlertDialog.Builder(this)
                .setTitle(R.string.profile_password_title)
                .setView(password)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    try {
                        String backup = ProfileBackup.exportProfile(
                                localUid,
                                localNickname,
                                localAddress,
                                crypto.getPublicKey(),
                                crypto.getPrivateKey(),
                                chatStore.exportHistory(),
                                password.getText().toString());
                        Intent share = new Intent(Intent.ACTION_SEND);
                        share.setType("text/plain");
                        share.putExtra(Intent.EXTRA_SUBJECT,
                                "FreeDomNet account " + localUid);
                        share.putExtra(Intent.EXTRA_TEXT, backup);
                        startActivity(Intent.createChooser(
                                share, getString(R.string.profile_export_ready)));
                    } catch (Exception e) {
                        Toast.makeText(this, R.string.profile_import_error,
                                Toast.LENGTH_LONG).show();
                    }
                })
                .show();
    }

    private void importProfile() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (16 * getResources().getDisplayMetrics().density);
        form.setPadding(padding, padding / 2, padding, 0);

        EditText backup = new EditText(this);
        backup.setHint(R.string.profile_backup_hint);
        backup.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        backup.setMaxLines(6);
        form.addView(backup);

        EditText password = new EditText(this);
        password.setHint(R.string.profile_password_hint);
        password.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        form.addView(password);

        new AlertDialog.Builder(this)
                .setTitle(R.string.import_profile)
                .setView(form)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    try {
                        ProfileBackup.Profile profile =
                                ProfileBackup.importProfile(
                                        backup.getText().toString().trim(),
                                        password.getText().toString());
                        E2eeCrypto.importIdentity(
                                this, profile.privateKey, profile.publicKey);
                        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                                .putString(PREF_KEY_UID, profile.uid)
                                .putString(PREF_KEY_NICKNAME, profile.nickname)
                                .putInt(PREF_KEY_ADDRESS,
                                        (int) profile.manetAddress)
                                .apply();
                        chatStore.importHistory(profile.history);
                        localUid = profile.uid;
                        localNickname = profile.nickname;
                        localAddress = profile.manetAddress;
                        Toast.makeText(this, R.string.profile_import_success,
                                Toast.LENGTH_LONG).show();
                        if (chatStore != null) {
                            chatStore.close();
                            chatStore = null;
                        }
                        Intent stopService = new Intent(
                                MainActivity.this, ManetService.class);
                        stopService.setAction(ManetService.ACTION_STOP);
                        startService(stopService);
                        network = null;
                        recreate();
                    } catch (Exception e) {
                        Toast.makeText(this, R.string.profile_import_error,
                                Toast.LENGTH_LONG).show();
                    }
                })
                .show();
    }

    private static final int REQUEST_PICK_MEDIA = 5001;

    private void createGroup() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (16 * getResources().getDisplayMetrics().density);
        form.setPadding(padding, padding / 2, padding, 0);

        EditText name = new EditText(this);
        name.setHint(R.string.group_name_hint);
        form.addView(name);
        EditText members = new EditText(this);
        members.setHint(R.string.group_members_hint);
        members.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        form.addView(members);

        new AlertDialog.Builder(this)
                .setTitle(R.string.create_group)
                .setView(form)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    String groupName = name.getText().toString().trim();
                    String memberUids = members.getText().toString().trim();
                    if (groupName.isEmpty() || memberUids.isEmpty()) {
                        return;
                    }
                    String groupId = ChatProtocol.newMessageId();
                    chatStore.saveGroup(groupId, groupName, memberUids);
                    if (network != null) {
                        network.broadcastApplicationPayload(
                                ChatProtocol.group(
                                        groupId, groupName, memberUids,
                                        ChatProtocol.newMessageId(), new byte[0]));
                    }
                    Toast.makeText(this, R.string.group_created,
                            Toast.LENGTH_SHORT).show();
                    drawerLayout.closeDrawers();
                })
                .show();
    }

    private void chooseMedia() {
        if (selectedPeerAddress <= 0) {
            Toast.makeText(this, R.string.select_chat_before_sending,
                    Toast.LENGTH_SHORT).show();
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQUEST_PICK_MEDIA);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_PICK_MEDIA
                || resultCode != RESULT_OK
                || data == null
                || data.getData() == null
                || network == null) {
            return;
        }
        try (java.io.InputStream input =
                     getContentResolver().openInputStream(data.getData());
             java.io.ByteArrayOutputStream output =
                     new java.io.ByteArrayOutputStream()) {
            if (input == null) {
                return;
            }
            byte[] buffer = new byte[4096];
            int read;
            int total = 0;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > 1200) {
                    Toast.makeText(this, R.string.media_too_large,
                            Toast.LENGTH_LONG).show();
                    return;
                }
                output.write(buffer, 0, read);
            }
            String peerKey = getPeerPublicKey(selectedPeerAddress);
            if (peerKey == null) {
                Toast.makeText(this, R.string.waiting_for_secure_peer,
                        Toast.LENGTH_SHORT).show();
                return;
            }
            String mime = getContentResolver().getType(data.getData());
            if (mime == null) {
                mime = "application/octet-stream";
            }
            String messageId = ChatProtocol.newMessageId();
            byte[] encrypted = crypto.encrypt(
                    localAddress, selectedPeerAddress, peerKey,
                    messageId, output.toByteArray());
            network.sendMessage(selectedPeerAddress,
                    ChatProtocol.media(messageId, mime, encrypted));
            chatStore.saveMessage(new ChatMessage(
                    messageId, selectedPeerAddress, "Media message",
                    System.currentTimeMillis(), true, false));
            refreshConversation();
        } catch (Exception e) {
            Toast.makeText(this, R.string.error_processing_message,
                    Toast.LENGTH_LONG).show();
        }
    }


    private void postStatus() {
        String body = statusInput == null ? "" : statusInput.getText().toString().trim();
        if (body.isEmpty()) {
            return;
        }
        String statusId = ChatProtocol.newMessageId();
        chatStore.saveStatus(statusId, localUid, localNickname,
                body, System.currentTimeMillis());
        if (network != null) {
            network.broadcastApplicationPayload(
                    ChatProtocol.status(statusId, body, localUid));
        } else if (ManetService.isRunning()
                && ManetService.getInstance().getNetwork() != null) {
            ManetService.getInstance().getNetwork()
                    .broadcastApplicationPayload(
                            ChatProtocol.status(statusId, body, localUid));
        }
        statusInput.setText("");
        refreshStatusSummary();
        Toast.makeText(this, R.string.status_posted, Toast.LENGTH_SHORT).show();
    }

    private void saveNicknameFromInput() {
        String nickname = nicknameInput.getText().toString().trim();
        if (nickname.isEmpty() || nickname.length() > 32) {
            Toast.makeText(this, R.string.invalid_nickname, Toast.LENGTH_SHORT).show();
            return;
        }
        localNickname = nickname;
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putString(PREF_KEY_NICKNAME, nickname).apply();
        if (network != null) {
            network.setNickname(nickname);
            network.refreshAdvertising();
        }
        refreshIdentity();
        Toast.makeText(this, R.string.nickname_saved, Toast.LENGTH_SHORT).show();
    }

    private void refreshIdentity() {
        if (identityLabel == null) {
            return;
        }
        nicknameInput.setText(localNickname);
        identityLabel.setText(getString(
                R.string.identity_address_uid, localUid, (int) localAddress));
    }

    private String getContactName(short address) {
        for (ChatStore.Contact contact : chatStore.getContacts()) {
            if (contact.address == address) {
                return contact.nickname;
            }
        }
        return getString(R.string.device_number, (int) address);
    }

    private String getPeerPublicKey(short address) {
        return getSharedPreferences(PREFS_KEYS, MODE_PRIVATE)
                .getString(peerKeyName(address), null);
    }

    private static String peerKeyName(short address) {
        return "peer_" + address;
    }

    private short getOrCreateAddress() {
        SharedPreferences preferences = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        int saved = preferences.getInt(PREF_KEY_ADDRESS, 0);
        if (saved > 0 && saved <= MAX_ADDRESS) {
            return (short) saved;
        }
        int generated = 1 + new java.security.SecureRandom().nextInt(MAX_ADDRESS);
        preferences.edit().putInt(PREF_KEY_ADDRESS, generated).apply();
        return (short) generated;
    }

    private String getOrCreateUid() {
        SharedPreferences preferences =
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String saved = preferences.getString(PREF_KEY_UID, "");
        if (saved.matches("[0-9]{9}") && !saved.equals("000000000")) {
            return saved;
        }
        java.security.SecureRandom random = new java.security.SecureRandom();
        String uid;
        do {
            uid = String.format(Locale.US, "%09d",
                    100_000_000 + random.nextInt(900_000_000));
        } while (uid.equals(saved));
        preferences.edit().putString(PREF_KEY_UID, uid).apply();
        return uid;
    }

    private String getOrCreateUidAfterCollision() {
        java.security.SecureRandom random = new java.security.SecureRandom();
        String uid;
        do {
            uid = String.format(Locale.US, "%09d",
                    100_000_000 + random.nextInt(900_000_000));
        } while (uid.equals(localUid));
        return uid;
    }

    private String getSavedNickname() {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getString(PREF_KEY_NICKNAME, "");
    }

    private void scheduleProfileBackup() {
        android.app.AlarmManager alarm =
                (android.app.AlarmManager) getSystemService(
                        Context.ALARM_SERVICE);
        if (alarm == null) {
            return;
        }
        Intent intent = new Intent(this, ProfileBackupReceiver.class);
        PendingIntent pending = PendingIntent.getBroadcast(
                this, 701, intent,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        long interval = android.app.AlarmManager.INTERVAL_DAY;
        alarm.setInexactRepeating(
                android.app.AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + interval,
                interval, pending);
    }

    private void hideKeyboard(View view) {
        InputMethodManager inputManager =
                (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (inputManager != null) {
            inputManager.hideSoftInputFromWindow(view.getWindowToken(), 0);
        }
    }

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
            };
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new String[]{
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.ACCESS_WIFI_STATE,
                    Manifest.permission.CHANGE_WIFI_STATE,
                    Manifest.permission.ACCESS_FINE_LOCATION,
            };
        }
        return new String[]{
                Manifest.permission.BLUETOOTH,
                Manifest.permission.BLUETOOTH_ADMIN,
                Manifest.permission.ACCESS_WIFI_STATE,
                Manifest.permission.CHANGE_WIFI_STATE,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION,
        };
    }

    private static boolean hasPermissions(Context context, String... permissions) {
        for (String permission : permissions) {
            if (ContextCompat.checkSelfPermission(context, permission)
                    != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_CODE_REQUIRED_PERMISSIONS) {
            return;
        }
        if (hasPermissions(this, getRequiredPermissions())) {
            ManetService.start(this);
            startNetwork();
        } else {
            networkStatus.setText(R.string.error_missing_permissions);
            Toast.makeText(this, R.string.error_missing_permissions, Toast.LENGTH_LONG).show();
        }
    }
}
