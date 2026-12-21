package com.crm.crm_backend.calendar.application;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Plain HTTP calls to the Microsoft identity platform and Microsoft Graph (no Microsoft SDK). Tokens are passed in
 * by the caller and never logged. Event times are asked for in UTC.
 */
@Component
public class MicrosoftClient {

	public static final String GRAPH = "https://graph.microsoft.com/v1.0";
	/** Calendars.ReadWrite also covers Teams links on events (isOnlineMeeting). offline_access gives a refresh token. */
	public static final List<String> SCOPES = List.of("openid", "email", "profile", "offline_access", "User.Read",
			"Calendars.ReadWrite");
	public static final String REQUIRED_SCOPE = "Calendars.ReadWrite";
	/** Inbox phase 1: read Outlook mail. Asked for only when a person connects email from the Inbox. */
	public static final String SCOPE_MAIL_READ = "Mail.Read";

	/** Inbox phase 2: send mail as the person (reply, forward, new email). Asked together with Mail.Read. */
	public static final String SCOPE_MAIL_SEND = "Mail.Send";

	/** True when a granted-scope string (as Microsoft returns it) includes reading mail. */
	public static boolean hasMail(String scopes) {
		return hasScope(scopes, SCOPE_MAIL_READ);
	}

	/** True when a granted-scope string includes sending mail. */
	public static boolean hasSend(String scopes) {
		return hasScope(scopes, SCOPE_MAIL_SEND);
	}

	private static boolean hasScope(String scopes, String scope) {
		return scopes != null && java.util.Arrays.stream(scopes.split("\\s+"))
				.anyMatch(s -> s.equalsIgnoreCase(scope) || s.equalsIgnoreCase("https://graph.microsoft.com/" + scope));
	}

	private static String scopes(boolean mail, boolean send) {
		return String.join(" ", SCOPES) + (mail ? " " + SCOPE_MAIL_READ : "") + (send ? " " + SCOPE_MAIL_SEND : "");
	}

