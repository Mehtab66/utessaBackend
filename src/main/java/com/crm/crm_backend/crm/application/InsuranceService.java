package com.crm.crm_backend.crm.application;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.crm.api.dto.InsuranceDtos.Coverage;
import com.crm.crm_backend.crm.api.dto.InsuranceDtos.CoverageBody;
import com.crm.crm_backend.crm.api.dto.InsuranceDtos.Settings;
import com.crm.crm_backend.crm.api.dto.InsuranceDtos.SettingsBody;
import com.crm.crm_backend.crm.domain.ActivityType;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.domain.Referral;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.crm.infrastructure.ReferralRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * The insurance a patient has on file, first and second, and the practice's settings for checking it.
 * The first one keeps its name, plan, member ID and group on the patient record, as everywhere else in the app;
 * crm_patient_insurance adds the insurer's ID and whose insurance it is.
 */
@Service
public class InsuranceService {

	public static final String PRIMARY = "PRIMARY";
	public static final String SECONDARY = "SECONDARY";

	private final JdbcTemplate jdbc;
	private final CrmSupport support;
	private final PatientRepository patients;
	private final ReferralRepository referrals;
	private final AvailityAccounts accounts;

	public InsuranceService(JdbcTemplate jdbc, CrmSupport support, PatientRepository patients, ReferralRepository referrals, AvailityAccounts accounts) {
		this.jdbc = jdbc;
		this.support = support;
		this.patients = patients;
		this.referrals = referrals;
		this.accounts = accounts;
	}

	/** Whoever works with patients or referrals works with their insurance. */
	static void requireAccess(UserPrincipal p) {
		RoleGuard.requireAny(p, CrmSupport.PERM_CRM, "referrals");
	}

	// ── insurance on file ───────────────────────────────────────────────

	/** Null when there is none. {@code r}: an incoming referral fills what the patient record does not have yet. */
	Coverage coverage(Patient p, String rank, Referral r) {
		Coverage row = jdbc.query("SELECT * FROM crm_patient_insurance WHERE patient_id = ? AND organization_id = ? AND coverage_rank = ?",
				(rs, i) -> new Coverage(rs.getString("payer_name"), rs.getString("payer_id"), rs.getString("plan_name"), rs.getString("member_id"),
						rs.getString("group_number"), rs.getString("holder"), rs.getString("holder_first_name"), rs.getString("holder_last_name"),
						rs.getObject("holder_birth_date", LocalDate.class)),
				p.getId(), p.getOrganizationId(), rank).stream().findFirst().orElse(null);
		if (SECONDARY.equals(rank)) {
			return row;
		}
		String name = CrmSupport.clean(p.getInsurancePayer());
		String member = CrmSupport.clean(p.getInsuranceMemberId());
		if (r != null && !r.isOutbound() && (name == null || same(name, r.getInsurancePayer()))) {
			name = name == null ? CrmSupport.clean(r.getInsurancePayer()) : name;
			member = member == null ? CrmSupport.clean(r.getMemberId()) : member;
		}
		if (name == null) {
			return null;
		}
		// Changed on the patient form since: the saved insurer ID belongs to another insurer
		boolean fits = row != null && same(name, row.payerName());
		String id = fits && row.payerId() != null ? row.payerId() : knownId(p.getOrganizationId(), name);
		String holder = fits ? row.holder() : holderOf(p.getPolicyHolder());
		return new Coverage(name, id, p.getInsurancePlan(), member, p.getInsuranceGroup(), holder, fits ? row.holderFirstName() : null,
				fits ? row.holderLastName() : null, fits ? row.holderBirthDate() : null);
	}

	/** The practice chose this insurer from the list before, always the same one: no need to choose again. */
	private String knownId(UUID org, String name) {
		List<String> ids = jdbc.queryForList("SELECT DISTINCT payer_id FROM crm_patient_insurance WHERE organization_id = ? AND LOWER(payer_name) = LOWER(?) "
				+ "AND payer_id IS NOT NULL LIMIT 2", String.class, org, name);
		return ids.size() == 1 ? ids.get(0) : null;
	}

	private static String holderOf(String policyHolder) {
		return switch (policyHolder == null ? "" : policyHolder.trim()) {
			case "Spouse" -> "SPOUSE";
			case "Parent" -> "PARENT";
			case "Other" -> "OTHER";
			default -> "SELF";
		};
	}

