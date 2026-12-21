package com.crm.crm_backend.calendar.application;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.calendar.application.GoogleClient.GoogleApiException;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.crm.application.TokenCipher;
import com.crm.crm_backend.shared.exception.ApiException;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Hands out a valid Google access token for a connection, refreshing it when needed. Refreshes are
 * serialised per connection and run in their own transaction against a freshly read row. When Google
 * says the grant is gone, the connection is marked NEEDS_RECONNECT and the person is asked to reconnect.
 */
@Component
public class GoogleTokens {

	public static final String RECONNECT_MESSAGE = "Your Google account needs to be connected again.";

	private final CalConnectionRepository connections;
	private final GoogleClient client;
	private final TokenCipher cipher;
	private final CalendarAudit audit;
	private final TransactionTemplate newTx;
	private final ConcurrentHashMap<UUID, Object> locks = new ConcurrentHashMap<>();

	public GoogleTokens(CalConnectionRepository connections, GoogleClient client, TokenCipher cipher,
			CalendarAudit audit, PlatformTransactionManager txManager) {
		this.connections = connections;
		this.client = client;
		this.cipher = cipher;
		this.audit = audit;
		this.newTx = new TransactionTemplate(txManager);
		this.newTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
	}

	/** Stores a token response on the connection (not saved here). Google sends a refresh token only on consent. */
	public void apply(CalConnection c, JsonNode token) {
		c.setAccessTokenEnc(cipher.encrypt(token.path("access_token").asText()));
		String refresh = token.path("refresh_token").asText(null);
		if (refresh != null && !refresh.isBlank()) {
			c.setRefreshTokenEnc(cipher.encrypt(refresh));
		}
		long expires = token.path("expires_in").asLong(3600);
		c.setAccessExpiresAt(Instant.now().plusSeconds(Math.max(60, expires - 60)));
		String scope = token.path("scope").asText(null);
		if (scope != null && !scope.isBlank()) {
			c.setScopes(scope);
		}
	}

	private record Outcome(String token, String error) {
	}

	/** A usable access token. {@code force} refreshes even when the current one looks valid (after a 401). */
	public String accessToken(UUID connectionId, boolean force) {
		Object lock = locks.computeIfAbsent(connectionId, k -> new Object());
		Outcome outcome;
		synchronized (lock) {
			outcome = newTx.execute(status -> refreshInTx(connectionId, force));
		}
		if (outcome == null || outcome.token() == null) {
			throw ApiException.conflict(outcome == null ? "Google is not connected." : outcome.error());
		}
		return outcome.token();
	}

	private Outcome refreshInTx(UUID connectionId, boolean force) {
		CalConnection c = connections.findById(connectionId).orElse(null);
		if (c == null) {
			return new Outcome(null, "Google is not connected.");
		}
		if (!c.isConnected()) {
			return new Outcome(null, RECONNECT_MESSAGE);
		}
		if (!force && c.getAccessExpiresAt() != null && c.getAccessExpiresAt().isAfter(Instant.now().plusSeconds(30))) {
			String token = cipher.decrypt(c.getAccessTokenEnc());
			if (token != null) {
				return new Outcome(token, null);
			}
		}
		String refresh = cipher.decrypt(c.getRefreshTokenEnc());
		if (refresh == null) {
			return needsReconnect(c, "Google sign-in is missing. Connect Google again.");
		}
		try {
			JsonNode token = client.refresh(refresh);
			apply(c, token);
			c.setLastError(null);
			connections.save(c);
			return new Outcome(token.path("access_token").asText(), null);
		} catch (GoogleApiException ex) {
			if (ex.grantRevoked() || ex.status() == 400 || ex.status() == 401) {
				return needsReconnect(c, "Google access ended (" + ex.getMessage() + ").");
			}
			return new Outcome(null, "Google could not refresh the sign-in: " + ex.getMessage());
		}
	}

	/** Marks the connection as needing a reconnect and forgets its tokens. */
	private Outcome needsReconnect(CalConnection c, String reason) {
		boolean changed = c.isConnected();
		c.setStatus(CalConnection.NEEDS_RECONNECT);
		c.setLastError(reason.length() > 500 ? reason.substring(0, 500) : reason);
		c.setAccessTokenEnc(null);
		c.setRefreshTokenEnc(null);
		c.setAccessExpiresAt(null);
		connections.save(c);
		if (changed) {
			audit.record(c.getOrganizationId(), null, c.getUserId(), CalendarAudit.NEEDS_RECONNECT, reason);
		}
		return new Outcome(null, RECONNECT_MESSAGE);
	}

	/** Ends the grant at Google (best effort) and deletes the connection; its calendars go with it (cascade). */
	public void revokeAndDelete(CalConnection c) {
		String refresh = cipher.decrypt(c.getRefreshTokenEnc());
		client.revoke(refresh != null ? refresh : cipher.decrypt(c.getAccessTokenEnc()));
		connections.delete(c);
	}

	/** GET on the Calendar API with a valid token, retrying once with a forced refresh on 401. */
	public JsonNode calendarGet(UUID connectionId, String path) {
		try {
			return client.calendarGet(accessToken(connectionId, false), path);
		} catch (GoogleApiException ex) {
			if (ex.status() != 401) {
				throw ex;
			}
			return client.calendarGet(accessToken(connectionId, true), path);
		}
	}

	/** A Calendar API change (POST/PATCH/DELETE) with a valid token, retrying once with a forced refresh on 401. */
	public JsonNode calendarSend(UUID connectionId, String method, String path, JsonNode body, String ifMatch) {
		try {
			return client.calendarSend(accessToken(connectionId, false), method, path, body, ifMatch);
		} catch (GoogleApiException ex) {
			if (ex.status() != 401) {
				throw ex;
			}
			return client.calendarSend(accessToken(connectionId, true), method, path, body, ifMatch);
		}
	}

	/** GET on the Gmail API with a valid token, retrying once with a forced refresh on 401. */
	public JsonNode gmailGet(UUID connectionId, String path) {
		try {
			return client.gmailGet(accessToken(connectionId, false), path);
		} catch (GoogleApiException ex) {
			if (ex.status() != 401) {
				throw ex;
			}
			return client.gmailGet(accessToken(connectionId, true), path);
		}
	}

	/** POST on the Gmail API (send). Retried once with a fresh token on 401: Google rejected it before sending. */
	public JsonNode gmailPost(UUID connectionId, String path, JsonNode body) {
		try {
			return client.gmailPost(accessToken(connectionId, false), path, body);
		} catch (GoogleApiException ex) {
			if (ex.status() != 401) {
				throw ex;
			}
			return client.gmailPost(accessToken(connectionId, true), path, body);
		}
	}

	/** GET on the Meet REST API with a valid token, retrying once with a forced refresh on 401. */
	public JsonNode meetGet(UUID connectionId, String path) {
		try {
			return client.meetGet(accessToken(connectionId, false), path);
		} catch (GoogleApiException ex) {
			if (ex.status() != 401) {
				throw ex;
			}
			return client.meetGet(accessToken(connectionId, true), path);
		}
	}
}