	private static final ObjectMapper JSON = new ObjectMapper();
	private final MicrosoftConfig config;
	private final HttpClient http = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(10))
			.followRedirects(HttpClient.Redirect.NEVER)
			.build();

	public MicrosoftClient(MicrosoftConfig config) {
		this.config = config;
	}

	/** A failed Microsoft call. {@code code} is Microsoft's short code (invalid_grant, ErrorItemNotFound…). */
	public static class MicrosoftApiException extends RuntimeException {
		private final int status;
		private final String code;

		public MicrosoftApiException(int status, String message, String code) {
			super(message);
			this.status = status;
			this.code = code;
		}

		public int status() {
			return status;
		}

		public String code() {
			return code;
		}

		/** The sign-in is gone (revoked, expired, password change…): the person must reconnect. */
		public boolean grantRevoked() {
			return "invalid_grant".equals(code) || "interaction_required".equals(code) || "unauthorized_client".equals(code);
		}
	}

	private String authority() {
		return "https://login.microsoftonline.com/" + config.tenant() + "/oauth2/v2.0";
	}

	public String authorizeUrl(String state, String loginHint) {
		return authorizeUrl(state, loginHint, false);
	}

	/** {@code mail} also asks to read and send Outlook mail (Inbox). */
	public String authorizeUrl(String state, String loginHint, boolean mail) {
		Map<String, String> q = new LinkedHashMap<>();
		q.put("client_id", config.clientId());
		q.put("redirect_uri", config.redirectUri());
		q.put("response_type", "code");
		q.put("response_mode", "query");
		q.put("scope", scopes(mail, mail));
		q.put("prompt", "select_account");
		q.put("state", state);
		if (loginHint != null && !loginHint.isBlank()) {
			q.put("login_hint", loginHint);
		}
		return authority() + "/authorize?" + form(q);
	}

	/** Scopes for a shared team mailbox: email only, no calendar. */
	public static final String TEAM_MAIL_SCOPES = "openid email profile offline_access User.Read " + SCOPE_MAIL_READ + " " + SCOPE_MAIL_SEND;

	/** The sign-in URL for a shared team mailbox (email only). Always shows the account chooser. */
	public String authorizeTeamMailUrl(String state) {
		Map<String, String> q = new LinkedHashMap<>();
		q.put("client_id", config.clientId());
		q.put("redirect_uri", config.redirectUri());
		q.put("response_type", "code");
		q.put("response_mode", "query");
		q.put("scope", TEAM_MAIL_SCOPES);
		q.put("prompt", "select_account");
		q.put("state", state);
		return authority() + "/authorize?" + form(q);
	}

	public JsonNode exchangeTeamMailCode(String code) {
		return token(Map.of("grant_type", "authorization_code", "code", code, "redirect_uri", config.redirectUri(),
				"scope", TEAM_MAIL_SCOPES));
	}

	public JsonNode refreshTeamMail(String refreshToken) {
		return token(Map.of("grant_type", "refresh_token", "refresh_token", refreshToken, "scope", TEAM_MAIL_SCOPES));
	}

	public JsonNode exchangeCode(String code) {
		return exchangeCode(code, false);
	}

	public JsonNode exchangeCode(String code, boolean mail) {
		return token(Map.of("grant_type", "authorization_code", "code", code, "redirect_uri", config.redirectUri(),
				"scope", scopes(mail, mail)));
	}

	public JsonNode refresh(String refreshToken) {
		return refresh(refreshToken, false);
	}

	/** {@code mail}: the connection was granted Mail.Read, so ask for it again (asking for an ungranted scope fails). */
	public JsonNode refresh(String refreshToken, boolean mail) {
		return refresh(refreshToken, mail, false);
	}

	/** Asks again for exactly what the connection was granted: Mail.Read and/or Mail.Send. */
	public JsonNode refresh(String refreshToken, boolean mail, boolean send) {
		return token(Map.of("grant_type", "refresh_token", "refresh_token", refreshToken, "scope", scopes(mail, send)));
	}

	private JsonNode token(Map<String, String> params) {
		Map<String, String> all = new LinkedHashMap<>(params);
		all.put("client_id", config.clientId());
		all.put("client_secret", config.clientSecret());
		HttpRequest req = HttpRequest.newBuilder(URI.create(authority() + "/token"))
				.timeout(Duration.ofSeconds(20))
				.header("Content-Type", "application/x-www-form-urlencoded")
				.header("Accept", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(form(all)))
				.build();
		return send(req);
	}

	/** GET on Graph. {@code pathOrUrl} is relative to {@link #GRAPH} or a full Graph next-page link. */
	public JsonNode graphGet(String accessToken, String pathOrUrl) {
		HttpRequest req = HttpRequest.newBuilder(URI.create(graphUrl(pathOrUrl)))
				.timeout(Duration.ofSeconds(30))
				.header("Authorization", "Bearer " + accessToken)
				.header("Accept", "application/json")
				.header("Prefer", "outlook.timezone=\"UTC\", outlook.body-content-type=\"text\"")
				.GET()
				.build();
		return send(req);
	}

	/** POST / PATCH / DELETE on Graph; {@code body} may be null. */
	public JsonNode graphSend(String accessToken, String method, String path, JsonNode body) {
		HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(graphUrl(path)))
				.timeout(Duration.ofSeconds(30))
				.header("Authorization", "Bearer " + accessToken)
				.header("Accept", "application/json")
				.header("Prefer", "outlook.timezone=\"UTC\", outlook.body-content-type=\"text\"");
		if (body != null) {
			b.header("Content-Type", "application/json");
			b.method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
		} else {
			b.method(method, HttpRequest.BodyPublishers.noBody());
		}
		return send(b.build());
	}

	/** Only Graph addresses are ever called, also for next-page links Graph returns. */
	static String graphUrl(String pathOrUrl) {
		if (pathOrUrl.startsWith("https://")) {
			if (!pathOrUrl.startsWith(GRAPH + "/")) {
				throw new MicrosoftApiException(0, "Unexpected Microsoft address.", "bad_link");
			}
			return pathOrUrl;
		}
		return GRAPH + pathOrUrl;
	}

	private JsonNode send(HttpRequest req) {
		HttpResponse<String> res;
		try {
			res = http.send(req, HttpResponse.BodyHandlers.ofString());
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new MicrosoftApiException(0, "Microsoft could not be reached.", "network");
		} catch (Exception ex) {
			throw new MicrosoftApiException(0, "Microsoft could not be reached.", "network");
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

	static MicrosoftApiException toError(int status, JsonNode body) {
		JsonNode err = body.path("error");
		if (err.isTextual()) {
			String description = body.path("error_description").asText("");
			int cut = description.indexOf("\r\n");
			return new MicrosoftApiException(status, (cut > 0 ? description.substring(0, cut) : description).isBlank()
					? err.asText() : (cut > 0 ? description.substring(0, cut) : description), err.asText());
		}
		String message = err.path("message").asText("");
		String code = err.path("code").asText("");
		return new MicrosoftApiException(status, message.isBlank() ? "Microsoft returned HTTP " + status : message,
				code.isBlank() ? null : code);
	}

	private static String form(Map<String, String> params) {
		return params.entrySet().stream().map(e -> GoogleClient.enc(e.getKey()) + "=" + GoogleClient.enc(e.getValue()))
				.collect(Collectors.joining("&"));
	}
}
