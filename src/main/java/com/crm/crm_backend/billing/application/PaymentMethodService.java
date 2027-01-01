package com.crm.crm_backend.billing.application;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.crm.crm_backend.organization.application.PracticeAddresses;
import com.crm.crm_backend.billing.api.dto.BillingDtos.CardResponse;
import com.crm.crm_backend.billing.api.dto.BillingDtos.PaymentMethodResponse;
import com.crm.crm_backend.billing.api.dto.BillingDtos.PaymentMethodsResponse;
import com.crm.crm_backend.billing.api.dto.BillingDtos.SetupSessionResponse;
import com.crm.crm_backend.billing.domain.OrganizationSubscription;
import com.crm.crm_backend.billing.infrastructure.OrganizationSubscriptionRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.stripe.model.Customer;
import com.stripe.model.PaymentMethod;
import com.stripe.model.SetupIntent;
import com.stripe.model.Subscription;
import com.stripe.model.checkout.Session;
import com.stripe.param.CustomerUpdateParams;
import com.stripe.param.SubscriptionUpdateParams;
import com.stripe.param.checkout.SessionCreateParams;

/**
 * Cards a practice pays with: lists them (brand, last 4, expiry, cardholder name — never the full
 * number or CVV), adds another, sets the default, replaces one, and removes one. Card details are
 * typed on Stripe's page only.
 */
@Service
public class PaymentMethodService {

	private static final Logger log = LoggerFactory.getLogger(PaymentMethodService.class);
	private static final String REPLACE_META = "replace_payment_method";

	private final StripeGateway gateway;
	private final StripeProperties props;
	@org.springframework.beans.factory.annotation.Autowired
	private PracticeAddresses addresses;
	private final BillingAccess access;
	private final OrganizationSubscriptionRepository subscriptions;

	public PaymentMethodService(StripeGateway gateway, StripeProperties props, BillingAccess access,
			OrganizationSubscriptionRepository subscriptions) {
		this.gateway = gateway;
		this.props = props;
		this.access = access;
		this.subscriptions = subscriptions;
	}

	/** GET /billing/payment-method — the card the next payment is taken from, if any. */
	public PaymentMethodResponse current(UserPrincipal principal) {
		List<CardResponse> cards = list(principal).cards();
		CardResponse def = cards.stream().filter(c -> Boolean.TRUE.equals(c.defaultCard())).findFirst()
				.orElse(cards.isEmpty() ? null : cards.get(0));
		return new PaymentMethodResponse(def);
	}

	/** GET /billing/payment-methods — every saved card, default first. */
	public PaymentMethodsResponse list(UserPrincipal principal) {
		UUID orgId = access.requireBillingAdmin(principal);
		OrganizationSubscription row = subscriptions.findByOrganizationId(orgId).orElse(null);
		if (row == null || row.getStripeCustomerId() == null) {
			return new PaymentMethodsResponse(List.of());
		}
		String defaultId = defaultPaymentMethodId(row);
		List<CardResponse> cards = new ArrayList<>();
		for (PaymentMethod pm : gateway.listCardPaymentMethods(row.getStripeCustomerId())) {
			CardResponse card = toCard(pm, defaultId);
			if (card != null) {
				cards.add(card);
			}
		}
		cards.sort((a, b) -> Boolean.compare(Boolean.TRUE.equals(b.defaultCard()), Boolean.TRUE.equals(a.defaultCard())));
		return new PaymentMethodsResponse(cards);
	}

	/** POST /billing/payment-method/setup — a Stripe page where the customer enters a card. */
	public SetupSessionResponse startUpdate(UserPrincipal principal, String idempotencyKey) {
		return startUpdate(principal, idempotencyKey, null);
	}

