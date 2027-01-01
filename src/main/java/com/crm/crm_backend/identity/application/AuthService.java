package com.crm.crm_backend.identity.application;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.Set;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.identity.api.dto.AuthResponse;
import com.crm.crm_backend.identity.api.dto.LoginRequest;
import com.crm.crm_backend.identity.api.dto.MeResponse;
import com.crm.crm_backend.identity.api.dto.ResendCodeRequest;
import com.crm.crm_backend.identity.api.dto.SignupRequest;
import com.crm.crm_backend.identity.api.dto.SignupResponse;
import com.crm.crm_backend.identity.api.dto.VerifyEmailRequest;
import com.crm.crm_backend.identity.domain.PlatformRole;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.onboarding.application.VerificationService;
import com.crm.crm_backend.organization.application.SlugService;
import com.crm.crm_backend.organization.application.RolePermissions;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.domain.OrgRole;
import com.crm.crm_backend.organization.domain.Organization;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.organization.application.PracticeRoles;
import com.crm.crm_backend.organization.infrastructure.OrganizationRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.validation.PersonNames;
import com.crm.crm_backend.shared.security.AppProperties;
import com.crm.crm_backend.shared.security.JwtService;
import com.crm.crm_backend.shared.security.UserPrincipal;

@Service
public class AuthService {

	private static final Set<String> ALLOWED_SERVICES = Set.of("crm", "ops", "mkt", "tc", "pm");

