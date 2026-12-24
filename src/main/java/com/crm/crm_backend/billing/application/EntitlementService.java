package com.crm.crm_backend.billing.application;

import org.springframework.beans.factory.annotation.Value;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.billing.domain.OrganizationSubscription;
import com.crm.crm_backend.billing.domain.SubscriptionItem;
import com.crm.crm_backend.billing.domain.SubscriptionItemStatus;
import com.crm.crm_backend.billing.infrastructure.OrganizationSubscriptionRepository;
import com.crm.crm_backend.billing.infrastructure.SubscriptionItemRepository;
import com.crm.crm_backend.organization.domain.Organization;
import com.crm.crm_backend.organization.infrastructure.OrganizationRepository;
import com.crm.crm_backend.shared.exception.ApiException;

/**
 * The single answer to "what may this practice use right now?". Trial access and paid
 * entitlements are kept apart:
 * <ul>
 * <li><b>Trial</b> (from signup until it ends or paid billing starts — then it's over for good,
 * even if the subscription is cancelled later): all four modules,
 * owner + {@code billing.trial-max-members} team members.</li>
 * <li><b>Paid</b>: the modules and seats on the Stripe subscription. A module booked for removal
 * stays available until the renewal; a scheduled cancellation keeps access until period end.</li>
 * <li><b>Payment overdue</b>: paid access continues during the grace period, then stops.</li>
 * </ul>
 * Restricting access never deletes data. Billing, workspace, team and sign-in are never blocked.
 */
@Service
public class EntitlementService {

	/** How long a computed answer is reused (billing changes evict it immediately). */
	private static final Duration CACHE_TTL = Duration.ofSeconds(20);
	private static final Set<String> PAID_LIVE = Set.of("active", "past_due");

	public enum State {
		/** Free trial: all modules. */
		TRIAL,
		/** Paid subscription in good standing. */
		ACTIVE,
		/** Payment failed; still usable until the grace period ends. */
		PAST_DUE,
		/** Grace period over or subscription unpaid: modules blocked until payment. */
		RESTRICTED,
		/** No paid plan, but the referral pages stay free: a free account, or a practice in the referral network. */
		FREE,
		/** No trial left and no paid subscription (never subscribed, cancelled, or first payment pending). */
		INACTIVE
	}

	public record Entitlements(
			UUID organizationId,
			State state,
			boolean trialActive,
			Instant trialEndsAt,
			boolean paidActive,
			Set<String> modules,
			/** Team members allowed besides the owner. */
			int maxMembers,
			/** Team members now (owner excluded). */
			int members,
			boolean paymentOverdue,
			Instant gracePeriodEndsAt,
			boolean cancellationScheduled,
			/** When access ends (trial end, cancellation date, grace end), if known. */
			Instant accessEndsAt,
			String subscriptionStatus,
			/** The practice has paid before (so a lapse means "subscription ended", not "trial ended"). */
			boolean everPaid,
			/** Keeps the referral pages when the plan has no Patient Access. */
			boolean referralsFree,
			/** Days of free trial a free account can still start; 0 when it had one or has paid before. */
			int trialDaysAvailable,
			Instant computedAt
	) {
		public boolean allows(BillingModule module) {
			return modules.contains(module.key());
		}

		/** Patient Access is not paid for, so only the referral pages work. */
		public boolean referralsOnly() {
			return referralsFree && !allows(BillingModule.CRM);
		}

		/** For the app's menus: the paid modules, and Patient Access when at least its referral pages work. */
		public Set<String> visibleModules() {
			if (!referralsOnly()) {
				return modules;
			}
			Set<String> all = new TreeSet<>(modules);
			all.add(BillingModule.CRM.key());
			return all;
		}

		public int seatsLeft() {
			return Math.max(0, maxMembers - members);
		}
	}

	private record Cached(Entitlements value, Instant at) {
	}

	private final OrganizationRepository organizations;
	private final OrganizationSubscriptionRepository subscriptions;
	private final SubscriptionItemRepository items;
	private final BillingAccess access;
	private final StripeProperties props;
	private final int freeMaxMembers;
	private final Map<UUID, Cached> cache = new ConcurrentHashMap<>();

