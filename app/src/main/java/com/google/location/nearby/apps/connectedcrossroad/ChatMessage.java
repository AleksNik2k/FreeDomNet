package com.google.location.nearby.apps.connectedcrossroad;

final class ChatMessage {

    final String id;
    final short peerAddress;
    final String body;
    final long timestamp;
    final boolean outgoing;
    final boolean delivered;
    String reaction;
    final boolean deleted;
    final boolean edited;
    final String replyToId;

    ChatMessage(String id, short peerAddress, String body, long timestamp,
                boolean outgoing, boolean delivered) {
        this(id, peerAddress, body, timestamp, outgoing, delivered, "", false, false, "");
    }

    ChatMessage(String id, short peerAddress, String body, long timestamp,
                boolean outgoing, boolean delivered, String reaction) {
        this(id, peerAddress, body, timestamp, outgoing, delivered, reaction, false, false, "");
    }

    ChatMessage(String id, short peerAddress, String body, long timestamp,
                boolean outgoing, boolean delivered, String reaction,
                boolean deleted, boolean edited, String replyToId) {
        this.id = id;
        this.peerAddress = peerAddress;
        this.body = body;
        this.timestamp = timestamp;
        this.outgoing = outgoing;
        this.delivered = delivered;
        this.reaction = reaction;
        this.deleted = deleted;
        this.edited = edited;
        this.replyToId = replyToId;
    }
}
