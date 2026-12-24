package com.crm.crm_backend.crm.application;

import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.billing.application.EntitlementService;
import com.crm.crm_backend.crm.api.dto.NetworkDtos.DirectoryPractice;
import com.crm.crm_backend.crm.api.dto.NetworkDtos.MyPractice;
import com.crm.crm_backend.crm.api.dto.NetworkDtos.PracticeBody;
import com.crm.crm_backend.crm.api.dto.NetworkDtos.PracticeCheck;
import com.crm.crm_backend.crm.api.dto.NetworkDtos.RegistryPractice;
import com.crm.crm_backend.crm.api.dto.NetworkDtos.WaitingReferral;
import com.crm.crm_backend.crm.domain.ReferralPartner;
import com.crm.crm_backend.crm.infrastructure.ReferralPartnerRepository;
import com.crm.crm_backend.identity.application.TwoStepPolicy;
import com.crm.crm_backend.marketing.api.dto.MktDtos.NpiResult;
import com.crm.crm_backend.marketing.application.NpiRegistryClient;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.crm.crm_backend.team.api.TeamDtos.SecurityUpdate;
import com.crm.crm_backend.team.application.TeamService;

/**
 * Practices that exchange referrals inside Utessa: joining, the check by Utessa staff, and the directory.
 * An NPI is public, so knowing one proves nothing. Utessa staff call the phone number in the NPI registry and the
 * practice reads its code out loud. Until then it can neither send nor receive.
 */
@Service
public class NetworkPractices {

	/** Change it when the sharing terms change. */
	static final String TERMS_VERSION = "2026-12";
	private static final int MAX_WRONG = 5;

	/** A practice passed the check: referrals waiting behind secure links can move into Utessa. */
	public record PracticeVerified(UUID orgId) {
	}

	/** What other practices may know about a practice. */
	public record Practice(UUID orgId, String npi, String legalName, String displayName, String specialty, String phone, String fax, String street,
			String city, String state, String zip, boolean acceptingNew, String notifyEmail, UUID ownerUserId, String status) {

		boolean verified() {
			return "VERIFIED".equals(status);
		}

		/** Utessa refused or removed it: nothing goes to it or comes from it inside Utessa. */
		boolean refused() {
			return "REJECTED".equals(status);
		}

		String address() {
			return joined(street, city, words(state, zip));
		}
	}

	private final JdbcTemplate jdbc;
	private final CrmSupport support;
	private final TokenCipher cipher;
	private final NpiRegistryClient registry;
	private final ReferralLinks links;
	private final ReferralPartnerRepository partners;
	private final EntitlementService entitlements;
	private final TeamService team;
	private final TwoStepPolicy twoStep;
	private final ApplicationEventPublisher events;
	private final PracticeLetterhead letterheads;
	private final TransactionTemplate tx;
	private final int freeMonthlySends;

	public NetworkPractices(JdbcTemplate jdbc, CrmSupport support, TokenCipher cipher, NpiRegistryClient registry, ReferralLinks links,
			ReferralPartnerRepository partners, EntitlementService entitlements, TeamService team, TwoStepPolicy twoStep,
			ApplicationEventPublisher events, PlatformTransactionManager tm, @Value("${referrals.free-monthly-sends:10}") int freeMonthlySends,
			PracticeLetterhead letterheads) {
		this.letterheads = letterheads;
		this.jdbc = jdbc;
		this.support = support;
		this.cipher = cipher;
		this.registry = registry;
		this.links = links;
		this.partners = partners;
		this.entitlements = entitlements;
		this.team = team;
		this.twoStep = twoStep;
		this.events = events;
		this.tx = new TransactionTemplate(tm);
		this.freeMonthlySends = freeMonthlySends;
	}

	// ── lookups for the other referral services ─────────────────────────

	/** The practice's place in the network whatever its status, or null. */
	public Practice find(UUID orgId) {
		return orgId == null ? null : jdbc.query(SELECT + "WHERE organization_id = ?", NetworkPractices::map, orgId).stream().findFirst().orElse(null);
	}

