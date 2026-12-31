package com.crm.crm_backend.crm.application;

import java.sql.Timestamp;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.crm.crm_backend.crm.api.dto.InsuranceDtos.AccountBody;
import com.crm.crm_backend.crm.api.dto.InsuranceDtos.AccountInfo;
import com.crm.crm_backend.crm.application.EligibilityClient.Account;
import com.crm.crm_backend.crm.application.EligibilityClient.SignIn;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Which Availity account a practice's insurance checks use: its own when it connected one (Availity bills the practice),
 * otherwise Utessa's from the environment, if there is one (Availity bills Utessa).
 */
@Service
public class AvailityAccounts {

	private static final int DEFAULT_LIMIT = 500;

	private final JdbcTemplate jdbc;
	private final TokenCipher cipher;
	private final CrmSupport support;
	private final EligibilityConfig config;
	private final EligibilityClient client;
	private final String utessaBase;
	private final String sandboxBase;
	private final String liveBase;

	public AvailityAccounts(JdbcTemplate jdbc, TokenCipher cipher, CrmSupport support, EligibilityConfig config, EligibilityClient client,
			@Value("${availity.base-url:https://build.api.availity.com/sandbox}") String utessaBase,
			@Value("${availity.sandbox-base-url:https://build.api.availity.com/sandbox}") String sandboxBase,
			@Value("${availity.live-base-url:}") String liveBase) {
		this.jdbc = jdbc;
		this.cipher = cipher;
		this.support = support;
		this.config = config;
		this.client = client;
		this.utessaBase = address(utessaBase);
		this.sandboxBase = address(sandboxBase);
		this.liveBase = address(liveBase);
	}

	private static String address(String url) {
		return url == null ? "" : url.trim().replaceAll("/+$", "");
	}

	private record Row(String mode, String idEnc, String secretEnc, int limit, Timestamp connectedAt, String connectedBy) {
	}

	private Row row(UUID org) {
		return jdbc.query("SELECT * FROM crm_availity_accounts WHERE organization_id = ?",
				(rs, i) -> new Row(rs.getString("mode"), rs.getString("client_id_enc"), rs.getString("client_secret_enc"), rs.getInt("monthly_limit"),
						rs.getTimestamp("connected_at"), rs.getString("connected_by_name")), org).stream().findFirst().orElse(null);
	}

	/** Never null. A practice's own account that does not work is off: it never falls back to Utessa's, which somebody else pays. */
	Account of(UUID org) {
		Row r = row(org);
		if (r == null) {
			return new Account(false, config.mode(), config.clientId(), config.clientSecret(), config.scope(), utessaBase, config.monthlyLimit());
		}
		return own(r.mode(), cipher.decrypt(r.idEnc()), cipher.decrypt(r.secretEnc()), r.limit());
	}

	/** The account for sandbox-only features, always at the sandbox address. Null unless the practice's account is in test mode. */
	Account sandbox(UUID org) {
		Account a = of(org);
		return "TEST".equals(a.mode()) ? new Account(a.own(), a.mode(), a.clientId(), a.clientSecret(), a.scope(), sandboxBase, a.monthlyLimit()) : null;
	}

	private Account own(String mode, String id, String secret, int limit) {
		String base = "LIVE".equals(mode) ? liveBase : sandboxBase;
		boolean works = id != null && secret != null && !base.isEmpty();
		return new Account(true, works ? mode : "OFF", id, secret, config.scope(), base, limit);
	}

	AccountInfo info(UUID org) {
		Row r = row(org);
		if (r == null) {
			return new AccountInfo(false, null, null, DEFAULT_LIMIT, null, null, null, !liveBase.isEmpty(), config.on());
		}
		Account a = of(org);
		String id = a.clientId();
		String problem = a.on() ? null : id == null || a.clientSecret() == null ? "Utessa can't read the saved keys any more. Please enter them again."
				: "Checks for real patients are not open in Utessa yet. Please contact Utessa support.";
		return new AccountInfo(true, r.mode(), id == null ? null : id.substring(Math.max(0, id.length() - 4)), r.limit(), r.connectedAt().toInstant(),
				r.connectedBy(), problem, !liveBase.isEmpty(), config.on());
	}

	/** Signs in at Availity first, so wrong keys are never saved. Not in a transaction: Availity may be slow. */
	public void connect(UserPrincipal who, AccountBody b) {
		support.requireAdmin(who);
		UUID org = support.orgId();
		boolean live = "LIVE".equals(b.mode());
		if (live && liveBase.isEmpty()) {
			throw ApiException.badRequest("Checks for real patients are not open in Utessa yet. You can connect your sandbox keys now.");
		}
		Row before = row(org);
		String id = CrmSupport.clean(b.clientId());
		String secret = CrmSupport.clean(b.clientSecret());
		boolean keep = id == null && secret == null && before != null;
		if (keep && !before.mode().equals(b.mode())) {
			throw ApiException.badRequest("Test and real checks use different keys. Enter the client ID and the client secret for this one.");
		}
		if (!keep && (id == null || secret == null)) {
			throw ApiException.badRequest("Enter the client ID and the client secret.");
		}
		if (keep) {
			id = cipher.decrypt(before.idEnc());
			secret = cipher.decrypt(before.secretEnc());
			if (id == null || secret == null) {
				throw ApiException.badRequest("Utessa can't read the saved keys any more. Please enter them again.");
			}
		} else if (live && !b.agreed()) {
			throw ApiException.badRequest("Please confirm your agreement and BAA with Availity first.");
		}
		SignIn result = client.signIn(own(b.mode(), id, secret, b.monthlyLimit()));
		switch (result) {
			case OK -> {
			}
			case REFUSED -> throw ApiException.badRequest("Availity did not accept these keys. Copy the client ID and the client secret again.");
			case BLOCKED -> throw new ApiException(HttpStatus.BAD_GATEWAY, "Availity's firewall blocks Utessa's server. Your keys may be right. Please contact Utessa support.");
			case NO_ANSWER -> throw new ApiException(HttpStatus.BAD_GATEWAY, "Availity did not answer. Nothing was saved. Try again in a minute.");
		}
		if (keep) {
			jdbc.update("UPDATE crm_availity_accounts SET monthly_limit = ? WHERE organization_id = ?", b.monthlyLimit(), org);
			return;
		}
		String name = support.actorName(who);
		jdbc.update("INSERT INTO crm_availity_accounts (organization_id, mode, client_id_enc, client_secret_enc, monthly_limit, connected_by_name, agreed_at, agreed_by_name) "
				+ "VALUES (?, ?, ?, ?, ?, ?, CASE WHEN ? THEN NOW() END, ?) ON CONFLICT (organization_id) DO UPDATE SET mode = EXCLUDED.mode, "
				+ "client_id_enc = EXCLUDED.client_id_enc, client_secret_enc = EXCLUDED.client_secret_enc, monthly_limit = EXCLUDED.monthly_limit, connected_at = NOW(), "
				+ "connected_by_name = EXCLUDED.connected_by_name, agreed_at = EXCLUDED.agreed_at, agreed_by_name = EXCLUDED.agreed_by_name",
				org, b.mode(), cipher.encrypt(id), cipher.encrypt(secret), b.monthlyLimit(), name, live, live ? name : null);
	}

	/** Deletes the keys. */
	public void disconnect(UserPrincipal who) {
		support.requireAdmin(who);
		jdbc.update("DELETE FROM crm_availity_accounts WHERE organization_id = ?", support.orgId());
	}
}
