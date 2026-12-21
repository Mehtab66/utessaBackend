package com.crm.crm_backend.mail.domain;

import java.time.Instant;
import java.util.UUID;

import com.crm.crm_backend.crm.domain.CrmAuditedEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/**
 * One person's mailbox (Gmail or Outlook). It uses the tokens of their Google or Microsoft connection and is removed
 * with it. Only its owner can read it.
 */
@Getter
@Setter
@Entity
@Table(name = "mail_mailboxes")
public class MailMailbox extends CrmAuditedEntity {

	public static final String NOT_SYNCED = "NOT_SYNCED";
	public static final String OK = "OK";
	public static final String ERROR = "ERROR";

	/** The owner of a personal mailbox. Null for a team mailbox (access comes from its member list). */
	@Column(name = "user_id")
	private UUID userId;

	/** A shared team mailbox (phase 3). */
	@Column(nullable = false)
	private boolean team;

	/** Team mailbox name shown in the Inbox, such as "Front desk". */
	@Column(length = 120)
	private String name;

	@Column(name = "connection_id", nullable = false)
	private UUID connectionId;

	/** GOOGLE or MICROSOFT, as on the connection. */
	@Column(nullable = false)
	private String provider;

	@Column(name = "account_email")
	private String accountEmail;

	@Column(name = "sync_status", nullable = false)
	private String syncStatus = NOT_SYNCED;

	@Column(name = "last_synced_at")
	private Instant lastSyncedAt;

	@Column(name = "last_sync_error", columnDefinition = "TEXT")
	private String lastSyncError;

	/** Mail up to this time has been read; the next sync starts a little before it. */
	@Column(name = "synced_through")
	private Instant syncedThrough;
}
