package com.speedbet.api.user;

import com.sun.mail.util.MailConnectException;
import com.sun.mail.util.SocketConnectException;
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
                        new MailConnectException(new SocketConnectException(
                                "Connection refused", new ConnectException("Connection refused"),
                                "smtp.gmail.com", 587, 10000))));
        assertThat(failure.code()).isEqualTo("SMTP_UNREACHABLE");
        assertThat(failure.message()).contains("Could not reach Gmail");
    }

    @Test
    void unreachableInFailedMessagesMapMapsToUnreachable() {
        Map<Object, Exception> failed = Map.of(new Object(),
                new MailConnectException(new SocketConnectException(
                        "Connection refused", new ConnectException("Connection refused"),
                        "smtp.gmail.com", 587, 10000)));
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
                new MailConnectException(new SocketConnectException(
                        "Connection refused", new ConnectException("Connection refused"),
                        "smtp.gmail.com", 587, 10000)));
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
