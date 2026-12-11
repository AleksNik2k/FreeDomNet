package com.google.location.nearby.apps.connectedcrossroad;

import android.util.Log;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;

import com.google.android.gms.nearby.connection.AdvertisingOptions;
import com.google.android.gms.nearby.connection.ConnectionInfo;
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback;
import com.google.android.gms.nearby.connection.ConnectionResolution;
import com.google.android.gms.nearby.connection.ConnectionsClient;
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo;
import com.google.android.gms.nearby.connection.DiscoveryOptions;
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback;
import com.google.android.gms.nearby.connection.Payload;
import com.google.android.gms.nearby.connection.PayloadCallback;
import com.google.android.gms.nearby.connection.PayloadTransferUpdate;
import com.google.android.gms.nearby.connection.Strategy;

import java.nio.BufferOverflowException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

class AODVNetwork {

    private static final String TAG = "connectedcrossroad";
    private static final Strategy STRATEGY = Strategy.P2P_CLUSTER;
    private static final short DEFAULT_NAME = 0;
    private static final int AODV_HEADER_SIZE = 18;
    private static final int MAX_PAYLOAD_BYTES = 2048;
    private static final int MAX_NEIGHBORS = 12;
    private static final int MAX_HOPS = 16;

    private static final long HELLO_INTERVAL_MS = 2_000L;
    private static final long ROUTE_EXPIRY_INTERVAL_MS = 3_000L;
    private static final long ROUTE_TIMEOUT_MS = 15_000L;
    private static final long QUEUE_TIMEOUT_MS = 7_000L;
    private static final long QUEUE_INTERVAL_MS = 500L;
    private static final long QUEUE_POLL_MS = 500L;
    private static final long SEEN_ENTRY_TIMEOUT_MS = 60_000L;

    private final AODVRoute self;
    private final Map<Short, AODVRoute> routeTable =
            Collections.synchronizedMap(new HashMap<>());
    private final Map<String, AODVRoute> neighbors =
            Collections.synchronizedMap(new HashMap<>());
    private final Map<Short, String> neighborAddressToEndpoint =
            Collections.synchronizedMap(new HashMap<>());
    private final Map<String, String> endpointNicknames =
            Collections.synchronizedMap(new HashMap<>());
    private final Map<String, SeenEntry> seenRreq =
            Collections.synchronizedMap(new HashMap<>());
    private final Map<String, Long> seenData =
            Collections.synchronizedMap(new HashMap<>());
    private final BlockingQueue<AODVTxData> dataTxQueue = new LinkedBlockingQueue<>();
    private final BlockingQueue<AODVMessage> handleQueue = new LinkedBlockingQueue<>();
    private final Object routeLock = new Object();

