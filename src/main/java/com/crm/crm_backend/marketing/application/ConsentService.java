package com.crm.crm_backend.marketing.application;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ConsentChange;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ConsentRow;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ConsentView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.PatientConsent;
import com.crm.crm_backend.marketing.api.dto.MktDtos.SuppressionBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.SuppressionView;
import com.crm.crm_backend.marketing.domain.MktConsent;
import com.crm.crm_backend.marketing.domain.MktSuppression;
import com.crm.crm_backend.marketing.infrastructure.MktConsentRepository;
import com.crm.crm_backend.marketing.infrastructure.MktSuppressionRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Consent per patient, channel (text, email, call) and purpose (care or marketing), with full
 * history, plus the do-not-send list. Also decides who may get a message, and why not.
 */
@Service
public class ConsentService {

	/** Sources that count as the patient's own written agreement (TCPA written consent, HIPAA authorization). */
	public static final Set<String> WRITTEN_SOURCES = Set.of("PAPER_FORM", "WEB_FORM", "PATIENT", "SMS_KEYWORD", "EMAIL_LINK");
	public static final Set<String> SOURCES = Set.of("STAFF", "PAPER_FORM", "WEB_FORM", "PATIENT", "SMS_KEYWORD", "EMAIL_LINK");

	private final MktConsentRepository consents;
	private final MktSuppressionRepository suppressions;
	private final PatientRepository patients;
	private final MktSupport support;

	public ConsentService(MktConsentRepository consents, MktSuppressionRepository suppressions, PatientRepository patients,
			MktSupport support) {
		this.consents = consents;
		this.suppressions = suppressions;
		this.patients = patients;
		this.support = support;
	}

	/* ── Who may get a message ───────────────────────────────────────── */

	/** Everything needed to decide eligibility for many patients at once. */
	public final class Gate {
		private final Map<String, String> latest = new HashMap<>();
		private final Map<String, MktSuppression> blocked = new HashMap<>();

		Gate(UUID orgId, Collection<UUID> patientIds) {
			List<MktConsent> rows = patientIds == null ? consents.latestAll(orgId)
					: patientIds.isEmpty() ? List.of() : consents.latestFor(orgId, patientIds);
			for (MktConsent c : rows) {
				latest.put(key(c.getPatientId(), c.getChannel(), c.getPurpose()), c.getStatus());
			}
			for (MktSuppression s : suppressions.findByOrganizationId(orgId)) {
				blocked.put(s.getChannel() + "|" + s.getContact(), s);
			}
		}

		public String consent(UUID patientId, String channel, String purpose) {
			return latest.get(key(patientId, channel, purpose));
		}

		public MktSuppression suppression(String channel, String contact) {
			return contact == null ? null : blocked.get(channel + "|" + contact);
		}

		/** The contact (normalized) for the channel, or null when missing. */
		public String contact(Patient p, String channel) {
			return "EMAIL".equals(channel) ? MktSupport.normalizeEmail(p.getEmail()) : MktSupport.normalizePhone(p.getPhone());
		}

		/** Null when the message may go out; otherwise the plain reason it may not. */
		public String reason(Patient p, String channel, String purpose) {
			boolean sms = "SMS".equals(channel);
			if (p.isDoNotContact()) {
				return "Do not contact is set on the record";
			}
			String contact = contact(p, channel);
			if (contact == null) {
				return sms ? "No mobile number" : "No email address";
			}
			MktSuppression s = suppression(channel, contact);
			if (s != null && ("ALL".equals(s.getScope()) || "MARKETING".equals(purpose))) {
				return sms ? "Opted out of texts (" + s.getReason() + ")" : "Unsubscribed (" + s.getReason() + ")";
			}
			String mine = consent(p.getId(), channel, purpose);
			if ("MARKETING".equals(purpose)) {
				if ("REVOKED".equals(mine)) {
					return "Withdrew marketing consent";
				}
				if (!"GRANTED".equals(mine)) {
					return sms ? "No written consent for marketing texts" : "No marketing consent for email";
				}
				return null;
			}
			if ("REVOKED".equals(mine)) {
				return sms ? "Withdrew consent to texts" : "Withdrew consent to email";
			}
			boolean crm = sms ? p.isConsentSms() : p.isConsentEmail();
			if (!crm && !"GRANTED".equals(mine)) {
				return sms ? "No text consent on the patient record" : "No email consent on the patient record";
			}
			return null;
		}

		private static String key(UUID patientId, String channel, String purpose) {
			return patientId + "|" + channel + "|" + purpose;
		}
	}

	public Gate gate(UUID orgId, Collection<UUID> patientIds) {
		return new Gate(orgId, patientIds);
	}