	/**
	 * The same, also for a practice that never joined: only its name and contact are known then. A practice joins for
	 * itself, so a sender that did not join still reaches a receiver that did.
	 */
	Practice party(UUID orgId) {
		Practice joined = find(orgId);
		if (joined != null || orgId == null) {
			return joined;
		}
		PracticeLetterhead.Letterhead l = TenantContext.callAs(orgId, () -> letterheads.of(orgId));
		String email = jdbc.queryForList("SELECT u.email FROM memberships m JOIN users u ON u.id = m.user_id WHERE m.organization_id = ? AND m.role = 'OWNER' "
				+ "ORDER BY m.created_at LIMIT 1", String.class, orgId).stream().findFirst().orElse(null);
		return new Practice(orgId, null, l.name(), l.name(), null, l.phone(), l.fax(), null, null, null, null, true, email, null, "NONE");
	}

	public boolean isVerified(UUID orgId) {
		Practice p = find(orgId);
		return p != null && p.verified();
	}

	/** The partner's own Utessa practice: connected before, or the same NPI. Null when it is not in the network. */
	public Practice of(ReferralPartner partner) {
		if (partner == null) {
			return null;
		}
		Practice p = find(partner.getNetworkOrgId());
		if (p == null && partner.getNpi() != null) {
			p = jdbc.query(SELECT + "WHERE npi = ? AND status = 'VERIFIED'", NetworkPractices::map, partner.getNpi().trim()).stream().findFirst().orElse(null);
		}
		return p != null && p.verified() && !p.orgId().equals(partner.getOrganizationId()) ? p : null;
	}

	/**
	 * The verified practice whose owner signs in with this email. Only the owner's email counts, because the owner
	 * proved it with a code. Other emails (the notice address, invited people) are not proof of who reads them.
	 */
	public Practice byOwnerEmail(String email) {
		return jdbc.query(SELECT + "n WHERE status = 'VERIFIED' AND EXISTS (SELECT 1 FROM memberships m JOIN users u ON u.id = m.user_id "
				+ "WHERE m.organization_id = n.organization_id AND m.role = 'OWNER' AND u.email_verified AND LOWER(u.email) = LOWER(?))",
				NetworkPractices::map, email).stream().findFirst().orElse(null);
	}

	/** Every verified practice's organization and NPI, to mark partners that are on Utessa. */
	public Map<UUID, String> verified() {
		return jdbc.query("SELECT organization_id, npi FROM network_practices WHERE status = 'VERIFIED'",
				(rs, i) -> Map.entry(rs.getObject(1, UUID.class), rs.getString(2))).stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
	}

	// ── limits of an account without a paid plan ────────────────────────

