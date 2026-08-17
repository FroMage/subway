package util;

import java.time.Duration;

import jakarta.enterprise.context.ApplicationScoped;

import io.quarkus.mailer.MailTemplate.MailTemplateInstance;
import io.quarkus.qute.CheckedTemplate;

@ApplicationScoped
public class EmailService {

    @CheckedTemplate
    static class Templates {
        public static native MailTemplateInstance verifyEmail(String userName, String verifyUrl);
    }

    public void sendVerificationEmail(String toAddress, String userName, String verifyUrl) {
        Templates.verifyEmail(userName, verifyUrl)
                .to(toAddress)
                .subject("Verify your email address - Subway")
                .send()
                .await().atMost(Duration.ofSeconds(30));
    }
}
