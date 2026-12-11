package com.crm.crm_backend.calendar.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Google OAuth app settings read from the environment (.env). The client secret never leaves the server. */
@Component
public class GoogleConfig {

	public static final String CALLBACK_PATH = "/api/v1/calendar/google/oauth/callback";
	public static final String PUSH_PATH = "/api/v1/calendar/google/push";

	private final boolean enabled;
	private final String clientId;
	private final String clientSecret;
	private final String redirectUri;
	private final String frontendUrl;
	private final String webhookBaseUrl;

	public GoogleConfig(
			@Value("${google.enabled:false}") String enabled,
			@Value("${google.client-id:}") String clientId,
			@Value("${google.client-secret:}") String clientSecret,
			@Value("${google.redirect-uri:}") String redirectUri,
			@Value("${google.frontend-url:}") String frontendUrl,
			@Value("${google.webhook-base-url:}") String webhookBaseUrl,
			@Value("${server.port:8080}") String port,
			@Value("${app.cors.allowed-origins:}") String corsOrigins
	) {
		String on = trim(enabled);
		this.enabled = "true".equalsIgnoreCase(on) || "1".equals(on) || "yes".equalsIgnoreCase(on);
		this.clientId = trim(clientId);
		this.clientSecret = trim(clientSecret);
		this.redirectUri = trim(redirectUri).isEmpty() ? "http://localhost:" + trim(port) + CALLBACK_PATH : trim(redirectUri);
		String fe = trim(frontendUrl);
		if (fe.isEmpty()) {
			String first = trim(corsOrigins).split(",")[0].trim();
			fe = first.isEmpty() || first.contains("*") ? "http://localhost:5173" : first;
		}
		this.frontendUrl = fe.endsWith("/") ? fe.substring(0, fe.length() - 1) : fe;
		String hook = trim(webhookBaseUrl);
		while (hook.endsWith("/")) {
			hook = hook.substring(0, hook.length() - 1);
		}
		// Google only sends notices to HTTPS addresses with a valid certificate.
		this.webhookBaseUrl = hook.toLowerCase().startsWith("https://") && !hook.contains("localhost") ? hook : "";
	}

	/** True when push notices can be used: Google is set up and a public HTTPS address is configured. */
	public boolean pushEnabled() {
		return isConfigured() && !webhookBaseUrl.isEmpty();
	}

	/** Where Google sends change notices. */
	public String pushAddress() {
		return webhookBaseUrl + PUSH_PATH;
	}

	/** True when the switch is on and real (non-placeholder) credentials are present. */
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

	public String redirectUri() {
		return redirectUri;
	}

	public String frontendUrl() {
		return frontendUrl;
	}

	private static String trim(String v) {
		return v == null ? "" : v.trim();
	}
}
