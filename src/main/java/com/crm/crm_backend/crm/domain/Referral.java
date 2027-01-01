package com.crm.crm_backend.crm.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Entity
@Table(name = "crm_referrals")
public class Referral extends CrmAuditedEntity {

	@Column(name = "patient_id", nullable = false)
	private UUID patientId;

	@Column(name = "referral_partner_id")
	private UUID referralPartnerId;

	@Column(nullable = false)
	private String direction = "INBOUND";

	@Enumerated(EnumType.STRING)
	@JdbcTypeCode(SqlTypes.NAMED_ENUM)
	@Column(nullable = false, columnDefinition = "crm_referral_status")
	private ReferralStatus status = ReferralStatus.RECEIVED;

	@Enumerated(EnumType.STRING)
	@JdbcTypeCode(SqlTypes.NAMED_ENUM)
	@Column(nullable = false, columnDefinition = "crm_priority")
	private Priority priority = Priority.MEDIUM;

	@Column(name = "referring_provider_name")
	private String referringProviderName;

	@Column(name = "referring_provider_npi")
	private String referringProviderNpi;

	@Column(name = "referred_to_provider")
	private String referredToProvider;

	@Column(name = "service_requested")
	private String serviceRequested;

	@Column(columnDefinition = "TEXT")
	private String reason;

	@Column(name = "diagnosis_codes")
	private String diagnosisCodes;

	@Column(name = "insurance_payer")
	private String insurancePayer;

	@Column(name = "authorization_number")
	private String authorizationNumber;

	@Column(name = "authorization_expires_on")
	private LocalDate authorizationExpiresOn;

	@Column(name = "received_on", nullable = false)
	private LocalDate receivedOn;

	@Column(name = "due_on")
	private LocalDate dueOn;

	@Column(name = "assigned_user_id")
	private UUID assignedUserId;

	@Column(name = "assigned_name")
	private String assignedName;

	@Column(name = "closed_reason")
	private String closedReason;

	@Column(name = "closed_at")
	private Instant closedAt;

	@Column(columnDefinition = "TEXT")
	private String notes;

	/** The received fax this referral was created from (set once, on create). */
	@Column(name = "source_fax_id")
	private UUID sourceFaxId;

	/** Office typed by hand when it isn't in the partner directory, and the fax number confirmed for it. */
	@Column(name = "office_name")
	private String officeName;

	@Column(name = "office_fax")
	private String officeFax;

	/** The saved contact: secure links and their codes go only here. */
	@Column(name = "office_email")
	private String officeEmail;

	/** Incoming: when our report was put behind the secure link. */
	@Column(name = "report_shared_at")
	private Instant reportSharedAt;

	@Column(name = "member_id")
	private String memberId;

	@Column(name = "appointment_at")
	private Instant appointmentAt;

	@Column(name = "appointment_provider")
	private String appointmentProvider;

	/** What is missing: asked for by the other office (outgoing) or by us (incoming). */
	@Column(name = "needs_info", columnDefinition = "TEXT")
	private String needsInfo;

	@Column(name = "decline_reason")
	private String declineReason;

	@Column(name = "call_attempts", nullable = false)
	private int callAttempts;

	/** ACTIVE, INACTIVE or UNCONFIRMED; null = not checked yet. */
	@Column(name = "insurance_status")
	private String insuranceStatus;

	/** NOT_NEEDED, REQUESTED, APPROVED or DENIED; null = not decided yet. */
	@Column(name = "authorization_status")
	private String authorizationStatus;

	@Column(name = "authorization_requested_on")
	private LocalDate authorizationRequestedOn;

	@Column(name = "authorization_starts_on")
	private LocalDate authorizationStartsOn;

	/** Visits the insurer approved; null = no limit given. */
	@Column(name = "authorization_visits")
	private Integer authorizationVisits;

	@Column(name = "authorization_visits_used", nullable = false)
	private int authorizationVisitsUsed;

	@Column(name = "report_reviewer_id")
	private UUID reportReviewerId;

	@Column(name = "report_reviewer_name")
	private String reportReviewerName;

	@Column(name = "report_requested_at")
	private Instant reportRequestedAt;

	/** How it was sent when not by fax from Utessa (LINK, PORTAL, OTHER_FAX, MAIL, PHONE, OTHER). */
	@Column(name = "sent_how")
	private String sentHow;

	@Column(name = "copied_from_id")
	private UUID copiedFromId;

	@Column(name = "status_changed_at")
	private Instant statusChangedAt;

	/** The due date a reminder task was last made for (one task per due date). */
	@Column(name = "reminded_due_on")
	private LocalDate remindedDueOn;

	/** A step the practice named itself (incoming only). Never shown to the other office. */
	@Column(name = "private_step_id")
	private UUID privateStepId;

	@Column(name = "private_step")
	private String privateStep;

	public boolean isOutbound() {
		return "OUTBOUND".equals(direction);
	}

	/**
	 * Still needs work. A declined outgoing referral stays open until it is sent to another office or
	 * cancelled, because the patient still has no specialist.
	 */
	public boolean isOpen() {
		return switch (status) {
			case COMPLETED, CANCELLED -> false;
			case DECLINED -> isOutbound() && closedAt == null;
			default -> true;
		};
	}

	/** Why the authorization does not cover the visit that is still ahead, or null. */
	public String authorizationProblem() {
		if (authorizationExpiresOn != null && authorizationExpiresOn.isBefore(LocalDate.now())
				&& status != ReferralStatus.COMPLETED && status != ReferralStatus.CANCELLED) {
			return "Authorization has expired";
		}
		if (authorizationStatus == null || "NOT_NEEDED".equals(authorizationStatus) || !switch (status) {
			case ACCEPTED, AUTHORIZATION_PENDING, CONTACTING_PATIENT, SCHEDULED, NO_SHOW -> true;
			default -> false;
		}) {
			return null;
		}
		if ("DENIED".equals(authorizationStatus)) {
			return "Authorization denied";
		}
		LocalDate visit = appointmentAt == null || status != ReferralStatus.SCHEDULED ? null
				: appointmentAt.atZone(java.time.ZoneId.systemDefault()).toLocalDate();
		if ("REQUESTED".equals(authorizationStatus)) {
			return visit == null ? null : "Visit is booked, but the authorization is not approved";
		}
		LocalDate day = visit == null ? LocalDate.now() : visit;
		if (authorizationExpiresOn != null && authorizationExpiresOn.isBefore(day)) {
			return visit == null ? "Authorization has ended" : "Authorization ends before the visit";
		}
		if (visit != null && authorizationStartsOn != null && authorizationStartsOn.isAfter(visit)) {
			return "Authorization starts after the visit";
		}
		return authorizationVisits != null && authorizationVisitsUsed >= authorizationVisits ? "All approved visits are used" : null;
	}

	public boolean isOverdue() {
		return isOpen() && dueOn != null && dueOn.isBefore(LocalDate.now());
	}

	/** Late, or stopped until somebody acts. */
	public boolean needsAttention() {
		return isOpen() && (isOverdue() || authorizationProblem() != null || switch (status) {
			case FAX_FAILED, NEEDS_INFO, DECLINED, NO_SHOW, UNREACHABLE -> isOutbound() || status == ReferralStatus.NO_SHOW;
			case CONTACTING_PATIENT -> callAttempts >= 3;
			case INSURANCE_VERIFICATION -> insuranceStatus != null && !"ACTIVE".equals(insuranceStatus);
			default -> false;
		});
	}
}
