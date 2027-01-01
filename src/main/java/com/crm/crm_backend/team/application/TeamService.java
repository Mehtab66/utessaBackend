package com.crm.crm_backend.team.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.billing.application.EntitlementService;
import com.crm.crm_backend.billing.application.EntitlementService.Entitlements;
import com.crm.crm_backend.identity.api.dto.AuthResponse;
import com.crm.crm_backend.identity.application.AuthService;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.organization.application.MembershipAccess;
import com.crm.crm_backend.organization.application.PracticeRoles;
import com.crm.crm_backend.organization.application.PracticeRoles.RoleInfo;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.domain.OrgRole;
import com.crm.crm_backend.organization.domain.Organization;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.organization.infrastructure.OrganizationRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.shared.validation.PersonNames;
import com.crm.crm_backend.team.api.TeamDtos.AcceptRequest;
import com.crm.crm_backend.team.api.TeamDtos.AuditResponse;
import com.crm.crm_backend.team.api.TeamDtos.InvitePreview;
import com.crm.crm_backend.team.api.TeamDtos.InviteRequest;
import com.crm.crm_backend.team.api.TeamDtos.InviteResponse;
import com.crm.crm_backend.team.api.TeamDtos.LinkableRecord;
import com.crm.crm_backend.team.api.TeamDtos.MemberResponse;
import com.crm.crm_backend.team.api.TeamDtos.SecuritySettings;
import com.crm.crm_backend.team.api.TeamDtos.SecurityUpdate;
import com.crm.crm_backend.team.api.TeamDtos.MemberUpdateRequest;
import com.crm.crm_backend.team.api.TeamDtos.Seats;
import com.crm.crm_backend.team.api.TeamDtos.TeamOverview;
import com.crm.crm_backend.team.domain.AccessAuditEntry;
import com.crm.crm_backend.team.domain.Invitation;
import com.crm.crm_backend.team.infrastructure.AccessAuditRepository;
import com.crm.crm_backend.team.infrastructure.InvitationRepository;

/**
 * Who has access to a practice, under strict role-based access: a person's access comes only from
 * their one role. Only roles with the "team" permission (owner and admin) can invite, change roles
 * or remove people. Nobody can grant the owner role, change the owner, or change or remove themselves.
 */
@Service
public class TeamService {

	public static final String PERM = "team";
	static final Duration INVITE_TTL = Duration.ofDays(7);

	private static final Map<String, String> ROLE_LABELS = Map.of(
			"OWNER", "Owner", "ADMIN", "Admin", "MANAGER", "Office manager", "FRONT", "Front desk",
			"CLINICAL", "Clinical staff", "PROVIDER", "Provider", "BILLING", "Billing", "OUTREACH", "Outreach",
			"HR", "HR / staff admin", "MEMBER", "Team member");

	private final SecureRandom random = new SecureRandom();
	private final UserRepository users;
	private final MembershipRepository memberships;
	private final OrganizationRepository organizations;
	private final StaffMemberRepository staff;
	private final InvitationRepository invitations;
	private final AccessAuditRepository audit;
	private final com.crm.crm_backend.identity.application.TwoStepService twoStep;
	private final com.crm.crm_backend.identity.application.TwoStepPolicy twoStepPolicy;
	private final org.springframework.jdbc.core.JdbcTemplate jdbc;
	private final EntitlementService entitlements;
	private final MembershipAccess membershipAccess;
	private final PasswordEncoder passwordEncoder;
	private final AuthService authService;
	private final InvitationMailer mailer;
	private final PracticeRoles practiceRoles;
	private final org.springframework.context.ApplicationEventPublisher events;

