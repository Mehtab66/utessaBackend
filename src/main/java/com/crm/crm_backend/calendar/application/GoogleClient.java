package com.crm.crm_backend.calendar.application;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Plain HTTP calls to Google's OAuth and Calendar endpoints (no Google SDK needed). Tokens are passed
 * in by the caller and never logged.
 */
@Component
public class GoogleClient {

	static final String AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth";
	static final String TOKEN_URL = "https://oauth2.googleapis.com/token";
	static final String REVOKE_URL = "https://oauth2.googleapis.com/revoke";
	public static final String CALENDAR_API = "https://www.googleapis.com/calendar/v3";

	public static final String SCOPE_CALENDAR_LIST = "https://www.googleapis.com/auth/calendar.calendarlist.readonly";
	public static final String SCOPE_EVENTS = "https://www.googleapis.com/auth/calendar.events";
	public static final String SCOPE_FREEBUSY = "https://www.googleapis.com/auth/calendar.events.freebusy";
	/** Phase 7: read Meet conference records and transcripts. Asked for only when a person turns on AI notes. */
	public static final String SCOPE_MEET_READ = "https://www.googleapis.com/auth/meetings.space.readonly";
	public static final String MEET_API = "https://meet.googleapis.com/v2";
	/** Inbox phase 1: read Gmail. Asked for only when a person connects email from the Inbox. */
	public static final String SCOPE_GMAIL_READ = "https://www.googleapis.com/auth/gmail.readonly";
	/** Inbox phase 2: send mail as the person. Asked together with Gmail read access. */
	public static final String SCOPE_GMAIL_SEND = "https://www.googleapis.com/auth/gmail.send";
	public static final String GMAIL_API = "https://gmail.googleapis.com/gmail/v1";

	/** Everything Utessa asks for. Calendar scopes are needed by later phases too, so people consent once. */
	public static final List<String> SCOPES = List.of("openid", "email", "profile",
			SCOPE_CALENDAR_LIST, SCOPE_EVENTS, SCOPE_FREEBUSY);

	/** Google lets people untick boxes on the consent screen; without these the connection is refused. */
	public static final List<String> REQUIRED_SCOPES = List.of(SCOPE_CALENDAR_LIST, SCOPE_EVENTS, SCOPE_FREEBUSY);

