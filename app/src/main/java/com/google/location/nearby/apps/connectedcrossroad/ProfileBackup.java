package com.google.location.nearby.apps.connectedcrossroad;

import android.util.Base64;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.spec.KeySpec;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

final class ProfileBackup {

    private static final String PREFIX = "FDN-PROFILE-1";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int ITERATIONS = 100_000;
    private static final int SALT_BYTES = 16;
    private static final int NONCE_BYTES = 12;

    private ProfileBackup() {
    }

    static String exportProfile(String uid, String nickname, short manetAddress,
                                String publicKey, String privateKey, String history,
                                String password)
            throws Exception {
        JSONObject profile = new JSONObject();
        profile.put("uid", uid);
        profile.put("nickname", nickname);
        profile.put("manetAddress", (int) manetAddress);
        profile.put("publicKey", publicKey);
        profile.put("privateKey", privateKey);
        profile.put("history", history);
        return encrypt(profile.toString(), password);
    }

    static Profile importProfile(String backup, String password) throws Exception {
        JSONObject profile = new JSONObject(decrypt(backup, password));
        String uid = profile.getString("uid");
        String nickname = profile.getString("nickname");
        int manetAddress = profile.getInt("manetAddress");
        String publicKey = profile.getString("publicKey");
        String privateKey = profile.getString("privateKey");
        String history = profile.optString("history", "[]");
        if (!uid.matches("[0-9]{9}")
                || nickname.trim().isEmpty()
                || nickname.length() > 32
                || manetAddress <= 0
                || manetAddress > Short.MAX_VALUE) {
            throw new IllegalArgumentException("Invalid profile data");
        }
        E2eeCrypto.validatePublicKey(publicKey);
        return new Profile(uid, nickname, (short) manetAddress,
                publicKey, privateKey, history);
    }

    private static String encrypt(String plaintext, String password) throws Exception {
        byte[] salt = new byte[SALT_BYTES];
        byte[] nonce = new byte[NONCE_BYTES];
        SecureRandom random = new SecureRandom();
        random.nextBytes(salt);
        random.nextBytes(nonce);
        SecretKeySpec key = deriveKey(password, salt);
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
        byte[] ciphertext = cipher.doFinal(
                plaintext.getBytes(StandardCharsets.UTF_8));
        return PREFIX + "|"
                + Base64.encodeToString(salt, Base64.NO_WRAP) + "|"
                + Base64.encodeToString(nonce, Base64.NO_WRAP) + "|"
                + Base64.encodeToString(ciphertext, Base64.NO_WRAP);
    }

    private static String decrypt(String backup, String password) throws Exception {
        if (backup == null || !backup.startsWith(PREFIX + "|")) {
            throw new IllegalArgumentException("Invalid profile backup");
        }
        String[] parts = backup.split("\\|", -1);
        if (parts.length != 4) {
            throw new IllegalArgumentException("Invalid profile backup");
        }
        byte[] salt = Base64.decode(parts[1], Base64.DEFAULT);
        byte[] nonce = Base64.decode(parts[2], Base64.DEFAULT);
        byte[] ciphertext = Base64.decode(parts[3], Base64.DEFAULT);
        SecretKeySpec key = deriveKey(password, salt);
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce));
        return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
    }

    private static SecretKeySpec deriveKey(String password, byte[] salt)
            throws Exception {
        if (password == null || password.length() < 6) {
            throw new IllegalArgumentException("Password must contain at least 6 characters");
        }
        KeySpec spec = new PBEKeySpec(password.toCharArray(), salt,
                ITERATIONS, 256);
        byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).getEncoded();
        return new SecretKeySpec(key, "AES");
    }

    static final class Profile {
        final String uid;
        final String nickname;
        final short manetAddress;
        final String publicKey;
        final String privateKey;
        final String history;

        Profile(String uid, String nickname, short manetAddress,
                String publicKey, String privateKey, String history) {
            this.uid = uid;
            this.nickname = nickname;
            this.manetAddress = manetAddress;
            this.publicKey = publicKey;
            this.privateKey = privateKey;
            this.history = history;
        }
    }
}
