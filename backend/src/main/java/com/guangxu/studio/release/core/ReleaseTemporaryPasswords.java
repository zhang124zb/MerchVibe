package com.guangxu.studio.release.core;

import java.security.SecureRandom;
import java.util.Base64;

final class ReleaseTemporaryPasswords {
    private static final SecureRandom RANDOM = new SecureRandom();

    private ReleaseTemporaryPasswords() {}

    static String generate() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
