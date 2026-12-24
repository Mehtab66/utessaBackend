package com.crm.crm_backend.marketing.application;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.util.HtmlUtils;

import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.marketing.domain.MktSend;
import com.crm.crm_backend.marketing.domain.MktSettings;
import com.crm.crm_backend.marketing.infrastructure.MktSendRepository;
import com.crm.crm_backend.organization.infrastructure.OrganizationRepository;

/**
 * The one way marketing messages leave Utessa. For each person it checks consent and opt-outs,
 * waits out quiet hours for texts, fills merge fields, adds the opt-out footer and sends.
 */
@Service
public class Dispatcher {

	private final MktSendRepository sends;
	private final PatientRepository patients;
	private final OrganizationRepository organizations;
	private final ConsentService consent;
	private final SmsGateway sms;
	private final MailGateway mail;
	private final MktLinks links;
	private final MktSupport support;

	public Dispatcher(MktSendRepository sends, PatientRepository patients, OrganizationRepository organizations,
			ConsentService consent, SmsGateway sms, MailGateway mail, MktLinks links, MktSupport support) {
		this.sends = sends;
		this.patients = patients;
		this.organizations = organizations;
		this.consent = consent;
		this.sms = sms;
		this.mail = mail;
		this.links = links;
		this.support = support;
	}

	/** What to send, shared by every recipient of one batch. */
	public record Message(String sourceType, UUID sourceId, String channel, String purpose, String subject, String body,
			UUID senderUserId) {
	}

	public String practiceName(UUID org, MktSettings s) {
		if (s != null && MktSupport.clean(s.getSenderName()) != null) {
			return s.getSenderName().trim();
		}
		return organizations.findById(org).map(o -> o.getName()).orElse("Your care team");
	}

	/** Things that stop any message going out (CAN-SPAM address for email). */
	public List<String> blockers(MktSettings s, String channel) {
		if ("EMAIL".equals(channel) && s.addressLine() == null) {
			return List.of("Add the practice's mailing address in Marketing settings. The law (CAN-SPAM) requires it in every email.");
		}
		return List.of();
	}

	/** Null when the person can get it now, "WAIT" when quiet hours apply, else the skip reason. */
	public String decide(ConsentService.Gate gate, Patient p, Message m, MktSettings s, Instant now) {
		String reason = gate.reason(p, m.channel(), m.purpose());
		if (reason != null) {
			return reason;
		}
		return nextAllowed(p, m.channel(), s, now) != null ? "WAIT" : null;
	}

	/** For texts outside quiet hours: the time they may go out; null when now is fine. */
	public Instant nextAllowed(Patient p, String channel, MktSettings s, Instant now) {
		if (!"SMS".equals(channel)) {
			return null;
		}
		ZoneId zone = support.zoneFor(p.getState(), s);
		ZonedDateTime local = now.atZone(zone);
		int h = local.getHour();
		if (h >= s.getQuietStartHour() && h < s.getQuietEndHour()) {
			return null;
		}
		ZonedDateTime next = local.withHour(s.getQuietStartHour()).withMinute(0).withSecond(0).withNano(0);
		if (!next.isAfter(local)) {
			next = next.plusDays(1);
		}
		return next.toInstant();
	}

	/**
	 * Creates the send row for one person and sends it now when allowed. {@code seen} holds contacts
	 * already in this batch so nobody gets the same message twice.
	 */
	@Transactional
	public MktSend dispatch(UUID org, ConsentService.Gate gate, Patient p, Message m, MktSettings s, Set<String> seen,
			String reviewLink, String practiceName, Instant now) {
		MktSend send = new MktSend();
		send.setOrganizationId(org);
		send.setSourceType(m.sourceType());
		send.setSourceId(m.sourceId());
		send.setPatientId(p.getId());
		send.setChannel(m.channel());
		send.setPurpose(m.purpose());
		send.setToken(MktSupport.token());
		String contact = gate.contact(p, m.channel());
		send.setContact(contact);
		String reason = gate.reason(p, m.channel(), m.purpose());
		if (reason == null && seen != null && contact != null && !seen.add(contact)) {
			reason = "SMS".equals(m.channel()) ? "Same mobile number already gets this message" : "Same email already gets this message";
		}
		if (reason != null) {
			send.setStatus("SKIPPED");
			send.setSkipReason(MktSupport.truncate(reason, 250));
			return sends.save(send);
		}
		String first = MktSupport.clean(p.getPreferredName()) != null ? p.getPreferredName().trim()
				: MktSupport.clean(p.getFirstName()) != null ? p.getFirstName().trim() : p.getFullName().split(" ")[0];
		String link = reviewLink == null ? null : reviewLink;
		send.setSubject(MktSupport.truncate(ContentCheck.render(m.subject(), first, practiceName, link), 255));
		String text = ContentCheck.render(m.body(), first, practiceName, link);
		send.setBody("SMS".equals(m.channel()) ? ContentCheck.finishSms(text, practiceName) : text);
		Instant after = nextAllowed(p, m.channel(), s, now);
		if (after != null) {
			send.setStatus("DEFERRED");
			send.setSendAfter(after);
			send.setSkipReason("Waiting for quiet hours to end");
			return sends.save(send);
		}
		send = sends.save(send);
		deliver(send, p, s, practiceName, m.senderUserId());
		return send;
	}

