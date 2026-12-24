package com.crm.crm_backend.marketing.application;

import java.security.SecureRandom;
import java.time.ZoneId;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.marketing.domain.MktAudit;
import com.crm.crm_backend.marketing.domain.MktSettings;
import com.crm.crm_backend.marketing.infrastructure.MktAuditRepository;
import com.crm.crm_backend.marketing.infrastructure.MktSettingsRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.shared.tenant.TenantContext;

/** Shared Marketing helpers: permissions, settings, audit trail, tokens and contact formats. */
@Component
public class MktSupport {

	/** Campaigns, audiences, templates, consent and automations. */
	public static final String CAMPAIGNS = "email";
	public static final String REVIEWS = "reviews";
	public static final String LEADS = "leads";
	public static final String CMS = "cms";
	public static final String SOCIAL = "social";
	/** Marketing settings, opt-out overrides, deletes and the audit trail. */
	public static final String ADMIN = "mktadmin";

	public static final String[] ANY = { CAMPAIGNS, REVIEWS, LEADS, CMS, SOCIAL, ADMIN };

	private static final SecureRandom RANDOM = new SecureRandom();

	private final MktSettingsRepository settingsRepo;
	private final MktAuditRepository auditRepo;
	private final UserRepository users;
	private final com.crm.crm_backend.billing.application.EntitlementService entitlements;

	public MktSupport(MktSettingsRepository settingsRepo, MktAuditRepository auditRepo, UserRepository users,
			com.crm.crm_backend.billing.application.EntitlementService entitlements) {
		this.entitlements = entitlements;
		this.settingsRepo = settingsRepo;
		this.auditRepo = auditRepo;
		this.users = users;
	}

	/** For background jobs: is Marketing part of the practice's plan now? */
	public boolean moduleOn(UUID org) {
		return entitlements.works(org, com.crm.crm_backend.billing.domain.BillingModule.MARKETING);
	}

	/* ── Access ─────────────────────────────────────────────────────── */

	public void require(UserPrincipal p, String perm) {
		RoleGuard.requireOrgAccess(p, perm);
	}

	public void requireAny(UserPrincipal p, String... perms) {
		RoleGuard.requireAny(p, perms);
	}

	public boolean has(UserPrincipal p, String perm) {
		return RoleGuard.has(p, perm);
	}

	public UUID orgId() {
		return TenantContext.requireOrganizationId();
	}

	public String actorName(UserPrincipal p) {
		if (p == null) {
			return "System";
		}
		return users.findById(p.userId()).map(User::getFullName).orElse(p.email());
	}

	/* ── Settings ───────────────────────────────────────────────────── */

	public MktSettings settings(UUID orgId) {
		return settingsRepo.findById(orgId).orElseGet(() -> {
			MktSettings s = new MktSettings();
			s.setOrganizationId(orgId);
			return s;
		});
	}

	public MktSettings saveSettings(MktSettings s) {
		return settingsRepo.save(s);
	}

	public ZoneId practiceZone(MktSettings s) {
		try {
			return ZoneId.of(s.getTimezone());
		} catch (Exception e) {
			return ZoneId.of("America/New_York");
		}
	}

	/* ── Audit ──────────────────────────────────────────────────────── */

	public void audit(UUID orgId, UserPrincipal actor, String action, String entityType, UUID entityId, UUID patientId, String detail) {
		MktAudit a = new MktAudit();
		a.setOrganizationId(orgId);
		a.setAction(action);
		a.setEntityType(entityType);
		a.setEntityId(entityId);
		a.setPatientId(patientId);
		a.setDetail(detail);
		a.setActorUserId(actor == null ? null : actor.userId());
		a.setActorName(actor == null ? "System" : actorName(actor));
		auditRepo.save(a);
	}

	public void auditSystem(UUID orgId, String action, String entityType, UUID entityId, UUID patientId, String detail) {
		audit(orgId, null, action, entityType, entityId, patientId, detail);
	}

	/* ── Small helpers ──────────────────────────────────────────────── */

	public static String token() {
		byte[] b = new byte[24];
		RANDOM.nextBytes(b);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
	}

