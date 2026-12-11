package com.google.location.nearby.apps.connectedcrossroad;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Base64;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

public final class ProfileBackupReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            SharedPreferences preferences = context
                    .getSharedPreferences("connected_crossroad_prefs",
                            Context.MODE_PRIVATE);
            String uid = preferences.getString("uid", "");
            String nickname = preferences.getString("nickname", "");
            int address = preferences.getInt("address", 0);
            if (uid.isEmpty() || nickname.isEmpty() || address <= 0) {
                return;
            }
            E2eeCrypto crypto = new E2eeCrypto(context);
            ChatStore store = new ChatStore(context, crypto);
            SharedPreferences backupPreferences =
                    context.getSharedPreferences("manet_backup",
                            Context.MODE_PRIVATE);
            String password = backupPreferences.getString("password", "");
            if (password.isEmpty()) {
                byte[] random = new byte[32];
                new SecureRandom().nextBytes(random);
                password = Base64.encodeToString(
                        random, Base64.NO_WRAP);
                backupPreferences.edit()
                        .putString("password", password).apply();
            }
            String backup = ProfileBackup.exportProfile(
                    uid, nickname, (short) address,
                    crypto.getPublicKey(), crypto.getPrivateKey(),
                    store.exportHistory(), password);
            File file = new File(context.getFilesDir(),
                    "freedomnet-account.backup");
            try (FileOutputStream output = new FileOutputStream(file)) {
                output.write(backup.getBytes(StandardCharsets.UTF_8));
            } finally {
                store.close();
            }
        } catch (Exception ignored) {
        }
    }
}
