package com.guangxu.studio.release;

import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

@Component
@Profile("release")
public final class ReleaseRuntime {
    public ReleaseRuntime(Environment environment) {
        var roles = List.of("user-api", "admin-api", "worker", "migrate", "provision-admin", "provision-user");
        if (roles.stream().filter(role -> environment.acceptsProfiles(Profiles.of(role))).count() != 1
                || environment.acceptsProfiles(Profiles.of("demo", "postgres"))) {
            throw new IllegalStateException("Release requires exactly one runtime role and excludes demo profiles");
        }
    }
}
