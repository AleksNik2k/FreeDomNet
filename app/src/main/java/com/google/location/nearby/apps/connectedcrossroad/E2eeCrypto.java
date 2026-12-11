package com.google.location.nearby.apps.connectedcrossroad;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class E2eeCrypto {

    private static final String PREFS = "manet_identity";
    private static final String WRAPPED_PRIVATE_KEY = "wrapped_private_key";
    private static final String KEYSTORE_ALIAS = "manet_identity_wrap_key";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_NONCE_BYTES = 12;

    private final SharedPreferences preferences;
    private final KeyPair identity;

    E2eeCrypto(Context context) throws Exception {
        preferences = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        identity = loadOrCreateIdentity();
    }

    String getPublicKey() {
        return Base64.encodeToString(identity.getPublic().getEncoded(), Base64.NO_WRAP);
    }

    String getPrivateKey() {
        return Base64.encodeToString(
                identity.getPrivate().getEncoded(), Base64.NO_WRAP);
    }

    static void importIdentity(Context context, String encodedPrivateKey,
                               String encodedPublicKey) throws Exception {
        byte[] privateBytes = Base64.decode(encodedPrivateKey, Base64.DEFAULT);
        byte[] publicBytes = Base64.decode(encodedPublicKey, Base64.DEFAULT);
        KeyFactory keyFactory = KeyFactory.getInstance("EC");
        java.security.PrivateKey privateKey = keyFactory.generatePrivate(
                new java.security.spec.PKCS8EncodedKeySpec(privateBytes));
        java.security.PublicKey publicKey = keyFactory.generatePublic(
                new X509EncodedKeySpec(publicBytes));
        KeyAgreement agreement = KeyAgreement.getInstance("ECDH");
        agreement.init(privateKey);
        agreement.doPhase(publicKey, true);
        agreement.generateSecret();

        SharedPreferences preferences = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        E2eeCrypto temporary = new E2eeCrypto(context);
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, temporary.getOrCreateWrappingKey());
        byte[] nonce = cipher.getIV();
        byte[] wrappedPrivate = cipher.doFinal(privateBytes);
        ByteBuffer stored = ByteBuffer.allocate(nonce.length + wrappedPrivate.length);
        stored.put(nonce).put(wrappedPrivate);
        preferences.edit()
                .putString(WRAPPED_PRIVATE_KEY,
                        Base64.encodeToString(stored.array(), Base64.NO_WRAP))
                .putString("public_key",
                        Base64.encodeToString(publicBytes, Base64.NO_WRAP))
                .apply();
        Arrays.fill(privateBytes, (byte) 0);
    }

    String encryptLocal(String plaintext) throws Exception {
        byte[] nonce = new byte[GCM_NONCE_BYTES];
        new SecureRandom().nextBytes(nonce);
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateWrappingKey(),
                new GCMParameterSpec(128, nonce));
        byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        ByteBuffer result = ByteBuffer.allocate(nonce.length + encrypted.length);
        result.put(nonce).put(encrypted);
        return Base64.encodeToString(result.array(), Base64.NO_WRAP);
    }

    String decryptLocal(String ciphertext) throws Exception {
        byte[] encrypted = Base64.decode(ciphertext, Base64.DEFAULT);
        if (encrypted.length <= GCM_NONCE_BYTES) {
            throw new IllegalArgumentException("Stored message is truncated");
        }
        ByteBuffer buffer = ByteBuffer.wrap(encrypted);
        byte[] nonce = new byte[GCM_NONCE_BYTES];
        buffer.get(nonce);
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateWrappingKey(),
                new GCMParameterSpec(128, nonce));
        return new String(cipher.doFinal(bytes), StandardCharsets.UTF_8);
    }

    static void validatePublicKey(String encodedPublicKey) throws Exception {
        byte[] encoded = Base64.decode(encodedPublicKey, Base64.DEFAULT);
        KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(encoded));
    }

    static String fingerprint(String encodedPublicKey) throws Exception {
        byte[] encoded = Base64.decode(encodedPublicKey, Base64.DEFAULT);
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(encoded);
        byte[] shortDigest = Arrays.copyOf(digest, 16);
        return Base64.encodeToString(shortDigest, Base64.NO_WRAP | Base64.NO_PADDING);
    }

    byte[] encrypt(short localAddress, short peerAddress, String peerPublicKey,
                   String messageId, byte[] plaintext) throws Exception {
        SecretKeySpec key = deriveKey(localAddress, peerAddress, peerPublicKey);
        byte[] nonce = new byte[GCM_NONCE_BYTES];
        new SecureRandom().nextBytes(nonce);
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(messageAad(localAddress, peerAddress, messageId));
        byte[] encrypted = cipher.doFinal(plaintext);
        ByteBuffer result = ByteBuffer.allocate(nonce.length + encrypted.length);
        result.put(nonce).put(encrypted);
        return result.array();
    }

    byte[] decrypt(short localAddress, short peerAddress, String peerPublicKey,
                   String messageId, byte[] ciphertext) throws Exception {
        if (ciphertext.length <= GCM_NONCE_BYTES) {
            throw new IllegalArgumentException("Encrypted message is truncated");
        }
        ByteBuffer buffer = ByteBuffer.wrap(ciphertext);
        byte[] nonce = new byte[GCM_NONCE_BYTES];
        buffer.get(nonce);
        byte[] encrypted = new byte[buffer.remaining()];
        buffer.get(encrypted);
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, deriveKey(localAddress, peerAddress, peerPublicKey),
                new GCMParameterSpec(128, nonce));
        cipher.updateAAD(messageAad(localAddress, peerAddress, messageId));
        return cipher.doFinal(encrypted);
    }

    String createAcknowledgement(short localAddress, short peerAddress,
                                 String peerPublicKey, String messageId) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(deriveKey(localAddress, peerAddress, peerPublicKey).getEncoded(),
                "HmacSHA256"));
        mac.update("FreeDomNet delivery ack v1".getBytes(StandardCharsets.UTF_8));
        mac.update(messageAad(localAddress, peerAddress, messageId));
        return Base64.encodeToString(mac.doFinal(), Base64.NO_WRAP);
    }

    boolean verifyAcknowledgement(short localAddress, short peerAddress,
                                  String peerPublicKey, String messageId, String acknowledgement)
            throws Exception {
        byte[] expected = Base64.decode(
                createAcknowledgement(localAddress, peerAddress, peerPublicKey, messageId),
                Base64.DEFAULT);
        byte[] actual = Base64.decode(acknowledgement, Base64.DEFAULT);
        return MessageDigest.isEqual(expected, actual);
    }

    private static byte[] messageAad(short localAddress, short peerAddress, String messageId) {
        byte[] id = messageId.getBytes(StandardCharsets.UTF_8);
        return id;
    }

    private SecretKeySpec deriveKey(short localAddress, short peerAddress, String encodedPublicKey)
            throws Exception {
        byte[] peerBytes = Base64.decode(encodedPublicKey, Base64.DEFAULT);
        java.security.PublicKey peerKey = KeyFactory.getInstance("EC")
                .generatePublic(new X509EncodedKeySpec(peerBytes));
        KeyAgreement agreement = KeyAgreement.getInstance("ECDH");
        agreement.init(identity.getPrivate());
        agreement.doPhase(peerKey, true);
        byte[] sharedSecret = agreement.generateSecret();

        byte[] salt = "FreeDomNet peer context".getBytes(StandardCharsets.UTF_8);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] pseudoRandomKey = mac.doFinal(sharedSecret);
        mac.init(new SecretKeySpec(pseudoRandomKey, "HmacSHA256"));
        mac.update("FreeDomNet E2EE v1".getBytes(StandardCharsets.UTF_8));
        mac.update((byte) 1);
        byte[] key = mac.doFinal();
        Arrays.fill(sharedSecret, (byte) 0);
        Arrays.fill(pseudoRandomKey, (byte) 0);
        return new SecretKeySpec(key, "AES");
    }

    private KeyPair loadOrCreateIdentity() throws Exception {
        byte[] wrapped = Base64.decode(
                preferences.getString(WRAPPED_PRIVATE_KEY, ""), Base64.DEFAULT);
        SecretKey wrappingKey = getOrCreateWrappingKey();
        if (wrapped.length > 0) {
            ByteBuffer buffer = ByteBuffer.wrap(wrapped);
            byte[] nonce = new byte[GCM_NONCE_BYTES];
            buffer.get(nonce);
            byte[] encryptedPrivateKey = new byte[buffer.remaining()];
            buffer.get(encryptedPrivateKey);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, wrappingKey, new GCMParameterSpec(128, nonce));
            byte[] privateKeyBytes = cipher.doFinal(encryptedPrivateKey);
            KeyFactory factory = KeyFactory.getInstance("EC");
            java.security.PrivateKey privateKey = factory.generatePrivate(
                    new java.security.spec.PKCS8EncodedKeySpec(privateKeyBytes));
            byte[] publicKeyBytes = Base64.decode(
                    preferences.getString("public_key", ""), Base64.DEFAULT);
            java.security.PublicKey publicKey = factory.generatePublic(
                    new X509EncodedKeySpec(publicKeyBytes));
            Arrays.fill(privateKeyBytes, (byte) 0);
            return new KeyPair(publicKey, privateKey);
        }

        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair keyPair = generator.generateKeyPair();
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey);
        byte[] encryptedPrivateKey = cipher.doFinal(keyPair.getPrivate().getEncoded());
        byte[] nonce = cipher.getIV();
        ByteBuffer stored = ByteBuffer.allocate(nonce.length + encryptedPrivateKey.length);
        stored.put(nonce).put(encryptedPrivateKey);
        preferences.edit()
                .putString(WRAPPED_PRIVATE_KEY, Base64.encodeToString(stored.array(), Base64.NO_WRAP))
                .putString("public_key", Base64.encodeToString(
                        keyPair.getPublic().getEncoded(), Base64.NO_WRAP))
                .apply();
        return keyPair;
    }

    private SecretKey getOrCreateWrappingKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        if (keyStore.containsAlias(KEYSTORE_ALIAS)) {
            return (SecretKey) keyStore.getKey(KEYSTORE_ALIAS, null);
        }
        KeyGenerator generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return generator.generateKey();
    }
}
