package com.crm.crm_backend.marketing.application;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.marketing.domain.MktKeywordEvent;
import com.crm.crm_backend.marketing.domain.MktSend;
import com.crm.crm_backend.marketing.domain.MktSettings;
import com.crm.crm_backend.marketing.infrastructure.MktKeywordEventRepository;
import com.crm.crm_backend.marketing.infrastructure.MktSendRepository;

/**
 * Reads incoming texts for opt-out, opt-in and help words. Opt-outs follow the 2024 FCC rule: any
 * of the common words (STOP, QUIT, END, REVOKE, OPT OUT, CANCEL, UNSUBSCRIBE…) stops all texts at
 * once, for every purpose. One short confirmation is sent back.
 */
@Service
public class KeywordService {

	private static final Logger log = LoggerFactory.getLogger(KeywordService.class);

	static final Set<String> OPT_OUT = Set.of("STOP", "STOPALL", "STOP ALL", "UNSUBSCRIBE", "CANCEL", "END", "QUIT", "REVOKE",
			"OPT OUT", "OPTOUT", "OPT-OUT", "STOP PLEASE", "PLEASE STOP", "REMOVE", "REMOVE ME", "DO NOT TEXT", "DONT TEXT", "DON'T TEXT");
	static final Set<String> OPT_IN = Set.of("START", "UNSTOP", "SUBSCRIBE", "RESUME");
	static final Set<String> HELP = Set.of("HELP", "INFO");

	private final NamedParameterJdbcTemplate jdbc;
	private final MktKeywordEventRepository events;
	private final MktSendRepository sends;
	private final PatientRepository patients;
	private final ConsentService consent;
	private final SmsGateway sms;
	private final Dispatcher dispatcher;
	private final MktSupport support;
	private final com.crm.crm_backend.crm.application.VisitCancelReplies cancelReplies;

	public KeywordService(NamedParameterJdbcTemplate jdbc, MktKeywordEventRepository events, MktSendRepository sends,
			PatientRepository patients, ConsentService consent, SmsGateway sms, Dispatcher dispatcher, MktSupport support,
			com.crm.crm_backend.crm.application.VisitCancelReplies cancelReplies) {
		this.cancelReplies = cancelReplies;
		this.jdbc = jdbc;
		this.events = events;
		this.sends = sends;
		this.patients = patients;
		this.consent = consent;
		this.sms = sms;
		this.dispatcher = dispatcher;
		this.support = support;
	}

	/** OPT_OUT, OPT_IN, HELP or null. */
	public static String classify(String body) {
		if (body == null) {
			return null;
		}
		String t = classifyWord(body);
		if (OPT_OUT.contains(t)) {
			return "OPT_OUT";
		}
		if (OPT_IN.contains(t)) {
			return "OPT_IN";
		}
		if (HELP.contains(t)) {
			return "HELP";
		}
		return null;
	}

	private static String classifyWord(String body) {
		return body.trim().toUpperCase(Locale.ROOT).replaceAll("[.!?,\"]+$", "").replaceAll("\\s+", " ").trim();
	}

	/** Handles incoming texts from the last 3 days that were not looked at yet. */
	@Transactional
	public int processInbound() {
		List<Map<String, Object>> rows = jdbc.queryForList("""
				SELECT m.id, m.organization_id, m.phone, m.body FROM crm_messages m
				WHERE m.direction = 'IN' AND m.created_at > now() - interval '3 days'
				  AND NOT EXISTS (SELECT 1 FROM mkt_keyword_events e WHERE e.message_id = m.id)
				ORDER BY m.created_at LIMIT 500
				""", new MapSqlParameterSource());
		int handled = 0;
		for (Map<String, Object> r : rows) {
			UUID id = (UUID) r.get("id");
			UUID org = (UUID) r.get("organization_id");
			String phone = (String) r.get("phone");
			String kind = classify((String) r.get("body"));
			try {
				handle(org, id, phone, (String) r.get("body"), kind);
				handled += kind == null ? 0 : 1;
			} catch (RuntimeException e) {
				log.warn("Marketing keyword handling failed for message {}: {}", id, e.getMessage());
			}
		}
		return handled;
	}

	void handle(UUID org, UUID messageId, String phone, String body, String kind) {
		MktKeywordEvent e = new MktKeywordEvent();
		e.setOrganizationId(org);
		e.setMessageId(messageId);
		e.setPhone(phone);
		e.setKeyword(kind == null ? null : MktSupport.truncate(body.trim().toUpperCase(Locale.ROOT), 20));
		e.setAction(kind == null ? "NONE" : kind);
		events.save(e);
		String contact = MktSupport.normalizePhone(phone);
		if (kind == null || contact == null) {
			return;
		}
		MktSettings s = support.settings(org);
		String practice = dispatcher.practiceName(org, s);
		switch (kind) {
			case "OPT_OUT" -> {
				consent.suppress(org, null, "SMS", contact, "ALL", "Replied " + e.getKeyword(), "SMS_KEYWORD", null);
				consent.revokeFor(org, "SMS", contact, Set.of("CARE", "MARKETING"), "SMS_KEYWORD", "Replied " + e.getKeyword());
				if ("CANCEL".equals(classifyWord(body))) {
					cancelReplies.callBeforeVisit(org, contact);
				}
				reply(org, phone, contact, practice + ": You are unsubscribed and will get no more texts from us. Reply START to get texts again.");
			}
			case "OPT_IN" -> {
				consent.unsuppress(org, "SMS", contact, "Replied " + e.getKeyword());
				consent.grantFor(org, "SMS", contact, "CARE", "SMS_KEYWORD", "Replied " + e.getKeyword() + " to resume texts",
						"Replied " + e.getKeyword());
				reply(org, phone, contact, practice + ": You will get texts from us again. Reply STOP to opt out.");
			}
			default -> {
				String help = MktSupport.clean(s.getSmsHelpText()) != null ? s.getSmsHelpText().trim()
						: practice + ": For help, call our office. Reply STOP to opt out. Msg & data rates may apply.";
				reply(org, phone, contact, help);
			}
		}
	}

	/** One confirmation text, logged as a system send. Allowed after an opt-out (one-time confirmation). */
	private void reply(UUID org, String phone, String contact, String text) {
		List<Patient> found = patients.findByPhone(org, contact);
		Patient p = found.isEmpty() ? null : found.get(0);
		MktSend send = new MktSend();
		send.setOrganizationId(org);
		send.setSourceType("SYSTEM");
		send.setPatientId(p == null ? null : p.getId());
		send.setChannel("SMS");
		send.setPurpose("CARE");
		send.setContact(contact);
		send.setToken(MktSupport.token());
		send.setBody(text);
		SmsGateway.Result r = sms.send(org, p == null ? null : p.getId(), p == null ? null : p.getFullName(), phone, text, null);
		send.setStatus(r.status());
		send.setError(MktSupport.truncate(r.error(), 480));
		send.setPhoneMessageId(r.phoneMessageId());
		send.setSentAt("FAILED".equals(r.status()) ? null : Instant.now());
		sends.save(send);
	}
}
