package com.guangxu.studio.release.core;

import com.guangxu.studio.ApiException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Server-only key encryption. This key is independent of administrative ID encryption. */
@Component
@Profile("release")
public final class ProviderSecretCipher {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final SecretKeySpec key;

    public ProviderSecretCipher(@Value("${STUDIO_PROVIDER_MASTER_KEY:}") String configuredKey) {
        byte[] decoded;
        try {
            decoded = configuredKey == null || configuredKey.isBlank() ? new byte[0]
                    : Base64.getDecoder().decode(configuredKey.strip());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("STUDIO_PROVIDER_MASTER_KEY must be a base64-encoded 32-byte key");
        }
        if (decoded.length != 0 && decoded.length != 32) {
            throw new IllegalStateException("STUDIO_PROVIDER_MASTER_KEY must be a base64-encoded 32-byte key");
        }
        key = decoded.length == 0 ? null : new SecretKeySpec(decoded, "AES");
        Arrays.fill(decoded, (byte) 0);
    }

    public boolean available() { return key != null; }

    public byte[] encrypt(UUID provider, String secret) {
        return encrypt("provider-key", provider, secret);
    }

    public byte[] encryptResult(UUID usage, String result) {
        return encrypt("prompt-result", usage, result);
    }

    private byte[] encrypt(String purpose, UUID identifier, String secret) {
        requireKey();
        byte[] plaintext = secret.getBytes(StandardCharsets.UTF_8);
        try {
            byte[] nonce = new byte[12];
            RANDOM.nextBytes(nonce);
            byte[] ciphertext = cipher(Cipher.ENCRYPT_MODE, purpose, identifier, nonce).doFinal(plaintext);
            return ByteBuffer.allocate(1 + nonce.length + ciphertext.length).put((byte) 1).put(nonce).put(ciphertext).array();
        } catch (GeneralSecurityException failure) {
            throw unavailable();
        } finally {
            Arrays.fill(plaintext, (byte) 0);
        }
    }

    public String decrypt(UUID provider, byte[] envelope) {
        return decrypt("provider-key", provider, envelope);
    }

    public String decryptResult(UUID usage, byte[] envelope) {
        return decrypt("prompt-result", usage, envelope);
    }

    private String decrypt(String purpose, UUID identifier, byte[] envelope) {
        requireKey();
        if (envelope == null || envelope.length < 30 || envelope.length > 8221 || envelope[0] != 1) throw unavailable();
        byte[] plaintext = null;
        try {
            byte[] nonce = Arrays.copyOfRange(envelope, 1, 13);
            plaintext = cipher(Cipher.DECRYPT_MODE, purpose, identifier, nonce).doFinal(envelope, 13, envelope.length - 13);
            return new String(plaintext, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException failure) {
            throw unavailable();
        } finally {
            if (plaintext != null) Arrays.fill(plaintext, (byte) 0);
        }
    }

    private Cipher cipher(int mode, String purpose, UUID identifier, byte[] nonce) throws GeneralSecurityException {
        Cipher result = Cipher.getInstance("AES/GCM/NoPadding");
        result.init(mode, key, new GCMParameterSpec(128, nonce));
        result.updateAAD(("guangxu:" + purpose + ":v1:" + identifier).getBytes(StandardCharsets.UTF_8));
        return result;
    }

    private void requireKey() { if (key == null) throw unavailable(); }

    private static ApiException unavailable() {
        return new ApiException(503, "PROVIDER_SECRET_UNAVAILABLE", "服务端凭据加密配置不可用，请联系运维");
    }
}