	public EntitlementService(OrganizationRepository organizations, OrganizationSubscriptionRepository subscriptions,
			SubscriptionItemRepository items, BillingAccess access, StripeProperties props,
			@Value("${referrals.free-max-members:10}") int freeMaxMembers) {
		this.freeMaxMembers = freeMaxMembers;
		this.organizations = organizations;
		this.subscriptions = subscriptions;
		this.items = items;
		this.access = access;
		this.props = props;
	}

	public Entitlements forOrganization(UUID orgId) {
		Cached c = cache.get(orgId);
		Instant now = Instant.now();
		if (c != null && c.at().plus(CACHE_TTL).isAfter(now)) {
			return c.value();
		}
		Entitlements e = compute(orgId, now);
		cache.put(orgId, new Cached(e, now));
		return e;
	}

	/** Called whenever billing state changes (sync, payment failure, cancellation). */
	public void evict(UUID orgId) {
		if (orgId != null) {
			cache.remove(orgId);
		}
	}

	/** A free account's one free trial: the same as at signup, without a card. When it ends the account is free again. */
	public Entitlements startTrial(UUID orgId) {
		evict(orgId);
		Entitlements e = forOrganization(orgId);
		if (e.trialActive()) {
			return e; // a second click
		}
		Instant now = Instant.now();
		if (e.trialDaysAvailable() == 0
				|| organizations.startFirstTrial(orgId, now, now.plus(Duration.ofDays(e.trialDaysAvailable()))) == 0) {
			throw ApiException.conflict("Your practice can't start a free trial. Choose a plan in Billing instead.");
		}
		evict(orgId);
		return forOrganization(orgId);
	}

	/** For background jobs: is the module part of the plan now? The free referral pages count as Patient Access. */
	public boolean works(UUID orgId, BillingModule module) {
		return forOrganization(orgId).visibleModules().contains(module.key());
	}

	/** 402 unless the practice may use this module right now. */
	public void requireModule(UUID orgId, BillingModule module) {
		Entitlements e = forOrganization(orgId);
		if (e.allows(module)) {
			return;
		}
		String why = switch (e.state()) {
			case RESTRICTED -> "Your subscription payment is overdue, so " + module.label()
					+ " is paused. Update your payment method in Billing to restore access — your data is safe.";
			case INACTIVE, FREE -> e.everPaid()
					? "Your subscription has ended. Start a new subscription in Billing to use " + module.label() + " again — your data is safe."
					: e.state() == State.FREE ? "Your free account has the referral pages. Choose a plan in Billing to use all of " + module.label() + "."
					: "Your free trial has ended. Choose a plan in Billing to keep using " + module.label() + ".";
			default -> module.label() + " isn't part of your plan. Add it in Billing to use it.";
		};
		throw new ApiException(HttpStatus.PAYMENT_REQUIRED, why);
	}

	/**
	 * Call before adding a team member (owner excluded): 402 when the trial's member cap or the
	 * paid seat count is reached. Use from any future invite / add-member flow.
	 */
	public void requireSeatForNewMember(UUID orgId) {
		requireSeatForNewMember(orgId, 0);
	}

	/**
	 * Like {@link #requireSeatForNewMember(UUID)}, but {@code reserved} seats are already promised to
	 * open invites, so they are not free for one more person.
	 */
	public void requireSeatForNewMember(UUID orgId, int reserved) {
		Entitlements e = forOrganization(orgId);
		if (e.seatsLeft() - Math.max(0, reserved) > 0) {
			return;
		}
		throw new ApiException(HttpStatus.PAYMENT_REQUIRED, e.state() == State.FREE ? "The free account includes up to " + e.maxMembers() + " team members besides the owner."
				: e.trialActive()
				? "The free trial includes up to " + e.maxMembers() + " team members besides the owner."
				: "All " + e.maxMembers() + " paid seats are in use. Add seats in Billing to invite more team members.");
	}

