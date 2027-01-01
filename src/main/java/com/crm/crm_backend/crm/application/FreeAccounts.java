package com.crm.crm_backend.crm.application;

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.crm.api.dto.NetworkDtos.AccountBody;
import com.crm.crm_backend.crm.api.dto.NetworkDtos.AccountOffer;
import com.crm.crm_backend.identity.api.dto.AuthResponse;
import com.crm.crm_backend.identity.application.AuthService;
import com.crm.crm_backend.identity.domain.PlatformRole;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.organization.application.SlugService;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.domain.OrgRole;
import com.crm.crm_backend.organization.domain.Organization;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.organization.infrastructure.OrganizationRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.validation.PersonNames;

/**
 * The free account of an office that receives referrals. It opens the referral pages only and never ends. The office
 * makes one before it can see or answer a referral with the secure link. Referrals move into the account after Utessa checked the practice.
 */
@Service
public class FreeAccounts {

	private final UserRepository users;
	private final OrganizationRepository organizations;
	private final MembershipRepository memberships;
	private final PasswordEncoder passwords;
	private final SlugService slugs;
	private final AuthService auth;
	private final ReferralLinks links;

	public FreeAccounts(UserRepository users, OrganizationRepository organizations, MembershipRepository memberships, PasswordEncoder passwords,
			SlugService slugs, AuthService auth, ReferralLinks links) {
		this.users = users;
		this.organizations = organizations;
		this.memberships = memberships;
		this.passwords = passwords;
		this.slugs = slugs;
		this.auth = auth;
		this.links = links;
	}

	public boolean has(String email) {
		return users.existsByEmailIgnoreCase(email);
	}

	/** For somebody who already proved this email with a code. */
	public AccountOffer offer(ReferralLinks.Link link) {
		return new AccountOffer(link.email(), has(link.email()), links.received(link.email()), link.id());
	}

	/** {@code email} was proved with the one-time code, so no second code is needed. */
	@Transactional
	public AuthResponse create(String email, AccountBody body) {
		if (users.existsByEmailIgnoreCase(email)) {
			throw ApiException.conflict("This email already has a Utessa account. Please sign in.");
		}
		User user = new User();
		user.setEmail(email.trim().toLowerCase());
		user.setFullName(PersonNames.requireFullName(body.fullName(), "Name"));
		user.setPasswordHash(passwords.encode(body.password()));
		user.setPhone(digitsOnlyPhone(body.phone()));
		user.setEmailVerified(true);
		user.setPlatformRole(PlatformRole.NONE);
		users.saveAndFlush(user);

		Instant now = Instant.now();
		Organization org = new Organization();
		org.setName(body.practiceName().trim());
		org.setSlug(slugs.uniqueSlug(body.practiceName()));
		org.setTeamSizeBand(body.teamSizeBand());
		org.setTrialStartsAt(now);
		org.setTrialEndsAt(now); // no trial: nothing ends and nothing is charged later
		org.setReferralsFree(true);
		org.setTermsAccepted(true);
		org.setOnboardingDone(true);
		org.setEnabledServices(new HashSet<>(Set.of("crm")));
		organizations.saveAndFlush(org);

		Membership m = new Membership();
		m.setUserId(user.getId());
		m.setOrganizationId(org.getId());
		m.setRole(OrgRole.OWNER);
		memberships.saveAndFlush(m);
		return auth.sessionFor(user);
	}

	private static String digitsOnlyPhone(String value) {
		String phone = CrmSupport.clean(value);
		if (phone == null) {
			throw ApiException.badRequest("Enter your phone number.");
		}
		if (!phone.chars().allMatch(Character::isDigit)) {
			throw ApiException.badRequest("Phone number can only contain digits.");
		}
		return phone;
	}
}
