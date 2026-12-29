package dev.codetui.syntax.identity;

import java.util.Locale;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

@Component
class MailSender {
    private final JavaMailSender channel;
    private final String from;
    private final LoginLimits limits;

    MailSender(ObjectProvider<JavaMailSender> channel, @Value("${login.from:}") String from, LoginLimits limits) {
        this.channel = channel.getIfAvailable();
        this.from = address(from);
        this.limits = limits;
    }

    boolean enabled() { return channel != null && from != null && limits.enabled(); }

    static String address(String input) {
        if (input.length() > 254 || input.contains("..")) return null;
        String value = input.strip().toLowerCase(Locale.ROOT);
        return value.matches("[a-z0-9_+%-][a-z0-9._+%-]{0,63}@[a-z0-9.-]+\\.[a-z]{2,63}") ? value : null;
    }

    void start(String input, String ip, String session) {
        String email = address(input);
        if (!enabled() || email == null) return;
        String code = limits.issue(email, ip, session);
        if (code == null) return;
        var message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(email);
        message.setSubject("登录验证码");
        message.setText("验证码：" + code + "，五分钟内有效，请勿转发。");
        try {
            channel.send(message);
        } catch (MailException ignored) {
            // Do not expose delivery status or log the message.
        }
    }
}