	/** What is still needed to ask the insurer, in words for the screen. */
	List<String> missing(Patient p, Coverage c) {
		List<String> m = new ArrayList<>();
		if (c == null) {
			m.add("insurance company");
			return m;
		}
		if (!accounts.of(p.getOrganizationId()).live()) {
			return m; // the demo sends made-up details
		}
		if (c.payerId() == null) {
			m.add("insurance company from the list");
		}
		if (CrmSupport.clean(c.memberId()) == null) {
			m.add("member ID");
		}
		if (CrmSupport.clean(p.getLastName()) == null) {
			m.add("patient's last name");
		}
		if (p.getDateOfBirth() == null) {
			m.add("patient's date of birth");
		}
		if (npi(p.getOrganizationId()) == null) {
			m.add("practice NPI (Integrations page)");
		}
		return m;
	}

	@Transactional
	public void save(UserPrincipal who, UUID patientId, String rank, CoverageBody b) {
		requireAccess(who);
		requireRank(rank);
		Patient p = support.requirePatient(patientId);
		String holder = b.holder() == null ? "SELF" : b.holder();
		boolean self = "SELF".equals(holder);
		if (!self && b.holderBirthDate() != null && b.holderBirthDate().isAfter(LocalDate.now())) {
			throw ApiException.badRequest("Date of birth cannot be in the future.");
		}
		String name = b.payerName().trim();
		String member = plain(b.memberId());
		Referral r = b.referralId() == null ? null
				: referrals.findByIdAndOrganizationId(b.referralId(), support.orgId()).filter(x -> x.getPatientId().equals(patientId))
						.orElseThrow(() -> ApiException.notFound("Referral not found."));
		Coverage before = coverage(p, rank, r);
		jdbc.update("INSERT INTO crm_patient_insurance (patient_id, coverage_rank, organization_id, payer_name, payer_id, plan_name, member_id, group_number, "
				+ "holder, holder_first_name, holder_last_name, holder_birth_date) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
				+ "ON CONFLICT (patient_id, coverage_rank) DO UPDATE SET payer_name = EXCLUDED.payer_name, payer_id = EXCLUDED.payer_id, plan_name = EXCLUDED.plan_name, "
				+ "member_id = EXCLUDED.member_id, group_number = EXCLUDED.group_number, holder = EXCLUDED.holder, holder_first_name = EXCLUDED.holder_first_name, "
				+ "holder_last_name = EXCLUDED.holder_last_name, holder_birth_date = EXCLUDED.holder_birth_date, updated_at = NOW()",
				patientId, rank, support.orgId(), name, CrmSupport.clean(b.payerId()), CrmSupport.clean(b.planName()), member, CrmSupport.clean(b.groupNumber()),
				holder, self ? null : plain(b.holderFirstName()), self ? null : plain(b.holderLastName()), self ? null : b.holderBirthDate());
		if (PRIMARY.equals(rank)) {
			boolean changed = before == null || !same(before.payerName(), name) || !same(before.memberId(), member);
			p.setCoverageType("INSURANCE");
			p.setInsurancePayer(name);
			p.setInsurancePlan(CrmSupport.clean(b.planName()));
			p.setInsuranceMemberId(member);
			p.setInsuranceGroup(CrmSupport.clean(b.groupNumber()));
			p.setPolicyHolder(switch (holder) {
				case "SPOUSE" -> "Spouse";
				case "PARENT" -> "Parent";
				case "OTHER" -> "Other";
				default -> "Patient";
			});
			if (changed) {
				p.setInsuranceVerified(false);
			}
			patients.save(p);
			if (r != null && !r.isOutbound() && r.isOpen()) {
				r.setInsurancePayer(name);
				r.setMemberId(member);
				if (changed) {
					r.setInsuranceStatus(null); // the earlier answer was about another insurance
				}
				referrals.save(r);
			}
		}
		support.log(who, ActivityType.SYSTEM, patientId, null, r == null ? null : r.getId(),
				(SECONDARY.equals(rank) ? "Second insurance" : "Insurance") + (before == null ? " added" : " changed"), name);
	}

	@Transactional
	public void removeSecondary(UserPrincipal who, UUID patientId) {
		requireAccess(who);
		support.requirePatient(patientId);
		if (jdbc.update("DELETE FROM crm_patient_insurance WHERE patient_id = ? AND organization_id = ? AND coverage_rank = 'SECONDARY'", patientId,
				support.orgId()) > 0) {
			support.log(who, ActivityType.SYSTEM, patientId, null, null, "Second insurance removed", null);
		}
	}

	static void requireRank(String rank) {
		if (!PRIMARY.equals(rank) && !SECONDARY.equals(rank)) {
			throw ApiException.badRequest("Choose the first or the second insurance.");
		}
	}

	/** Clearinghouses use these signs as separators and refuse them inside a value. */
	private static String plain(String value) {
		String v = CrmSupport.clean(value);
		if (v != null && v.matches(".*[~*:^>].*")) {
			throw ApiException.badRequest("Please remove the signs ~ * : ^ > from the name or member ID.");
		}
		return v;
	}

