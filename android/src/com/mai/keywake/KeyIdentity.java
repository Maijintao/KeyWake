package com.mai.keywake;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONObject;

/**
 * KeyWake 身份钥匙管理：
 * 首次启动自动加载与 U 盘同源铸造的预绑定密钥 (assets/default_key.json)，
 * 用于对局域网 UDP 认主信标进行 HMAC-SHA256 验签与派生会话鉴权令牌。
 */
public final class KeyIdentity {

    private static final String PREF = "keywake_identity_prefs";
    public static final int DISCOVERY_PORT = 19730;
    public static final int DEFAULT_SERVICE_PORT = 19731;

    public final String keyId;
    public final String secret;
    public final int port;

    public KeyIdentity(String keyId, String secret, int port) {
        this.keyId = keyId;
        this.secret = secret;
        this.port = port > 0 ? port : DEFAULT_SERVICE_PORT;
    }

    public static KeyIdentity load(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        if (sp.getBoolean("unpaired", false)) {
            return new KeyIdentity("未绑定", "", DEFAULT_SERVICE_PORT);
        }
        String id = sp.getString("key_id", "");
        String sec = sp.getString("secret", "");
        int port = sp.getInt("port", DEFAULT_SERVICE_PORT);
        if (!id.isEmpty() && sec.length() >= 32) {
            return new KeyIdentity(id, sec, port);
        }
        // 从预绑定 assets/default_key.json 导入与 U 盘一致的身份钥匙
        try (InputStream is = ctx.getAssets().open("default_key.json");
             BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            JSONObject obj = new JSONObject(sb.toString());
            id = obj.optString("key_id", "");
            sec = obj.optString("secret", "");
            port = obj.optInt("port", DEFAULT_SERVICE_PORT);
            if (!id.isEmpty() && sec.length() >= 32) {
                save(ctx, id, sec, port);
                return new KeyIdentity(id, sec, port);
            }
        } catch (Exception ignored) {
        }
        return new KeyIdentity("未绑定", "", DEFAULT_SERVICE_PORT);
    }

    public static void save(Context ctx, String keyId, String secret, int port) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putBoolean("unpaired", false)
                .putString("key_id", keyId == null ? "" : keyId.trim())
                .putString("secret", secret == null ? "" : secret.trim())
                .putInt("port", port > 0 ? port : DEFAULT_SERVICE_PORT)
                .apply();
    }

    /** 解除当前 U 盘绑定，清空本地钥匙（用于换人/换 U 盘重新绑定） */
    public static void clear(Context ctx) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putBoolean("unpaired", true)
                .remove("key_id")
                .remove("secret")
                .apply();
    }

    /** 解析并导入 U 盘 bin/key.json 文件内容 */
    public static KeyIdentity importFromJson(Context ctx, String rawJson) {
        try {
            JSONObject obj = new JSONObject(rawJson);
            String id = obj.optString("key_id", "").trim();
            String sec = obj.optString("secret", "").trim();
            int port = obj.optInt("port", DEFAULT_SERVICE_PORT);
            if (!id.isEmpty() && sec.length() >= 32) {
                save(ctx, id, sec, port);
                return new KeyIdentity(id, sec, port);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static boolean isAutoWake(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean("auto_wake", true);
    }

    public static void setAutoWake(Context ctx, boolean enabled) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putBoolean("auto_wake", enabled)
                .apply();
    }

    public boolean isValid() {
        return !keyId.isEmpty() && secret.length() >= 32;
    }

    /** 派生与电脑端一致的会话鉴权令牌 */
    public String sessionToken() {
        return hmacSha256(secret, "session|" + keyId);
    }

    /** 校验电脑端 UDP 信标的 HMAC-SHA256 签名与时间窗口 */
    public boolean verifyBeacon(String recvKeyId, long ts, int beaconPort, String sig) {
        if (!isValid() || !keyId.equals(recvKeyId) || sig == null || sig.isEmpty()) return false;
        long nowSec = System.currentTimeMillis() / 1000L;
        if (Math.abs(nowSec - ts) > 300) return false;
        String expected = hmacSha256(secret, recvKeyId + "|" + ts + "|" + beaconPort);
        return constantTimeEquals(expected, sig);
    }

    /** 派生与 Go 端完全一致的隐形跨网信令频道名 */
    public String cloudTopic() {
        byte[] hash = sha256(("topic|" + keyId + "|" + secret).getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder("kw-");
        for (int i = 0; i < 14 && i < hash.length; i++) {
            sb.append(String.format("%02x", hash[i]));
        }
        return sb.toString();
    }

    /** 派生反向出站反连指令的防篡改 HMAC-SHA256 签名 */
    public String signReverseDial(String targetSession, int padPort, long ts) {
        String s = targetSession == null ? "" : targetSession;
        return hmacSha256(secret, "rev|" + keyId + "|" + s + "|" + padPort + "|" + ts);
    }

    /** 使用 AES-256-GCM 加密信令明文，输出与 Go 端字节级一致的 Base64 */
    public String encryptSignal(String plain) {
        try {
            byte[] keyBytes = sha256(("enc|" + secret).getBytes(StandardCharsets.UTF_8));
            byte[] nonce = new byte[12];
            new SecureRandom().nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            GCMParameterSpec spec = new GCMParameterSpec(128, nonce);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), spec);
            byte[] ct = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[nonce.length + ct.length];
            System.arraycopy(nonce, 0, out, 0, nonce.length);
            System.arraycopy(ct, 0, out, nonce.length, ct.length);
            return Base64.encodeToString(out, Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    /** 使用 AES-256-GCM 解密跨网段公共信令密文 */
    public String decryptSignal(String b64) {
        try {
            byte[] raw = Base64.decode(b64.trim(), Base64.DEFAULT);
            if (raw.length < 28) return null;
            byte[] keyBytes = sha256(("enc|" + secret).getBytes(StandardCharsets.UTF_8));
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            GCMParameterSpec spec = new GCMParameterSpec(128, raw, 0, 12);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), spec);
            byte[] plain = cipher.doFinal(raw, 12, raw.length - 12);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] sha256(byte[] in) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(in);
        } catch (Exception e) {
            return new byte[32];
        }
    }

    private static String hmacSha256(String secret, String msg) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] out = mac.doFinal(msg.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(out.length * 2);
            for (byte b : out) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }
}