	/* ── Consent list and history ────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<ConsentRow> list(UserPrincipal p, String q) {
		support.requireAny(p, MktSupport.CAMPAIGNS, MktSupport.ADMIN);
		UUID org = support.orgId();
		String needle = MktSupport.clean(q) == null ? null : q.trim().toLowerCase(Locale.ROOT);
		String digits = needle == null ? "" : needle.replaceAll("[^0-9]", "");
		List<Patient> all = patients.findByOrganizationIdOrderByCreatedAtDesc(org).stream()
				.filter(x -> needle == null || x.getFullName().toLowerCase(Locale.ROOT).contains(needle)
						|| (x.getEmail() != null && x.getEmail().toLowerCase(Locale.ROOT).contains(needle))
						|| (digits.length() >= 3 && x.getPhoneNormalized() != null && x.getPhoneNormalized().contains(digits)))
				.limit(1000)
				.toList();
		Gate g = gate(org, all.stream().map(Patient::getId).toList());
		return all.stream().map(x -> row(x, g)).toList();
	}

	private ConsentRow row(Patient x, Gate g) {
		return new ConsentRow(x.getId(), x.getFullName(), x.getLifecycleStage().name(), x.getPhone(), x.getEmail(),
				x.isDoNotContact(),
				state(g, x, "SMS", "CARE"), state(g, x, "SMS", "MARKETING"),
				state(g, x, "EMAIL", "CARE"), state(g, x, "EMAIL", "MARKETING"));
	}

	/** YES, NO, REVOKED or OPTED_OUT for display. */
	private String state(Gate g, Patient x, String channel, String purpose) {
		String contact = g.contact(x, channel);
		MktSuppression s = g.suppression(channel, contact);
		if (s != null && ("ALL".equals(s.getScope()) || "MARKETING".equals(purpose))) {
			return "OPTED_OUT";
		}
		String c = g.consent(x.getId(), channel, purpose);
		if (c != null) {
			return "GRANTED".equals(c) ? "YES" : "REVOKED";
		}
		if ("CARE".equals(purpose)) {
			return ("SMS".equals(channel) ? x.isConsentSms() : x.isConsentEmail()) ? "YES" : "NO";
		}
		return "NO";
	}

	@Transactional(readOnly = true)
	public PatientConsent forPatient(UserPrincipal p, UUID patientId) {
		support.requireAny(p, MktSupport.CAMPAIGNS, MktSupport.ADMIN);
		UUID org = support.orgId();
		Patient x = patient(org, patientId);
		Gate g = gate(org, List.of(x.getId()));
		List<ConsentView> history = consents.findByOrganizationIdAndPatientIdOrderByCreatedAtDesc(org, patientId).stream()
				.map(ConsentService::view).toList();
		return new PatientConsent(row(x, g), history,
				g.reason(x, "SMS", "CARE"), g.reason(x, "SMS", "MARKETING"),
				g.reason(x, "EMAIL", "CARE"), g.reason(x, "EMAIL", "MARKETING"));
	}

	static ConsentView view(MktConsent c) {
		return new ConsentView(c.getId(), c.getChannel(), c.getPurpose(), c.getStatus(), c.getSource(), c.getContact(),
				c.getWording(), c.getEvidence(), c.getRecordedByName(), c.getCreatedAt());
	}

	@Transactional
	public PatientConsent record(UserPrincipal p, UUID patientId, ConsentChange body) {
		support.requireAny(p, MktSupport.CAMPAIGNS, MktSupport.ADMIN);
		UUID org = support.orgId();
		Patient x = patient(org, patientId);
		String channel = MktSupport.oneOf(body.channel(), "Channel", "SMS", "EMAIL", "CALL");
		String purpose = MktSupport.oneOf(body.purpose(), "Purpose", "CARE", "MARKETING");
		String status = MktSupport.oneOf(body.status(), "Status", "GRANTED", "REVOKED");
		String source = MktSupport.oneOf(body.source() == null ? "STAFF" : body.source(), "Source", SOURCES.toArray(String[]::new));
		if ("CALL".equals(channel) && "MARKETING".equals(purpose)) {
			throw ApiException.badRequest("Marketing calls are not supported. Record call consent as Care.");
		}
		String wording = MktSupport.clean(body.wording());
		String evidence = MktSupport.clean(body.evidence());
		if ("GRANTED".equals(status) && "MARKETING".equals(purpose)) {
			if (!WRITTEN_SOURCES.contains(source)) {
				throw ApiException.badRequest("Marketing consent must be in writing from the patient (signed form, web form or the patient's own reply). A verbal OK taken by staff is not enough.");
			}
			if (wording == null) {
				throw ApiException.badRequest("Add the exact words the patient agreed to.");
			}
			if (evidence == null) {
				throw ApiException.badRequest("Say where the proof is kept (for example: signed intake form, scanned on 3/2).");
			}
		}
		String contact = "SMS".equals(channel) || "CALL".equals(channel) ? MktSupport.normalizePhone(x.getPhone())
				: MktSupport.normalizeEmail(x.getEmail());
		if ("GRANTED".equals(status) && !"CALL".equals(channel) && contact != null) {
			MktSuppression s = suppressions.findByOrganizationIdAndChannelAndContact(org, channel, contact).orElse(null);
			if (s != null) {
				if (!WRITTEN_SOURCES.contains(source)) {
					throw ApiException.conflict("This " + ("SMS".equals(channel) ? "number opted out" : "email unsubscribed")
							+ ". Only the patient can opt back in (in writing, or by replying START).");
				}
				suppressions.delete(s);
				support.audit(org, p, "OPT_OUT_REMOVED", "SUPPRESSION", s.getId(), x.getId(),
						channel + " " + mask(contact) + ": patient opted back in (" + source + ")");
			}
		}
		add(org, p, x, channel, purpose, status, source, contact, wording, evidence);
		return forPatient(p, patientId);
	}

