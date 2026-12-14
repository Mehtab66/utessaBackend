package com.crm.crm_backend.calendar.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Microsoft 365 (Entra ID app) settings for Outlook calendars and Teams links, read from the environment (.env).
 * The client secret never leaves the server. {@code tenant} is "common" (work and school accounts from any
 * organization) unless the practice limits it to its own tenant id.
 */
@Component
public class MicrosoftConfig {

	public static final String CALLBACK_PATH = "/api/v1/calendar/microsoft/oauth/callback";

	private final boolean enabled;
	private final String clientId;
	private final String clientSecret;
	private final String tenant;
	private final String redirectUri;

	public MicrosoftConfig(
			@Value("${microsoft.enabled:false}") String enabled,
			@Value("${microsoft.client-id:}") String clientId,
			@Value("${microsoft.client-secret:}") String clientSecret,
			@Value("${microsoft.tenant:common}") String tenant,
			@Value("${microsoft.redirect-uri:}") String redirectUri,
			@Value("${server.port:8080}") String port) {
		String on = trim(enabled);
		this.enabled = "true".equalsIgnoreCase(on) || "1".equals(on) || "yes".equalsIgnoreCase(on);
		this.clientId = trim(clientId);
		this.clientSecret = trim(clientSecret);
		String t = trim(tenant);
		// Only a tenant id, a domain or one of Microsoft's keywords; never a path.
		this.tenant = t.isEmpty() || !t.matches("[A-Za-z0-9.-]+") ? "common" : t;
		this.redirectUri = trim(redirectUri).isEmpty() ? "http://localhost:" + trim(port) + CALLBACK_PATH : trim(redirectUri);
	}

	public boolean isConfigured() {
		return enabled && !clientId.isEmpty() && !clientSecret.isEmpty()
				&& !clientId.toLowerCase().startsWith("your_") && !clientId.toLowerCase().startsWith("dummy");
	}

	public String clientId() {
		return clientId;
	}

	public String clientSecret() {
		return clientSecret;
	}

	public String tenant() {
		return tenant;
	}

	public String redirectUri() {
		return redirectUri;
	}

	private static String trim(String v) {
		return v == null ? "" : v.trim();
	}
}
