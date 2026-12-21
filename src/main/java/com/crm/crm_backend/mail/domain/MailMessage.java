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
 * A copy of one email from a person's mailbox (received or sent), and the CRM record it is linked to, if any.
 * Read state is kept in Utessa only (phase 1 reads mail, it never changes the mailbox).
 */
@Getter
@Setter
@Entity
@Table(name = "mail_messages")
public class MailMessage extends CrmAuditedEntity {

	public static final String INBOX = "INBOX";
	public static final String SENT = "SENT";

	@Column(name = "mailbox_id", nullable = false)
	private UUID mailboxId;

	/** The mailbox owner. Null in a team mailbox. */
	@Column(name = "user_id")
	private UUID userId;

	/** The cleaned HTML version. Null: not read yet; empty: plain text only. */
	@Column(name = "body_html", columnDefinition = "TEXT")
	private String bodyHtml;

	/** Team mailboxes: who is handling the email. */
	@Column(name = "assigned_user_id")
	private UUID assignedUserId;

	@Column(name = "assigned_at")
	private Instant assignedAt;

	/** Team mailboxes: handled, so it leaves the open list. */
	@Column(nullable = false)
	private boolean done;

	@Column(name = "done_at")
	private Instant doneAt;

	@Column(name = "done_by_user_id")
	private UUID doneByUserId;

	@Column(name = "provider_message_id", nullable = false)
	private String providerMessageId;

	@Column(name = "thread_id")
	private String threadId;

	@Column(nullable = false)
	private String folder = INBOX;

	@Column(name = "from_email")
	private String fromEmail;

	@Column(name = "from_name")
	private String fromName;

	/** "Name <email>" entries separated by new lines. */
	@Column(name = "to_list", columnDefinition = "TEXT")
	private String toList;

	@Column(name = "cc_list", columnDefinition = "TEXT")
	private String ccList;

	private String subject;

	private String snippet;

	@Column(name = "body_text", columnDefinition = "TEXT")
	private String bodyText;

	@Column(name = "sent_at", nullable = false)
	private Instant sentAt;

	@Column(name = "is_read", nullable = false)
	private boolean read;

	@Column(name = "has_attachments", nullable = false)
	private boolean hasAttachments;

	/** PATIENT, PARTNER, PROVIDER, STAFF, VENDOR or CONTACT. */
	@Column(name = "link_type")
	private String linkType;

	@Column(name = "link_id")
	private UUID linkId;

	@Column(name = "link_name")
	private String linkName;

	@Column(name = "link_email")
	private String linkEmail;

	/** Set by a person; automatic matching never changes it. */
	@Column(name = "link_manual", nullable = false)
	private boolean linkManual;

	/** The EMAIL entry on the patient's timeline, when linked to a patient. */
	@Column(name = "activity_id")
	private UUID activityId;
}