    private final ConnectionsClient connectionsClient;
    private final NetworkListener listener;
    private String nickname = "User";
    private volatile boolean searching;
    private volatile boolean running;
    private volatile boolean advertisingStarted;
    private final Handler networkHandler = new Handler(Looper.getMainLooper());
    private final Runnable reconnectRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            if (!searching) {
                startDiscovery();
            }
            if (!advertisingStarted) {
                startAdvertising();
            }
            networkHandler.postDelayed(this, 5_000L);
        }
    };

    private final Thread helloThread;
    private final Thread dataThread;
    private final Thread expiryThread;
    private final Thread handlerThread;

    AODVNetwork(ConnectionsClient connectionsClient, NetworkListener listener) {
        this.connectionsClient = connectionsClient;
        this.listener = listener;
        this.self = new AODVRoute();
        this.self.address = DEFAULT_NAME;

        helloThread = new Thread(() -> {
            try {
                while (running && !Thread.interrupted()) {
                    broadcastMessage(newMessage(AODVMessageType.HELO, self.address, null));
                    Thread.sleep(HELLO_INTERVAL_MS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "FreeDomNet-HELLO");

        dataThread = new Thread(() -> {
            while (running && !Thread.interrupted()) {
                try {
                    AODVTxData queued = dataTxQueue.poll(QUEUE_POLL_MS, TimeUnit.MILLISECONDS);
                    if (queued == null) {
                        continue;
                    }
                    synchronized (routeLock) {
                        AODVRoute route = getRoute(queued.message.header.destAddr);
                        if (route != null) {
                            sendRoutedMessage(queued.message, route);
                        } else if (queued.lifetime >= System.currentTimeMillis()) {
                            dataTxQueue.add(queued);
                            Thread.sleep(QUEUE_INTERVAL_MS);
                        } else {
                            Log.d(TAG, "Dropped expired queued payload for "
                                    + queued.message.header.destAddr);
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "FreeDomNet-DATA");

        expiryThread = new Thread(() -> {
            while (running && !Thread.interrupted()) {
                try {
                    synchronized (routeLock) {
                        long now = System.currentTimeMillis();
                        pruneExpiredRoutes(now);
                        pruneSeenEntries(now);
                    }
                    Thread.sleep(ROUTE_EXPIRY_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "FreeDomNet-EXPIRY");

        handlerThread = new Thread(() -> {
            while (running && !Thread.interrupted()) {
                try {
                    AODVMessage message = handleQueue.poll(QUEUE_POLL_MS, TimeUnit.MILLISECONDS);
                    if (message != null) {
                        synchronized (routeLock) {
                            handleMessage(message);
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "FreeDomNet-Routing");
    }

    void start() {
        if (running) {
            return;
        }
        running = true;
        startAdvertising();
        startDiscovery();
        helloThread.start();
        dataThread.start();
        expiryThread.start();
        handlerThread.start();
        networkHandler.removeCallbacks(reconnectRunnable);
        networkHandler.postDelayed(reconnectRunnable, 5_000L);
        listener.onPeersChanged();
    }

    void stop() {
        if (!running) {
            return;
        }
        running = false;
        networkHandler.removeCallbacks(reconnectRunnable);
        helloThread.interrupt();
        dataThread.interrupt();
        expiryThread.interrupt();
        handlerThread.interrupt();
        stopDiscovery();
        stopAdvertising();
        connectionsClient.stopAllEndpoints();
    }

    void setAddress(short address) {
        if (address <= 0 || address > Short.MAX_VALUE) {
            throw new IllegalArgumentException("Invalid MANET address");
        }
        if (address == self.address) {
            return;
        }
        synchronized (routeLock) {
            routeTable.entrySet().removeIf(entry ->
                    entry.getKey() == self.address
                            || entry.getValue().nextHopAddr == self.address);
            neighborAddressToEndpoint.entrySet().removeIf(entry ->
                    entry.getKey() == self.address);
            self.seqNum++;
        }
        self.address = address;
        broadcastMessage(newMessage(AODVMessageType.HELO, self.address, null));
        listener.onPeersChanged();
    }

    void setNickname(String nick) {
        nickname = nick == null || nick.trim().isEmpty()
                ? "User_" + self.address : nick.trim();
        self.nickname = nickname;
    }

    String getNickname() {
        return nickname;
    }

    short getAddress() {
        return self.address;
    }

    void refreshAdvertising() {
        stopAdvertising();
        startAdvertising();
    }

    void startDiscovery() {
        if (!running || searching) {
            return;
        }
        searching = true;
        connectionsClient.startDiscovery(TAG, endpointDiscoveryCallback,
                new DiscoveryOptions.Builder().setStrategy(STRATEGY).build())
                .addOnSuccessListener(result -> {
                    listener.onNetworkError("Discovery active");
                })
                .addOnFailureListener(error -> {
                    searching = false;
                    listener.onNetworkError("Discovery: " + error.getMessage());
                });
    }

    void stopDiscovery() {
        if (searching) {
            connectionsClient.stopDiscovery();
            searching = false;
        }
    }

    void startAdvertising() {
        if (!running) {
            return;
        }
        connectionsClient.startAdvertising(nickname, TAG, connectionLifecycleCallback,
                new AdvertisingOptions.Builder().setStrategy(STRATEGY).build())
                .addOnSuccessListener(result ->
                        advertisingStarted = true)
                .addOnFailureListener(error ->
                        {
                            advertisingStarted = false;
                            listener.onNetworkError(
                                    "Advertising: " + error.getMessage());
                        });
    }

    void stopAdvertising() {
        advertisingStarted = false;
        connectionsClient.stopAdvertising();
    }

    int getLocalSize() {
        synchronized (routeLock) {
            return 1 + routeTable.size();
        }
    }

    ArrayList<String> getDiscoveredUsers() {
        ArrayList<String> result = new ArrayList<>();
        synchronized (routeLock) {
            for (AODVRoute route : neighbors.values()) {
                if (route.address > 0) {
                    String name = route.nickname == null || route.nickname.isEmpty()
                            ? "Device " + route.address : route.nickname;
                    if (!result.contains(name)) {
                        result.add(name);
                    }
                }
            }
        }
        return result;
    }

    ArrayList<Peer> getDiscoveredPeers() {
        Map<Short, Peer> peers = new HashMap<>();
        synchronized (routeLock) {
            for (AODVRoute route : routeTable.values()) {
                if (route.address > 0 && route.address != self.address) {
                    peers.put(route.address, new Peer(route.address,
                            route.nickname == null || route.nickname.isEmpty()
                                    ? "Device " + route.address : route.nickname));
                }
            }
            for (AODVRoute route : neighbors.values()) {
                if (route.address > 0 && route.address != self.address) {
                    peers.put(route.address, new Peer(route.address,
                            route.nickname == null || route.nickname.isEmpty()
                                    ? "Device " + route.address : route.nickname));
                }
            }
        }
        return new ArrayList<>(peers.values());
    }

    short findAddressByNickname(String nickname) {
        if (nickname == null) {
            return 0;
        }
        synchronized (routeLock) {
            for (AODVRoute route : routeTable.values()) {
                if (nickname.equals(route.nickname)) {
                    return route.address;
                }
            }
        }
        return 0;
    }

    void sendMessage(short address, String data) {
        if (address <= 0 || address == self.address || data == null) {
            return;
        }
        synchronized (routeLock) {
            AODVRoute route = getRoute(address);
            AODVMessage message = newMessage(AODVMessageType.DATA, address, data);
            message.header.srcAddr = self.address;
            if (route != null) {
                sendRoutedMessage(message, route);
            } else {
                dataTxQueue.add(new AODVTxData(message));
                broadcastMessage(newRreq(address));
            }
        }
    }

    void broadcastApplicationPayload(String data) {
        if (data == null) {
            return;
        }
        synchronized (routeLock) {
            AODVMessage message = newMessage(
                    AODVMessageType.DATA, (short) 0xFFFF, data);
            broadcastMessage(message);
        }
    }

    private void sendRoutedMessage(AODVMessage message, AODVRoute route) {
        if (route.nextHopId == null) {
            return;
        }
        message.header.destSeqNum = route.seqNum;
        message.header.nextAddr = route.nextHopAddr;
        message.header.nextId = route.nextHopId;
        message.header.hopCnt = route.hopCnt;
        message.header.sendAddr = self.address;
        sendToEndpoint(route.nextHopId, message);
    }

    private void broadcastMessage(AODVMessage message) {
        synchronized (routeLock) {
            for (AODVRoute neighbor : new ArrayList<>(neighbors.values())) {
                if (neighbor.nextHopId != null) {
                    AODVMessage copy = copyMessage(message);
                    copy.header.nextId = neighbor.nextHopId;
                    copy.header.nextAddr = neighbor.address;
                    copy.header.sendAddr = self.address;
                    sendToEndpoint(neighbor.nextHopId, copy);
                }
            }
        }
    }

    private void sendToEndpoint(String endpointId, AODVMessage message) {
        if (endpointId == null || !neighbors.containsKey(endpointId)) {
            return;
        }
        byte[] bytes = serializeMessage(message);
        if (bytes == null) {
            return;
        }
        connectionsClient.sendPayload(endpointId, Payload.fromBytes(bytes))
                .addOnFailureListener(error -> {
                    listener.onNetworkError("Payload transfer: " + error.getMessage());
                    handleLinkFailure(endpointId);
                });
    }

    private void handleLinkFailure(String endpointId) {
        synchronized (routeLock) {
            Set<Short> affected = getRoutesThroughEndpoint(endpointId);
            removeNeighbor(endpointId);
            for (short unreachable : affected) {
                AODVRoute route = getReverseRoute();
                if (route != null) {
                    AODVMessage rerr = newRerr(unreachable, route.address);
                    sendRoutedMessage(rerr, route);
                }
            }
            requeueAffectedPayloads(affected);
        }
        listener.onPeersChanged();
    }

    private AODVRoute getReverseRoute() {
        for (AODVRoute route : routeTable.values()) {
            if (route.nextHopId != null) {
                return route;
            }
        }
        return null;
    }

    private Set<Short> getRoutesThroughEndpoint(String endpointId) {
        Set<Short> affected = new HashSet<>();
        for (AODVRoute route : routeTable.values()) {
            if (endpointId.equals(route.nextHopId)) {
                affected.add(route.address);
            }
        }
        return affected;
    }

    private void requeueAffectedPayloads(Set<Short> affected) {
        for (AODVTxData queued : new ArrayList<>(dataTxQueue)) {
            if (affected.contains(queued.message.header.destAddr)
                    && queued.lifetime >= System.currentTimeMillis()) {
                broadcastMessage(newRreq(queued.message.header.destAddr));
            }
        }
    }

    private AODVRoute getRoute(short address) {
        AODVRoute route = routeTable.get(address);
        if (route == null) {
            String endpointId = neighborAddressToEndpoint.get(address);
            route = endpointId == null ? null : neighbors.get(endpointId);
        }
        return route != null && route.timeout >= System.currentTimeMillis()
                ? route : null;
    }

    private void removeRoute(short address) {
        AODVRoute route = routeTable.remove(address);
        if (route != null) {
            return;
        }
        String endpointId = neighborAddressToEndpoint.remove(address);
        if (endpointId != null) {
            neighbors.remove(endpointId);
        }
    }

    private void removeRoutesUsingEndpoint(String endpointId) {
        Iterator<Map.Entry<Short, AODVRoute>> iterator =
                routeTable.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Short, AODVRoute> entry = iterator.next();
            if (endpointId.equals(entry.getValue().nextHopId)) {
                iterator.remove();
            }
        }
        neighborAddressToEndpoint.entrySet().removeIf(
                entry -> endpointId.equals(entry.getValue()));
    }

    private void removeNeighbor(String endpointId) {
        AODVRoute neighbor = neighbors.remove(endpointId);
        endpointNicknames.remove(endpointId);
        if (neighbor != null) {
            neighborAddressToEndpoint.entrySet().removeIf(
                    entry -> endpointId.equals(entry.getValue()));
        }
        removeRoutesUsingEndpoint(endpointId);
    }

    private void pruneExpiredRoutes(long now) {
        routeTable.entrySet().removeIf(entry ->
                entry.getValue().timeout < now);
        neighbors.entrySet().removeIf(entry ->
                entry.getValue().timeout < now);
        neighborAddressToEndpoint.entrySet().removeIf(entry ->
                neighbors.get(entry.getValue()) == null);
    }

    private void pruneSeenEntries(long now) {
        seenRreq.entrySet().removeIf(entry ->
                entry.getValue().expiresAt < now);
        seenData.entrySet().removeIf(entry -> entry.getValue() < now);
    }

    private void handleMessage(AODVMessage message) {
        switch (message.header.type) {
            case HELO:
                handleHello(message);
                break;
            case RREQ:
                handleRreq(message);
                break;
            case RREP:
                handleRrep(message);
                break;
            case RERR:
                handleRerr(message);
                break;
            case DATA:
                handleData(message);
                break;
        }
    }

    private void handleHello(AODVMessage message) {
        String endpointId = message.header.sendId;
        if (endpointId == null || !neighbors.containsKey(endpointId)) {
            return;
        }
        if (message.header.srcAddr == self.address) {
            listener.onAddressConflict(message.header.srcAddr);
            return;
        }
        AODVRoute neighbor = neighbors.get(endpointId);
        neighbor.address = message.header.srcAddr;
        neighbor.nextHopAddr = message.header.srcAddr;
        neighbor.nextHopId = endpointId;
        neighbor.seqNum = message.header.srcSeqNum;
        neighbor.hopCnt = 1;
        neighbor.timeout = System.currentTimeMillis() + ROUTE_TIMEOUT_MS;
        neighbor.nickname = endpointNicknames.get(endpointId);
        neighborAddressToEndpoint.put(message.header.srcAddr, endpointId);
        routeTable.put(message.header.srcAddr, neighbor);
        listener.onPeersChanged();
    }

    private void handleRreq(AODVMessage message) {
        if (message.header.srcAddr == self.address
                || message.header.hopCnt > MAX_HOPS) {
            return;
        }

        String seenKey = message.header.srcAddr + ":"
                + message.header.bcastSeqNum;
        SeenEntry seen = seenRreq.get(seenKey);
        if (seen != null && seen.bcastSeqNum >= message.header.bcastSeqNum) {
            return;
        }
        seenRreq.put(seenKey, new SeenEntry(
                message.header.bcastSeqNum,
                System.currentTimeMillis() + SEEN_ENTRY_TIMEOUT_MS));

        AODVRoute reverse = routeTable.get(message.header.srcAddr);
        if (reverse == null
                || message.header.srcSeqNum > reverse.seqNum
                || (message.header.srcSeqNum == reverse.seqNum
                && message.header.hopCnt < reverse.hopCnt)) {
            reverse = new AODVRoute();
            reverse.address = message.header.srcAddr;
            reverse.nextHopAddr = message.header.sendAddr;
            reverse.nextHopId = message.header.sendId;
            reverse.seqNum = message.header.srcSeqNum;
            reverse.hopCnt = (byte) (message.header.hopCnt + 1);
            reverse.timeout = System.currentTimeMillis() + ROUTE_TIMEOUT_MS;
            routeTable.put(message.header.srcAddr, reverse);
        }

        AODVRoute destinationRoute = getRoute(message.header.destAddr);
        if (message.header.destAddr == self.address) {
            if (self.seqNum <= message.header.destSeqNum) {
                self.seqNum++;
            }
            sendRoutedMessage(newRrep(message.header.destAddr,
                            message.header.srcAddr, self.seqNum),
                    reverse);
        } else if (destinationRoute != null
                && destinationRoute.seqNum >= message.header.destSeqNum) {
            AODVMessage rrep = newRrep(message.header.destAddr,
                    message.header.srcAddr, destinationRoute.seqNum);
            rrep.header.hopCnt = destinationRoute.hopCnt;
            sendRoutedMessage(rrep, reverse);
        } else {
            message.header.hopCnt++;
            broadcastMessage(message);
        }
    }

    private void handleRrep(AODVMessage message) {
        if (message.header.srcAddr == self.address
                || message.header.hopCnt > MAX_HOPS) {
            return;
        }
        AODVRoute targetRoute = routeTable.get(message.header.srcAddr);
        if (targetRoute == null
                || message.header.srcSeqNum > targetRoute.seqNum
                || (message.header.srcSeqNum == targetRoute.seqNum
                && message.header.hopCnt < targetRoute.hopCnt)) {
            targetRoute = new AODVRoute();
            targetRoute.address = message.header.srcAddr;
            targetRoute.nextHopAddr = message.header.sendAddr;
            targetRoute.nextHopId = message.header.sendId;
            targetRoute.seqNum = message.header.srcSeqNum;
            targetRoute.hopCnt = (byte) (message.header.hopCnt + 1);
            targetRoute.timeout = System.currentTimeMillis() + ROUTE_TIMEOUT_MS;
            routeTable.put(message.header.srcAddr, targetRoute);
        }

        if (message.header.destAddr == self.address) {
            listener.onPeersChanged();
            return;
        }
        AODVRoute originRoute = getRoute(message.header.destAddr);
        if (originRoute != null) {
            message.header.hopCnt++;
            sendRoutedMessage(message, originRoute);
        }
    }

    private void handleRerr(AODVMessage message) {
        short unreachable = parseUnreachableAddress(message.payload);
        if (unreachable > 0) {
            removeRoute(unreachable);
            routeTable.entrySet().removeIf(entry ->
                    unreachable == entry.getValue().address
                            || unreachable == entry.getValue().nextHopAddr);
        }
        if (message.header.destAddr != self.address) {
            AODVRoute route = getRoute(message.header.destAddr);
            if (route != null) {
                sendRoutedMessage(message, route);
            }
        }
        listener.onPeersChanged();
    }

    private void handleData(AODVMessage message) {
        String dataKey = message.header.srcAddr + ":"
                + message.header.destAddr + ":"
                + (message.payload == null ? 0 : message.payload.hashCode());
        Long seenUntil = seenData.get(dataKey);
        long now = System.currentTimeMillis();
        if (seenUntil != null && seenUntil > now) {
            return;
        }
        seenData.put(dataKey, now + SEEN_ENTRY_TIMEOUT_MS);

        if (message.header.destAddr == (short) 0xFFFF) {
            listener.onDataReceived(message.header.srcAddr, message.payload);
            message.header.hopCnt++;
            if (message.header.hopCnt <= MAX_HOPS) {
                broadcastMessage(message);
            }
            return;
        }
        if (message.header.destAddr == self.address) {
            listener.onDataReceived(message.header.srcAddr, message.payload);
            return;
        }
        if (message.header.hopCnt > MAX_HOPS) {
            return;
        }
        AODVRoute route = getRoute(message.header.destAddr);
        if (route != null) {
            message.header.hopCnt++;
            sendRoutedMessage(message, route);
        } else {
            AODVRoute reverse = getRoute(message.header.srcAddr);
            if (reverse != null) {
                AODVMessage rerr = newRerr(message.header.destAddr,
                        message.header.srcAddr);
                sendRoutedMessage(rerr, reverse);
            }
            broadcastMessage(newRreq(message.header.destAddr));
        }
    }

    private short parseUnreachableAddress(String payload) {
        if (payload == null) {
            return 0;
        }
        try {
            int value = Integer.parseInt(payload.trim());
            return value > 0 && value <= Short.MAX_VALUE ? (short) value : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private AODVMessage newRreq(short destination) {
        AODVMessage message = newMessage(AODVMessageType.RREQ, destination, null);
        message.header.srcAddr = self.address;
        message.header.srcSeqNum = self.seqNum;
        message.header.destAddr = destination;
        message.header.destSeqNum = 0;
        message.header.bcastSeqNum = ++self.bcastSeqNum;
        AODVRoute route = getRoute(destination);
        if (route != null) {
            message.header.destSeqNum = route.seqNum;
        }
        return message;
    }

    private AODVMessage newRrep(short target, short origin, short targetSequence) {
        AODVMessage message = newMessage(AODVMessageType.RREP, origin, null);
        message.header.srcAddr = target;
        message.header.srcSeqNum = targetSequence;
        message.header.destAddr = origin;
        message.header.destSeqNum = self.seqNum;
        message.header.hopCnt = 0;
        return message;
    }

    private AODVMessage newRerr(short unreachable, short destination) {
        AODVMessage message = newMessage(
                AODVMessageType.RERR, destination, String.valueOf(unreachable));
        message.header.srcAddr = self.address;
        message.header.destAddr = destination;
        message.header.hopCnt = Byte.MAX_VALUE;
        return message;
    }

    private AODVMessage newMessage(AODVMessageType type, short destination,
                                   String payload) {
        AODVMessage message = new AODVMessage();
        message.header.type = type;
        message.header.srcAddr = self.address;
        message.header.destAddr = destination;
        message.header.sendAddr = self.address;
        message.header.sendDevType = AODVDeviceType.AND;
        message.payload = payload;
        return message;
    }

    private AODVMessage copyMessage(AODVMessage source) {
        AODVMessage copy = new AODVMessage();
        copy.header.type = source.header.type;
        copy.header.srcAddr = source.header.srcAddr;
        copy.header.destAddr = source.header.destAddr;
        copy.header.nextAddr = source.header.nextAddr;
        copy.header.nextId = source.header.nextId;
        copy.header.sendAddr = source.header.sendAddr;
        copy.header.sendId = source.header.sendId;
        copy.header.sendDevType = source.header.sendDevType;
        copy.header.srcSeqNum = source.header.srcSeqNum;
        copy.header.bcastSeqNum = source.header.bcastSeqNum;
        copy.header.destSeqNum = source.header.destSeqNum;
        copy.header.hopCnt = source.header.hopCnt;
        copy.header.length = source.header.length;
        copy.payload = source.payload;
        return copy;
    }

    private AODVHeader copyHeader(AODVHeader source) {
        AODVHeader copy = new AODVHeader();
        copy.type = source.type;
        copy.srcAddr = source.srcAddr;
        copy.destAddr = source.destAddr;
        copy.nextAddr = source.nextAddr;
        copy.nextId = source.nextId;
        copy.sendAddr = source.sendAddr;
        copy.sendId = source.sendId;
        copy.sendDevType = source.sendDevType;
        copy.srcSeqNum = source.srcSeqNum;
        copy.bcastSeqNum = source.bcastSeqNum;
        copy.destSeqNum = source.destSeqNum;
        copy.hopCnt = source.hopCnt;
        copy.length = source.length;
        return copy;
    }

    private byte[] serializeMessage(AODVMessage message) {
        try {
            byte[] payload = message.payload == null
                    ? new byte[0]
                    : message.payload.getBytes(StandardCharsets.UTF_8);
            if (payload.length > MAX_PAYLOAD_BYTES - AODV_HEADER_SIZE) {
                return null;
            }
            message.header.length = (short) payload.length;
            ByteBuffer packet = ByteBuffer.allocate(AODV_HEADER_SIZE + payload.length)
                    .put(message.header.type.id)
                    .put((byte) 0)
                    .putShort(message.header.srcAddr)
                    .putShort(message.header.srcSeqNum)
                    .putShort(message.header.destAddr)
                    .putShort(message.header.destSeqNum)
                    .putShort(message.header.nextAddr)
                    .putShort(message.header.sendAddr)
                    .put(message.header.sendDevType.id)
                    .putShort(message.header.bcastSeqNum)
                    .put(message.header.hopCnt)
                    .putShort(message.header.length);
            packet.put(payload);
            return packet.array();
        } catch (BufferOverflowException | IllegalArgumentException e) {
            Log.e(TAG, "Could not serialize AODV packet", e);
            return null;
        }
    }

    private AODVMessage deserializeMessage(byte[] bytes) {
        if (bytes == null || bytes.length < AODV_HEADER_SIZE
                || bytes.length > MAX_PAYLOAD_BYTES) {
            return null;
        }
        ByteBuffer packet = ByteBuffer.wrap(bytes);
        try {
            AODVMessage message = new AODVMessage();
            message.header.type = AODVMessageType.fromId(packet.get());
            packet.get();
            message.header.srcAddr = packet.getShort();
            message.header.srcSeqNum = packet.getShort();
            message.header.destAddr = packet.getShort();
            message.header.destSeqNum = packet.getShort();
            message.header.nextAddr = packet.getShort();
            message.header.sendAddr = packet.getShort();
            message.header.sendDevType =
                    AODVDeviceType.fromId(packet.get());
            message.header.bcastSeqNum = packet.getShort();
            message.header.hopCnt = packet.get();
            message.header.length = packet.getShort();
            if (message.header.length < 0
                    || message.header.length != packet.remaining()) {
                return null;
            }
            byte[] payload = new byte[message.header.length];
            packet.get(payload);
            message.payload = new String(payload, StandardCharsets.UTF_8);
            return message;
        } catch (BufferUnderflowException e) {
            return null;
        }
    }

    interface NetworkListener {
        void onDataReceived(short fromAddress, String payload);
        void onPeersChanged();
        void onNetworkError(String message);
        void onAddressConflict(short address);
    }

    static final class Peer {
        final short address;
        final String nickname;

        Peer(short address, String nickname) {
            this.address = address;
            this.nickname = nickname;
        }
    }

    private final EndpointDiscoveryCallback endpointDiscoveryCallback =
            new EndpointDiscoveryCallback() {
                @Override
                public void onEndpointFound(@NonNull String endpointId,
                                            @NonNull DiscoveredEndpointInfo info) {
                    endpointNicknames.put(endpointId, info.getEndpointName());
                    synchronized (routeLock) {
                        if (!neighbors.containsKey(endpointId)
                                && neighbors.size() < MAX_NEIGHBORS) {
                            connectionsClient.requestConnection(nickname, endpointId,
                                    connectionLifecycleCallback)
                                    .addOnFailureListener(error -> {
                                        listener.onNetworkError(
                                                "Connection request: " + error.getMessage());
                                        networkHandler.postDelayed(() -> {
                                            if (running
                                                    && !neighbors.containsKey(endpointId)
                                                    && neighbors.size() < MAX_NEIGHBORS) {
                                                connectionsClient.requestConnection(
                                                        nickname, endpointId,
                                                        connectionLifecycleCallback);
                                            }
                                        }, 1_500L);
                                    });
                        }
                    }
                }

                @Override
                public void onEndpointLost(@NonNull String endpointId) {
                    handleLinkFailure(endpointId);
                }
            };

    private final ConnectionLifecycleCallback connectionLifecycleCallback =
            new ConnectionLifecycleCallback() {
                @Override
                public void onConnectionInitiated(@NonNull String endpointId,
                                                  @NonNull ConnectionInfo info) {
                    endpointNicknames.put(endpointId, info.getEndpointName());
                    connectionsClient.acceptConnection(endpointId, payloadCallback);
                }

                @Override
                public void onConnectionResult(@NonNull String endpointId,
                                               ConnectionResolution result) {
                    if (!result.getStatus().isSuccess()) {
                        listener.onNetworkError("Nearby connection failed");
                        networkHandler.postDelayed(() -> {
                            if (running
                                    && !neighbors.containsKey(endpointId)
                                    && neighbors.size() < MAX_NEIGHBORS) {
                                connectionsClient.requestConnection(
                                        nickname, endpointId,
                                        connectionLifecycleCallback);
                            }
                        }, 1_500L);
                        return;
                    }
                    synchronized (routeLock) {
                        if (neighbors.size() >= MAX_NEIGHBORS
                                || neighbors.containsKey(endpointId)) {
                            if (!neighbors.containsKey(endpointId)) {
                                connectionsClient.disconnectFromEndpoint(endpointId);
                            }
                            return;
                        }
                        AODVRoute neighbor = new AODVRoute();
                        neighbor.id = endpointId;
                        neighbor.nextHopId = endpointId;
                        neighbor.nickname = endpointNicknames.get(endpointId);
                        neighbor.timeout = System.currentTimeMillis()
                                + ROUTE_TIMEOUT_MS;
                        neighbors.put(endpointId, neighbor);
                        broadcastMessage(newMessage(
                                AODVMessageType.HELO, self.address, null));
                    }
                    listener.onPeersChanged();
                }

                @Override
                public void onDisconnected(@NonNull String endpointId) {
                    handleLinkFailure(endpointId);
                }
            };

    private final PayloadCallback payloadCallback = new PayloadCallback() {
        @Override
        public void onPayloadReceived(@NonNull String endpointId, Payload payload) {
            byte[] bytes = payload.asBytes();
            if (bytes == null) {
                return;
            }
            AODVMessage message = deserializeMessage(bytes);
            if (message == null) {
                return;
            }
            if (!neighbors.containsKey(endpointId)) {
                return;
            }
            message.header.sendId = endpointId;
            handleQueue.add(message);
        }

        @Override
        public void onPayloadTransferUpdate(@NonNull String endpointId,
                                            PayloadTransferUpdate update) {
            if (update.getStatus() == PayloadTransferUpdate.Status.FAILURE) {
                handleLinkFailure(endpointId);
            }
        }
    };

    private enum AODVMessageType {
        NONE((byte) 0),
        RREQ((byte) 120),
        RREP((byte) 121),
        RERR((byte) 122),
        HELO((byte) 123),
        DATA((byte) 124);

        final byte id;

        AODVMessageType(byte id) {
            this.id = id;
        }

        static AODVMessageType fromId(byte id) {
            for (AODVMessageType type : values()) {
                if (type.id == id) {
                    return type;
                }
            }
            return NONE;
        }
    }

    private enum AODVDeviceType {
        NONE((byte) 0),
        AND((byte) 1);

        final byte id;

        AODVDeviceType(byte id) {
            this.id = id;
        }

        static AODVDeviceType fromId(byte id) {
            for (AODVDeviceType type : values()) {
                if (type.id == id) {
                    return type;
                }
            }
            return AND;
        }
    }

    private static class AODVHeader {
        AODVMessageType type = AODVMessageType.NONE;
        short srcAddr;
        short destAddr;
        short nextAddr;
        String nextId;
        short sendAddr;
        String sendId;
        AODVDeviceType sendDevType = AODVDeviceType.AND;
        short srcSeqNum;
        short bcastSeqNum;
        short destSeqNum;
        byte hopCnt;
        short length;
    }

    private static class AODVMessage {
        final AODVHeader header = new AODVHeader();
        String payload;
    }

    private static class AODVTxData {
        final AODVMessage message;
        final long lifetime;

        AODVTxData(AODVMessage message) {
            this.message = message;
            lifetime = System.currentTimeMillis() + QUEUE_TIMEOUT_MS;
        }
    }

    private static class AODVRoute {
        short address;
        String id;
        short nextHopAddr;
        String nextHopId;
        String nickname;
        short seqNum;
        short bcastSeqNum;
        byte hopCnt;
        long timeout;
    }

    private static class SeenEntry {
        final short bcastSeqNum;
        final long expiresAt;

        SeenEntry(short bcastSeqNum, long expiresAt) {
            this.bcastSeqNum = bcastSeqNum;
            this.expiresAt = expiresAt;
        }
    }
}