	public SetupSessionResponse startUpdate(UserPrincipal principal, String idempotencyKey, String replacePaymentMethodId) {
		UUID orgId = access.requireBillingAdmin(principal);
		if (idempotencyKey == null || idempotencyKey.isBlank()) {
			throw ApiException.badRequest("Missing Idempotency-Key header.");
		}
		OrganizationSubscription row = subscriptions.findByOrganizationId(orgId)
				.orElseThrow(() -> ApiException.badRequest("Choose a plan first — the card is added at checkout."));
		if (row.getStripeCustomerId() == null) {
			throw ApiException.badRequest("Choose a plan first — the card is added at checkout.");
		}
		if (replacePaymentMethodId != null && !replacePaymentMethodId.isBlank()) {
			requireOwnedCard(row, replacePaymentMethodId);
		}
		String base = addresses.returnTo(orgId);
		SessionCreateParams.Builder params = SessionCreateParams.builder()
				.setMode(SessionCreateParams.Mode.SETUP)
				.setCustomer(row.getStripeCustomerId())
				.setCurrency(props.currency())
				.addAllowedPaymentMethodType(SessionCreateParams.AllowedPaymentMethodType.CARD)
				.setClientReferenceId(orgId.toString())
				.putMetadata(StripeGateway.ORG_METADATA, orgId.toString())
				.setSetupIntentData(SessionCreateParams.SetupIntentData.builder()
						.putMetadata(StripeGateway.ORG_METADATA, orgId.toString())
						.build())
				.setSuccessUrl(base + "/app/billing?card=updated&session_id={CHECKOUT_SESSION_ID}")
				.setCancelUrl(base + "/app/billing?card=cancelled");
		if (replacePaymentMethodId != null && !replacePaymentMethodId.isBlank()) {
			params.putMetadata(REPLACE_META, replacePaymentMethodId);
		}
		Session session = gateway.createCheckoutSession(params.build(), "card-setup-" + orgId + "-" + idempotencyKey);
		log.info("Card update session {} started for organization {}", session.getId(), orgId);
		return new SetupSessionResponse(session.getId(), session.getUrl());
	}

	/**
	 * POST /billing/payment-method/confirm — called when Stripe sends the customer back. Checks the
	 * session on the server. The first card becomes the default; a replacement takes the old card's
	 * place; an extra card is kept without changing the default.
	 */
	public PaymentMethodResponse confirmUpdate(UserPrincipal principal, String sessionId) {
		UUID orgId = access.requireBillingAdmin(principal);
		if (sessionId == null || sessionId.isBlank()) {
			throw ApiException.badRequest("Missing session id.");
		}
		OrganizationSubscription row = subscriptions.findByOrganizationId(orgId)
				.orElseThrow(() -> ApiException.notFound("No billing account for this practice."));
		Session session = gateway.retrieveCheckoutSession(sessionId);
		if (row.getStripeCustomerId() == null || !row.getStripeCustomerId().equals(session.getCustomer())
				|| session.getMode() == null || !"setup".equals(session.getMode())) {
			throw ApiException.notFound("This card update does not belong to your practice.");
		}
		if (!"complete".equals(session.getStatus()) || session.getSetupIntent() == null) {
			throw ApiException.badRequest("The new card was not saved. Please try again.");
		}
		SetupIntent intent = gateway.retrieveSetupIntent(session.getSetupIntent());
		String pmId = intent.getPaymentMethod();
		if (pmId == null) {
			throw ApiException.badRequest("The new card was not saved. Please try again.");
		}

		String replaceId = session.getMetadata() == null ? null : session.getMetadata().get(REPLACE_META);
		boolean firstCard = gateway.listCardPaymentMethods(row.getStripeCustomerId()).size() <= 1;
		boolean makeDefault = firstCard || (replaceId != null && !replaceId.isBlank())
				|| defaultPaymentMethodId(row) == null;
		if (makeDefault) {
			setDefault(row, pmId, sessionId);
		}
		if (replaceId != null && !replaceId.isBlank() && !replaceId.equals(pmId)) {
			requireOwnedCard(row, replaceId);
			gateway.detachPaymentMethod(replaceId, "card-replace-detach-" + sessionId);
		}
		log.info("Organization {} saved card {}", orgId, pmId);
		PaymentMethod pm = gateway.retrievePaymentMethod(pmId);
		return new PaymentMethodResponse(toCard(pm, makeDefault ? pmId : defaultPaymentMethodId(row)));
	}

	/** POST /billing/payment-methods/{id}/default */
	public PaymentMethodsResponse makeDefault(UserPrincipal principal, String paymentMethodId, String idempotencyKey) {
		UUID orgId = access.requireBillingAdmin(principal);
		if (idempotencyKey == null || idempotencyKey.isBlank()) {
			throw ApiException.badRequest("Missing Idempotency-Key header.");
		}
		OrganizationSubscription row = requireCustomer(orgId);
		requireOwnedCard(row, paymentMethodId);
		setDefault(row, paymentMethodId, idempotencyKey);
		return list(principal);
	}

