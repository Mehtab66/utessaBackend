package com.crm.crm_backend.calendar.domain;

import java.time.Instant;
import java.util.UUID;

import com.crm.crm_backend.crm.domain.CrmAuditedEntity;

import org.hibernate.annotations.DynamicUpdate;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A calendar the connected account can see, and whether its owner shows it in Utessa. */
@Getter
@Setter
@Entity
// Only changed columns are written, so a sync and a push-channel update never overwrite each other.
@DynamicUpdate
@Table(name = "cal_calendars")
public class CalCalendar extends CrmAuditedEntity {

	@Column(name = "connection_id", nullable = false)
	private UUID connectionId;

	@Column(name = "provider_calendar_id", nullable = false, length = 1024)
	private String providerCalendarId;

	@Column(nullable = false)
	private String name;

	private String color;

	/** owner, writer, reader or freeBusyReader. */
	@Column(name = "access_role", nullable = false)
	private String accessRole;

	@Column(name = "is_primary", nullable = false)
	private boolean primary;

	@Column(nullable = false)
	private boolean shown;

	@Column(name = "time_zone")
	private String timeZone;

	/** Google's token for the next change-only sync; null means a full sync is needed. */
	@Column(name = "sync_token", columnDefinition = "TEXT")
	private String syncToken;

	/** NOT_SYNCED, OK or ERROR. */
	@Column(name = "sync_status", nullable = false)
	private String syncStatus = "NOT_SYNCED";

	@Column(name = "last_synced_at")
	private Instant lastSyncedAt;

	@Column(name = "last_sync_error")
	private String lastSyncError;

	/** Consecutive failures, for back-off. */
	@Column(name = "sync_failures", nullable = false)
	private int syncFailures;

	@Column(name = "next_sync_after")
	private Instant nextSyncAfter;

	/** Google push channel (phase 4). Only a hash of the channel's secret token is kept. */
	@Column(name = "push_channel_id", length = 64)
	private String pushChannelId;

	@Column(name = "push_resource_id")
	private String pushResourceId;

	@Column(name = "push_token_hash", length = 64)
	private String pushTokenHash;

	@Column(name = "push_expires_at")
	private Instant pushExpiresAt;

	@Column(name = "push_retry_at")
	private Instant pushRetryAt;

	@Column(name = "push_error", length = 500)
	private String pushError;

	/** Set when Google says the calendar changed; the push job syncs it and clears this. */
	@Column(name = "sync_requested_at")
	private Instant syncRequestedAt;

	/** True while a push channel is open and not expired. */
	public boolean hasLivePush(Instant now) {
		return pushChannelId != null && pushExpiresAt != null && pushExpiresAt.isAfter(now);
	}

	public void clearPush() {
		pushChannelId = null;
		pushResourceId = null;
		pushTokenHash = null;
		pushExpiresAt = null;
	}

	/** Busy-only calendars can't list events. */
	public boolean canReadEvents() {
		return !"freeBusyReader".equals(accessRole);
	}
}
