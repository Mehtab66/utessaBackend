package com.crm.crm_backend.calendar.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Zoom (user-managed OAuth app on the Zoom App Marketplace) settings, read from the environment (.env). The client
 * secret never leaves the server.
 */
@Component
public class ZoomConfig {

	public static final String CALLBACK_PATH = "/api/v1/calendar/zoom/oauth/callback";

	private final boolean enabled;
	private final String clientId;
	private final String clientSecret;
	private final String redirectUri;
	private final String webhookSecret;

	public ZoomConfig(
			@Value("${zoom.enabled:false}") String enabled,
			@Value("${zoom.client-id:}") String clientId,
			@Value("${zoom.client-secret:}") String clientSecret,
			@Value("${zoom.redirect-uri:}") String redirectUri,
			@Value("${zoom.webhook-secret-token:}") String webhookSecret,
			@Value("${server.port:8080}") String port) {
		String on = trim(enabled);
		this.enabled = "true".equalsIgnoreCase(on) || "1".equals(on) || "yes".equalsIgnoreCase(on);
		this.clientId = trim(clientId);
		this.clientSecret = trim(clientSecret);
		this.webhookSecret = trim(webhookSecret);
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

	/** The app's "Secret Token" (Zoom app → Features → Access): signs the notices Zoom sends. Empty = notices refused. */
	public String webhookSecret() {
		return webhookSecret;
	}

	public String webhookUri() {
		return redirectUri.replace(CALLBACK_PATH, "/api/v1/calendar/zoom/webhook");
	}

	public String redirectUri() {
		return redirectUri;
	}

	private static String trim(String v) {
		return v == null ? "" : v.trim();
	}
}
