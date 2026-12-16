package com.guangxu.studio.release.core;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("release & admin-api")
class ReleaseAdminReferences {
    private static final int NONCE_LENGTH = 12;
    private static final int UUID_LENGTH = 16;
    private static final int TAG_LENGTH = 16;
    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;

    ReleaseAdminReferences(@Value("${studio.release.admin-ref-key:}") String configuredKey) {
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(configuredKey.strip());
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("STUDIO_ADMIN_REF_KEY must be a base64-encoded 32-byte key");
        }
        if (decoded.length != 32) {
            throw new IllegalStateException("STUDIO_ADMIN_REF_KEY must be a base64-encoded 32-byte key");
        }
        key = new SecretKeySpec(decoded, "AES");
    }

    String encode(String scope, UUID id) {
        try {
            byte[] nonce = new byte[NONCE_LENGTH];
            random.nextBytes(nonce);
            byte[] uuid = ByteBuffer.allocate(UUID_LENGTH).putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits()).array();
            byte[] payload = cipher(Cipher.ENCRYPT_MODE, nonce, scope).doFinal(uuid);
            return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(ByteBuffer.allocate(nonce.length + payload.length).put(nonce).put(payload).array());
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Cannot encrypt administrative reference", exception);
        }
    }

    UUID decode(String scope, String value) {
        if (value == null || value.length() != 59) throw ReleaseInput.missing();
        try {
            ByteBuffer buffer = ByteBuffer.wrap(Base64.getUrlDecoder().decode(value));
            if (buffer.remaining() != NONCE_LENGTH + UUID_LENGTH + TAG_LENGTH) throw ReleaseInput.missing();
            byte[] nonce = new byte[NONCE_LENGTH];
            byte[] payload = new byte[UUID_LENGTH + TAG_LENGTH];
            buffer.get(nonce).get(payload);
            ByteBuffer uuid = ByteBuffer.wrap(cipher(Cipher.DECRYPT_MODE, nonce, scope).doFinal(payload));
            return new UUID(uuid.getLong(), uuid.getLong());
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            throw ReleaseInput.missing();
        }
    }

    private Cipher cipher(int mode, byte[] nonce, String scope) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_LENGTH * 8, nonce));
        cipher.updateAAD(("studio:admin:v1:" + scope).getBytes(StandardCharsets.UTF_8));
        return cipher;
    }
}
