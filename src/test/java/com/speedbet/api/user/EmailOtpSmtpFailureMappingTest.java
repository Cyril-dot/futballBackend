package com.speedbet.api.user;

import jakarta.mail.MessagingException;
import org.junit.jupiter.api.Test;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailSendException;

import java.net.ConnectException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves the Gmail failure mapping in {@link EmailOtpService#mapSmtpFailure}:
 * a wrong app password, an unreachable Gmail host and a Gmail rate limit
 * are three different outcomes — they must never collapse into one
 * generic reason. The mapping is a pure function, so it is tested
 * without a mail server.
 *
 * The unreachable cases are built only from classes that exist on this
 * classpath (jakarta.mail + the JDK): the mail implementation's own
 * connect-failure type is never imported — its package moved between
 * JavaMail (com.sun.mail.util) and Jakarta Mail / Angus
 * (org.eclipse.angus.mail.util), and importing either one breaks the
 * build on the other.
 */
class EmailOtpSmtpFailureMappingTest {

    @Test
    void wrongAppPasswordMapsToAuthFailed() {
        var failure = EmailOtpService.mapSmtpFailure(
                new MailAuthenticationException("535-5.7.8 Username and Password not accepted"));
        assertThat(failure.code()).isEqualTo("SMTP_AUTH_FAILED");
        assertThat(failure.message()).contains("app password");
    }

    @Test
    void authFailureInTheCauseChainStillMapsToAuthFailed() {
        var failure = EmailOtpService.mapSmtpFailure(
                new MailSendException("failed to send", new RuntimeException("535-5.7.8 Bad credentials")));
        assertThat(failure.code()).isEqualTo("SMTP_AUTH_FAILED");
    }

    @Test
    void unreachableHostMapsToUnreachable() {
        var failure = EmailOtpService.mapSmtpFailure(
                new MailSendException("failed to send",
                        new MessagingException("Couldn't connect to host, port: smtp.gmail.com, 587")));
        assertThat(failure.code()).isEqualTo("SMTP_UNREACHABLE");
        assertThat(failure.message()).contains("Could not reach Gmail");
    }

    @Test
    void unreachableInFailedMessagesMapMapsToUnreachable() {
        Map<Object, Exception> failed = Map.of(new Object(),
                new ConnectException("Connection refused"));
        var failure = EmailOtpService.mapSmtpFailure(
                new MailSendException("failed to send", failed));
        assertThat(failure.code()).isEqualTo("SMTP_UNREACHABLE");
        assertThat(failure.message()).contains("Could not reach Gmail");
    }

    @Test
    void authAndUnreachableAreDifferentOutcomes() {
        var auth = EmailOtpService.mapSmtpFailure(
                new MailAuthenticationException("535-5.7.8 Username and Password not accepted"));
        var unreachable = EmailOtpService.mapSmtpFailure(
                new ConnectException("Connection refused"));
        assertThat(auth.code()).isNotEqualTo(unreachable.code());
    }

    @Test
    void refusedRecipientMapsToRejected() {
        var failure = EmailOtpService.mapSmtpFailure(
                new MailSendException("failed to send", new RuntimeException("550-5.1.1 The email account does not exist")));
        assertThat(failure.code()).isEqualTo("SMTP_REJECTED");
    }

    @Test
    void gmailRateLimitMapsToRateLimited() {
        var failure = EmailOtpService.mapSmtpFailure(
                new MailSendException("failed to send", new RuntimeException("421-4.7.0 Too many messages")));
        assertThat(failure.code()).isEqualTo("SMTP_RATE_LIMITED");
        assertThat(failure.message()).contains("limiting mail");
    }

    @Test
    void unknownFailureKeepsTheProviderReason() {
        var failure = EmailOtpService.mapSmtpFailure(
                new MailSendException("failed to send", new RuntimeException("454-4.7.0 TLS required")));
        assertThat(failure.code()).isEqualTo("SMTP_FAILED");
        assertThat(failure.message()).contains("454-4.7.0 TLS required");
    }
}
