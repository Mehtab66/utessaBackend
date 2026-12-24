package com.crm.crm_backend.crm.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Basic;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Entity
@Table(name = "crm_faxes")
public class Fax extends CrmAuditedEntity {

	/** IN or OUT. */
	@Column(nullable = false)
	private String direction;

	/** Null when the sender is not known (a scan, or a hidden number). */
	@Column(name = "fax_number")
	private String faxNumber;

	@Column(name = "party_name")
	private String partyName;

	@Column(name = "patient_id")
	private UUID patientId;

	private String subject;

	@Column(name = "document_type")
	private String documentType;

	private Integer pages;

	@Column(name = "cover_page", nullable = false)
	private boolean coverPage;

	@Column(name = "cover_note", columnDefinition = "TEXT")
	private String coverNote;

	/** Outgoing: QUEUED, SENDING, DELIVERED, FAILED. Incoming: RECEIVED, FILED, NOT_NEEDED, SPLIT. */
	@Column(nullable = false)
	private String status;

	@Column(name = "file_name")
	private String fileName;

	@Column(name = "content_type")
	private String contentType;

	@Column(name = "file_size")
	private Integer fileSize;

	@Basic(fetch = FetchType.LAZY)
	@Convert(converter = EncryptedFile.class)
	@Column(name = "file_data", columnDefinition = "bytea")
	private byte[] fileData;

	/** WEB_FORM when it came through the practice's referral form; null for faxes and scans. */
	private String source;

	/** Web form: what the sender typed (JSON), to fill the referral form. */
	@Basic(fetch = FetchType.LAZY)
	@Convert(converter = EncryptedFile.class)
	@Column(name = "form_data", columnDefinition = "bytea")
	private byte[] formData;

	/** Written only by FaxAiRetry. */
	@Column(name = "ai_status", insertable = false, updatable = false)
	private String aiStatus;

	public boolean isWebForm() {
		return "WEB_FORM".equals(source);
	}

	@Column(name = "filed_by_name")
	private String filedByName;

	@Column(name = "filed_at")
	private Instant filedAt;

	@Column(name = "created_by_name")
	private String createdByName;

	@Column(name = "referral_id")
	private UUID referralId;

	/** Why a referral fax was sent: REFERRAL, STATUS, INFO_REQUEST, REPORT_REQUEST or REPORT. */
	private String purpose;

	@Column(name = "sender_user_id")
	private UUID senderUserId;

	/** RingCentral connection and message id of the current try. */
	@Column(name = "connection_id")
	private UUID connectionId;

	@Column(name = "external_id")
	private String externalId;

	@Column(nullable = false)
	private int attempts;

	/** When to send (QUEUED) or ask for the delivery report (SENDING) next. */
	@Column(name = "next_check_at")
	private Instant nextCheckAt;

	@Column(name = "sent_at")
	private Instant sentAt;

	@Column(name = "finished_at")
	private Instant finishedAt;

	@Column(name = "error_text")
	private String errorText;

	/** Incoming: when it reached the practice. */
	@Column(name = "received_at")
	private Instant receivedAt;

	/** The fax these pages were split from. */
	@Column(name = "split_from_id")
	private UUID splitFromId;

	/** Why it is not needed: WRONG_NUMBER, JUNK, DUPLICATE or OTHER. */
	@Column(name = "closed_reason")
	private String closedReason;

	/** SHA-256 of an uploaded scan. */
	@Column(name = "file_hash")
	private String fileHash;
}
