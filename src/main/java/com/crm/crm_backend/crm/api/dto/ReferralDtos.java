package com.crm.crm_backend.crm.api.dto;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import com.crm.crm_backend.crm.domain.Priority;
import com.crm.crm_backend.crm.domain.ReferralStatus;
import com.crm.crm_backend.shared.validation.PersonName;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

public final class ReferralDtos {

	private ReferralDtos() {
	}

	public record PartnerRequest(
			@NotBlank(message = "Partner name is required.") @Size(max = 255) String name,
			@Size(max = 50) String partnerType,
			@Size(max = 30) String relationshipStatus,
			@Size(max = 20) String npi,
			@Size(max = 150) String specialty,
			@Size(max = 150) String contactName,
			@Size(max = 50) String phone,
			@Size(max = 50) String fax,
			@Email(message = "Email is not valid.") @Size(max = 255) String email,
			@Size(max = 255) String street,
			@Size(max = 100) String city,
			@Size(max = 50) String state,
			@Size(max = 20) String zip,
			UUID ownerUserId,
			String notes
	) {
	}

	public record PartnerResponse(
			UUID id,
			String name,
			String partnerType,
			String relationshipStatus,
			String npi,
			String specialty,
			String contactName,
			String phone,
			String fax,
			String email,
			String street,
			String city,
			String state,
			String zip,
			UUID ownerUserId,
			String ownerName,
			Instant lastTouchAt,
			String notes,
			long totalReferrals,
			long openReferrals,
			long referralsLast90Days,
			long patientsReferred,
			Instant createdAt,
			Instant updatedAt,
			/* A practice in the Utessa network: referrals can go straight into its account. */
			boolean onUtessa
	) {
	}

	/** Either patientId, or the new-patient fields (patientFirstName + phone) must be supplied. */
	public record ReferralRequest(
			UUID patientId,
			@PersonName(required = false, field = "First name") String patientFirstName,
			@PersonName(required = false, field = "Last name") String patientLastName,
			@Size(max = 50) String patientPhone,
			@Size(max = 255) String patientEmail,
			LocalDate patientDateOfBirth,
			UUID referralPartnerId,
			@Size(max = 20) String direction,
			ReferralStatus status,
			Priority priority,
			@Size(max = 150) String referringProviderName,
			@Size(max = 20) String referringProviderNpi,
			@Size(max = 150) String referredToProvider,
			@Size(max = 150) String serviceRequested,
			String reason,
			@Size(max = 255) String diagnosisCodes,
			@Size(max = 150) String insurancePayer,
			@Size(max = 100) String authorizationNumber,
			LocalDate authorizationExpiresOn,
			LocalDate receivedOn,
			LocalDate dueOn,
			UUID assignedUserId,
			String notes,
			/* Received fax this referral comes from (create only). */
			UUID sourceFaxId,
			@Size(max = 255) String officeName,
			@Size(max = 50) String officeFax,
			@Size(max = 60) String memberId,
			@Email(message = "Office email is not valid.") @Size(max = 255) String officeEmail
	) {
	}

	public record ReferralResponse(
			UUID id,
			UUID patientId,
			String patientName,
			String patientPhone,
			UUID referralPartnerId,
			String referralPartnerName,
			String direction,
			ReferralStatus status,
			Priority priority,
			String referringProviderName,
			String referringProviderNpi,
			String referredToProvider,
			String serviceRequested,
			String reason,
			String diagnosisCodes,
			String insurancePayer,
			String authorizationNumber,
			LocalDate authorizationExpiresOn,
			LocalDate receivedOn,
			LocalDate dueOn,
			UUID assignedUserId,
			String assignedName,
			String closedReason,
			Instant closedAt,
			String notes,
			boolean overdue,
			Instant createdAt,
			Instant updatedAt,
			UUID sourceFaxId,
			String officeName,
			String officeFax,
			String officePhone,
			String specialty,
			LocalDate patientDateOfBirth,
			String memberId,
			Instant appointmentAt,
			String appointmentProvider,
			String needsInfo,
			String declineReason,
			int callAttempts,
			String insuranceStatus,
			String authorizationStatus,
			String reportReviewerName,
			Instant reportRequestedAt,
			UUID copiedFromId,
			String sentHow,
			Instant statusChangedAt,
			boolean open,
			boolean attention,
			String nextStep,
			String officeEmail,
			/* Incoming: our report waits behind the secure link until the office opens it. */
			Instant reportSharedAt,
			LocalDate authorizationRequestedOn,
			LocalDate authorizationStartsOn,
			Integer authorizationVisits,
			int authorizationVisitsUsed,
			/* Why the authorization does not cover the visit ahead, or null. */
			String authorizationProblem,
			/* A step this practice named itself; the other office never gets it. */
			UUID privateStepId,
			String privateStep
	) {
	}