	/** Appends a consent row, keeps the CRM yes/no fields in step, and audits it. */
	void add(UUID org, UserPrincipal actor, Patient x, String channel, String purpose, String status, String source,
			String contact, String wording, String evidence) {
		MktConsent c = new MktConsent();
		c.setOrganizationId(org);
		c.setPatientId(x.getId());
		c.setChannel(channel);
		c.setPurpose(purpose);
		c.setStatus(status);
		c.setSource(source);
		c.setContact(contact);
		c.setWording(wording);
		c.setEvidence(evidence);
		c.setRecordedBy(actor == null ? null : actor.userId());
		c.setRecordedByName(actor == null ? "System" : support.actorName(actor));
		consents.save(c);
		boolean on = "GRANTED".equals(status);
		boolean changed = false;
		if ("CARE".equals(purpose) || !on) {
			// Withdrawing marketing consent leaves care messages alone; withdrawing care consent stops both.
			if ("CARE".equals(purpose)) {
				switch (channel) {
					case "SMS" -> {
						changed = x.isConsentSms() != on;
						x.setConsentSms(on);
						if (!on) {
							x.setSmsReminders(false);
						}
					}
					case "EMAIL" -> {
						changed = x.isConsentEmail() != on;
						x.setConsentEmail(on);
					}
					default -> {
						changed = x.isConsentCall() != on;
						x.setConsentCall(on);
					}
				}
			}
		}
		if (changed || "CARE".equals(purpose)) {
			patients.save(x);
		}
		support.audit(org, actor, "CONSENT_" + status, "PATIENT", x.getId(), x.getId(),
				label(channel) + " / " + purpose.toLowerCase(Locale.ROOT) + " via " + source.toLowerCase(Locale.ROOT).replace('_', ' ')
						+ (evidence == null ? "" : " — " + evidence));
	}

