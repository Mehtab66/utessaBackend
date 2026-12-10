package com.crm.crm_backend.marketing.application;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

import jakarta.mail.internet.MimeMessage;

/** Sends marketing email through the app's mail server, with one-click unsubscribe headers. */
@Component
public class SmtpMailGateway implements MailGateway {

	private static final Logger log = LoggerFactory.getLogger(SmtpMailGateway.class);

	private final JavaMailSender mailSender;

	@Value("${app.mail.from:info@utessa.com}")
	private String mailFrom;

	public SmtpMailGateway(@Autowired(required = false) JavaMailSender mailSender) {
		this.mailSender = mailSender;
	}

	@Override
	public Result send(String to, String fromName, String replyTo, String subject, String html, String text, String unsubscribeUrl) {
		// Same convention as sign-up codes: links are in the log so local testing works without mail.
		log.info("[DEV] Marketing email to {}: \"{}\" unsubscribe: {}", to, subject, unsubscribeUrl);
		if (mailSender == null) {
			return new Result("FAILED", "Email sending is not set up on this server.");
		}
		try {
			MimeMessage message = mailSender.createMimeMessage();
			MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
			helper.setFrom(mailFrom, fromName == null || fromName.isBlank() ? "Utessa" : fromName);
			if (replyTo != null && !replyTo.isBlank()) {
				helper.setReplyTo(replyTo);
			}
			helper.setTo(to);
			helper.setSubject(subject);
			helper.setText(text, html);
			if (unsubscribeUrl != null) {
				message.addHeader("List-Unsubscribe", "<" + unsubscribeUrl + ">");
				message.addHeader("List-Unsubscribe-Post", "List-Unsubscribe=One-Click");
			}
			mailSender.send(message);
			return new Result("SENT", null);
		} catch (Exception ex) {
			log.warn("Marketing email to {} failed: {}", to, ex.getMessage());
			return new Result("FAILED", "The mail server did not accept this email. Check the practice email settings.");
		}
	}
}