	/** One step in a referral. Which fields matter depends on the action. {@code how} = LINK uses the secure link instead of a fax. */
	public record ReferralAction(
			@Size(max = 50) String faxNumber,
			/* The person checked the fax number or email. */
			boolean numberChecked,
			ReferralStatus status,
			@Size(max = 30) String source,
			@Size(max = 30) String how,
			Instant appointmentAt,
			@Size(max = 150) String providerName,
			@Size(max = 255) String reason,
			@Size(max = 2000) String info,
			@Size(max = 2000) String note,
			@Size(max = 20) String insuranceStatus,
			@Size(max = 20) String authorizationStatus,
			@Size(max = 100) String authorizationNumber,
			boolean tellOffice,
			UUID partnerId,
			/* The browser's time zone, so a date on a fax is the one staff typed. */
			@Size(max = 60) String timeZone,
			@Email(message = "Email is not valid.") @Size(max = 255) String email,
			/* Dates and visits of the authorization ("insurance" step). Its status and number are above. */
			@Valid AuthorizationDetails authorization
	) {
	}

	public record AuthorizationDetails(LocalDate requestedOn, LocalDate startsOn, LocalDate expiresOn,
			@Min(value = 1, message = "Enter at least 1 approved visit.") @Max(999) Integer visits,
			@Min(value = 0, message = "Used visits can't be below 0.") @Max(999) Integer visitsUsed) {
	}

	public record OwnerRequest(@NotNull @Size(min = 1, max = 200) java.util.List<UUID> ids, UUID userId) {
	}

	public record DocumentInfo(UUID id, String kind, String documentType, String fileName, String contentType, int fileSize,
			String uploadedByName, Instant createdAt, boolean fromOffice, Instant sharedAt) {
	}

	/** state: SENT, OPENED, EXPIRED, LOCKED, CANCELLED or MOVED (into the office's own Utessa account). */
	public record LinkInfo(String email, String state, Instant createdAt, Instant expiresAt, Instant lastOpenedAt, String lastOpenedBy, String emailError,
			/* The office that got our referral has no Utessa account yet, so it can't see the patient or answer. */
			boolean needsAccount) {
	}

	public record MessageInfo(UUID id, boolean fromOffice, String author, String body, Instant readAt, Instant createdAt) {
	}

	public record MessageRequest(@NotBlank(message = "Write a message.") @Size(max = 4000, message = "The message is too long.") String text) {
	}

	public record FaxInfo(UUID id, String purpose, String status, String faxNumber, Integer pages, int attempts, String errorText,
			Instant createdAt, Instant finishedAt) {
	}

	public record ReferralDetail(
			ReferralResponse referral,
			java.util.List<DocumentInfo> documents,
			java.util.List<String> requiredDocuments,
			java.util.List<FaxInfo> faxes,
			java.util.List<ActivityDtos.ActivityResponse> history,
			/* RingCentral is connected, so faxes can go out. */
			boolean canFax,
			boolean canSeeAccessLog,
			LinkInfo link,
			java.util.List<MessageInfo> messages,
			/* Why secure links can't be sent (null = they can), and a warning while Utessa has no public address. */
			String linkProblem,
			String linkWarning,
			/* Null when the office is not on Utessa. */
			NetworkDtos.NetworkInfo network,
			/* A free account that may not send a new referral now (null = it may). */
			String sendProblem,
			boolean canMoveVisit
	) {
	}

	public record TimesRequest(
			@Min(1) @Max(30) int answerDays,
			@Min(1) @Max(60) int scheduleDays,
			@Min(1) @Max(60) int reportDays,
			@Min(1) @Max(30) int newDays
	) {
	}

	public record ReasonCount(String reason, long count) {
	}

	/** Last 90 days. A rate or average is null when there is nothing to measure yet. */
	public record ReferralDashboard(
			java.util.List<ReferralResponse> attention,
			Integer bookedPercent,
			int receivedCount,
			Double daysToSchedule,
			int scheduledCount,
			Integer reportsBackPercent,
			int seenCount,
			java.util.List<ReasonCount> declineReasons
	) {
	}
}