	public static String clean(String s) {
		if (s == null) {
			return null;
		}
		String t = s.trim();
		return t.isEmpty() ? null : t;
	}

	public static String truncate(String s, int max) {
		return s == null || s.length() <= max ? s : s.substring(0, max);
	}

	/** Last 10 digits, so "+1 (555) 010-2000" and "5550102000" match. */
	public static String normalizePhone(String phone) {
		if (phone == null) {
			return null;
		}
		String digits = phone.replaceAll("[^0-9]", "");
		if (digits.length() < 10) {
			return null;
		}
		return digits.substring(digits.length() - 10);
	}

	public static String normalizeEmail(String email) {
		String e = clean(email);
		if (e == null || !e.contains("@")) {
			return null;
		}
		return e.toLowerCase(Locale.ROOT);
	}

	public static String normalizeContact(String channel, String contact) {
		return "EMAIL".equals(channel) ? normalizeEmail(contact) : normalizePhone(contact);
	}

	public static String oneOf(String value, String field, String... allowed) {
		if (value != null) {
			for (String a : allowed) {
				if (a.equalsIgnoreCase(value.trim())) {
					return a;
				}
			}
		}
		throw ApiException.badRequest(field + " must be one of: " + String.join(", ", allowed) + ".");
	}

	/** Main time zone of a US state, so quiet hours follow the patient's local time. */
	private static final Map<String, String> STATE_ZONES = Map.ofEntries(
			Map.entry("CT", "America/New_York"), Map.entry("DE", "America/New_York"), Map.entry("DC", "America/New_York"),
			Map.entry("FL", "America/New_York"), Map.entry("GA", "America/New_York"), Map.entry("IN", "America/Indiana/Indianapolis"),
			Map.entry("KY", "America/New_York"), Map.entry("ME", "America/New_York"), Map.entry("MD", "America/New_York"),
			Map.entry("MA", "America/New_York"), Map.entry("MI", "America/Detroit"), Map.entry("NH", "America/New_York"),
			Map.entry("NJ", "America/New_York"), Map.entry("NY", "America/New_York"), Map.entry("NC", "America/New_York"),
			Map.entry("OH", "America/New_York"), Map.entry("PA", "America/New_York"), Map.entry("RI", "America/New_York"),
			Map.entry("SC", "America/New_York"), Map.entry("VT", "America/New_York"), Map.entry("VA", "America/New_York"),
			Map.entry("WV", "America/New_York"), Map.entry("AL", "America/Chicago"), Map.entry("AR", "America/Chicago"),
			Map.entry("IL", "America/Chicago"), Map.entry("IA", "America/Chicago"), Map.entry("KS", "America/Chicago"),
			Map.entry("LA", "America/Chicago"), Map.entry("MN", "America/Chicago"), Map.entry("MS", "America/Chicago"),
			Map.entry("MO", "America/Chicago"), Map.entry("NE", "America/Chicago"), Map.entry("ND", "America/Chicago"),
			Map.entry("OK", "America/Chicago"), Map.entry("SD", "America/Chicago"), Map.entry("TN", "America/Chicago"),
			Map.entry("TX", "America/Chicago"), Map.entry("WI", "America/Chicago"), Map.entry("AZ", "America/Phoenix"),
			Map.entry("CO", "America/Denver"), Map.entry("ID", "America/Boise"), Map.entry("MT", "America/Denver"),
			Map.entry("NM", "America/Denver"), Map.entry("UT", "America/Denver"), Map.entry("WY", "America/Denver"),
			Map.entry("CA", "America/Los_Angeles"), Map.entry("NV", "America/Los_Angeles"), Map.entry("OR", "America/Los_Angeles"),
			Map.entry("WA", "America/Los_Angeles"), Map.entry("AK", "America/Anchorage"), Map.entry("HI", "Pacific/Honolulu"),
			Map.entry("PR", "America/Puerto_Rico"));

	public ZoneId zoneFor(String state, MktSettings s) {
		String st = clean(state);
		if (st != null && STATE_ZONES.containsKey(st.toUpperCase(Locale.ROOT))) {
			return ZoneId.of(STATE_ZONES.get(st.toUpperCase(Locale.ROOT)));
		}
		return practiceZone(s);
	}
}