	/** DELETE /billing/payment-methods/{id} */
	public PaymentMethodsResponse remove(UserPrincipal principal, String paymentMethodId, String idempotencyKey) {
		UUID orgId = access.requireBillingAdmin(principal);
		if (idempotencyKey == null || idempotencyKey.isBlank()) {
			throw ApiException.badRequest("Missing Idempotency-Key header.");
		}
		OrganizationSubscription row = requireCustomer(orgId);
		requireOwnedCard(row, paymentMethodId);
		List<PaymentMethod> cards = gateway.listCardPaymentMethods(row.getStripeCustomerId());
		boolean live = row.getStripeSubscriptionId() != null
				&& row.getSubscriptionStatus() != null
				&& !SubscriptionSyncService.ENDED.contains(row.getSubscriptionStatus());
		if (live && cards.size() <= 1) {
			throw ApiException.badRequest("Keep at least one card while the subscription is active.");
		}
		String defaultId = defaultPaymentMethodId(row);
		gateway.detachPaymentMethod(paymentMethodId, "card-detach-" + orgId + "-" + idempotencyKey);
		if (paymentMethodId.equals(defaultId)) {
			cards.stream().map(PaymentMethod::getId).filter(id -> !id.equals(paymentMethodId)).findFirst()
					.ifPresent(next -> setDefault(row, next, "card-default-after-remove-" + idempotencyKey));
		}
		log.info("Organization {} removed card {}", orgId, paymentMethodId);
		return list(principal);
	}

	private OrganizationSubscription requireCustomer(UUID orgId) {
		OrganizationSubscription row = subscriptions.findByOrganizationId(orgId)
				.orElseThrow(() -> ApiException.notFound("No billing account for this practice."));
		if (row.getStripeCustomerId() == null) {
			throw ApiException.badRequest("Choose a plan first — the card is added at checkout.");
		}
		return row;
	}

	private void requireOwnedCard(OrganizationSubscription row, String paymentMethodId) {
		if (paymentMethodId == null || paymentMethodId.isBlank()) {
			throw ApiException.badRequest("Missing payment method.");
		}
		PaymentMethod pm = gateway.retrievePaymentMethod(paymentMethodId);
		if (pm.getCustomer() == null || !row.getStripeCustomerId().equals(pm.getCustomer())) {
			throw ApiException.notFound("That card does not belong to your practice.");
		}
	}

	private void setDefault(OrganizationSubscription row, String pmId, String key) {
		gateway.updateCustomer(row.getStripeCustomerId(), CustomerUpdateParams.builder()
				.setInvoiceSettings(CustomerUpdateParams.InvoiceSettings.builder().setDefaultPaymentMethod(pmId).build())
				.build(), "card-default-customer-" + key);
		if (row.getStripeSubscriptionId() != null) {
			try {
				gateway.updateSubscription(row.getStripeSubscriptionId(), SubscriptionUpdateParams.builder()
						.setDefaultPaymentMethod(pmId).build(), "card-default-sub-" + key);
			} catch (StripeCallException ex) {
				log.warn("Could not set the new card on subscription {}: {}", row.getStripeSubscriptionId(), ex.getMessage());
			}
		}
	}

	/** The subscription's card, else the customer's default, else the newest saved card. */
	private String defaultPaymentMethodId(OrganizationSubscription row) {
		if (row.getStripeSubscriptionId() != null) {
			Subscription s = gateway.retrieveSubscription(row.getStripeSubscriptionId());
			if (s.getDefaultPaymentMethod() != null) {
				return s.getDefaultPaymentMethod();
			}
		}
		Customer c = gateway.retrieveCustomer(row.getStripeCustomerId());
		if (c.getInvoiceSettings() != null && c.getInvoiceSettings().getDefaultPaymentMethod() != null) {
			return c.getInvoiceSettings().getDefaultPaymentMethod();
		}
		return gateway.listCardPaymentMethods(row.getStripeCustomerId()).stream()
				.map(PaymentMethod::getId).findFirst().orElse(null);
	}

	private static CardResponse toCard(PaymentMethod pm, String defaultId) {
		if (pm == null || pm.getCard() == null) {
			return null;
		}
		PaymentMethod.Card c = pm.getCard();
		String name = pm.getBillingDetails() == null ? null : pm.getBillingDetails().getName();
		return new CardResponse(c.getBrand(), c.getLast4(),
				c.getExpMonth() == null ? null : c.getExpMonth().intValue(),
				c.getExpYear() == null ? null : c.getExpYear().intValue(),
				pm.getId(), name, pm.getId() != null && pm.getId().equals(defaultId));
	}
}