	static boolean same(String a, String b) {
		String x = CrmSupport.clean(a);
		String y = CrmSupport.clean(b);
		return Objects.equals(x == null ? null : x.toLowerCase(Locale.ROOT), y == null ? null : y.toLowerCase(Locale.ROOT));
	}

	// ── settings ────────────────────────────────────────────────────────

	/** The NPI the practice entered, otherwise the one Utessa checked for the network. */
	String npi(UUID org) {
		return jdbc.queryForObject("SELECT COALESCE((SELECT npi FROM crm_eligibility_settings WHERE organization_id = ?), "
				+ "(SELECT npi FROM network_practices WHERE organization_id = ? AND status = 'VERIFIED'))", String.class, org, org);
	}

	/** Who is asking the insurer. */
	record Practice(String name, String npi, String taxId) {
	}

	Practice practice(UUID org) {
		return jdbc.queryForObject("SELECT COALESCE(n.legal_name, o.name) AS name, s.tax_id FROM organizations o "
				+ "LEFT JOIN network_practices n ON n.organization_id = o.id AND n.status = 'VERIFIED' "
				+ "LEFT JOIN crm_eligibility_settings s ON s.organization_id = o.id WHERE o.id = ?",
				(rs, i) -> new Practice(rs.getString(1), npi(org), rs.getString(2)), org);
	}

	boolean automatic(UUID org, boolean beforeVisit) {
		return jdbc.queryForList("SELECT " + (beforeVisit ? "before_visit" : "on_accept") + " FROM crm_eligibility_settings WHERE organization_id = ?",
				Boolean.class, org).contains(true);
	}

	/** Real checks sent this month through the practice's own account, or through Utessa's. Test checks are free and don't count. */
	int used(UUID org, boolean own) {
		Integer n = jdbc.queryForObject("SELECT COALESCE(SUM(attempts), 0) FROM crm_eligibility_checks WHERE organization_id = ? AND NOT test_mode "
				+ "AND own_account = ? AND created_at >= date_trunc('month', NOW())", Integer.class, org, own);
		return n == null ? 0 : n;
	}

	@Transactional(readOnly = true)
	public Settings settings(UserPrincipal who) {
		requireAccess(who);
		UUID org = support.orgId();
		EligibilityClient.Account a = accounts.of(org);
		return jdbc.query("SELECT s.* FROM (SELECT 1) one LEFT JOIN crm_eligibility_settings s ON s.organization_id = ?",
				(rs, i) -> new Settings(a.mode(), npi(org), rs.getString("tax_id"), rs.getBoolean("on_accept"), rs.getBoolean("before_visit"), used(org, a.own()), a.monthlyLimit(),
						rs.getTimestamp("updated_at") == null ? null : rs.getTimestamp("updated_at").toInstant(), rs.getString("updated_by_name"), accounts.info(org)),
				org).get(0);
	}

	@Transactional
	public Settings saveSettings(UserPrincipal who, SettingsBody b) {
		support.requireAdmin(who);
		String npi = CrmSupport.clean(b.npi());
		if (npi != null && !validNpi(npi)) {
			throw ApiException.badRequest("This NPI is not right. It has 10 digits. Please check the number.");
		}
		if (npi == null && (b.onAccept() || b.beforeVisit())) {
			throw ApiException.badRequest("Enter the practice NPI first.");
		}
		String tax = CrmSupport.clean(b.taxId()) == null ? null : b.taxId().replaceAll("[\\s-]", "");
		if (tax != null && !tax.matches("\\d{9}")) {
			throw ApiException.badRequest("This tax ID is not right. It has 9 digits. Please check the number.");
		}
		jdbc.update("INSERT INTO crm_eligibility_settings (organization_id, npi, tax_id, on_accept, before_visit, updated_by_name) VALUES (?, ?, ?, ?, ?, ?) "
				+ "ON CONFLICT (organization_id) DO UPDATE SET npi = EXCLUDED.npi, tax_id = EXCLUDED.tax_id, on_accept = EXCLUDED.on_accept, before_visit = EXCLUDED.before_visit, "
				+ "updated_by_name = EXCLUDED.updated_by_name, updated_at = NOW()", support.orgId(), npi, tax, b.onAccept(), b.beforeVisit(), support.actorName(who));
		return settings(who);
	}

	/** The last digit of an NPI is a check digit (Luhn, with 80840 in front). */
	public static boolean validNpi(String npi) {
		if (!npi.matches("[12]\\d{9}")) {
			return false;
		}
		int sum = 24;
		for (int i = 0; i < 10; i++) {
			int d = npi.charAt(9 - i) - '0';
			if (i % 2 == 1) {
				d = d * 2 > 9 ? d * 2 - 9 : d * 2;
			}
			sum += d;
		}
		return sum % 10 == 0;
	}
}