	public TeamService(UserRepository users, MembershipRepository memberships, OrganizationRepository organizations,
			StaffMemberRepository staff, InvitationRepository invitations, AccessAuditRepository audit,
			EntitlementService entitlements, MembershipAccess membershipAccess, PasswordEncoder passwordEncoder,
			AuthService authService, InvitationMailer mailer, PracticeRoles practiceRoles,
			org.springframework.context.ApplicationEventPublisher events,
			com.crm.crm_backend.identity.application.TwoStepService twoStep,
			com.crm.crm_backend.identity.application.TwoStepPolicy twoStepPolicy,
			org.springframework.jdbc.core.JdbcTemplate jdbc) {
		this.twoStep = twoStep;
		this.twoStepPolicy = twoStepPolicy;
		this.jdbc = jdbc;
		this.practiceRoles = practiceRoles;
		this.events = events;
		this.users = users;
		this.memberships = memberships;
		this.organizations = organizations;
		this.staff = staff;
		this.invitations = invitations;
		this.audit = audit;
		this.entitlements = entitlements;
		this.membershipAccess = membershipAccess;
		this.passwordEncoder = passwordEncoder;
		this.authService = authService;
		this.mailer = mailer;
	}

	public static String roleLabel(String role) {
		return ROLE_LABELS.getOrDefault(role, "Team member");
	}

	/* ══ Overview ══════════════════════════════════════════════════════ */

