package com.crm.crm_backend.calendar.application;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.calendar.application.MicrosoftClient.MicrosoftApiException;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.crm.application.TokenCipher;
import com.crm.crm_backend.shared.exception.ApiException;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * A valid Microsoft Graph access token for a connection, refreshed when needed (serialised per connection, own
 * transaction). Microsoft rotates refresh tokens, so each new one is saved. When the sign-in is gone the connection
 * is marked NEEDS_RECONNECT.
 */
@Component
public class MicrosoftTokens {

	public static final String RECONNECT_MESSAGE = "Your Microsoft 365 account needs to be connected again.";

	private final CalConnectionRepository connections;
	private final MicrosoftClient client;
	private final TokenCipher cipher;
	private final CalendarAudit audit;
	private final TransactionTemplate newTx;
	private final ConcurrentHashMap<UUID, Object> locks = new ConcurrentHashMap<>();

	public MicrosoftTokens(CalConnectionRepository connections, MicrosoftClient client, TokenCipher cipher,
			CalendarAudit audit, PlatformTransactionManager txManager) {
		this.connections = connections;
		this.client = client;
		this.cipher = cipher;
		this.audit = audit;
		this.newTx = new TransactionTemplate(txManager);
		this.newTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
	}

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

	public String accessToken(UUID connectionId, boolean force) {
		Object lock = locks.computeIfAbsent(connectionId, k -> new Object());
		Outcome outcome;
		synchronized (lock) {
			outcome = newTx.execute(status -> refreshInTx(connectionId, force));
		}
		if (outcome == null || outcome.token() == null) {
			throw ApiException.conflict(outcome == null ? "Microsoft 365 is not connected." : outcome.error());
		}
		return outcome.token();
	}

	private Outcome refreshInTx(UUID connectionId, boolean force) {
		CalConnection c = connections.findById(connectionId).orElse(null);
		if (c == null) {
			return new Outcome(null, "Microsoft 365 is not connected.");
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
			return needsReconnect(c, "Microsoft sign-in is missing. Connect again.");
		}
		try {
			boolean mail = MicrosoftClient.hasMail(c.getScopes());
			boolean send = MicrosoftClient.hasSend(c.getScopes());
			JsonNode token = c.isTeam() ? client.refreshTeamMail(refresh)
					: send ? client.refresh(refresh, mail, true) : mail ? client.refresh(refresh, true) : client.refresh(refresh);
			apply(c, token);
			c.setLastError(null);
			connections.save(c);
			return new Outcome(token.path("access_token").asText(), null);
		} catch (MicrosoftApiException ex) {
			if (ex.grantRevoked() || ex.status() == 400 || ex.status() == 401) {
				return needsReconnect(c, "Microsoft access ended (" + ex.getMessage() + ").");
			}
			return new Outcome(null, "Microsoft could not refresh the sign-in: " + ex.getMessage());
		}
	}

	private Outcome needsReconnect(CalConnection c, String reason) {
		boolean changed = c.isConnected();
		c.setStatus(CalConnection.NEEDS_RECONNECT);
		c.setLastError(reason.length() > 500 ? reason.substring(0, 500) : reason);
		c.setAccessTokenEnc(null);
		c.setRefreshTokenEnc(null);
		c.setAccessExpiresAt(null);
		connections.save(c);
		if (changed) {
			audit.record(c.getOrganizationId(), null, c.getUserId(), CalendarAudit.MS_NEEDS_RECONNECT, reason);
		}
		return new Outcome(null, RECONNECT_MESSAGE);
	}

	public JsonNode get(UUID connectionId, String path) {
		try {
			return client.graphGet(accessToken(connectionId, false), path);
		} catch (MicrosoftApiException ex) {
			if (ex.status() != 401) {
				throw ex;
			}
			return client.graphGet(accessToken(connectionId, true), path);
		}
	}

	public JsonNode send(UUID connectionId, String method, String path, JsonNode body) {
		try {
			return client.graphSend(accessToken(connectionId, false), method, path, body);
		} catch (MicrosoftApiException ex) {
			if (ex.status() != 401) {
				throw ex;
			}
			return client.graphSend(accessToken(connectionId, true), method, path, body);
		}
	}
}