	Entitlements compute(UUID orgId, Instant now) {
		Organization org = organizations.findById(orgId).orElse(null);
		if (org == null) {
			return new Entitlements(orgId, State.INACTIVE, false, null, false, Set.of(), 0, 0, false, null, false, null,
					OrganizationSubscription.STATUS_NONE, false, false, 0, now);
		}
		OrganizationSubscription row = subscriptions.findByOrganizationId(orgId).orElse(null);
		int members = access.billableMembers(orgId);
		String status = row == null ? OrganizationSubscription.STATUS_NONE : row.getSubscriptionStatus();
		boolean hasLiveSubscription = row != null && row.getStripeSubscriptionId() != null
				&& !SubscriptionSyncService.ENDED.contains(status);

		// ── trial: from signup; ends for good once paid billing has started (even if cancelled later) ──
		Instant trialEnd = org.getTrialEndsAt();
		if (row != null && "trialing".equals(status) && row.getTrialEnd() != null) {
			trialEnd = row.getTrialEnd();
		}
		boolean billingStarted = (row != null && row.getPaidBillingStartedAt() != null)
				|| (hasLiveSubscription && !"trialing".equals(status) && !"incomplete".equals(status));
		boolean trialActive = trialEnd != null && trialEnd.isAfter(now) && !billingStarted;

		// ── paid entitlement from the subscription ──
		Set<String> paidModules = new TreeSet<>();
		int paidSeats = 0;
		if (row != null && row.getStripeSubscriptionId() != null) {
			for (SubscriptionItem i : items.findBySubscriptionIdAndStatusIn(row.getId(),
					List.of(SubscriptionItemStatus.ACTIVE, SubscriptionItemStatus.SCHEDULED_REMOVAL))) {
				if (i.isSeat()) {
					paidSeats = i.getQuantity();
				} else {
					paidModules.add(i.getModuleKey());
				}
			}
		}
		Instant graceEnd = null;
		boolean overdue = "past_due".equals(status) || "unpaid".equals(status);
		if ("past_due".equals(status)) {
			graceEnd = row.getGracePeriodEndsAt();
			if (graceEnd == null) {
				// Missed webhook: count the grace period from the start of the unpaid period.
				Instant from = row.getPaymentFailedAt() != null ? row.getPaymentFailedAt()
						: row.getCurrentPeriodStart() != null ? row.getCurrentPeriodStart() : now;
				graceEnd = from.plus(Duration.ofDays(props.gracePeriodDays()));
			}
		}
		boolean paidActive = PAID_LIVE.contains(status) && !("past_due".equals(status) && !graceEnd.isAfter(now));
		boolean cancelScheduled = row != null && (row.isCancelAtPeriodEnd() || row.getCancelAt() != null)
				&& hasLiveSubscription;

		State state;
		Set<String> modules;
		int maxMembers;
		Instant accessEnds;
		if (trialActive) {
			state = State.TRIAL;
			modules = allModules();
			maxMembers = props.trialMaxMembers();
			accessEnds = trialEnd;
		} else if (paidActive) {
			state = "past_due".equals(status) ? State.PAST_DUE : State.ACTIVE;
			modules = paidModules;
			maxMembers = paidSeats;
			accessEnds = "past_due".equals(status) ? graceEnd
					: cancelScheduled ? (row.getCancelAt() != null ? row.getCancelAt() : row.getCurrentPeriodEnd()) : null;
		} else if (overdue) {
			state = State.RESTRICTED;
			modules = Set.of();
			maxMembers = paidSeats;
			accessEnds = graceEnd;
		} else {
			state = org.isReferralsFree() ? State.FREE : State.INACTIVE;
			modules = Set.of();
			maxMembers = org.isReferralsFree() ? freeMaxMembers : 0;
			accessEnds = null;
		}
		boolean everPaid = row != null && row.getPaidBillingStartedAt() != null;
		boolean hadTrial = org.getTrialEndsAt().isAfter(org.getTrialStartsAt());
		int trialDays = state == State.FREE && !hadTrial && !everPaid && !hasLiveSubscription ? props.trialDays() : 0;
		return new Entitlements(orgId, state, trialActive, trialEnd, paidActive, Set.copyOf(modules), maxMembers, members,
				overdue, graceEnd, cancelScheduled, accessEnds, status, everPaid, org.isReferralsFree(), trialDays, now);
	}

	private static Set<String> allModules() {
		Set<String> all = new TreeSet<>();
		Arrays.stream(BillingModule.values()).forEach(m -> all.add(m.key()));
		return all;
	}
}
