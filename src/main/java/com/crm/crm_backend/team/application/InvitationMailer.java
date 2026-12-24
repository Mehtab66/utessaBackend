package com.crm.crm_backend.team.application;

import com.crm.crm_backend.organization.application.PracticeAddresses;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

import jakarta.mail.internet.MimeMessage;

/** Sends the "you're invited" email. A failed send is logged, never thrown: the invite stays valid and can be resent. */
@Component
public class InvitationMailer {

	private static final Logger log = LoggerFactory.getLogger(InvitationMailer.class);

	private final JavaMailSender mailSender;

	@Value("${app.mail.from:info@utessa.com}")
	private String mailFrom;

	@Autowired
	private PracticeAddresses addresses;

	public InvitationMailer(@Autowired(required = false) JavaMailSender mailSender) {
		this.mailSender = mailSender;
	}

	public String linkFor(UUID orgId, String token) {
		return addresses.of(orgId) + "/invite/" + token;
	}

	public void send(String toEmail, String practiceName, String inviterName, String roleLabel, String link) {
		// Same convention as the signup code: the link is in the log so local testing works without mail.
		log.info("[DEV] Invite link for {}: {}", toEmail, link);
		if (mailSender == null) {
			log.warn("JavaMailSender bean not available; invite email not sent to {}", toEmail);
			return;
		}
		try {
			MimeMessage message = mailSender.createMimeMessage();
			MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
			helper.setFrom(mailFrom, "Utessa");
			helper.setTo(toEmail);
			helper.setSubject(inviterName + " invited you to " + practiceName + " on Utessa");
			String practice = HtmlUtils.htmlEscape(practiceName);
			String inviter = HtmlUtils.htmlEscape(inviterName);
			String role = HtmlUtils.htmlEscape(roleLabel);
			String href = HtmlUtils.htmlEscape(link);
			String html = """
					<!DOCTYPE html>
					<html><head><meta charset="utf-8"><title>Invitation</title></head>
					<body style="font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #f7f8fb; padding: 30px; margin: 0;">
					  <div style="max-width: 480px; margin: 0 auto; background: #ffffff; border-radius: 5px; padding: 32px; border: 1px solid #e5e7eb;">
					    <h2 style="color: #0f172a; margin-top: 0; font-size: 20px;">Join %s on Utessa</h2>
					    <p style="color: #475569; font-size: 14px; line-height: 1.5;">%s invited you to join as <b>%s</b>.</p>
					    <p style="text-align: center; margin: 28px 0;">
					      <a href="%s" style="background: #03767E; color: #ffffff; text-decoration: none; padding: 12px 24px; border-radius: 5px; font-weight: 600; display: inline-block;">Accept invite</a>
					    </p>
					    <p style="color: #64748b; font-size: 13px; line-height: 1.5;">This link works for 7 days. If you weren't expecting it, you can ignore this email.</p>
					    <hr style="border: none; border-top: 1px solid #f1f5f9; margin: 24px 0;">
					    <p style="color: #94a3b8; font-size: 12px; margin: 0;">Utessa &bull; Healthcare practice operations</p>
					  </div>
					</body></html>
					""".formatted(practice, inviter, role, href);
			helper.setText(inviterName + " invited you to join " + practiceName + " on Utessa as " + roleLabel
					+ ".\n\nAccept the invite: " + link + "\n\nThis link works for 7 days.", html);
			mailSender.send(message);
			log.info("Sent invite email to {}", toEmail);
		} catch (Exception ex) {
			log.error("Failed to send invite email to {}: {}", toEmail, ex.getMessage());
		}
	}
}