	private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AuthService.class);

	private final UserRepository userRepository;
	private final OrganizationRepository organizationRepository;
	private final MembershipRepository membershipRepository;
	private final PasswordEncoder passwordEncoder;
	private final JwtService jwtService;
	private final VerificationService verificationService;
	private final SlugService slugService;
	private final AppProperties appProperties;
	private final RolePermissions rolePermissions;
	private final PracticeRoles practiceRoles;
	private final com.crm.crm_backend.onboarding.application.ToursSeen toursSeen;
	private final org.springframework.beans.factory.ObjectProvider<com.crm.crm_backend.billing.application.EntitlementService> entitlements;
	private final org.springframework.beans.factory.ObjectProvider<com.crm.crm_backend.shared.security.OwnTimeTracking> ownTime;

	private final SessionService sessions;
	private final TwoStepService twoStep;
	private final TwoStepPolicy twoStepPolicy;
	private final LoginLimiter limiter;

	public AuthService(
			UserRepository userRepository,
			OrganizationRepository organizationRepository,
			MembershipRepository membershipRepository,
			PasswordEncoder passwordEncoder,
			JwtService jwtService,
			VerificationService verificationService,
			SlugService slugService,
			AppProperties appProperties,
			RolePermissions rolePermissions,
			PracticeRoles practiceRoles,
			com.crm.crm_backend.onboarding.application.ToursSeen toursSeen,
			org.springframework.beans.factory.ObjectProvider<com.crm.crm_backend.billing.application.EntitlementService> entitlements,
			org.springframework.beans.factory.ObjectProvider<com.crm.crm_backend.shared.security.OwnTimeTracking> ownTime,
			SessionService sessions,
			TwoStepService twoStep,
			TwoStepPolicy twoStepPolicy,
			LoginLimiter limiter
	) {
		this.limiter = limiter;
		this.twoStepPolicy = twoStepPolicy;
		this.sessions = sessions;
		this.twoStep = twoStep;
		this.practiceRoles = practiceRoles;
		this.toursSeen = toursSeen;
		this.entitlements = entitlements;
		this.ownTime = ownTime;
		this.userRepository = userRepository;
		this.organizationRepository = organizationRepository;
		this.membershipRepository = membershipRepository;
		this.passwordEncoder = passwordEncoder;
		this.jwtService = jwtService;
		this.verificationService = verificationService;
		this.slugService = slugService;
		this.appProperties = appProperties;
		this.rolePermissions = rolePermissions;
	}

	@Transactional
	public SignupResponse signup(SignupRequest request) {
		String email = request.email().trim().toLowerCase();
		if (userRepository.existsByEmailIgnoreCase(email)) {
			throw ApiException.conflict("An account with this email already exists.");
		}

		User user = new User();
		user.setEmail(email);
		user.setFullName(signupName(request));
		user.setPasswordHash(passwordEncoder.encode(request.password()));
		user.setPhone(digitsOnlyPhone(request.phone()));
		user.setEmailVerified(false);
		user.setPlatformRole(PlatformRole.NONE);
		userRepository.save(user);

		Instant trialStart = Instant.now();
		Organization org = new Organization();
		org.setName(request.organizationName().trim());
		org.setSlug(slugService.uniqueSlug(request.organizationName()));
		org.setTeamSizeBand(request.teamSizeBand());
		org.setTrialStartsAt(trialStart);
		org.setTrialEndsAt(trialStart.plus(appProperties.trial().days(), ChronoUnit.DAYS));
		org.setTermsAccepted(request.termsAccepted());
		org.setNewsOptIn(request.newsOptIn());
		org.setOnboardingDone(false);
		org.setEnabledServices(new HashSet<>(Set.of("crm", "ops", "mkt", "tc", "pm")));
		organizationRepository.save(org);

		Membership membership = new Membership();
		membership.setUserId(user.getId());
		membership.setOrganizationId(org.getId());
		membership.setRole(OrgRole.OWNER);
		membershipRepository.save(membership);

		verificationService.issueCode(email);

		boolean requiresDemo = request.teamSizeBand() != null && request.teamSizeBand() > 300;
		return new SignupResponse(
				"Account created. Check your email for a verification code.",
				email,
				requiresDemo
		);
	}

	@Transactional
	public AuthResponse verifyEmail(VerifyEmailRequest request) {
		String email = request.email().trim().toLowerCase();
		User user = userRepository.findByEmailIgnoreCase(email)
				.orElseThrow(() -> ApiException.notFound("No account found for that email."));

		verificationService.verifyCode(email, request.code());
		user.setEmailVerified(true);
		userRepository.save(user);

		return issueAuth(user);
	}

	@Transactional
	public void resendCode(ResendCodeRequest request) {
		String email = request.email().trim().toLowerCase();
		User user = userRepository.findByEmailIgnoreCase(email)
				.orElseThrow(() -> ApiException.notFound("No account found for that email."));
		if (user.isEmailVerified()) {
			throw ApiException.badRequest("Email is already verified.");
		}
		verificationService.requireResendAllowed(email);
		verificationService.issueCode(email);
	}

	/** A finished sign-in ({@code auth}), or a ticket for the two-step code ({@code twoStepTicket}). */
	public record LoginResult(AuthResponse auth, String twoStepTicket) {
	}

	@Transactional(readOnly = true)
	public LoginResult login(LoginRequest request) {
		String email = request.email().trim().toLowerCase();
		limiter.check(email);
		User user = userRepository.findByEmailIgnoreCase(email).orElse(null);
		if (user == null) {
			limiter.wrongPassword(email);
			throw ApiException.unauthorized("Invalid email or password.");
		}
		if (!passwordEncoder.matches(request.password(), user.getPasswordHash())) {
			limiter.wrongPassword(email);
			sessions.recordSignIn(user.getId(), false, "Wrong password");
			throw ApiException.unauthorized("Invalid email or password.");
		}
		limiter.clear(email);
		requireVerifiedEmail(user);
		if (twoStep.enabled(user.getId())) {
			// Password right; the session starts only after the code
			return new LoginResult(null, twoStep.startChallenge(user.getId()));
		}
		AuthResponse auth = issueAuth(user);
		sessions.recordSignIn(user.getId(), true, null);
		return new LoginResult(auth, null);
	}

	/** The second step: the code from the authenticator app or a backup code. */
	@Transactional(readOnly = true)
	public AuthResponse completeTwoStep(String ticket, String code) {
		TwoStepService.Verdict v = twoStep.verifyChallenge(ticket, code);
		if (!v.ok()) {
			if (v.userId() != null) {
				sessions.recordSignIn(v.userId(), false, "Wrong two-step code");
			}
			throw v.ticketDead() ? ApiException.unauthorized(v.message()) : ApiException.badRequest(v.message());
		}
		User user = userRepository.findById(v.userId()).orElseThrow(() -> ApiException.unauthorized("Sign in again."));
		requireVerifiedEmail(user);
		AuthResponse auth = issueAuth(user);
		sessions.recordSignIn(user.getId(), true, v.usedBackupCode() ? "Backup code" : null);
		return auth;
	}

	@Transactional(readOnly = true)
	public MeResponse me(UserPrincipal principal) {
		User user = userRepository.findById(principal.userId())
				.orElseThrow(() -> ApiException.unauthorized("User not found."));
		if (user.isSuperAdmin() || principal.superAdmin()) {
			return toSuperAdminMe(user);
		}
		Organization org = organizationRepository.findById(principal.organizationId())
				.orElseThrow(() -> ApiException.unauthorized("Organization not found."));
		Membership membership = membershipRepository.findByUserIdAndOrganizationId(user.getId(), org.getId())
				.orElseThrow(() -> ApiException.forbidden("You are not a member of this organization."));
		return toOrgMe(user, org, membership);
	}

	@Transactional
	public MeResponse completeWelcome(UserPrincipal principal, String orgType, String ehrName, Set<String> services) {
		if (principal.superAdmin()) {
			throw ApiException.badRequest("Platform super admins do not complete practice onboarding.");
		}
		Organization org = organizationRepository.findById(principal.organizationId())
				.orElseThrow(() -> ApiException.notFound("Organization not found."));
		if (orgType != null && !orgType.isBlank()) {
			org.setOrgType(orgType.trim());
		}
		if (ehrName != null && !ehrName.isBlank()) {
			org.setEhrName(ehrName.trim());
		}
		if (services != null && !services.isEmpty()) {
			Set<String> cleaned = new HashSet<>();
			for (String service : services) {
				if (ALLOWED_SERVICES.contains(service)) {
					cleaned.add(service);
				}
			}
			if (!cleaned.isEmpty()) {
				org.setEnabledServices(cleaned);
			}
		}
		org.setOnboardingDone(true);
		organizationRepository.save(org);

		User user = userRepository.findById(principal.userId())
				.orElseThrow(() -> ApiException.unauthorized("User not found."));
		Membership membership = membershipRepository.findByUserIdAndOrganizationId(user.getId(), org.getId())
				.orElseThrow(() -> ApiException.forbidden("You are not a member of this organization."));
		return toOrgMe(user, org, membership);
	}

	/** A fresh session for a user who just joined a practice (for example by accepting an invite). */
	@Transactional(readOnly = true)
	public AuthResponse sessionFor(User user) {
		return issueAuth(user);
	}

	private void requireVerifiedEmail(User user) {
		if (!user.isSuperAdmin() && !user.isEmailVerified()) {
			throw ApiException.forbidden("Please verify your email address before signing in.");
		}
	}

	private AuthResponse issueAuth(User user) {
		requireVerifiedEmail(user);
		if (user.isSuperAdmin()) {
			String token = jwtService.generateToken(
					user.getId(),
					null,
					user.getEmail(),
					"SUPERADMIN",
					user.isEmailVerified(),
					true,
					sessions.start(user.getId(), null)
			);
			return new AuthResponse(token, toSuperAdminMe(user));
		}

		Membership membership = membershipRepository.findByUserId(user.getId())
				.orElseThrow(() -> ApiException.forbidden("No organization membership found."));
		Organization org = organizationRepository.findById(membership.getOrganizationId())
				.orElseThrow(() -> ApiException.notFound("Organization not found."));

		String token = jwtService.generateToken(
				user.getId(),
				org.getId(),
				user.getEmail(),
				membership.getRole().name(),
				user.isEmailVerified(),
				false,
				sessions.start(user.getId(), org.getId())
		);
		return new AuthResponse(token, toOrgMe(user, org, membership));
	}

	private MeResponse toSuperAdminMe(User user) {
		return new MeResponse(
				user.getId(),
				user.getEmail(),
				user.getFullName(),
				user.isEmailVerified(),
				true,
				null,
				null,
				"SUPERADMIN",
				null,
				null,
				true,
				Set.of(),
				Set.of(),
				null,
				null,
				Set.of(),
				true,
				Set.of(),
				false,
				false,
				Set.of(),
				null
		);
	}

	private MeResponse toOrgMe(User user, Organization org, Membership membership) {
		String role = membership.getRole().name();
		String roleKey = PracticeRoles.keyOf(role, membership.getCustomRoleId());
		Set<String> permissions = rolePermissions.effective(org.getId(), role, membership.getCustomRoleId());
		Set<String> visible = visiblePages(org, permissions);
		Set<String> locked = new HashSet<>(permissions);
		locked.removeAll(visible);
		return new MeResponse(
				user.getId(),
				user.getEmail(),
				user.getFullName(),
				user.isEmailVerified(),
				false,
				org.getId(),
				org.getName(),
				role,
				org.getTrialStartsAt(),
				org.getTrialEndsAt(),
				org.isOnboardingDone(),
				org.getEnabledServices(),
				visible,
				roleKey,
				practiceRoles.label(org.getId(), roleKey),
				entitledModules(org),
				tracksOwnTime(org, role),
				toursSeen.list(user.getId()),
				twoStepPolicy.mustSetUp(user.getId(), org.getId()),
				referralsOnly(org),
				locked,
				org.getSlug()
		);
	}

	/** Patient Access pages that need a paid plan. The server refuses them too (ModuleAccessInterceptor). */
	private static final Set<String> PAID_PAGES = Set.of("crmdash", "calls", "recalls", "opportunities", "appointments", "faxes");

	private Set<String> visiblePages(Organization org, Set<String> permissions) {
		if (!referralsOnly(org)) {
			return permissions;
		}
		Set<String> some = new HashSet<>(permissions);
		some.removeAll(PAID_PAGES);
		return some;
	}

	private boolean referralsOnly(Organization org) {
		try {
			var service = entitlements.getIfAvailable();
			return service != null && service.forOrganization(org.getId()).referralsOnly();
		} catch (RuntimeException ex) {
			return false;
		}
	}

	private boolean tracksOwnTime(Organization org, String role) {
		try {
			var t = ownTime.getIfAvailable();
			return t == null || t.tracksOwnTime(org.getId(), role);
		} catch (RuntimeException ex) {
			return true;
		}
	}

	/** What the plan allows; if billing can't answer, fall back to the modules the practice turned on. */
	private Set<String> entitledModules(Organization org) {
		try {
			var service = entitlements.getIfAvailable();
			if (service != null) {
				return Set.copyOf(service.forOrganization(org.getId()).visibleModules());
			}
		} catch (RuntimeException ex) {
			log.warn("Could not read entitlements for organization {}: {}", org.getId(), ex.getMessage());
		}
		return org.getEnabledServices();
	}

	private String blankToNull(String value) {
		if (value == null || value.isBlank()) {
			return null;
		}
		return value.trim();
	}

	private String signupName(SignupRequest request) {
		if (request.firstName() != null || request.lastName() != null) {
			String first = PersonNames.require(request.firstName(), true, "First name");
			String last = PersonNames.require(request.lastName(), true, "Last name");
			return PersonNames.compose(first, last);
		}
		return PersonNames.requireFullName(request.fullName(), "Name");
	}

	private String digitsOnlyPhone(String value) {
		String phone = blankToNull(value);
		if (phone == null) {
			throw ApiException.badRequest("Enter your phone number.");
		}
		if (!phone.chars().allMatch(Character::isDigit)) {
			throw ApiException.badRequest("Phone number can only contain digits.");
		}
		return phone;
	}
}
