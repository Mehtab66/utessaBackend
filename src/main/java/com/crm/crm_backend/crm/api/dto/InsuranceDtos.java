package com.crm.crm_backend.crm.api.dto;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.crm.crm_backend.crm.application.EligibilityClient.Summary;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** Insurance on file and the checks with the insurer. */
public final class InsuranceDtos {

	private InsuranceDtos() {
	}

	/** holder: SELF, SPOUSE, PARENT or OTHER. The holder fields matter only when it is not SELF. */
	public record Coverage(String payerName, String payerId, String planName, String memberId, String groupNumber, String holder,
			String holderFirstName, String holderLastName, LocalDate holderBirthDate) {
	}

	/** current: the insurance on file is still the one that was checked. */
	public record Check(UUID id, String rank, String reason, String status, String outcome, String payerName, String memberId, LocalDate visitOn,
			Summary summary, String errorText, boolean testMode, boolean current, String requestedByName, Instant createdAt, Instant finishedAt) {
	}

	/** problem: why nothing can be checked now (turned off, limit reached). missing*: what to fill in first. */
	public record InsuranceInfo(String mode, String problem, boolean selfPay, Coverage primary, Coverage secondary, List<String> missingPrimary,
			List<String> missingSecondary, List<Check> checks) {
	}

	public record CoverageBody(
			@NotBlank(message = "Enter the insurance company.") @Size(max = 150) String payerName,
			@Size(max = 80) String payerId,
			@Size(max = 150) String planName,
			@Size(max = 60) String memberId,
			@Size(max = 100) String groupNumber,
			@Pattern(regexp = "SELF|SPOUSE|PARENT|OTHER", message = "Choose whose insurance it is.") String holder,
			@Size(max = 100) String holderFirstName,
			@Size(max = 100) String holderLastName,
			LocalDate holderBirthDate,
			/* Opened from this referral: an incoming one shows the same insurance. */
			UUID referralId
	) {
	}

	public record CheckBody(@Pattern(regexp = "PRIMARY|SECONDARY") String rank, UUID referralId) {
	}

	public record Settings(String mode, String npi, String taxId, boolean onAccept, boolean beforeVisit, int usedThisMonth, int monthlyLimit, Instant updatedAt,
			String updatedByName) {
	}

	public record SettingsBody(@Size(max = 10) String npi, @Size(max = 12) String taxId, boolean onAccept, boolean beforeVisit) {
	}
}
