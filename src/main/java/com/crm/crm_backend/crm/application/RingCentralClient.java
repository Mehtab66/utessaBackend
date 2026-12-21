package com.crm.crm_backend.crm.application;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;

import com.crm.crm_backend.shared.net.SystemTrust;

/** Thin HTTP wrapper over the RingCentral REST API (https://developers.ringcentral.com/api-reference). */
@Component
public class RingCentralClient {

	private final RingCentralConfig config;
	private final ObjectMapper json = new ObjectMapper();
	// Trusts Java's CAs plus the OS store, so antivirus HTTPS scanning (e.g. Avast) doesn't break the connection.
	private final HttpClient http = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(15))
			.sslContext(SystemTrust.sslContext())
			.build();

	public RingCentralClient(RingCentralConfig config) {
		this.config = config;
	}

	/** Raised for any non-2xx answer from RingCentral. */
	public static class RcApiException extends RuntimeException {
		private final int status;
		private final String errorCode;
		private final JsonNode body;

		public RcApiException(int status, String message, String errorCode, JsonNode body) {
			super(message);
			this.status = status;
			this.errorCode = errorCode;
			this.body = body;
		}

		public int status() {
			return status;
		}

		public String errorCode() {
			return errorCode;
		}

		public JsonNode body() {
			return body;
		}
	}

	public String authorizeUrl(String state) {
		return config.serverUrl() + "/restapi/oauth/authorize?response_type=code"
				+ "&client_id=" + enc(config.clientId())
				+ "&redirect_uri=" + enc(config.redirectUri())
				+ "&state=" + enc(state)
				+ "&display=popup";
	}

	/** POST /restapi/oauth/token (authorization_code or refresh_token grant). */
	public JsonNode token(Map<String, String> form) {
		String body = form.entrySet().stream()
				.map(e -> enc(e.getKey()) + "=" + enc(e.getValue()))
				.collect(Collectors.joining("&"));
		String basic = Base64.getEncoder().encodeToString(
				(config.clientId() + ":" + config.clientSecret()).getBytes(StandardCharsets.UTF_8));
		HttpRequest req = HttpRequest.newBuilder(URI.create(config.serverUrl() + "/restapi/oauth/token"))
				.timeout(Duration.ofSeconds(20))
				.header("Authorization", "Basic " + basic)
				.header("Content-Type", "application/x-www-form-urlencoded")
				.header("Accept", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body))
				.build();
		return send(req);
	}

	/** POST /restapi/oauth/revoke — ends the sign-in at RingCentral. Failures are ignored. */
	public void revoke(String token) {
		if (token == null) {
			return;
		}
		try {
			String basic = Base64.getEncoder().encodeToString(
					(config.clientId() + ":" + config.clientSecret()).getBytes(StandardCharsets.UTF_8));
			HttpRequest req = HttpRequest.newBuilder(URI.create(config.serverUrl() + "/restapi/oauth/revoke"))
					.timeout(Duration.ofSeconds(15))
					.header("Authorization", "Basic " + basic)
					.header("Content-Type", "application/x-www-form-urlencoded")
					.POST(HttpRequest.BodyPublishers.ofString("token=" + enc(token)))
					.build();
			http.send(req, HttpResponse.BodyHandlers.discarding());
		} catch (Exception ignored) {
			// Revocation is best effort; the local tokens are deleted either way.
		}
	}

	public JsonNode get(String accessToken, String path) {
		return api("GET", accessToken, path, null);
	}

	public JsonNode post(String accessToken, String path, Object body) {
		return api("POST", accessToken, path, body);
	}

	public JsonNode api(String method, String accessToken, String path, Object body) {
		try {
			HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(config.serverUrl() + path))
					.timeout(Duration.ofSeconds(25))
					.header("Authorization", "Bearer " + accessToken)
					.header("Accept", "application/json");
			if (body != null) {
				b.header("Content-Type", "application/json")
						.method(method, HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
			} else {
				b.method(method, "POST".equals(method)
						? HttpRequest.BodyPublishers.ofString("")
						: HttpRequest.BodyPublishers.noBody());
			}
			return send(b.build());
		} catch (RcApiException ex) {
			throw ex;
		} catch (Exception ex) {
			throw new RcApiException(0, "RingCentral could not be reached: " + ex.getMessage(), null, MissingNode.getInstance());
		}
	}

	public record FaxFile(String name, String contentType, byte[] data) {
	}

	/**
	 * POST …/fax as multipart/form-data: one JSON part, then one "attachment" part per file.
	 * coverIndex 0 turns off RingCentral's own cover page; Utessa adds its own.
	 */
	public JsonNode fax(String accessToken, String toE164, java.util.List<FaxFile> files) {
		String boundary = "utessa-" + java.util.UUID.randomUUID();
		java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
		try {
			String request = json.writeValueAsString(Map.of("to", java.util.List.of(Map.of("phoneNumber", toE164)),
					"faxResolution", "High", "coverIndex", 0));
			out.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"json\"; filename=\"request.json\"\r\n"
					+ "Content-Type: application/json\r\n\r\n" + request + "\r\n").getBytes(StandardCharsets.UTF_8));
			for (FaxFile f : files) {
				out.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"attachment\"; filename=\"" + f.name()
						+ "\"\r\nContent-Type: " + f.contentType() + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
				out.writeBytes(f.data());
				out.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
			}
			out.writeBytes(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
		} catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
			throw new IllegalStateException(ex);
		}
		return send(HttpRequest.newBuilder(URI.create(config.serverUrl() + "/restapi/v1.0/account/~/extension/~/fax"))
				.timeout(Duration.ofSeconds(120))
				.header("Authorization", "Bearer " + accessToken)
				.header("Accept", "application/json")
				.header("Content-Type", "multipart/form-data; boundary=" + boundary)
				.POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()))
				.build());
	}

	/**
	 * Downloads an attachment by the address RingCentral gave. The access token only ever goes to a
	 * RingCentral host over HTTPS, redirects are not followed, and reading stops at {@code maxBytes}.
	 */
	public byte[] download(String accessToken, String uri, int maxBytes) {
		URI target;
		try {
			target = URI.create(uri);
		} catch (RuntimeException ex) {
			throw new RcApiException(400, "Not a valid document address.", "BadAddress", MissingNode.getInstance());
		}
		String host = target.getHost() == null ? "" : target.getHost().toLowerCase(java.util.Locale.ROOT);
		if (!"https".equalsIgnoreCase(target.getScheme()) || !host.endsWith(".ringcentral.com") || target.getUserInfo() != null) {
			throw new RcApiException(400, "Not a RingCentral document address.", "BadAddress", MissingNode.getInstance());
		}
		HttpRequest req = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(60))
				.header("Authorization", "Bearer " + accessToken).GET().build();
		try {
			HttpResponse<java.io.InputStream> res = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
			try (java.io.InputStream in = res.body()) {
				if (res.statusCode() != 200) {
					throw new RcApiException(res.statusCode(), "RingCentral could not give the document (" + res.statusCode() + ").", null,
							MissingNode.getInstance());
				}
				byte[] data = in.readNBytes(maxBytes + 1);
				if (data.length > maxBytes) {
					throw new RcApiException(413, "The document is too large.", "TooLarge", MissingNode.getInstance());
				}
				return data;
			}
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new RcApiException(0, "RingCentral request was interrupted.", null, MissingNode.getInstance());
		} catch (java.io.IOException ex) {
			throw new RcApiException(0, "RingCentral could not be reached: " + ex.getMessage(), null, MissingNode.getInstance());
		}
	}

	private JsonNode send(HttpRequest req) {
		HttpResponse<String> res;
		try {
			res = http.send(req, HttpResponse.BodyHandlers.ofString());
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new RcApiException(0, "RingCentral request was interrupted.", null, MissingNode.getInstance());
		} catch (Exception ex) {
			throw new RcApiException(0, "RingCentral could not be reached: " + ex.getMessage(), null, MissingNode.getInstance());
		}
		JsonNode node;
		try {
			node = res.body() == null || res.body().isBlank() ? MissingNode.getInstance() : json.readTree(res.body());
		} catch (Exception ex) {
			node = MissingNode.getInstance();
		}
		if (res.statusCode() >= 400) {
			String message = firstText(node, "error_description", "message", "error");
			String code = firstText(node, "errorCode", "error");
			if (node.has("errors") && node.get("errors").isArray() && node.get("errors").size() > 0) {
				JsonNode e = node.get("errors").get(0);
				if (message == null) {
					message = e.path("message").asText(null);
				}
				if (code == null) {
					code = e.path("errorCode").asText(null);
				}
			}
			throw new RcApiException(res.statusCode(),
					message == null ? "RingCentral returned an error (" + res.statusCode() + ")." : message, code, node);
		}
		return node;
	}

	private static String firstText(JsonNode node, String... keys) {
		for (String k : keys) {
			JsonNode v = node.path(k);
			if (v.isTextual() && !v.asText().isBlank()) {
				return v.asText();
			}
		}
		return null;
	}

	public static String enc(String v) {
		return URLEncoder.encode(v == null ? "" : v, StandardCharsets.UTF_8);
	}
}
