package com.guangxu.studio.release.auth;

import com.guangxu.studio.ApiException;
import jakarta.annotation.PreDestroy;
import jakarta.mail.AuthenticationFailedException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Service;

@Service
@Profile("release & user-api")
final class ReleaseVerificationMail {
    private static final Logger LOG = LoggerFactory.getLogger(ReleaseVerificationMail.class);
    private static final Pattern HOST = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9.\\-]{0,252}");
    private static final long MAX_QUEUE_AGE = Duration.ofSeconds(40).toNanos();

    private final JavaMailSenderImpl sender;
    private final String senderAddress;
    private final ThreadPoolExecutor delivery;

    ReleaseVerificationMail(Environment environment,
                            @Value("${studio.release.mail.host:}") String host,
                            @Value("${studio.release.mail.port:0}") int port,
                            @Value("${studio.release.mail.security:STARTTLS}") String transport,
                            @Value("${studio.release.mail.from:}") String from,
                            @Value("${studio.release.mail.username:}") String username,
                            @Value("${studio.release.mail.password:}") String password) {
        if (host.isBlank() && from.isBlank() && username.isEmpty() && password.isEmpty()) {
            sender = null;
            senderAddress = null;
            delivery = null;
            return;
        }
        Security security = transport(transport);
        if (!HOST.matcher(host).matches() || port < 0 || port > 65535 || username.isEmpty() != password.isEmpty()) {
            throw new IllegalStateException("Invalid verification mail configuration");
        }
        if (security == Security.LOCAL_FIXTURE && (!environment.matchesProfiles("local")
                || !"127.0.0.1".equals(host) || !username.isEmpty())) {
            throw new IllegalStateException("The plain SMTP fixture requires the local profile and literal loopback");
        }
        senderAddress = fromAddress(from);
        sender = configureSender(host, port, security, username, password);
        delivery = new ThreadPoolExecutor(2, 2, 15, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8),
                Thread.ofPlatform().daemon().name("verification-mail-", 1).factory());
        delivery.allowCoreThreadTimeOut(true);
    }

    boolean enabled() {
        return sender != null;
    }

    void send(String email, String purpose, String code) {
        if (!enabled()) return;
        String action = switch (purpose) {
            case "REGISTER" -> "注册";
            case "RESET" -> "重置密码";
            default -> throw new IllegalArgumentException("Unknown verification mail purpose");
        };
        if (!code.matches("[0-9]{6}")) throw new IllegalArgumentException("Invalid verification mail code");
        long enqueued = System.nanoTime();
        try {
            // Network latency and SMTP failures must never distinguish eligible requests in the API.
            delivery.execute(() -> deliver(email, action, code, enqueued));
        } catch (RejectedExecutionException full) {
            LOG.warn("Verification mail delivery queue is unavailable");
        }
    }

    private void deliver(String email, String action, String code, long enqueued) {
        if (System.nanoTime() - enqueued > MAX_QUEUE_AGE) {
            LOG.warn("Verification mail expired in delivery queue");
            return;
        }
        var message = new SimpleMailMessage();
        message.setFrom(senderAddress);
        message.setTo(email);
        message.setSubject("MerchVibe " + action + "验证码");
        message.setText("验证码\r\n\r\n" + code + "\r\n\r\n此验证码用于" + action + "，10 分钟内有效。请勿向他人提供。\r\n");
        try {
            sender.send(message);
            LOG.info("Verification mail accepted by SMTP provider");
        } catch (MailException failure) {
            logDeliveryFailure(failure);
        }
    }

    private static void logDeliveryFailure(MailException failure) {
        // A delivery sends one message. Spring may store its exception separately from the cause.
        Throwable cause = failure;
        if (failure instanceof MailSendException send) {
            Exception[] messageFailures = send.getMessageExceptions();
            if (messageFailures.length > 0) cause = messageFailures[0];
        }
        String reason = "mail_error";
        String exceptionType = failure.getClass().getSimpleName();
        for (int depth = 0; cause != null && depth < 12; depth++, cause = cause.getCause()) {
            int code = switch (cause) {
                case SMTPSendFailedException rejected -> rejected.getReturnCode();
                case SMTPAddressFailedException rejected -> rejected.getReturnCode();
                default -> 0;
            };
            // Log only numeric SMTP replies and exception types. Provider text can include addresses or mail data.
            if (code >= 400 && code <= 599) {
                LOG.warn("Verification mail delivery failed: reason=smtp_rejected smtp_code={} exception={}",
                    code, cause.getClass().getSimpleName());
                return;
            }
            String causeReason = switch (cause) {
                case MailAuthenticationException ignored -> "authentication";
                case AuthenticationFailedException ignored -> "authentication";
                case UnknownHostException ignored -> "dns";
                case SSLException ignored -> "tls";
                case SocketTimeoutException ignored -> "timeout";
                case SocketException ignored -> "connection";
                default -> null;
            };
            if (causeReason != null || reason.equals("mail_error")) {
                exceptionType = cause.getClass().getSimpleName();
                if (causeReason != null) reason = causeReason;
            }
        }
        LOG.warn("Verification mail delivery failed: reason={} exception={}", reason, exceptionType);
    }

    @PreDestroy
    void stop() {
        if (delivery != null) delivery.shutdownNow();
    }

    private static JavaMailSenderImpl configureSender(String host, int port, Security security, String username, String password) {
        var result = new JavaMailSenderImpl();
        result.setHost(host);
        result.setPort(port == 0 ? security.defaultPort : port);
        result.setDefaultEncoding(StandardCharsets.UTF_8.name());
        if (!username.isEmpty()) {
            result.setUsername(username);
            result.setPassword(password);
        }
        var properties = new Properties();
        properties.setProperty("mail.debug", "false");
        properties.setProperty("mail.smtp.auth", Boolean.toString(!username.isEmpty()));
        properties.setProperty("mail.smtp.connectiontimeout", "3000");
        properties.setProperty("mail.smtp.timeout", "5000");
        properties.setProperty("mail.smtp.writetimeout", "5000");
        properties.setProperty("mail.smtp.quitwait", "false");
        if (security != Security.LOCAL_FIXTURE) {
            properties.setProperty("mail.smtp.ssl.checkserveridentity", "true");
            properties.setProperty("mail.smtp.ssl.protocols", "TLSv1.2 TLSv1.3");
        }
        if (security == Security.SMTPS) properties.setProperty("mail.smtp.ssl.enable", "true");
        if (security == Security.STARTTLS) {
            properties.setProperty("mail.smtp.starttls.enable", "true");
            properties.setProperty("mail.smtp.starttls.required", "true");
        }
        result.setJavaMailProperties(properties);
        return result;
    }

    private static String fromAddress(String from) {
        try {
            return ReleaseIdentity.normalizeEmail(from);
        } catch (ApiException invalid) {
            throw new IllegalStateException("Invalid verification mail sender address");
        }
    }

    private static Security transport(String transport) {
        try {
            return Security.valueOf(transport.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("Invalid verification mail transport security");
        }
    }

    private enum Security {
        STARTTLS(587), SMTPS(465), LOCAL_FIXTURE(2525);

        private final int defaultPort;

        Security(int defaultPort) {
            this.defaultPort = defaultPort;
        }
    }
}
