package cn.foliagepeer.sharemanager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.foliagepeer.sharemanager.service.ShareTokenService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ShareTokenServiceTest {

    @TempDir
    Path tempDir;

    private ShareTokenService service() {
        return new ShareTokenService(() -> tempDir);
    }

    @Test
    void encryptDecryptRoundTrip() {
        var service = service();
        var encrypted = service.encryptPassword("Ab3k");
        assertNotEquals("Ab3k", encrypted);
        assertEquals("Ab3k", service.decryptPassword(encrypted));
    }

    @Test
    void encryptionUsesFreshIv() {
        var service = service();
        assertNotEquals(service.encryptPassword("same"),
            service.encryptPassword("same"));
    }

    @Test
    void tokenIssueAndParse() {
        var service = service();
        var fingerprint = service.fingerprint("Ab3k");
        var token = service.issueToken("sharenm1", fingerprint);
        var payload = service.parseToken(token);
        assertTrue(payload.isPresent());
        assertEquals("sharenm1", payload.get().shareName());
        assertEquals(fingerprint, payload.get().passwordFingerprint());
    }

    @Test
    void issueTokenWithNullFingerprintRoundTrip() {
        var service = service();
        var token = service.issueToken("sharenm1", null);
        var payload = service.parseToken(token);
        assertTrue(payload.isPresent());
        assertEquals("sharenm1", payload.get().shareName());
        assertEquals("", payload.get().passwordFingerprint());
    }

    @Test
    void tamperedOrInvalidTokenRejected() {
        var service = service();
        var token = service.issueToken("sharenm1", service.fingerprint("Ab3k"));
        assertTrue(service.parseToken(token + "x").isEmpty());
        assertTrue(service.parseToken("not-a-token").isEmpty());
        assertTrue(service.parseToken("").isEmpty());
        assertTrue(service.parseToken(null).isEmpty());
        var dot = token.indexOf('.');
        var tamperedPayload = (token.charAt(0) == 'a' ? "b" : "a")
            + token.substring(1);
        assertTrue(service.parseToken(tamperedPayload).isEmpty());
    }

    @Test
    void generatedPasswordCharset() {
        var service = service();
        for (int i = 0; i < 50; i++) {
            var password = service.generatePassword();
            assertEquals(4, password.length());
            assertTrue(password.matches(
                "[23456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz]{4}"));
        }
    }

    @Test
    void masterKeyPersistedAcrossInstances() {
        var service1 = service();
        var encrypted = service1.encryptPassword("Ab3k");
        var service2 = service();
        assertEquals("Ab3k", service2.decryptPassword(encrypted));
    }

    @Test
    void fingerprintChangesWithPassword() {
        var service = service();
        assertNotEquals(service.fingerprint("Ab3k"), service.fingerprint("Ab3K"));
    }

    @Test
    void fingerprintIsSaltedByMasterKey() {
        var service1 = new ShareTokenService(() -> tempDir.resolve("instance-a"));
        var service2 = new ShareTokenService(() -> tempDir.resolve("instance-b"));
        assertNotEquals(service1.fingerprint("Ab3k"), service2.fingerprint("Ab3k"));
        assertEquals(service1.fingerprint("Ab3k"),
            new ShareTokenService(() -> tempDir.resolve("instance-a")).fingerprint("Ab3k"));
    }

    @Test
    void expiredTokenRejectedWithSuppliedInstant() {
        var service = service();
        var token = service.issueToken("sharenm1", service.fingerprint("Ab3k"));
        assertTrue(service.parseToken(token, Instant.now().minus(Duration.ofHours(1)))
            .isPresent());
        assertTrue(service.parseToken(token, Instant.now().plus(Duration.ofHours(3)))
            .isEmpty());
    }

    @Test
    void preExistingKeyFileAccepted() throws Exception {
        var dir = tempDir.resolve("preexisting");
        Files.createDirectories(dir);
        var key = new byte[32];
        new SecureRandom().nextBytes(key);
        Files.write(dir.resolve("token.key"), key);
        var service = new ShareTokenService(() -> dir);
        assertEquals("Ab3k", service.decryptPassword(service.encryptPassword("Ab3k")));
    }

    @Test
    void waitsForConcurrentlyWrittenKeyFile() throws Exception {
        var dir = tempDir.resolve("concurrent");
        Files.createDirectories(dir);
        var keyFile = dir.resolve("token.key");
        Files.write(keyFile, new byte[0]);
        var key = new byte[32];
        new SecureRandom().nextBytes(key);
        var writer = new Thread(() -> {
            try {
                Thread.sleep(30);
                Files.write(keyFile, key);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, "key-writer");
        writer.start();
        try {
            var service = new ShareTokenService(() -> dir);
            assertEquals("Ab3k", service.decryptPassword(service.encryptPassword("Ab3k")));
        } finally {
            writer.join();
        }
    }
}