	/** First sends left this month; null when the practice has the module in its plan or trial. */
	public Integer sendsLeft(UUID orgId) {
		if (!entitlements.forOrganization(orgId).referralsOnly()) {
			return null;
		}
		Integer sent = jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT e.referral_id FROM crm_referral_events e JOIN crm_referrals r ON r.id = e.referral_id "
				+ "WHERE e.organization_id = ? AND r.direction = 'OUTBOUND' AND e.to_status IN ('SENT', 'DELIVERED') GROUP BY e.referral_id "
				+ "HAVING MIN(e.created_at) >= date_trunc('month', NOW())) x", Integer.class, orgId);
		return Math.max(0, freeMonthlySends - (sent == null ? 0 : sent));
	}

	/** Why a new referral can't go out from a free account, or null. Receiving and answering never have a limit. */
	public String sendProblem(UUID orgId) {
		Integer left = sendsLeft(orgId);
		if (left == null) {
			return null;
		}
		if (!isVerified(orgId)) {
			return "Utessa must check your practice before you can send referrals. An owner or admin can start this on the Referrals page, under “Utessa network”.";
		}
		return left > 0 ? null : "Your free account can send " + freeMonthlySends + " referrals a month. Choose a plan in Billing to send more.";
	}

	// ── the practice's own page ─────────────────────────────────────────

	@Transactional(readOnly = true)
	public MyPractice mine(UserPrincipal p) {
		support.require(p, "referrals");
		UUID org = support.orgId();
		boolean canEdit = RoleGuard.has(p, "settings");
		Integer left = sendsLeft(org);
		Integer perMonth = left == null ? null : freeMonthlySends;
		boolean twoStepOn = twoStep.enabled(p.userId());
		return jdbc.query("SELECT * FROM network_practices WHERE organization_id = ?", (rs, i) -> new MyPractice(rs.getString("status"), rs.getString("npi"),
				rs.getString("legal_name"), rs.getString("registry_phone"), rs.getString("registry_address"), rs.getString("display_name"),
				rs.getString("specialty"), rs.getString("services"), rs.getString("insurances"), rs.getString("phone"), rs.getString("fax"),
				rs.getString("street"), rs.getString("city"), rs.getString("state"), rs.getString("zip"), rs.getBoolean("accepting_new"),
				rs.getBoolean("listed"), rs.getString("notify_email"), rs.getObject("owner_user_id", UUID.class),
				canEdit && "PENDING".equals(rs.getString("status")) && rs.getString("code_enc") != null ? cipher.decrypt(rs.getString("code_enc")) : null,
				rs.getString("reject_reason"), rs.getString("terms_accepted_by_name"), rs.getTimestamp("terms_accepted_at").toInstant(), canEdit, twoStepOn,
				left, perMonth), org).stream().findFirst()
				.orElseGet(() -> new MyPractice("NONE", null, null, null, null, null, null, null, null, null, null, null, null, null, null, true, true,
						p.email(), null, null, null, null, null, canEdit, twoStepOn, left, perMonth));
	}

	/**
	 * Referrals that came by secure link and wait outside the account until this practice is checked. Same rule as for
	 * moving them in: only the owner's own proven email counts.
	 */
	public List<WaitingReferral> waiting(UserPrincipal p) {
		support.require(p, "referrals");
		return "OWNER".equals(p.role()) ? links.waiting(p.userId(), support.orgId()) : List.of();
	}

	/** What the public registry says about an NPI, so the practice sees which phone number will be called. */
	public RegistryPractice lookup(UserPrincipal p, String npi) {
		RoleGuard.requireOrgAccess(p, "settings");
		links.limit("npi-lookup", p.organizationId().toString(), 30, Duration.ofHours(1), "Too many searches. Please try again in an hour.");
		NpiResult r = registry.search(new NpiRegistryClient.Query(null, null, null, null, null, null, null, npi)).stream()
				.filter(x -> npi.equals(x.npi())).findFirst()
				.orElseThrow(() -> ApiException.badRequest("This NPI is not in the public NPI registry. Please check the number."));
		if (CrmSupport.normalizePhone(r.phone()) == null) {
			throw ApiException.badRequest("The NPI registry has no phone number for this NPI, so Utessa can't check it. Add one at nppes.cms.hhs.gov first.");
		}
		String name = CrmSupport.clean(r.name()) != null ? r.name() : "NPI " + npi;
		String street = joined(r.street(), r.street2());
		return new RegistryPractice(npi, CrmSupport.truncate(name, 255), CrmSupport.truncate(r.specialty(), 150), r.phone(), r.fax(), street, r.city(),
				r.state(), r.zip(), CrmSupport.truncate(joined(street, r.city(), words(r.state(), r.zip())), 400));
	}

	/** Joins the network, or changes the profile. A new or changed NPI must be checked by Utessa staff first. */
	@Transactional
	public MyPractice save(UserPrincipal p, PracticeBody b) {
		RoleGuard.requireOrgAccess(p, "settings");
		UUID org = support.orgId();
		support.memberName(b.ownerUserId()); // must be a member
		Practice before = find(org);
		boolean check = before == null || "REJECTED".equals(before.status()) || !before.npi().equals(b.npi());
		if (check) {
			askForCheck(p, org, b, before);
		}
		jdbc.update("UPDATE network_practices SET display_name = ?, specialty = ?, services = ?, insurances = ?, phone = ?, fax = ?, street = ?, city = ?, "
				+ "state = ?, zip = ?, accepting_new = ?, listed = ?, notify_email = ?, owner_user_id = ?, updated_at = NOW() WHERE organization_id = ?",
				b.displayName().trim(), CrmSupport.clean(b.specialty()), CrmSupport.clean(b.services()), CrmSupport.clean(b.insurances()),
				CrmSupport.clean(b.phone()), CrmSupport.clean(b.fax()), CrmSupport.clean(b.street()), CrmSupport.clean(b.city()),
				upper(b.state()), CrmSupport.clean(b.zip()), b.acceptingNew(), b.listed(), b.notifyEmail().trim().toLowerCase(Locale.ROOT), b.ownerUserId(), org);
		if (!check) {
			event(org, "PROFILE", null, support.actorName(p));
		}
		return mine(p);
	}

	private void askForCheck(UserPrincipal p, UUID org, PracticeBody b, Practice before) {
		if (!b.acceptTerms()) {
			throw ApiException.badRequest("Please accept the sharing terms.");
		}
		if (!twoStep.enabled(p.userId())) {
			throw ApiException.badRequest("Turn on two-step sign-in for yourself first (My profile, Sign-in and security).");
		}
		Integer taken = jdbc.queryForObject("SELECT COUNT(*) FROM network_practices WHERE npi = ? AND status = 'VERIFIED' AND organization_id <> ?",
				Integer.class, b.npi(), org);
		if (taken != null && taken > 0) {
			throw ApiException.conflict("Another practice on Utessa already uses this NPI. Please contact Utessa support.");
		}
		RegistryPractice r = lookup(p, b.npi());
		String who = support.actorName(p);
		jdbc.update("INSERT INTO network_practices (organization_id, npi, legal_name, registry_phone, registry_address, display_name, notify_email, "
				+ "code_enc, terms_version, terms_accepted_at, terms_accepted_by, terms_accepted_by_name) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(), ?, ?) "
				+ "ON CONFLICT (organization_id) DO UPDATE SET npi = EXCLUDED.npi, legal_name = EXCLUDED.legal_name, registry_phone = EXCLUDED.registry_phone, "
				+ "registry_address = EXCLUDED.registry_address, code_enc = EXCLUDED.code_enc, wrong_codes = 0, status = 'PENDING', requested_at = NOW(), "
				+ "verified_at = NULL, reject_reason = NULL, terms_version = EXCLUDED.terms_version, terms_accepted_at = EXCLUDED.terms_accepted_at, "
				+ "terms_accepted_by = EXCLUDED.terms_accepted_by, terms_accepted_by_name = EXCLUDED.terms_accepted_by_name", org, r.npi(), r.name(),
				r.phone(), r.address(), b.displayName().trim(), b.notifyEmail().trim(), cipher.encrypt(ReferralLinks.code()), TERMS_VERSION, p.userId(), who);
		event(org, before == null ? "JOINED" : "NEW_CHECK", "NPI " + r.npi() + ", sharing terms " + TERMS_VERSION + " accepted", who);
		// Practices that exchange patient information sign in with two steps
		team.updateSecurity(p, new SecurityUpdate(true));
	}

	@Transactional
	public MyPractice newCode(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, "settings");
		int n = jdbc.update("UPDATE network_practices SET code_enc = ?, wrong_codes = 0 WHERE organization_id = ? AND status = 'PENDING'",
				cipher.encrypt(ReferralLinks.code()), support.orgId());
		if (n == 0) {
			throw ApiException.conflict("There is no open check. Refresh the page.");
		}
		return mine(p);
	}

	// ── directory ───────────────────────────────────────────────────────

	/** Verified practices in alphabetical order. Nobody can pay for a higher place. */
	@Transactional(readOnly = true)
	public List<DirectoryPractice> directory(UserPrincipal p, String q, String state) {
		support.require(p, "referrals");
		UUID org = support.orgId();
		String like = CrmSupport.clean(q) == null ? null : "%" + q.trim().toLowerCase(Locale.ROOT).replaceAll("[%_\\\\]", "") + "%";
		Map<UUID, String> replies = replyTimes();
		return jdbc.query("SELECT n.*, (SELECT p.id FROM crm_referral_partners p WHERE p.organization_id = ? AND (p.network_org_id = n.organization_id "
				+ "OR p.npi = n.npi) ORDER BY p.network_org_id NULLS LAST, p.created_at LIMIT 1) AS partner_id FROM network_practices n "
				+ "WHERE n.status = 'VERIFIED' AND n.listed AND n.organization_id <> ? "
				+ "AND (?::text IS NULL OR LOWER(CONCAT_WS(' ', n.display_name, n.legal_name, n.specialty, n.services, n.insurances, n.city, n.npi)) LIKE ?) "
				+ "AND (?::text IS NULL OR n.state = ?) ORDER BY LOWER(n.display_name), n.npi LIMIT 200",
				(rs, i) -> new DirectoryPractice(rs.getObject("organization_id", UUID.class), rs.getString("display_name"), rs.getString("legal_name"),
						rs.getString("npi"), rs.getString("specialty"), rs.getString("services"), rs.getString("insurances"), rs.getString("phone"),
						rs.getString("fax"), rs.getString("street"), rs.getString("city"), rs.getString("state"), rs.getString("zip"),
						rs.getBoolean("accepting_new"), replies.get(rs.getObject("organization_id", UUID.class)), rs.getObject("partner_id", UUID.class)),
				org, org, like, like, upper(state), upper(state));
	}

	/** Adds a practice from the directory to our partners, or finds the one that is already there. */
	@Transactional
	public UUID addPartner(UserPrincipal p, UUID practiceId) {
		support.require(p, "referrals");
		Practice there = find(practiceId);
		if (there == null || !there.verified() || there.orgId().equals(support.orgId())) {
			throw ApiException.notFound("Practice not found.");
		}
		return partnerFor(there).getId();
	}

	/** Our partner record for another practice in the network: the connected one, one with the same NPI, or a new one. */
	ReferralPartner partnerFor(Practice there) {
		List<ReferralPartner> ours = partners.findByOrganizationIdOrderByNameAsc(support.orgId());
		ReferralPartner found = ours.stream().filter(x -> there.orgId().equals(x.getNetworkOrgId())).findFirst()
				.or(() -> ours.stream().filter(x -> there.npi() != null && x.getNetworkOrgId() == null && there.npi().equals(x.getNpi())).findFirst()).orElse(null);
		if (found == null) {
			found = new ReferralPartner();
			found.setName(there.displayName());
			found.setPartnerType("PRACTICE");
			found.setNpi(there.npi());
			found.setSpecialty(there.specialty());
			found.setPhone(there.phone());
			found.setFax(there.fax());
			found.setStreet(there.street());
			found.setCity(there.city());
			found.setState(there.state());
			found.setZip(there.zip());
		}
		found.setNetworkOrgId(there.orgId());
		return partners.saveAndFlush(found);
	}

	/** Remembers that a partner is this practice, unless another partner record already is. */
	void connectPartner(ReferralPartner ours, Practice there) {
		if (ours.getNetworkOrgId() == null && partners.findByOrganizationIdOrderByNameAsc(support.orgId()).stream()
				.noneMatch(x -> there.orgId().equals(x.getNetworkOrgId()))) {
			ours.setNetworkOrgId(there.orgId());
			partners.saveAndFlush(ours);
		}
	}

	/** Half of the answers came at least this fast. Only with 5 or more referrals, so it says something. */
	private Map<UUID, String> replyTimes() {
		return jdbc.query("SELECT s.receiver_org_id, percentile_cont(0.5) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM (e.first - s.created_at)) / 86400.0) "
				+ "FROM crm_referral_shares s JOIN LATERAL (SELECT MIN(created_at) AS first FROM crm_referral_events e WHERE e.referral_id = s.receiver_referral_id "
				+ "AND e.source <> 'NETWORK') e ON e.first IS NOT NULL WHERE s.created_at > NOW() - INTERVAL '180 days' GROUP BY s.receiver_org_id "
				+ "HAVING COUNT(*) >= 5", (rs, i) -> {
					long days = Math.round(rs.getDouble(2));
					return Map.entry(rs.getObject(1, UUID.class), days <= 0 ? "Usually answers the same day"
							: "Usually answers in " + days + (days == 1 ? " day" : " days"));
				}).stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
	}

	// ── Utessa staff ────────────────────────────────────────────────────

	@Transactional(readOnly = true)
	public List<PracticeCheck> checks(UserPrincipal admin) {
		requireStaff(admin);
		return jdbc.query("SELECT n.*, o.name AS org_name FROM network_practices n JOIN organizations o ON o.id = n.organization_id "
				+ "ORDER BY (n.status = 'PENDING') DESC, n.requested_at DESC", (rs, i) -> {
					Timestamp done = rs.getTimestamp("verified_at");
					return new PracticeCheck(rs.getObject("organization_id", UUID.class), rs.getString("org_name"), rs.getString("status"), rs.getString("npi"),
							rs.getString("legal_name"), rs.getString("registry_phone"), rs.getString("registry_address"), rs.getString("display_name"),
							rs.getString("terms_accepted_by_name"), rs.getTimestamp("requested_at").toInstant(), done == null ? null : done.toInstant(),
							rs.getString("reject_reason"), rs.getInt("wrong_codes"));
				});
	}

	/** The practice read its code out loud on the phone number from the registry. */
	public void approve(UserPrincipal admin, UUID orgId, String code) {
		requireStaff(admin);
		ApiException wrong = tx.execute(s -> {
			record Row(String status, String code, int wrong, String email, String name) {
			}
			Row r = jdbc.query("SELECT status, code_enc, wrong_codes, notify_email, display_name FROM network_practices WHERE organization_id = ? FOR UPDATE",
					(rs, i) -> new Row(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getString(5)), orgId).stream().findFirst()
					.orElseThrow(() -> ApiException.notFound("Practice not found."));
			if (!"PENDING".equals(r.status()) || r.code() == null) {
				throw ApiException.conflict("This check is already closed. Refresh the page.");
			}
			if (r.wrong() >= MAX_WRONG) {
				throw ApiException.conflict("Too many wrong codes. Ask the practice to make a new code in Utessa.");
			}
			if (!MessageDigest.isEqual(cipher.decrypt(r.code()).getBytes(), code.replaceAll("\\s", "").getBytes())) {
				jdbc.update("UPDATE network_practices SET wrong_codes = wrong_codes + 1 WHERE organization_id = ?", orgId);
				event(orgId, "WRONG_CODE", null, support.actorName(admin));
				return ApiException.badRequest("Wrong code."); // thrown after the commit, so it is counted
			}
			try {
				jdbc.update("UPDATE network_practices SET status = 'VERIFIED', verified_at = NOW(), code_enc = NULL, updated_at = NOW() WHERE organization_id = ?", orgId);
			} catch (DuplicateKeyException ex) {
				throw ApiException.conflict("Another verified practice already uses this NPI.");
			}
			// The referral pages stay free from now on, also when a trial or plan ends
			jdbc.update("UPDATE organizations SET referrals_free = TRUE WHERE id = ?", orgId);
			event(orgId, "VERIFIED", "Code confirmed by phone", support.actorName(admin));
			events.publishEvent(new PracticeVerified(orgId));
			links.noticeLater(orgId, r.email(), r.name() + " can now exchange referrals in Utessa",
					"We checked your practice. You can now send referrals to other practices in Utessa and receive theirs.", "Open Utessa", "/app/crm/referrals");
			TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
				@Override
				public void afterCommit() {
					entitlements.evict(orgId);
				}
			});
			return null;
		});
		if (wrong != null) {
			throw wrong;
		}
	}

	/** Refuses the check, or takes a practice out of the network. Nothing that was already shared is deleted. */
	@Transactional
	public void reject(UserPrincipal admin, UUID orgId, String reason) {
		requireStaff(admin);
		int n = jdbc.update("UPDATE network_practices SET status = 'REJECTED', reject_reason = ?, code_enc = NULL, verified_at = NULL, updated_at = NOW() "
				+ "WHERE organization_id = ? AND status <> 'REJECTED'", reason.trim(), orgId);
		if (n == 0) {
			throw ApiException.conflict("This practice is already refused. Refresh the page.");
		}
		event(orgId, "REJECTED", reason.trim(), support.actorName(admin));
	}

	// ── internals ───────────────────────────────────────────────────────

	private static void requireStaff(UserPrincipal p) {
		if (p == null || !p.superAdmin()) {
			throw ApiException.forbidden("Platform console is for super admins only.");
		}
	}

	private void event(UUID orgId, String action, String detail, String who) {
		jdbc.update("INSERT INTO network_practice_events (id, organization_id, action, detail, actor_name) VALUES (?, ?, ?, ?, ?)", UUID.randomUUID(), orgId,
				action, CrmSupport.truncate(detail, 500), CrmSupport.truncate(who, 255));
	}

	private static String upper(String s) {
		String c = CrmSupport.clean(s);
		return c == null ? null : c.toUpperCase(Locale.ROOT);
	}

	private static String joined(String... parts) {
		return glue(", ", parts);
	}

	private static String words(String... parts) {
		return glue(" ", parts);
	}

	private static String glue(String between, String... parts) {
		return CrmSupport.clean(Stream.of(parts).map(CrmSupport::clean).filter(x -> x != null).collect(Collectors.joining(between)));
	}

	private static final String SELECT = "SELECT organization_id, npi, legal_name, display_name, specialty, phone, fax, street, city, state, zip, "
			+ "accepting_new, notify_email, owner_user_id, status FROM network_practices ";

	private static Practice map(ResultSet rs, int i) throws SQLException {
		return new Practice(rs.getObject("organization_id", UUID.class), rs.getString("npi"), rs.getString("legal_name"), rs.getString("display_name"),
				rs.getString("specialty"), rs.getString("phone"), rs.getString("fax"), rs.getString("street"), rs.getString("city"), rs.getString("state"),
				rs.getString("zip"), rs.getBoolean("accepting_new"), rs.getString("notify_email"), rs.getObject("owner_user_id", UUID.class), rs.getString("status"));
	}
}
