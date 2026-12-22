package com.crm.crm_backend.crm.application;

import java.time.LocalDate;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Utessa's own Availity account from the environment (.env), for practices that did not connect theirs ({@link AvailityAccounts}). Three modes:
 * off; test (Availity's free demo: made-up details go out and a made-up answer comes back, nothing about a real patient);
 * live (the owner of Utessa turned it on after signing the contract and the BAA with Availity).
 */
@Component
public class EligibilityConfig {

	private final String mode;
	private final String clientId;
	private final String clientSecret;
	private final String scope;
	private final int monthlyLimit;

	public EligibilityConfig(@Value("${eligibility.mode:off}") String mode, @Value("${availity.client-id:}") String clientId,
			@Value("${availity.client-secret:}") String clientSecret, @Value("${availity.scope:auth_extend_m2m}") String scope,
			@Value("${eligibility.monthly-limit:500}") int monthlyLimit) {
		String m = mode == null ? "" : mode.trim().toLowerCase();
		this.mode = "live".equals(m) || "test".equals(m) ? m : "off";
		this.clientId = clientId == null ? "" : clientId.trim();
		this.clientSecret = clientSecret == null ? "" : clientSecret.trim();
		this.scope = scope == null ? "" : scope.trim(); // empty: none is sent
		this.monthlyLimit = monthlyLimit;
	}

	/** OFF, TEST or LIVE. Without the client ID and secret it is always off. */
	public String mode() {
		return clientId.isEmpty() || clientSecret.isEmpty() ? "OFF" : mode.toUpperCase();
	}

	public boolean on() {
		return !"OFF".equals(mode());
	}

	public boolean live() {
		return "LIVE".equals(mode());
	}

	String clientId() {
		return clientId;
	}

	String clientSecret() {
		return clientSecret;
	}

	String scope() {
		return scope;
	}

	/** Checks one practice may send in a month, so a mistake can't become a large bill. */
	public int monthlyLimit() {
		return monthlyLimit;
	}

	static boolean future(LocalDate day) {
		return day != null && day.isAfter(LocalDate.now());
	}
}