	/* ── Do-not-send list ────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<SuppressionView> suppressions(UserPrincipal p) {
		support.requireAny(p, MktSupport.CAMPAIGNS, MktSupport.ADMIN);
		return suppressions.findByOrganizationIdOrderByCreatedAtDesc(support.orgId()).stream().map(ConsentService::view).toList();
	}

	static SuppressionView view(MktSuppression s) {
		return new SuppressionView(s.getId(), s.getChannel(), s.getContact(), s.getScope(), s.getReason(), s.getSource(),
				s.getPatientId(), s.getCreatedByName(), s.getCreatedAt());
	}

	@Transactional
	public SuppressionView addSuppression(UserPrincipal p, SuppressionBody body) {
		support.requireAny(p, MktSupport.CAMPAIGNS, MktSupport.ADMIN);
		UUID org = support.orgId();
		String channel = MktSupport.oneOf(body.channel(), "Channel", "SMS", "EMAIL");
		String contact = MktSupport.normalizeContact(channel, body.contact());
		if (contact == null) {
			throw ApiException.badRequest("SMS".equals(channel) ? "Enter a 10-digit phone number." : "Enter a valid email address.");
		}
		String reason = MktSupport.clean(body.reason()) == null ? "Asked not to be contacted" : body.reason().trim();
		MktSuppression s = suppress(org, p, channel, contact, "ALL", MktSupport.truncate(reason, 250), "STAFF", null);
		return view(s);
	}

	@Transactional
	public void removeSuppression(UserPrincipal p, UUID id, String reason) {
		support.require(p, MktSupport.ADMIN);
		UUID org = support.orgId();
		MktSuppression s = suppressions.findByIdAndOrganizationId(id, org)
				.orElseThrow(() -> ApiException.notFound("Opt-out not found."));
		if (MktSupport.clean(reason) == null) {
			throw ApiException.badRequest("Say why this opt-out is being removed (for example: patient asked in writing on 3/2).");
		}
		suppressions.delete(s);
		support.audit(org, p, "OPT_OUT_REMOVED", "SUPPRESSION", s.getId(), s.getPatientId(),
				s.getChannel() + " " + mask(s.getContact()) + ": " + reason.trim());
	}

	/** Adds (or widens) an opt-out for a contact; links matching patients. */
	MktSuppression suppress(UUID org, UserPrincipal actor, String channel, String contact, String scope, String reason,
			String source, UUID patientId) {
		MktSuppression s = suppressions.findByOrganizationIdAndChannelAndContact(org, channel, contact).orElse(null);
		if (s == null) {
			s = new MktSuppression();
			s.setOrganizationId(org);
			s.setChannel(channel);
			s.setContact(contact);
			s.setScope(scope);
		} else if ("ALL".equals(scope)) {
			s.setScope("ALL");
		}
		s.setReason(reason);
		s.setSource(source);
		if (patientId == null) {
			List<Patient> found = "SMS".equals(channel) ? patients.findByPhone(org, contact) : patients.findByEmail(org, contact);
			patientId = found.isEmpty() ? null : found.get(0).getId();
		}
		s.setPatientId(patientId);
		s.setCreatedBy(actor == null ? null : actor.userId());
		s.setCreatedByName(actor == null ? "Patient" : support.actorName(actor));
		s = suppressions.save(s);
		support.audit(org, actor, "OPT_OUT", "SUPPRESSION", s.getId(), patientId,
				label(channel) + " " + mask(contact) + " (" + scope.toLowerCase(Locale.ROOT) + "): " + reason);
		return s;
	}

	/** Removes an opt-out the patient created themself (START reply, resubscribe link). */
	boolean unsuppress(UUID org, String channel, String contact, String why) {
		MktSuppression s = suppressions.findByOrganizationIdAndChannelAndContact(org, channel, contact).orElse(null);
		if (s == null) {
			return false;
		}
		suppressions.delete(s);
		support.auditSystem(org, "OPT_OUT_REMOVED", "SUPPRESSION", s.getId(), s.getPatientId(), label(channel) + " " + mask(contact) + ": " + why);
		return true;
	}

	/** Revokes consent for every patient with this contact (used by STOP replies and unsubscribe links). */
	void revokeFor(UUID org, String channel, String contact, Set<String> purposes, String source, String evidence) {
		List<Patient> found = "SMS".equals(channel) ? patients.findByPhone(org, contact) : patients.findByEmail(org, contact);
		for (Patient x : found) {
			for (String purpose : purposes) {
				add(org, null, x, channel, purpose, "REVOKED", source, contact, null, evidence);
			}
		}
	}

	void grantFor(UUID org, String channel, String contact, String purpose, String source, String wording, String evidence) {
		List<Patient> found = "SMS".equals(channel) ? patients.findByPhone(org, contact) : patients.findByEmail(org, contact);
		for (Patient x : found) {
			add(org, null, x, channel, purpose, "GRANTED", source, contact, wording, evidence);
		}
	}

	/* ── helpers ─────────────────────────────────────────────────────── */

	Patient patient(UUID org, UUID id) {
		return patients.findById(id).filter(x -> org.equals(x.getOrganizationId()))
				.orElseThrow(() -> ApiException.notFound("Patient not found."));
	}

	static String label(String channel) {
		return switch (channel) {
			case "SMS" -> "Texts";
			case "EMAIL" -> "Email";
			default -> "Calls";
		};
	}

	/** Shows only enough of a phone or email to recognise it. */
	public static String mask(String contact) {
		if (contact == null) {
			return "";
		}
		if (contact.contains("@")) {
			int at = contact.indexOf('@');
			return (at <= 1 ? contact.substring(0, Math.min(1, at)) : contact.charAt(0) + "***") + contact.substring(at);
		}
		return contact.length() >= 4 ? "***-***-" + contact.substring(contact.length() - 4) : "****";
	}

	static Map<UUID, Patient> byId(Collection<Patient> list) {
		return list.stream().collect(Collectors.toMap(Patient::getId, x -> x, (a, b) -> a));
	}

	static List<String> reasons(List<String> in) {
		return new ArrayList<>(in);
	}

	static Instant now() {
		return Instant.now();
	}
}
