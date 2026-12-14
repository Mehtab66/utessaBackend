package com.crm.crm_backend.calendar.application;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Plain HTTP calls to Zoom OAuth and the Zoom REST API v2 (no Zoom SDK). Tokens are passed in by the caller and
 * never logged. Only zoom.us addresses are called.
 */
@Component
public class ZoomClient {

	public static final String OAUTH = "https://zoom.us/oauth";
	public static final String API = "https://api.zoom.us/v2";

	private static final ObjectMapper JSON = new ObjectMapper();
	private final ZoomConfig config;
	private final HttpClient http = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(10))
			.followRedirects(HttpClient.Redirect.NEVER)
			.build();

	public ZoomClient(ZoomConfig config) {
		this.config = config;
	}

	/** A failed Zoom call. {@code code} is Zoom's error code (invalid_grant, 3001 …). */
	public static class ZoomApiException extends RuntimeException {
		private final int status;
		private final String code;

		public ZoomApiException(int status, String message, String code) {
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

		/** The grant is gone (revoked, expired, app removed): the person must reconnect. */
		public boolean grantRevoked() {
			return "invalid_grant".equals(code) || "invalid_token".equals(code) || "invalid_client".equals(code);
		}

		/** The Zoom meeting no longer exists (deleted in Zoom). */
		public boolean notFound() {
			return status == 404 || "3001".equals(code);
		}
	}

	public String authorizeUrl(String state) {
		Map<String, String> q = new LinkedHashMap<>();
		q.put("response_type", "code");
		q.put("client_id", config.clientId());
		q.put("redirect_uri", config.redirectUri());
		q.put("state", state);
		return OAUTH + "/authorize?" + form(q);
	}

	public JsonNode exchangeCode(String code) {
		return token(Map.of("grant_type", "authorization_code", "code", code, "redirect_uri", config.redirectUri()));
	}

	/** Zoom rotates refresh tokens: the new one must be saved every time. */
	public JsonNode refresh(String refreshToken) {
		return token(Map.of("grant_type", "refresh_token", "refresh_token", refreshToken));
	}

	/** Ends Utessa's access at Zoom. Best effort: errors are ignored by callers. */
	public void revoke(String token) {
		HttpRequest req = HttpRequest.newBuilder(URI.create(OAUTH + "/revoke"))
				.timeout(Duration.ofSeconds(15))
				.header("Authorization", basic())
				.header("Content-Type", "application/x-www-form-urlencoded")
				.POST(HttpRequest.BodyPublishers.ofString(form(Map.of("token", token))))
				.build();
		send(req);
	}

	private JsonNode token(Map<String, String> params) {
		HttpRequest req = HttpRequest.newBuilder(URI.create(OAUTH + "/token"))
				.timeout(Duration.ofSeconds(20))
				.header("Authorization", basic())
				.header("Content-Type", "application/x-www-form-urlencoded")
				.header("Accept", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(form(params)))
				.build();
		return send(req);
	}

	/** GET / POST / PATCH / DELETE on the Zoom API ({@code path} relative to {@link #API}); {@code body} may be null. */
	public JsonNode api(String accessToken, String method, String path, JsonNode body) {
		if (!path.startsWith("/") || path.contains("://")) {
			throw new ZoomApiException(0, "Unexpected Zoom address.", "bad_link");
		}
		HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(API + path))
				.timeout(Duration.ofSeconds(30))
				.header("Authorization", "Bearer " + accessToken)
				.header("Accept", "application/json");
		if (body != null) {
			b.header("Content-Type", "application/json");
			b.method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
		} else {
			b.method(method, HttpRequest.BodyPublishers.noBody());
		}
		return send(b.build());
	}

	private String basic() {
		return "Basic " + Base64.getEncoder().encodeToString((config.clientId() + ":" + config.clientSecret())
				.getBytes(StandardCharsets.UTF_8));
	}

	private JsonNode send(HttpRequest req) {
		HttpResponse<String> res;
		try {
			res = http.send(req, HttpResponse.BodyHandlers.ofString());
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new ZoomApiException(0, "Zoom could not be reached.", "network");
		} catch (Exception ex) {
			throw new ZoomApiException(0, "Zoom could not be reached.", "network");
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

	static ZoomApiException toError(int status, JsonNode body) {
		// OAuth errors: {"reason": "...", "error": "invalid_grant"}; API errors: {"code": 3001, "message": "..."}.
		String code = body.hasNonNull("error") ? body.path("error").asText() : body.hasNonNull("code") ? body.path("code").asText() : null;
		String message = body.path("reason").asText(body.path("message").asText(""));
		return new ZoomApiException(status, message.isBlank() ? "Zoom returned HTTP " + status : message, code);
	}

	private static String form(Map<String, String> params) {
		return params.entrySet().stream().map(e -> GoogleClient.enc(e.getKey()) + "=" + GoogleClient.enc(e.getValue()))
				.collect(Collectors.joining("&"));
	}
}
