package org.chatonline.client;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Stores one opt-in login per server. Only ciphertext is written to preferences. */
final class RememberedLogin {
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "chatonline.remembered_login.v1";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private final SharedPreferences preferences;

    static final class Entry {
        final String username;
        final String password;

        Entry(String username, String password) {
            this.username = username;
            this.password = password;
        }
    }

    RememberedLogin(Context context) {
        preferences = context.getSharedPreferences("remembered_login", Context.MODE_PRIVATE);
    }

    Entry read(String endpoint) throws IOException, GeneralSecurityException {
        String stored = preferences.getString(endpoint, null);
        if (stored == null) return null;
        byte[] packed;
        try {
            packed = Base64.decode(stored, Base64.NO_WRAP);
        } catch (IllegalArgumentException error) {
            throw new GeneralSecurityException("Invalid stored login", error);
        }
        SecretKey key = key(false);
        if (key == null || packed.length <= IV_BYTES + TAG_BITS / 8) {
            throw new GeneralSecurityException("Stored login is unavailable");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, packed, 0, IV_BYTES));
        cipher.updateAAD(endpoint.getBytes(StandardCharsets.UTF_8));
        String decoded = new String(cipher.doFinal(packed, IV_BYTES, packed.length - IV_BYTES), StandardCharsets.UTF_8);
        int separator = decoded.indexOf('\n');
        if (separator <= 0 || separator == decoded.length() - 1) throw new GeneralSecurityException("Invalid stored login");
        return new Entry(decoded.substring(0, separator), decoded.substring(separator + 1));
    }

    void save(String endpoint, String username, String password) throws IOException, GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key(true));
        cipher.updateAAD(endpoint.getBytes(StandardCharsets.UTF_8));
        byte[] iv = cipher.getIV();
        if (iv.length != IV_BYTES) throw new GeneralSecurityException("Unexpected AES-GCM IV length");
        byte[] data = cipher.doFinal((username + "\n" + password).getBytes(StandardCharsets.UTF_8));
        byte[] packed = ByteBuffer.allocate(iv.length + data.length).put(iv).put(data).array();
        if (!preferences.edit().putString(endpoint, Base64.encodeToString(packed, Base64.NO_WRAP)).commit()) {
            throw new IOException("Unable to save remembered login");
        }
    }

    boolean forget(String endpoint) { return preferences.edit().remove(endpoint).commit(); }

    private static SecretKey key(boolean create) throws IOException, GeneralSecurityException {
        KeyStore store = KeyStore.getInstance(KEYSTORE);
        store.load(null);
        SecretKey key = (SecretKey) store.getKey(KEY_ALIAS, null);
        if (key != null || !create) return key;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
        return generator.generateKey();
    }
}
