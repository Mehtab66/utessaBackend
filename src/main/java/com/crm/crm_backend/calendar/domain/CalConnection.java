package com.crm.crm_backend.calendar.domain;

import java.time.Instant;
import java.util.UUID;

import com.crm.crm_backend.crm.domain.CrmAuditedEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/**
 * One person's connected calendar account (Google for now). Tokens are stored encrypted
 * ({@code *_enc}) and are never sent to the browser.
 */
@Getter
@Setter
@Entity
@Table(name = "cal_connections")
public class CalConnection extends CrmAuditedEntity {

	public static final String PROVIDER_GOOGLE = "GOOGLE";
	/** Microsoft 365 / Outlook calendar, with Microsoft Teams links (phase 8). */
	public static final String PROVIDER_MICROSOFT = "MICROSOFT";
	/** Zoom: video links only, no calendars (phase 8). */
	public static final String PROVIDER_ZOOM = "ZOOM";
	public static final String CONNECTED = "CONNECTED";
	public static final String NEEDS_RECONNECT = "NEEDS_RECONNECT";
	/** A person's own account (calendar, and their own email). */
	public static final String PURPOSE_USER = "USER";
	/** A shared team mailbox (Inbox phase 3): mail only, never read by calendar code. */
	public static final String PURPOSE_TEAM = "TEAM";

	@Column(nullable = false, length = 10)
	private String purpose = PURPOSE_USER;

	@Column(name = "user_id", nullable = false)
	private UUID userId;

	@Column(nullable = false)
	private String provider = PROVIDER_GOOGLE;

	/** The provider's stable account id (Google "sub"). */
	@Column(name = "account_subject")
	private String accountSubject;

	@Column(name = "account_email")
	private String accountEmail;

	@Column(name = "account_name")
	private String accountName;

	/** Google Workspace domain; null for a personal Google account. */
	@Column(name = "hosted_domain")
	private String hostedDomain;

	@Column(columnDefinition = "TEXT")
	private String scopes;

	@Column(name = "access_token_enc", columnDefinition = "TEXT")
	private String accessTokenEnc;

	@Column(name = "refresh_token_enc", columnDefinition = "TEXT")
	private String refreshTokenEnc;

	@Column(name = "access_expires_at")
	private Instant accessExpiresAt;

	@Column(name = "time_zone")
	private String timeZone;

	@Column(nullable = false)
	private String status = CONNECTED;

	@Column(name = "last_error")
	private String lastError;

	@Column(name = "connected_at", nullable = false)
	private Instant connectedAt = Instant.now();

	@Column(name = "calendars_read_at")
	private Instant calendarsReadAt;

	public boolean isTeam() {
		return PURPOSE_TEAM.equals(purpose);
	}

	public boolean isConnected() {
		return CONNECTED.equals(status);
	}
}
