package com.crm.crm_backend.billing;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import com.stripe.model.Customer;
import com.stripe.model.PaymentMethod;
import com.stripe.model.Subscription;
import com.stripe.net.ApiResource;

import jakarta.servlet.http.Cookie;

/** Saved cards are listed masked, and only the practice's own cards can be changed. */
@AutoConfigureMockMvc
class PaymentMethodIntegrationTest extends BillingIntegrationTestBase {

	@Autowired
	MockMvc mvc;

	UUID org;
	String customerId;
	String subscriptionId;
	Cookie owner;

	@BeforeEach
	void paidPractice() {
		org = practice(20).getId();
		customerId = "cus_card_" + UUID.randomUUID().toString().substring(0, 8);
		subscriptionId = "sub_card_" + UUID.randomUUID().toString().substring(0, 8);
		billingRow(org, customerId, subscriptionId);
		owner = memberSession(org, "OWNER");
	}

	@Test
	void listsMaskedCardsWithNameAndDefault() throws Exception {
		when(gateway.retrieveSubscription(subscriptionId)).thenReturn(subscription("pm_default"));
		when(gateway.retrieveCustomer(customerId)).thenReturn(customer("pm_default"));
		when(gateway.listCardPaymentMethods(customerId)).thenReturn(List.of(
				card("pm_default", "visa", "4242", "Ada Owner"),
				card("pm_backup", "mastercard", "4444", "Clinic Card")));

		mvc.perform(get("/api/v1/billing/payment-methods").cookie(owner))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.cards.length()").value(2))
				.andExpect(jsonPath("$.cards[0].id").value("pm_default"))
				.andExpect(jsonPath("$.cards[0].last4").value("4242"))
				.andExpect(jsonPath("$.cards[0].name").value("Ada Owner"))
				.andExpect(jsonPath("$.cards[0].defaultCard").value(true))
				.andExpect(jsonPath("$.cards[1].last4").value("4444"))
				.andExpect(jsonPath("$.cards[0].number").doesNotExist());
	}

	@Test
	void staffCannotSeeSavedCards() throws Exception {
		Cookie staff = memberSession(org, "FRONT");
		mvc.perform(get("/api/v1/billing/payment-methods").cookie(staff)).andExpect(status().isForbidden());
	}

	@Test
	void refusesToRemoveTheLastCardOnALiveSubscription() throws Exception {
		when(gateway.retrievePaymentMethod("pm_default")).thenReturn(card("pm_default", "visa", "4242", "Ada Owner"));
		when(gateway.listCardPaymentMethods(customerId)).thenReturn(List.of(card("pm_default", "visa", "4242", "Ada Owner")));
		var row = subscriptions.findByOrganizationId(org).orElseThrow();
		row.setSubscriptionStatus("active");
		subscriptions.saveAndFlush(row);

		mvc.perform(delete("/api/v1/billing/payment-methods/pm_default")
						.cookie(owner)
						.header("Idempotency-Key", "ui-remove-last-card")
						.contentType(MediaType.APPLICATION_JSON))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.message").value("Keep at least one card while the subscription is active."));
	}

	@Test
	void checkoutStatusRejectsAFakeSession() throws Exception {
		mvc.perform(get("/api/v1/billing/checkout/not-a-session").cookie(owner))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.message").value("Checkout session not found."));
	}

	private PaymentMethod card(String id, String brand, String last4, String name) {
		String json = """
				{"id":"%s","object":"payment_method","customer":"%s","type":"card",
				 "billing_details":{"name":"%s"},
				 "card":{"brand":"%s","last4":"%s","exp_month":12,"exp_year":2030}}
				""".formatted(id, customerId, name, brand, last4);
		return ApiResource.GSON.fromJson(json, PaymentMethod.class);
	}

	private Subscription subscription(String defaultPm) {
		String json = """
				{"id":"%s","object":"subscription","status":"active","customer":"%s","default_payment_method":"%s"}
				""".formatted(subscriptionId, customerId, defaultPm);
		return ApiResource.GSON.fromJson(json, Subscription.class);
	}

	private Customer customer(String defaultPm) {
		String json = """
				{"id":"%s","object":"customer","invoice_settings":{"default_payment_method":"%s"}}
				""".formatted(customerId, defaultPm);
		return ApiResource.GSON.fromJson(json, Customer.class);
	}
}