	/** Sends a prepared message through the gateway and records the result. */
	@Transactional
	public void deliver(MktSend send, Patient p, MktSettings s, String practiceName, UUID senderUserId) {
		Instant now = Instant.now();
		if ("SMS".equals(send.getChannel())) {
			SmsGateway.Result r = sms.send(send.getOrganizationId(), p.getId(), p.getFullName(), p.getPhone(), send.getBody(), senderUserId);
			send.setPhoneMessageId(r.phoneMessageId());
			apply(send, r.status(), r.error(), now);
		} else {
			String html = emailHtml(send.getBody(), practiceName, s.addressLine(), links.prefs(send.getToken()));
			String text = send.getBody() + "\n\n--\n" + practiceName + (s.addressLine() == null ? "" : "\n" + s.addressLine())
					+ "\nUnsubscribe or change your choices: " + links.prefs(send.getToken());
			MailGateway.Result r = mail.send(p.getEmail(), practiceName, s.getReplyToEmail(), send.getSubject(), html, text,
					links.oneClick(send.getToken()));
			apply(send, r.status(), r.error(), now);
		}
		send.setSkipReason(null);
		sends.save(send);
	}

	private static void apply(MktSend send, String status, String error, Instant now) {
		send.setStatus(status);
		send.setError(MktSupport.truncate(error, 480));
		if (!"FAILED".equals(status)) {
			send.setSentAt(now);
		}
	}

	/** Texts held for quiet hours whose time has come: re-check consent (they may have opted out) and send. */
	@Transactional
	public int sendDue(Instant now) {
		int done = 0;
		for (MktSend send : sends.findTop500ByStatusAndSendAfterBeforeOrderBySendAfterAsc("DEFERRED", now)) {
			UUID org = send.getOrganizationId();
			Patient p = send.getPatientId() == null ? null : patients.findById(send.getPatientId()).orElse(null);
			if (p == null) {
				send.setStatus("SKIPPED");
				send.setSkipReason("Record was removed");
				sends.save(send);
				continue;
			}
			MktSettings s = support.settings(org);
			String reason = !support.moduleOn(org) ? "Marketing is not part of the plan"
					: consent.gate(org, List.of(p.getId())).reason(p, send.getChannel(), send.getPurpose());
			if (reason != null) {
				send.setStatus("SKIPPED");
				send.setSkipReason(MktSupport.truncate(reason, 250));
				sends.save(send);
				continue;
			}
			Instant after = nextAllowed(p, send.getChannel(), s, now);
			if (after != null) {
				send.setSendAfter(after);
				sends.save(send);
				continue;
			}
			deliver(send, p, s, practiceName(org, s), null);
			done++;
		}
		return done;
	}

	static String emailHtml(String body, String practice, String address, String prefsUrl) {
		String content = HtmlUtils.htmlEscape(body).replace("\n", "<br>");
		return """
				<!DOCTYPE html>
				<html><head><meta charset="utf-8"></head>
				<body style="font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background:#f7f8fb; padding:24px; margin:0;">
				  <div style="max-width:560px; margin:0 auto; background:#ffffff; border:1px solid #e5e7eb; border-radius:5px; padding:28px;">
				    <div style="color:#0f172a; font-size:15px; line-height:1.6;">%s</div>
				    <hr style="border:none; border-top:1px solid #f1f5f9; margin:24px 0;">
				    <p style="color:#64748b; font-size:12px; line-height:1.5; margin:0;">%s<br>%s<br>
				    <a href="%s" style="color:#64748b;">Unsubscribe or change your email choices</a></p>
				  </div>
				</body></html>
				""".formatted(content, HtmlUtils.htmlEscape(practice), HtmlUtils.htmlEscape(address == null ? "" : address),
				HtmlUtils.htmlEscape(prefsUrl));
	}
}
