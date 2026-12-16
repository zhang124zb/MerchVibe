import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/** A generated test password enters over stdin, never as a command-line argument. */
public final class FixturePassword {
    public static void main(String[] args) throws Exception {
        String password = new String(System.in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        if (password.length() < 24) throw new IllegalArgumentException("Test password is too short");
        System.out.println(new BCryptPasswordEncoder(12).encode(password));
    }
}
