package com.guangxu.studio.release.auth;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.core.env.Environment;

/** Explicit workstation allowlist. Membership never replaces password or session authentication. */
public final class LocalAdminPolicy {
    private static final Pattern EMAIL = Pattern.compile(
            "[a-z0-9!#$%&'*+/=?^_{|}~-]+(?:\\.[a-z0-9!#$%&'*+/=?^_{|}~-]+)*"
                    + "@[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+");

    private LocalAdminPolicy() {}

    public static Set<String> emails(Environment environment) {
        Set<String> emails = new LinkedHashSet<>();
        String primary = environment.getProperty("studio.local.admin-email", "");
        if (!primary.isEmpty()) emails.add(validEmail(primary));
        String additional = environment.getProperty("studio.local.admin-emails", "");
        if (!additional.isEmpty()) {
            if (additional.length() > 5120) throw invalid();
            String[] entries = additional.split(",", -1);
            if (entries.length > 20) throw invalid();
            for (String entry : entries) emails.add(validEmail(entry.strip()));
        }
        if (emails.isEmpty() || emails.size() > 20) throw invalid();
        return Set.copyOf(emails);
    }

    private static String validEmail(String email) {
        if (email.length() > 254 || email.indexOf('@') > 64 || !EMAIL.matcher(email).matches()) throw invalid();
        return email;
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("Configure 1 to 20 canonical lowercase ASCII local administrator emails using STUDIO_LOCAL_ADMIN_EMAIL/EMAILS");
    }
}
