package com.crm.crm_backend.crm.api.dto;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** Practices that send each other referrals inside Utessa. */
public final class NetworkDtos {

	private NetworkDtos() {
	}

	public record NpiBody(@NotBlank(message = "Enter the NPI.") @Pattern(regexp = "\\d{10}", message = "An NPI has 10 digits.") String npi) {
	}

	/** What the public NPI registry says. The practice can't change it. */
	public record RegistryPractice(String npi, String name, String specialty, String phone, String fax, String street, String city, String state,
			String zip, String address) {
	}

	public record PracticeBody(
			@NotBlank(message = "Enter the NPI.") @Pattern(regexp = "\\d{10}", message = "An NPI has 10 digits.") String npi,
			@NotBlank(message = "Enter the practice name.") @Size(max = 255) String displayName,
			@Size(max = 150) String specialty,
			@Size(max = 1000) String services,
			@Size(max = 1000) String insurances,
			@Size(max = 50) String phone,
			@Size(max = 50) String fax,
			@Size(max = 255) String street,
			@Size(max = 100) String city,
			@Size(max = 50) String state,
			@Size(max = 20) String zip,
			boolean acceptingNew,
			boolean listed,
			@NotBlank(message = "Enter the email for notices.") @Email(message = "Email is not valid.") @Size(max = 255) String notifyEmail,
			UUID ownerUserId,
			/* Needed when the practice joins or changes its NPI. */
			boolean acceptTerms) {
	}

	/** status: NONE, PENDING, VERIFIED or REJECTED. The code shows only while the check is open, and only to an owner or admin. */
	public record MyPractice(
			String status,
			String npi,
			String legalName,
			String registryPhone,
			String registryAddress,
			String displayName,
			String specialty,
			String services,
			String insurances,
			String phone,
			String fax,
			String street,
			String city,
			String state,
			String zip,
			boolean acceptingNew,
			boolean listed,
			String notifyEmail,
			UUID ownerUserId,
			String code,
			String rejectReason,
			String termsAcceptedByName,
			Instant termsAcceptedAt,
			boolean canEdit,
			/* The signed-in person uses two-step sign-in, so they may turn it on for the practice. */
			boolean twoStepOn,
			/* No paid plan: how many first sends are left this month. Null = no limit. */
			Integer sendsLeft,
			Integer sendsPerMonth) {
	}

	public record DirectoryPractice(UUID id, String name, String legalName, String npi, String specialty, String services, String insurances,
			String phone, String fax, String street, String city, String state, String zip, boolean acceptingNew, String replyTime, UUID partnerId) {
	}

	public record PartnerId(UUID id) {
	}

	/** A referral sent to this person's email by secure link that is not in the account yet. No patient details. */
	public record WaitingReferral(UUID id, String practiceName, Instant sentAt, Instant openedAt, String token) {
	}

	public record PossibleDuplicate(UUID id, String name, LocalDate dateOfBirth, String phone) {
	}

	/**
	 * How this referral and Utessa-to-Utessa go together. {@code shared}: it is in both practices. Otherwise
	 * {@code canSend} or {@code problem} say if it could be sent that way. The whole record is null when the office is
	 * not on Utessa.
	 */
	public record NetworkInfo(
			boolean shared,
			String officeName,
			String officeLegalName,
			String officeNpi,
			String officeAddress,
			/* Utessa checked the other practice by phone. A sender may not have joined. */
			boolean officeChecked,
			boolean acceptingNew,
			boolean canSend,
			String problem,
			Instant sentAt,
			Instant openedAt,
			String openedBy,
			boolean canMessage,
			List<PossibleDuplicate> duplicates) {
	}

	/** Null = they are different people, keep the new record. */
	public record SamePatientBody(UUID patientId) {
	}

	// ── free account, made from a secure link ───────────────────────────

	public record AccountBody(
			@NotBlank(message = "Enter your practice name.") @Size(max = 255) String practiceName,
			@NotBlank(message = "Enter your name.") @Size(max = 100) String fullName,
			@NotBlank(message = "Use a password of at least 8 characters.") @Size(min = 8, max = 64, message = "Use a password of at least 8 characters.") String password,
			@NotBlank(message = "Enter your phone number.") @Size(max = 40) String phone,
			@Min(value = 1, message = "Choose your team size.") Integer teamSizeBand,
			@AssertTrue(message = "Accept the terms and BAA to create your account.") boolean termsAccepted) {
	}

	/** Offered on the secure page after the code proved the email. {@code received}: referrals sent to this email so far. {@code linkId}: opens this referral inside Utessa. */
	public record AccountOffer(String email, boolean hasAccount, int received, UUID linkId) {
	}

	// ── Utessa staff ────────────────────────────────────────────────────

	public record PracticeCheck(UUID organizationId, String organizationName, String status, String npi, String legalName, String registryPhone,
			String registryAddress, String displayName, String requestedBy, Instant requestedAt, Instant verifiedAt, String rejectReason, int wrongCodes) {
	}

	public record CodeBody(@NotBlank(message = "Enter the code.") @Size(max = 20) String code) {
	}

	public record ReasonBody(@NotBlank(message = "Enter the reason.") @Size(max = 500) String reason) {
	}
}
