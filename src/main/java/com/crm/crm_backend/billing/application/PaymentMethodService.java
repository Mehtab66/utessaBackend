package com.crm.crm_backend.billing.application;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.crm.crm_backend.organization.application.PracticeAddresses;
import com.crm.crm_backend.billing.api.dto.BillingDtos.CardResponse;
import com.crm.crm_backend.billing.api.dto.BillingDtos.PaymentMethodResponse;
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
import com.stripe.net.RequestOptions;
import com.stripe.param.CustomerUpdateParams;
import com.stripe.param.PaymentMethodListParams;
import com.stripe.param.SubscriptionUpdateParams;
import com.stripe.param.checkout.SessionCreateParams;

/**
 * The card a practice pays with: shows it (brand, last 4 digits, expiry — never the full number)
 * and replaces it through a Stripe Checkout session in setup mode. Card details are typed on
 * Stripe's page only; Utessa never sees them.
 */
@Service
public class PaymentMethodService {

	private static final Logger log = LoggerFactory.getLogger(PaymentMethodService.class);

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
		UUID orgId = access.requireBillingAdmin(principal);
		OrganizationSubscription row = subscriptions.findByOrganizationId(orgId).orElse(null);
		if (row == null || row.getStripeCustomerId() == null) {
			return new PaymentMethodResponse(null);
		}
		return new PaymentMethodResponse(toCard(findDefault(row)));
	}

	/** POST /billing/payment-method/setup — a Stripe page where the customer enters a new card. */
	public SetupSessionResponse startUpdate(UserPrincipal principal, String idempotencyKey) {
		UUID orgId = access.requireBillingAdmin(principal);
		if (idempotencyKey == null || idempotencyKey.isBlank()) {
			throw ApiException.badRequest("Missing Idempotency-Key header.");
		}
		String customerId = subscriptions.findByOrganizationId(orgId)
				.map(OrganizationSubscription::getStripeCustomerId)
				.orElseThrow(() -> ApiException.badRequest("Choose a plan first — the card is added at checkout."));
		String base = addresses.returnTo(orgId);
		SessionCreateParams params = SessionCreateParams.builder()
				.setMode(SessionCreateParams.Mode.SETUP)
				.setCustomer(customerId)
				.setCurrency(props.currency())
				.addAllowedPaymentMethodType(SessionCreateParams.AllowedPaymentMethodType.CARD)
				.setClientReferenceId(orgId.toString())
				.putMetadata(StripeGateway.ORG_METADATA, orgId.toString())
				.setSetupIntentData(SessionCreateParams.SetupIntentData.builder()
						.putMetadata(StripeGateway.ORG_METADATA, orgId.toString())
						.build())
				.setSuccessUrl(base + "/app/billing?card=updated&session_id={CHECKOUT_SESSION_ID}")
				.setCancelUrl(base + "/app/billing?card=cancelled")
				.build();
		Session session = gateway.createCheckoutSession(params, "card-setup-" + orgId + "-" + idempotencyKey);
		log.info("Card update session {} started for organization {}", session.getId(), orgId);
		return new SetupSessionResponse(session.getId(), session.getUrl());
	}

	/**
	 * POST /billing/payment-method/confirm — called when Stripe sends the customer back. Checks the
	 * session on the server and makes the new card the default for the customer and the subscription.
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
		SetupIntent intent = gateway.call("setup_intent.retrieve",
				() -> gateway.client().v1().setupIntents().retrieve(session.getSetupIntent()));
		String pmId = intent.getPaymentMethod();
		if (pmId == null) {
			throw ApiException.badRequest("The new card was not saved. Please try again.");
		}

		gateway.updateCustomer(row.getStripeCustomerId(), CustomerUpdateParams.builder()
				.setInvoiceSettings(CustomerUpdateParams.InvoiceSettings.builder().setDefaultPaymentMethod(pmId).build())
				.build(), "card-default-customer-" + sessionId);
		if (row.getStripeSubscriptionId() != null) {
			try {
				gateway.updateSubscription(row.getStripeSubscriptionId(), SubscriptionUpdateParams.builder()
						.setDefaultPaymentMethod(pmId).build(), "card-default-sub-" + sessionId);
			} catch (StripeCallException ex) {
				// An ended subscription can't be changed; the customer default still applies to new ones.
				log.warn("Could not set the new card on subscription {}: {}", row.getStripeSubscriptionId(), ex.getMessage());
			}
		}
		log.info("Organization {} changed its card (payment method {})", orgId, pmId);
		PaymentMethod pm = gateway.call("payment_method.retrieve", () -> gateway.client().v1().paymentMethods().retrieve(pmId));
		return new PaymentMethodResponse(toCard(pm));
	}

	/** The subscription's card, else the customer's default, else the newest saved card. */
	private PaymentMethod findDefault(OrganizationSubscription row) {
		String pmId = null;
		if (row.getStripeSubscriptionId() != null) {
			Subscription s = gateway.retrieveSubscription(row.getStripeSubscriptionId());
			pmId = s.getDefaultPaymentMethod();
		}
		if (pmId == null) {
			Customer c = gateway.retrieveCustomer(row.getStripeCustomerId());
			if (c.getInvoiceSettings() != null) {
				pmId = c.getInvoiceSettings().getDefaultPaymentMethod();
			}
		}
		if (pmId != null) {
			String id = pmId;
			return gateway.call("payment_method.retrieve", () -> gateway.client().v1().paymentMethods().retrieve(id));
		}
		PaymentMethodListParams params = PaymentMethodListParams.builder()
				.setCustomer(row.getStripeCustomerId())
				.setType(PaymentMethodListParams.Type.CARD)
				.setLimit(1L)
				.build();
		return gateway.call("payment_method.list",
				() -> gateway.client().v1().paymentMethods().list(params, RequestOptions.getDefault()).getData())
				.stream().findFirst().orElse(null);
	}

	private static CardResponse toCard(PaymentMethod pm) {
		if (pm == null || pm.getCard() == null) {
			return null;
		}
		PaymentMethod.Card c = pm.getCard();
		return new CardResponse(c.getBrand(), c.getLast4(),
				c.getExpMonth() == null ? null : c.getExpMonth().intValue(),
				c.getExpYear() == null ? null : c.getExpYear().intValue());
	}
}
