package com.guangxu.studio.release.provider;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("release & worker")
final class ArkCredentials {
    private final Path directory;
    private final Set<String> aliases;

    ArkCredentials(@Value("${studio.release.provider-secret-dir}") String directory,
            @Value("${studio.release.ark-aliases}") String aliases) {
        this.directory = Path.of(directory).toAbsolutePath().normalize();
        this.aliases = Arrays.stream(aliases.split(",")).map(String::strip).filter(alias -> !alias.isBlank())
            .collect(Collectors.toUnmodifiableSet());
        if (this.aliases.stream().anyMatch(alias -> !validAlias(alias))) {
            throw new IllegalStateException("Invalid Ark credential alias");
        }
    }

    String read(String alias) throws IOException {
        if (!validAlias(alias) || !aliases.contains(alias)) throw new IOException("Provider connection is unavailable");
        Path file = directory.resolve(alias);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 1024) {
            throw new IOException("Provider credential is unavailable");
        }
        String value = Files.readString(file).strip();
        if (!value.matches("[!-~]{8,512}")) throw new IOException("Provider credential is unavailable");
        return value;
    }

    private static boolean validAlias(String name) {
        return name != null && name.matches("[a-z][a-z0-9-]{0,47}");
    }
}
