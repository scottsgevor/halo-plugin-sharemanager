package cn.foliagepeer.sharemanager.service;

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;
import run.halo.app.plugin.PluginsRootGetter;

/**
 * 提取码加密（AES-GCM，每次随机 IV）与分享访问令牌（HMAC-SHA256）。
 */
@Component
public class ShareTokenService {

    private static final Duration TOKEN_TTL = Duration.ofHours(2);

    private static final int IV_LENGTH = 12;

    private static final int GCM_TAG_BITS = 128;

    private static final int MASTER_KEY_BYTES = 32;

    private static final int KEY_READ_RETRY_INTERVAL_MS = 20;

    private static final int KEY_READ_MAX_ATTEMPTS = 25;

    private static final String PASSWORD_CHARSET =
        "23456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz";

    private static final SecureRandom RANDOM = new SecureRandom();

    private static final Base64.Encoder B64_URL_ENCODER =
        Base64.getUrlEncoder().withoutPadding();

    private static final Base64.Decoder B64_URL_DECODER = Base64.getUrlDecoder();

    private final byte[] aesKey;

    private final byte[] hmacKey;

    public ShareTokenService(PluginsRootGetter pluginsRootGetter) {
        var master = loadOrCreateMasterKey(pluginsRootGetter);
        this.aesKey = hmac(master, "sharemanager-aes".getBytes(StandardCharsets.UTF_8));
        this.hmacKey = hmac(master, "sharemanager-hmac".getBytes(StandardCharsets.UTF_8));
    }

    public String generatePassword() {
        var sb = new StringBuilder(4);
        for (int i = 0; i < 4; i++) {
            sb.append(PASSWORD_CHARSET.charAt(RANDOM.nextInt(PASSWORD_CHARSET.length())));
        }
        return sb.toString();
    }

    /**
     * 提取码指纹：HMAC-SHA256(主密钥派生 key, 明文)，加盐防止只读角色离线穷举。
     */
    public String fingerprint(String plainPassword) {
        return HexFormat.of().formatHex(
            hmac(hmacKey, plainPassword.getBytes(StandardCharsets.UTF_8)));
    }

    public String encryptPassword(String plainPassword) {
        try {
            byte[] iv = new byte[IV_LENGTH];
            RANDOM.nextBytes(iv);
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aesKey, "AES"),
                new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] cipherText = cipher.doFinal(plainPassword.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + cipherText.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(cipherText, 0, out, iv.length, cipherText.length);
            return Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            throw new IllegalStateException("加密提取码失败", e);
        }
    }

    public String decryptPassword(String encoded) {
        try {
            byte[] data = Base64.getDecoder().decode(encoded);
            var iv = new byte[IV_LENGTH];
            var cipherText = new byte[data.length - IV_LENGTH];
            System.arraycopy(data, 0, iv, 0, IV_LENGTH);
            System.arraycopy(data, IV_LENGTH, cipherText, 0, cipherText.length);
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aesKey, "AES"),
                new GCMParameterSpec(GCM_TAG_BITS, iv));
            return new String(cipher.doFinal(cipherText), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("解密提取码失败", e);
        }
    }

    public String issueToken(String shareName, String passwordFingerprint) {
        long expiresAt = Instant.now().plus(TOKEN_TTL).getEpochSecond();
        var fingerprint = passwordFingerprint == null ? "" : passwordFingerprint;
        var payload = shareName + "|" + fingerprint + "|" + expiresAt;
        var encodedPayload = B64_URL_ENCODER.encodeToString(
            payload.getBytes(StandardCharsets.UTF_8));
        var signature = B64_URL_ENCODER.encodeToString(
            hmac(hmacKey, encodedPayload.getBytes(StandardCharsets.UTF_8)));
        return encodedPayload + "." + signature;
    }

    public Optional<TokenPayload> parseToken(String token) {
        return parseToken(token, Instant.now());
    }

    public Optional<TokenPayload> parseToken(String token, Instant now) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        var dot = token.indexOf('.');
        if (dot <= 0 || dot == token.length() - 1) {
            return Optional.empty();
        }
        var encodedPayload = token.substring(0, dot);
        var signature = token.substring(dot + 1);
        try {
            var expected = hmac(hmacKey, encodedPayload.getBytes(StandardCharsets.UTF_8));
            if (!MessageDigest.isEqual(expected, B64_URL_DECODER.decode(signature))) {
                return Optional.empty();
            }
            var payload = new String(B64_URL_DECODER.decode(encodedPayload),
                StandardCharsets.UTF_8);
            var parts = payload.split("\\|");
            if (parts.length != 3) {
                return Optional.empty();
            }
            var expiresAt = Instant.ofEpochSecond(Long.parseLong(parts[2]));
            if (!now.isBefore(expiresAt)) {
                return Optional.empty();
            }
            return Optional.of(new TokenPayload(parts[0], parts[1], expiresAt));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public record TokenPayload(String shareName, String passwordFingerprint,
                               Instant expiresAt) {
    }

    private static byte[] hmac(byte[] key, byte[] data) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException("HMAC 计算失败", e);
        }
    }

    private static byte[] loadOrCreateMasterKey(PluginsRootGetter pluginsRootGetter) {
        Path dir = pluginsRootGetter.get().resolve(ShareManagerConstants.PLUGIN_NAME);
        Path keyFile = dir.resolve("token.key");
        try {
            Files.createDirectories(dir);
            if (Files.notExists(keyFile)) {
                byte[] key = new byte[MASTER_KEY_BYTES];
                RANDOM.nextBytes(key);
                try {
                    Files.write(keyFile, key, StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE);
                    try {
                        Files.setPosixFilePermissions(keyFile,
                            PosixFilePermissions.fromString("rw-------"));
                    } catch (UnsupportedOperationException ignored) {
                        // 非 POSIX 文件系统
                    }
                } catch (FileAlreadyExistsException ignored) {
                    // 多副本并发首次启动：另一副本已创建密钥，读取已有值
                }
            }
            var key = readMasterKey(keyFile);
            if (key == null) {
                throw new IllegalStateException("token.key 内容损坏，请删除后重启插件");
            }
            return key;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * 读取主密钥；多副本并发首次启动时创建方可能尚未写完 32 字节，
     * 读到不完整内容时短暂重试，仍不足返回 null。
     */
    private static byte[] readMasterKey(Path keyFile) throws IOException {
        for (int attempt = 0; attempt < KEY_READ_MAX_ATTEMPTS; attempt++) {
            var key = Files.readAllBytes(keyFile);
            if (key.length >= MASTER_KEY_BYTES) {
                return key;
            }
            if (attempt + 1 < KEY_READ_MAX_ATTEMPTS) {
                try {
                    Thread.sleep(KEY_READ_RETRY_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
        return null;
    }
}
