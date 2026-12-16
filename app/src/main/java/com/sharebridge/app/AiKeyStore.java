/*
 * ShareBridge - Android local-network file transfer
 * Copyright (C) 2026 liufan-eats-code
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package com.sharebridge.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * AI settings persistence. The API key is encrypted with an AndroidKeyStore
 * AES-GCM key on API 23+ and only the ciphertext lands in SharedPreferences.
 * API 21-22 has no symmetric KeyStore keys, so there the key is kept in the
 * app-private prefs as-is; the settings UI says so plainly (usesKeyStore()).
 */
public final class AiKeyStore {
    private AiKeyStore() {}

    private static final String PREF = "sharebridge";
    private static final String ALIAS = "sharebridge_ai_key";
    private static final String ENC_PREFIX = "enc1:";

    public static boolean usesKeyStore() {
        return Build.VERSION.SDK_INT >= 23;
    }

    public static AiClient.Config load(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        AiClient.Config cfg = new AiClient.Config();
        String base = p.getString("ai_base_url", "");
        if (base != null && !base.trim().isEmpty()) cfg.baseUrl = base.trim();
        String model = p.getString("ai_model", "");
        if (model != null && !model.trim().isEmpty()) cfg.model = model.trim();
        try {
            cfg.temperature = Double.parseDouble(p.getString("ai_temperature", "0.7"));
        } catch (Exception ignored) {
            cfg.temperature = AiClient.DEFAULT_TEMPERATURE;
        }
        cfg.apiKey = decrypt(p.getString("ai_api_key", ""));
        return cfg;
    }

    public static void save(Context ctx, AiClient.Config cfg) {
        SharedPreferences p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        p.edit()
                .putString("ai_base_url", cfg.baseUrl == null ? "" : cfg.baseUrl.trim())
                .putString("ai_model", cfg.model == null ? "" : cfg.model.trim())
                .putString("ai_temperature", String.valueOf(cfg.temperature))
                .putString("ai_api_key", encrypt(cfg.apiKey == null ? "" : cfg.apiKey.trim()))
                .apply();
    }

    static String encrypt(String plain) {
        if (plain == null || plain.isEmpty()) return "";
        if (!usesKeyStore()) return plain;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            byte[] iv = cipher.getIV();
            byte[] ct = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return ENC_PREFIX
                    + Base64.encodeToString(iv, Base64.NO_WRAP) + ":"
                    + Base64.encodeToString(ct, Base64.NO_WRAP);
        } catch (Exception e) {
            AppLog.w("ai", "API Key 加密失败，未保存 Key: " + e.getClass().getSimpleName());
            return "";
        }
    }

    static String decrypt(String stored) {
        if (stored == null || stored.isEmpty()) return "";
        if (!stored.startsWith(ENC_PREFIX)) return stored;
        if (!usesKeyStore()) return "";
        try {
            String[] parts = stored.substring(ENC_PREFIX.length()).split(":");
            if (parts.length != 2) return "";
            byte[] iv = Base64.decode(parts[0], Base64.NO_WRAP);
            byte[] ct = Base64.decode(parts[1], Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(ct), StandardCharsets.UTF_8);
        } catch (Exception e) {
            AppLog.w("ai", "API Key 解密失败，请重新填写: " + e.getClass().getSimpleName());
            return "";
        }
    }

    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) {
            return ((KeyStore.SecretKeyEntry) ks.getEntry(ALIAS, null)).getSecretKey();
        }
        KeyGenerator gen = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }
}
