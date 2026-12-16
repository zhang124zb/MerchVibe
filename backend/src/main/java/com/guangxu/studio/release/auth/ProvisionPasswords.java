package com.guangxu.studio.release.auth;

import java.io.Console;
import java.util.Arrays;
import java.util.regex.Pattern;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

final class ProvisionPasswords {
    private static final Pattern BCRYPT_HASH = Pattern.compile("\\$2[aby]\\$12\\$[./A-Za-z0-9]{53}");

    private ProvisionPasswords() {}

    static String readHash(Environment environment, String property) {
        String hash = environment.getProperty(property);
        if (hash != null) {
            if (!BCRYPT_HASH.matcher(hash).matches()) throw new IllegalStateException(property + " must be a cost 12 BCrypt hash");
            return hash;
        }
        Console console = System.console();
        if (console == null) throw new IllegalStateException("Run provisioning in an interactive terminal or configure " + property);
        char[] password = console.readPassword("Account password (hidden): ");
        char[] confirmation = console.readPassword("Confirm password (hidden): ");
        try {
            if (password == null || confirmation == null || !Arrays.equals(password, confirmation)
                    || !ReleaseIdentity.validPassword(new String(password))) {
                throw new IllegalStateException("Passwords must match, contain at least 12 characters, and use at most 72 UTF-8 bytes");
            }
            return new BCryptPasswordEncoder(12).encode(new String(password));
        } finally {
            if (password != null) Arrays.fill(password, '\0');
            if (confirmation != null) Arrays.fill(confirmation, '\0');
        }
    }
}