	private final GoogleConfig config;
	private static final ObjectMapper JSON = new ObjectMapper();
	private final HttpClient http = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(10))
			.followRedirects(HttpClient.Redirect.NEVER)
			.build();

	public GoogleClient(GoogleConfig config) {
		this.config = config;
	}

	/** A failed Google call. {@code reason} is Google's short code (invalid_grant, rateLimitExceeded…). */
	public static class GoogleApiException extends RuntimeException {
		private final int status;
		private final String reason;

		public GoogleApiException(int status, String message, String reason) {
			super(message);
			this.status = status;
			this.reason = reason;
		}

		public int status() {
			return status;
		}

		public String reason() {
			return reason;
		}

		/** The grant is gone (revoked, expired testing-mode token, password change…): the person must reconnect. */
		public boolean grantRevoked() {
			return "invalid_grant".equals(reason) || "unauthorized_client".equals(reason);
		}
	}

	/** The consent URL. {@code loginHint} pre-selects the person's Utessa login email in Google's account chooser. */
	public String authorizeUrl(String state, String loginHint) {
		return authorizeUrl(state, loginHint, false);
	}

	/** {@code meetTranscripts} adds read access to Meet transcripts (incremental consent; earlier grants are kept). */
	public String authorizeUrl(String state, String loginHint, boolean meetTranscripts) {
		return authorizeUrl(state, loginHint, meetTranscripts, false);
	}

	/** {@code gmail} adds read access to Gmail (Inbox). Earlier grants are kept (incremental consent). */
	public String authorizeUrl(String state, String loginHint, boolean meetTranscripts, boolean gmail) {
		Map<String, String> q = new LinkedHashMap<>();
		q.put("client_id", config.clientId());
		q.put("redirect_uri", config.redirectUri());
		q.put("response_type", "code");
		q.put("scope", String.join(" ", SCOPES) + (meetTranscripts ? " " + SCOPE_MEET_READ : "")
				+ (gmail ? " " + SCOPE_GMAIL_READ + " " + SCOPE_GMAIL_SEND : ""));
		q.put("access_type", "offline");
		// Always show consent, so Google always returns a refresh token (also after a reconnect).
		q.put("prompt", "consent");
		q.put("include_granted_scopes", "true");
		q.put("state", state);
		if (loginHint != null && !loginHint.isBlank()) {
			q.put("login_hint", loginHint);
		}
		return AUTH_URL + "?" + form(q);
	}

	/**
	 * The consent URL for a shared team mailbox: email only (read and send), no calendar. Always shows the account
	 * chooser so the person picks the shared address, not their own.
	 */
	public String authorizeTeamMailUrl(String state) {
		Map<String, String> q = new LinkedHashMap<>();
		q.put("client_id", config.clientId());
		q.put("redirect_uri", config.redirectUri());
		q.put("response_type", "code");
		q.put("scope", "openid email profile " + SCOPE_GMAIL_READ + " " + SCOPE_GMAIL_SEND);
		q.put("access_type", "offline");
		q.put("prompt", "select_account consent");
		q.put("state", state);
		return AUTH_URL + "?" + form(q);
	}

	public JsonNode exchangeCode(String code) {
		return token(Map.of(
				"grant_type", "authorization_code",
				"code", code,
				"redirect_uri", config.redirectUri()));
	}

	public JsonNode refresh(String refreshToken) {
		return token(Map.of("grant_type", "refresh_token", "refresh_token", refreshToken));
	}

	private JsonNode token(Map<String, String> params) {
		Map<String, String> all = new LinkedHashMap<>(params);
		all.put("client_id", config.clientId());
		all.put("client_secret", config.clientSecret());
		HttpRequest req = HttpRequest.newBuilder(URI.create(TOKEN_URL))
				.timeout(Duration.ofSeconds(20))
				.header("Content-Type", "application/x-www-form-urlencoded")
				.header("Accept", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(form(all)))
				.build();
		return send(req);
	}

	/** Ends the grant at Google (all scopes). Best effort: local tokens are deleted either way. */
	public void revoke(String token) {
		if (token == null || token.isBlank()) {
			return;
		}
		try {
			HttpRequest req = HttpRequest.newBuilder(URI.create(REVOKE_URL))
					.timeout(Duration.ofSeconds(15))
					.header("Content-Type", "application/x-www-form-urlencoded")
					.POST(HttpRequest.BodyPublishers.ofString("token=" + enc(token)))
					.build();
			http.send(req, HttpResponse.BodyHandlers.discarding());
		} catch (Exception ex) {
			if (ex instanceof InterruptedException) {
				Thread.currentThread().interrupt();
			}
		}
	}

	/** GET on the Calendar API; {@code path} starts with "/" and is relative to {@link #CALENDAR_API}. */
	public JsonNode calendarGet(String accessToken, String path) {
		HttpRequest req = HttpRequest.newBuilder(URI.create(CALENDAR_API + path))
				.timeout(Duration.ofSeconds(20))
				.header("Authorization", "Bearer " + accessToken)
				.header("Accept", "application/json")
				.GET()
				.build();
		return send(req);
	}

	/** GET on the Meet REST API; {@code path} starts with "/" and is relative to {@link #MEET_API}. */
	public JsonNode meetGet(String accessToken, String path) {
		HttpRequest req = HttpRequest.newBuilder(URI.create(MEET_API + path))
				.timeout(Duration.ofSeconds(30))
				.header("Authorization", "Bearer " + accessToken)
				.header("Accept", "application/json")
				.GET()
				.build();
		return send(req);
	}

	/** GET on the Gmail API; {@code path} starts with "/" and is relative to {@link #GMAIL_API}. */
	public JsonNode gmailGet(String accessToken, String path) {
		HttpRequest req = HttpRequest.newBuilder(URI.create(GMAIL_API + path))
				.timeout(Duration.ofSeconds(30))
				.header("Authorization", "Bearer " + accessToken)
				.header("Accept", "application/json")
				.GET()
				.build();
		return send(req);
	}

	/** POST on the Gmail API (send) with a JSON body. */
	public JsonNode gmailPost(String accessToken, String path, JsonNode body) {
		HttpRequest req = HttpRequest.newBuilder(URI.create(GMAIL_API + path))
				.timeout(Duration.ofSeconds(60))
				.header("Authorization", "Bearer " + accessToken)
				.header("Accept", "application/json")
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body.toString()))
				.build();
		return send(req);
	}

	/**
	 * POST / PATCH / PUT / DELETE on the Calendar API. {@code body} may be null; {@code ifMatch} (an etag) makes
	 * Google refuse the change with 412 when the event changed since it was read.
	 */
	public JsonNode calendarSend(String accessToken, String method, String path, JsonNode body, String ifMatch) {
		HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(CALENDAR_API + path))
				.timeout(Duration.ofSeconds(30))
				.header("Authorization", "Bearer " + accessToken)
				.header("Accept", "application/json");
		if (ifMatch != null && !ifMatch.isBlank()) {
			b.header("If-Match", ifMatch);
		}
		if (body != null) {
			b.header("Content-Type", "application/json");
			b.method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
		} else {
			b.method(method, HttpRequest.BodyPublishers.noBody());
		}
		return send(b.build());
	}

	private JsonNode send(HttpRequest req) {
		HttpResponse<String> res;
		try {
			res = http.send(req, HttpResponse.BodyHandlers.ofString());
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new GoogleApiException(0, "Google could not be reached.", "network");
		} catch (Exception ex) {
			throw new GoogleApiException(0, "Google could not be reached.", "network");
		}
		JsonNode body;
		try {
			String text = res.body();
			body = text == null || text.isBlank() ? JSON.createObjectNode() : JSON.readTree(text);
		} catch (Exception ex) {
			body = JSON.createObjectNode();
		}
		if (res.statusCode() >= 200 && res.statusCode() < 300) {
			return body;
		}
		throw toError(res.statusCode(), body);
	}

	static GoogleApiException toError(int status, JsonNode body) {
		JsonNode err = body.path("error");
		if (err.isTextual()) {
			// OAuth endpoint: {"error":"invalid_grant","error_description":"..."}
			String description = body.path("error_description").asText("");
			return new GoogleApiException(status, description.isBlank() ? err.asText() : description, err.asText());
		}
		// API: {"error":{"code":403,"message":"...","errors":[{"reason":"..."}],"status":"PERMISSION_DENIED"}}
		String message = err.path("message").asText("");
		String reason = err.path("errors").path(0).path("reason").asText(err.path("status").asText(""));
		return new GoogleApiException(status, message.isBlank() ? "Google returned HTTP " + status : message,
				reason.isBlank() ? null : reason);
	}

	/**
	 * Reads the claims of the ID token Google returned in the same TLS response as the access token. Google's
	 * docs allow skipping signature checks for tokens received directly from its token endpoint.
	 */
	public static JsonNode idTokenClaims(String idToken) {
		if (idToken == null) {
			return JSON.createObjectNode();
		}
		String[] parts = idToken.split("\\.");
		if (parts.length < 2) {
			return JSON.createObjectNode();
		}
		try {
			return JSON.readTree(Base64.getUrlDecoder().decode(parts[1]));
		} catch (Exception ex) {
			return JSON.createObjectNode();
		}
	}

	public static String enc(String v) {
		return URLEncoder.encode(v == null ? "" : v, StandardCharsets.UTF_8);
	}

	private static String form(Map<String, String> params) {
		return params.entrySet().stream().map(e -> enc(e.getKey()) + "=" + enc(e.getValue())).collect(Collectors.joining("&"));
	}
}
