package com.google.location.nearby.apps.connectedcrossroad;

import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

final class ChatProtocol {

    static final String PREFIX = "FDN1";
    static final int MAX_TEXT_BYTES = 900;

    private ChatProtocol() {
    }

    static String keyAnnouncement(String publicKey, String nickname, String uid) {
        String encodedNickname = Base64.encodeToString(
                nickname.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        return PREFIX + "|K|" + publicKey + "|" + encodedNickname + "|" + uid;
    }

    static String message(String messageId, byte[] ciphertext) {
        return PREFIX + "|M|" + messageId + "|"
                + Base64.encodeToString(ciphertext, Base64.NO_WRAP);
    }

    static String acknowledgement(String messageId, String proof) {
        return PREFIX + "|A|" + messageId + "|" + proof;
    }

    static String status(String statusId, String text, String uid) {
        return PREFIX + "|S|" + statusId + "|"
                + Base64.encodeToString(
                        text.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP)
                + "|" + uid;
    }

    static String reaction(String messageId, String emoji) {
        return PREFIX + "|R|" + messageId + "|"
                + Base64.encodeToString(
                        emoji.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    static String typing(String uid, boolean isTyping) {
        return PREFIX + "|T|" + uid + "|" + (isTyping ? "1" : "0");
    }

    static String edit(String messageId, byte[] encryptedBody) {
        return PREFIX + "|E|" + messageId + "|"
                + Base64.encodeToString(encryptedBody, Base64.NO_WRAP);
    }

    static String delete(String messageId) {
        return PREFIX + "|D|" + messageId;
    }

    static String group(String groupId, String groupName, String members,
                        String messageId, byte[] ciphertext) {
        return PREFIX + "|G|" + groupId + "|"
                + Base64.encodeToString(groupName.getBytes(StandardCharsets.UTF_8),
                        Base64.NO_WRAP) + "|"
                + Base64.encodeToString(members.getBytes(StandardCharsets.UTF_8),
                        Base64.NO_WRAP) + "|"
                + messageId + "|"
                + Base64.encodeToString(ciphertext, Base64.NO_WRAP);
    }

    static String media(String messageId, String mimeType,
                        byte[] encryptedData) {
        return PREFIX + "|I|" + messageId + "|"
                + Base64.encodeToString(mimeType.getBytes(StandardCharsets.UTF_8),
                        Base64.NO_WRAP) + "|"
                + Base64.encodeToString(encryptedData, Base64.NO_WRAP);
    }


    static String newMessageId() {
        return UUID.randomUUID().toString();
    }

    static byte[] encodeText(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    static String decodeText(byte[] text) {
        return new String(text, StandardCharsets.UTF_8);
    }

    static String decodeName(String encodedName) {
        return new String(Base64.decode(encodedName, Base64.DEFAULT), StandardCharsets.UTF_8);
    }

    static String[] parse(String payload) {
        if (payload == null || !payload.startsWith(PREFIX + "|")) {
            return null;
        }
        return payload.split("\\|", -1);
    }
}