	@Transactional(readOnly = true)
	public TeamOverview overview(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, PERM);
		UUID org = p.organizationId();
		Instant now = Instant.now();
		List<Membership> ms = memberships.findByOrganizationId(org);
		Map<UUID, User> byId = usersById(ms.stream().map(Membership::getUserId).toList());
		Map<UUID, StaffMember> recordByUser = staff.findByOrganizationIdAndUserIdIsNotNull(org).stream()
				.collect(Collectors.toMap(StaffMember::getUserId, Function.identity(), (a, b) -> a));
		List<MemberResponse> members = ms.stream()
				.filter(m -> byId.containsKey(m.getUserId()))
				.map(m -> {
					User u = byId.get(m.getUserId());
					StaffMember s = recordByUser.get(u.getId());
					return new MemberResponse(u.getId(), u.getFullName(), u.getEmail(), u.getPhone(),
							PracticeRoles.keyOf(m.getRole(), m.getCustomRoleId()), u.getId().equals(p.userId()), m.getCreatedAt(), s == null ? null : s.getId(),
							s == null ? null : staffName(s), s == null ? null : (s.isProvider() ? "PROVIDER" : "STAFF"),
							u.getLastSeenAt(), twoStep.enabled(u.getId()));
				})
				.sorted(Comparator.comparing((MemberResponse m) -> !"OWNER".equals(m.role()))
						.thenComparing(m -> m.fullName() == null ? "" : m.fullName().toLowerCase(Locale.ROOT)))
				.toList();
		List<Invitation> open = invitations.findByOrganizationIdAndAcceptedAtIsNullAndCancelledAtIsNullOrderByCreatedAtDesc(org);
		List<InviteResponse> invites = open.stream().map(i -> toInvite(i, now)).toList();
		return new TeamOverview(members, invites, seats(org, now));
	}

	/** Staff and provider records, for the "link to a record" picker. */
	@Transactional(readOnly = true)
	public List<LinkableRecord> linkableRecords(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, PERM);
		return staff.findByOrganizationIdOrderByLastNameAscFirstNameAsc(p.organizationId()).stream()
				.map(s -> new LinkableRecord(s.getId(), staffName(s), s.getJobTitle(), s.isProvider(), s.getEmail(), s.getUserId()))
				.toList();
	}

	@Transactional(readOnly = true)
	public List<AuditResponse> history(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, PERM);
		return audit.findTop200ByOrganizationIdOrderByCreatedAtDesc(p.organizationId()).stream()
				.map(a -> new AuditResponse(a.getId(), a.getActorName(), a.getSubjectUserId(), a.getSubjectEmail(),
						a.getAction(), a.getDetail(), a.getCreatedAt()))
				.toList();
	}

	/* ══ Invites ═══════════════════════════════════════════════════════ */

	@Transactional
	public InviteResponse invite(UserPrincipal p, InviteRequest r) {
		RoleGuard.requireOrgAccess(p, PERM);
		UUID org = p.organizationId();
		Instant now = Instant.now();
		String email = r.email().trim().toLowerCase(Locale.ROOT);
		RoleInfo role = assignableRole(org, r.role());

		Optional<User> existing = users.findByEmailIgnoreCase(email);
		if (existing.isPresent()) {
			memberships.findByUserId(existing.get().getId()).ifPresent(m -> {
				throw ApiException.conflict(m.getOrganizationId().equals(org)
						? email + " already has access to this practice."
						: email + " already belongs to another practice. One login can join one practice for now.");
			});
		}

		List<Invitation> open = invitations.findByOrganizationIdAndAcceptedAtIsNullAndCancelledAtIsNullOrderByCreatedAtDesc(org);
		for (Invitation i : open) {
			if (i.getEmail().equalsIgnoreCase(email)) {
				if (i.isOpen(now)) {
					throw ApiException.conflict(email + " already has an open invite. Resend it instead.");
				}
				i.setCancelledAt(now); // expired: clear it so a new invite can be sent
				invitations.saveAndFlush(i);
			}
		}
		int reserved = (int) open.stream().filter(i -> i.isOpen(now)).count();
		entitlements.requireSeatForNewMember(org, reserved);

		UUID staffId = linkableRecord(org, r.staffMemberId(), null);

		Invitation inv = new Invitation();
		inv.setOrganizationId(org);
		inv.setEmail(email);
		inv.setFullName(r.fullName() == null || r.fullName().isBlank() ? null : PersonNames.requireFullName(r.fullName(), "Name"));
		inv.setRole(role.base());
		inv.setCustomRoleId(role.customId());
		inv.setStaffMemberId(staffId);
		inv.setInvitedBy(p.userId());
		String token = newToken();
		inv.setTokenHash(hash(token));
		inv.setExpiresAt(now.plus(INVITE_TTL));
		try {
			inv = invitations.saveAndFlush(inv);
		} catch (DataIntegrityViolationException ex) {
			throw ApiException.conflict(email + " already has an open invite. Resend it instead.");
		}
		record(p, null, email, "INVITE_SENT", "Invited as " + role.name());
		sendMail(inv, token, p);
		return toInvite(inv, now);
	}

	/** New link and a fresh 7 days. An expired invite needs a free seat again before it is renewed. */
	@Transactional
	public InviteResponse resend(UserPrincipal p, UUID inviteId) {
		RoleGuard.requireOrgAccess(p, PERM);
		Instant now = Instant.now();
		Invitation inv = openInvite(p.organizationId(), inviteId);
		if (!inv.isOpen(now)) {
			int reserved = (int) invitations
					.findByOrganizationIdAndAcceptedAtIsNullAndCancelledAtIsNullOrderByCreatedAtDesc(p.organizationId())
					.stream().filter(i -> i.isOpen(now)).count();
			entitlements.requireSeatForNewMember(p.organizationId(), reserved);
		}
		String token = newToken();
		inv.setTokenHash(hash(token));
		inv.setExpiresAt(now.plus(INVITE_TTL));
		invitations.save(inv);
		record(p, null, inv.getEmail(), "INVITE_RESENT", null);
		sendMail(inv, token, p);
		return toInvite(inv, now);
	}

	@Transactional
	public void cancel(UserPrincipal p, UUID inviteId) {
		RoleGuard.requireOrgAccess(p, PERM);
		Invitation inv = openInvite(p.organizationId(), inviteId);
		inv.setCancelledAt(Instant.now());
		invitations.save(inv);
		record(p, null, inv.getEmail(), "INVITE_CANCELLED", null);
	}

	/* ══ Members ═══════════════════════════════════════════════════════ */

	@Transactional
	public MemberResponse updateMember(UserPrincipal p, UUID userId, MemberUpdateRequest r) {
		RoleGuard.requireOrgAccess(p, PERM);
		UUID org = p.organizationId();
		Membership m = memberships.findByUserIdAndOrganizationId(userId, org)
				.orElseThrow(() -> ApiException.notFound("This person is not in your practice."));
		User u = users.findById(userId).orElseThrow(() -> ApiException.notFound("User not found."));

		String fromKey = PracticeRoles.keyOf(m.getRole(), m.getCustomRoleId());
		RoleInfo wantedRole = r.role() == null ? null : practiceRoles.find(org, r.role()).orElse(null);
		if (wantedRole == null ? r.role() != null && !r.role().isBlank() : !wantedRole.key().equals(fromKey)) {
			if (userId.equals(p.userId())) {
				throw ApiException.forbidden("You can't change your own role.");
			}
			if (m.getRole() == OrgRole.OWNER) {
				throw ApiException.forbidden("The owner's role can't be changed.");
			}
			RoleInfo to = assignableRole(org, r.role());
			m.setRole(OrgRole.valueOf(to.base()));
			m.setCustomRoleId(to.customId());
			memberships.save(m);
			membershipAccess.evict(userId, org);
			record(p, userId, u.getEmail(), "ROLE_CHANGED", practiceRoles.label(org, fromKey) + " → " + to.name());
		}

		StaffMember current = staff.findByOrganizationIdAndUserId(org, userId).orElse(null);
		UUID wanted = r.staffMemberId();
		UUID currentId = current == null ? null : current.getId();
		if (wanted == null ? currentId != null : !wanted.equals(currentId)) {
			if (current != null) {
				current.setUserId(null);
				staff.saveAndFlush(current);
				record(p, userId, u.getEmail(), "RECORD_UNLINKED", staffName(current));
			}
			if (wanted != null) {
				UUID id = linkableRecord(org, wanted, userId);
				StaffMember s = staff.findByIdAndOrganizationId(id, org).orElseThrow();
				s.setUserId(userId);
				staff.saveAndFlush(s);
				record(p, userId, u.getEmail(), "RECORD_LINKED", staffName(s));
			}
		}
		StaffMember s = staff.findByOrganizationIdAndUserId(org, userId).orElse(null);
		return new MemberResponse(u.getId(), u.getFullName(), u.getEmail(), u.getPhone(),
				PracticeRoles.keyOf(m.getRole(), m.getCustomRoleId()), userId.equals(p.userId()), m.getCreatedAt(), s == null ? null : s.getId(), s == null ? null : staffName(s),
				s == null ? null : (s.isProvider() ? "PROVIDER" : "STAFF"), u.getLastSeenAt(), twoStep.enabled(u.getId()));
	}

	@Transactional(readOnly = true)
	public SecuritySettings security(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, PERM);
		Map<String, Object> row = jdbc.queryForMap(
				"SELECT require_two_step, require_two_step_at, require_two_step_by FROM organizations WHERE id = ?", p.organizationId());
		List<Membership> ms = memberships.findByOrganizationId(p.organizationId());
		int on = (int) ms.stream().filter(m -> twoStep.enabled(m.getUserId())).count();
		java.sql.Timestamp at = (java.sql.Timestamp) row.get("require_two_step_at");
		return new SecuritySettings(Boolean.TRUE.equals(row.get("require_two_step")), at == null ? null : at.toInstant(),
				(String) row.get("require_two_step_by"), on, ms.size(), twoStep.enabled(p.userId()));
	}

	/**
	 * Requires (or stops requiring) two-step sign-in for everyone in the practice. To avoid locking
	 * the practice out, the person turning it on must already use two-step sign-in themself.
	 */
	@Transactional
	public SecuritySettings updateSecurity(UserPrincipal p, SecurityUpdate r) {
		RoleGuard.requireOrgAccess(p, PERM);
		if (r == null || r.requireTwoStep() == null) {
			throw ApiException.badRequest("Nothing to change.");
		}
		boolean want = r.requireTwoStep();
		if (!want && Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM network_practices WHERE organization_id = ? AND status <> 'REJECTED')",
				Boolean.class, p.organizationId()))) {
			throw ApiException.badRequest("Practices in the Utessa referral network must use two-step sign-in.");
		}
		if (want && !twoStep.enabled(p.userId())) {
			throw ApiException.badRequest("Turn on two-step sign-in for yourself first (My profile → Sign-in and security).");
		}
		User actor = users.findById(p.userId()).orElseThrow();
		int n = jdbc.update("UPDATE organizations SET require_two_step = ?, require_two_step_at = ?, require_two_step_by = ? "
				+ "WHERE id = ? AND require_two_step <> ?",
				want, want ? java.sql.Timestamp.from(Instant.now()) : null, want ? actor.getFullName() : null, p.organizationId(), want);
		if (n > 0) {
			UUID orgId = p.organizationId();
			twoStepPolicy.evictOrg(orgId);
			org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
					new org.springframework.transaction.support.TransactionSynchronization() {
						@Override
						public void afterCommit() {
							twoStepPolicy.evictOrg(orgId);
						}
					});
			record(p, null, null, want ? "TWO_STEP_REQUIRED" : "TWO_STEP_NOT_REQUIRED",
					want ? "Everyone must now use two-step sign-in." : "Two-step sign-in is now optional.");
		}
		return security(p);
	}

	/**
	 * Turns off two-step sign-in for someone in the practice who lost their phone and backup codes.
	 * They sign in with their password and can set it up again. Only the owner can do this for the owner.
	 */
	@Transactional
	public void resetTwoStep(UserPrincipal p, UUID userId) {
		RoleGuard.requireOrgAccess(p, PERM);
		UUID org = p.organizationId();
		Membership m = memberships.findByUserIdAndOrganizationId(userId, org)
				.orElseThrow(() -> ApiException.notFound("This person is not in your practice."));
		if (m.getRole() == OrgRole.OWNER && !userId.equals(p.userId())) {
			throw ApiException.forbidden("Only the owner can change the owner's sign-in.");
		}
		if (!twoStep.enabled(userId)) {
			throw ApiException.badRequest("Two-step sign-in is already off for this person.");
		}
		twoStep.resetFor(userId);
		User u = users.findById(userId).orElse(null);
		record(p, userId, u == null ? null : u.getEmail(), "TWO_STEP_RESET", "Turned off their two-step sign-in so they can set it up again.");
	}

	/** Ends a person's access at once. Their history (tasks, punches, notes) stays in the practice. */
	@Transactional
	public void removeMember(UserPrincipal p, UUID userId) {
		RoleGuard.requireOrgAccess(p, PERM);
		UUID org = p.organizationId();
		if (userId.equals(p.userId())) {
			throw ApiException.forbidden("You can't remove yourself.");
		}
		Membership m = memberships.findByUserIdAndOrganizationId(userId, org)
				.orElseThrow(() -> ApiException.notFound("This person is not in your practice."));
		if (m.getRole() == OrgRole.OWNER) {
			throw ApiException.forbidden("The owner can't be removed.");
		}
		User u = users.findById(userId).orElse(null);
		staff.findByOrganizationIdAndUserId(org, userId).ifPresent(s -> {
			s.setUserId(null);
			staff.save(s);
		});
		memberships.delete(m);
		memberships.flush();
		membershipAccess.evict(userId, org);
		entitlements.evict(org);
		events.publishEvent(new MemberRemovedEvent(org, userId, p.userId()));
		record(p, userId, u == null ? null : u.getEmail(), "ACCESS_REMOVED",
				"Was " + practiceRoles.label(org, PracticeRoles.keyOf(m.getRole(), m.getCustomRoleId())));
	}

	/* ══ Accepting (public, by link) ═══════════════════════════════════ */

	@Transactional(readOnly = true)
	public InvitePreview preview(String token) {
		Invitation inv = usableInvite(token);
		Organization org = organizations.findById(inv.getOrganizationId())
				.orElseThrow(() -> ApiException.notFound("This invite link is not valid."));
		String inviter = inv.getInvitedBy() == null ? null : users.findById(inv.getInvitedBy()).map(User::getFullName).orElse(null);
		boolean existing = users.findByEmailIgnoreCase(inv.getEmail()).isPresent();
		String key = PracticeRoles.keyOf(inv.getRole(), inv.getCustomRoleId());
		return new InvitePreview(org.getName(), inv.getEmail(), inv.getFullName(), key,
				practiceRoles.label(org.getId(), key), inviter,
				inv.getExpiresAt(), existing);
	}

	@Transactional
	public AuthResponse accept(String token, AcceptRequest r) {
		Invitation inv = usableInvite(token);
		UUID org = inv.getOrganizationId();
		Instant now = Instant.now();

		User user = users.findByEmailIgnoreCase(inv.getEmail()).orElse(null);
		if (user != null && memberships.findByUserId(user.getId()).isPresent()) {
			boolean here = memberships.findByUserIdAndOrganizationId(user.getId(), org).isPresent();
			throw ApiException.conflict(here
					? "You already have access to this practice. Sign in instead."
					: "This email already belongs to another practice. One login can join one practice for now.");
		}
		// The invite already holds a seat; other open invites keep theirs.
		int otherOpen = (int) invitations.findByOrganizationIdAndAcceptedAtIsNullAndCancelledAtIsNullOrderByCreatedAtDesc(org)
				.stream().filter(i -> i.isOpen(now) && !i.getId().equals(inv.getId())).count();
		entitlements.requireSeatForNewMember(org, otherOpen);

		if (user == null) {
			user = new User();
			user.setEmail(inv.getEmail());
		}
		// Opening the emailed link proves the person owns the address.
		user.setFullName(acceptName(r));
		user.setPasswordHash(passwordEncoder.encode(r.password()));
		user.setEmailVerified(true);
		user = users.saveAndFlush(user);

		Membership m = new Membership();
		m.setUserId(user.getId());
		m.setOrganizationId(org);
		String inviteKey = PracticeRoles.keyOf(inv.getRole(), inv.getCustomRoleId());
		RoleInfo joined = practiceRoles.find(org, inviteKey).orElse(null);
		if (joined == null || joined.locked()) {
			m.setRole(OrgRole.MEMBER); // the role was removed since the invite was sent
		} else {
			m.setRole(OrgRole.valueOf(joined.base()));
			m.setCustomRoleId(joined.customId());
		}
		memberships.saveAndFlush(m);
		membershipAccess.evict(user.getId(), org);
		entitlements.evict(org);

		if (inv.getStaffMemberId() != null) {
			UUID uid = user.getId();
			staff.findByIdAndOrganizationId(inv.getStaffMemberId(), org)
					.filter(s -> s.getUserId() == null)
					.ifPresent(s -> {
						s.setUserId(uid);
						staff.save(s);
					});
		}
		inv.setAcceptedAt(now);
		invitations.save(inv);
		// Other modules (Projects) add the new person to what they were invited to.
		events.publishEvent(new InvitationAcceptedEvent(org, user.getId(), user.getEmail(), inv.getInvitedBy()));

		AccessAuditEntry a = new AccessAuditEntry();
		a.setOrganizationId(org);
		a.setActorUserId(user.getId());
		a.setActorName(user.getFullName());
		a.setSubjectUserId(user.getId());
		a.setSubjectEmail(user.getEmail());
		a.setAction("INVITE_ACCEPTED");
		a.setDetail("Joined as " + (joined == null ? roleLabel("MEMBER") : joined.name()));
		audit.save(a);

		return authService.sessionFor(user);
	}

	/* ══ helpers ═══════════════════════════════════════════════════════ */

	private Seats seats(UUID org, Instant now) {
		Entitlements e = entitlements.forOrganization(org);
		int reserved = (int) invitations.findByOrganizationIdAndAcceptedAtIsNullAndCancelledAtIsNullOrderByCreatedAtDesc(org)
				.stream().filter(i -> i.isOpen(now)).count();
		return new Seats(e.members(), reserved, e.maxMembers(), e.trialActive());
	}

	/** A role an admin may hand out: any of the practice's roles except owner and hidden roles. */
	private RoleInfo assignableRole(UUID org, String raw) {
		RoleInfo role = practiceRoles.find(org, raw).orElseThrow(() -> ApiException.badRequest("Choose a valid role."));
		if (role.locked()) {
			throw ApiException.forbidden("The owner role can't be given to someone else.");
		}
		if (role.hidden()) {
			throw ApiException.badRequest(role.name() + " is hidden. Show it again in Customize roles to use it.");
		}
		return role;
	}

	/** Checks a staff/provider record can be linked to {@code forUser} (null = a new invite). */
	private UUID linkableRecord(UUID org, UUID staffId, UUID forUser) {
		if (staffId == null) {
			return null;
		}
		StaffMember s = staff.findByIdAndOrganizationId(staffId, org)
				.orElseThrow(() -> ApiException.notFound("That staff or provider record was not found."));
		if (s.getUserId() != null && !s.getUserId().equals(forUser)) {
			throw ApiException.conflict(staffName(s) + " is already linked to another login.");
		}
		return s.getId();
	}

	private Invitation openInvite(UUID org, UUID id) {
		Invitation inv = invitations.findByIdAndOrganizationId(id, org)
				.orElseThrow(() -> ApiException.notFound("Invite not found."));
		if (inv.getAcceptedAt() != null || inv.getCancelledAt() != null) {
			throw ApiException.badRequest("This invite was already " + (inv.getAcceptedAt() != null ? "accepted." : "cancelled."));
		}
		return inv;
	}

	private Invitation usableInvite(String token) {
		if (token == null || token.isBlank() || token.length() > 100) {
			throw ApiException.notFound("This invite link is not valid.");
		}
		Invitation inv = invitations.findByTokenHash(hash(token))
				.orElseThrow(() -> ApiException.notFound("This invite link is not valid. Ask your practice to send a new one."));
		switch (inv.status(Instant.now())) {
			case "ACCEPTED" -> throw ApiException.badRequest("This invite was already used. Sign in instead.");
			case "CANCELLED" -> throw new ApiException(HttpStatus.GONE, "This invite was cancelled. Ask your practice to send a new one.");
			case "EXPIRED" -> throw new ApiException(HttpStatus.GONE, "This invite link has expired. Ask your practice to send a new one.");
			default -> {
			}
		}
		return inv;
	}

	private void sendMail(Invitation inv, String token, UserPrincipal p) {
		String practice = organizations.findById(inv.getOrganizationId()).map(Organization::getName).orElse("your practice");
		mailer.send(inv.getEmail(), practice, actorName(p),
				practiceRoles.label(inv.getOrganizationId(), PracticeRoles.keyOf(inv.getRole(), inv.getCustomRoleId())),
				mailer.linkFor(inv.getOrganizationId(), token));
	}

	private InviteResponse toInvite(Invitation i, Instant now) {
		String staffName = i.getStaffMemberId() == null ? null
				: staff.findById(i.getStaffMemberId()).map(TeamService::staffName).orElse(null);
		String by = i.getInvitedBy() == null ? null : users.findById(i.getInvitedBy()).map(User::getFullName).orElse(null);
		return new InviteResponse(i.getId(), i.getEmail(), i.getFullName(), PracticeRoles.keyOf(i.getRole(), i.getCustomRoleId()),
				i.getStaffMemberId(), staffName,
				by, i.getCreatedAt(), sentAt(i), i.getExpiresAt(), i.status(now));
	}

	/** Every send (first or resend) sets the link to expire INVITE_TTL later, so the send time follows from it. */
	private static Instant sentAt(Invitation i) {
		if (i.getExpiresAt() == null) {
			return i.getCreatedAt();
		}
		Instant sent = i.getExpiresAt().minus(INVITE_TTL);
		return i.getCreatedAt() != null && sent.isBefore(i.getCreatedAt()) ? i.getCreatedAt() : sent;
	}

	private void record(UserPrincipal p, UUID subjectUserId, String subjectEmail, String action, String detail) {
		AccessAuditEntry a = new AccessAuditEntry();
		a.setOrganizationId(p.organizationId());
		a.setActorUserId(p.userId());
		a.setActorName(actorName(p));
		a.setSubjectUserId(subjectUserId);
		a.setSubjectEmail(subjectEmail);
		a.setAction(action);
		a.setDetail(detail);
		audit.save(a);
	}

	private String actorName(UserPrincipal p) {
		return users.findById(p.userId()).map(User::getFullName).orElse(p.email());
	}

	private Map<UUID, User> usersById(List<UUID> ids) {
		return users.findAllById(ids).stream().collect(Collectors.toMap(User::getId, Function.identity()));
	}

	static String staffName(StaffMember s) {
		String first = s.getPreferredName() != null && !s.getPreferredName().isBlank() ? s.getPreferredName() : s.getFirstName();
		return (first + " " + s.getLastName()).trim();
	}

	private static String clean(String v) {
		return v == null || v.isBlank() ? null : v.trim();
	}

	private static String acceptName(AcceptRequest r) {
		if (r.firstName() != null || r.lastName() != null) {
			String first = PersonNames.require(r.firstName(), true, "First name");
			String last = PersonNames.require(r.lastName(), true, "Last name");
			return PersonNames.compose(first, last);
		}
		return PersonNames.requireFullName(r.fullName(), "Name");
	}

	private String newToken() {
		byte[] bytes = new byte[32];
		random.nextBytes(bytes);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	static String hash(String token) {
		try {
			byte[] d = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(d);
		} catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}
}
