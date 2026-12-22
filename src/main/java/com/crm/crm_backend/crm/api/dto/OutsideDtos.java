package com.crm.crm_backend.crm.api.dto;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.crm.crm_backend.crm.domain.ReferralStatus;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** What offices without Utessa send and see. Never internal notes, owners or the rest of the patient record. */
public final class OutsideDtos {

	private OutsideDtos() {
	}

	// ── secure link ─────────────────────────────────────────────────────

	public record TokenBody(@Size(max = 200) String token) {
	}

	public record OpenBody(@Size(max = 200) String token, @Size(max = 20) String code, @Size(max = 100) String name) {
	}

	/** Before the code: only who it is from and where the code goes. state: READY, EXPIRED, LOCKED, CANCELLED or MOVED. */
	public record LinkPreview(String state, String practiceName, String practicePhone, String emailHint, String audience) {
	}

	public record Opened(String session, OutsideView view) {
	}

	/** Opened by the signed-in owner. {@code referralId}: it already moved into the account, open that one instead. */
	public record WaitingOpened(String session, OutsideView view, UUID referralId) {
	}

	public record ReferenceBody(
			@NotBlank(message = "Enter the reference number.") @Size(max = 20) String reference,
			@NotBlank(message = "Enter your office's email.") @Email(message = "Email is not valid.") @Size(max = 255) String email) {
	}

	public record AnswerBody(
			@NotNull(message = "Choose an answer.") ReferralStatus status,
			Instant appointmentAt,
			@Size(max = 150) String providerName,
			@Size(max = 255) String reason,
			@Size(max = 2000) String info,
			@Size(max = 2000) String note,
			@Size(max = 60) String timeZone) {
	}

	public record MessageBody(@NotBlank(message = "Write a message.") @Size(max = 4000, message = "The message is too long.") String text) {
	}

	public record OutsideFile(UUID id, String name, boolean yours, Instant addedAt) {
	}

	public record OutsideMessage(boolean yours, String author, String body, Instant at) {
	}

	/** Patient fields are null while a web form waits for the practice (audience SENDER, nothing reviewed yet). */
	public record OutsideView(
			String audience,
			String practiceName,
			String practicePhone,
			String practiceFax,
			String officeName,
			String personName,
			String reference,
			/* Shared status: NEW, ACCEPTED, SCHEDULED, SEEN, NEEDS_INFO, DECLINED, NO_SHOW, UNREACHABLE, REPORT, CLOSED */
			String status,
			String statusText,
			boolean open,
			boolean canAnswer,
			boolean urgent,
			LocalDate sentOn,
			String patientName,
			LocalDate patientDateOfBirth,
			String patientPhone,
			String insurancePayer,
			String memberId,
			String authorizationNumber,
			String serviceRequested,
			String reason,
			String diagnosisCodes,
			String referringProviderName,
			String referringProviderNpi,
			String referredToProvider,
			Instant appointmentAt,
			String appointmentProvider,
			String needsInfo,
			String declineReason,
			List<OutsideFile> files,
			List<OutsideMessage> messages,
			NetworkDtos.AccountOffer account) {
	}

	// ── web form ────────────────────────────────────────────────────────

	public record FormView(String practiceName, String practicePhone, String practiceFax, String intro) {
	}

	public record FormCodeBody(@NotBlank(message = "Enter your email.") @Email(message = "Email is not valid.") @Size(max = 255) String email) {
	}

	public record FormCheckBody(
			@NotBlank(message = "Enter your email.") @Email(message = "Email is not valid.") @Size(max = 255) String email,
			@NotBlank(message = "Enter the code.") @Size(max = 20) String code) {
	}

	public record FormTicket(String ticket) {
	}

	/** Field names match the referral form, so staff start from what the sender typed. */
	public record WebReferral(
			@NotBlank(message = "Enter the patient's first name.") @Size(max = 100) String patientFirstName,
			@NotBlank(message = "Enter the patient's last name.") @Size(max = 100) String patientLastName,
			@NotNull(message = "Enter the patient's date of birth.") LocalDate patientDateOfBirth,
			@NotBlank(message = "Enter the patient's phone.") @Size(max = 50) String patientPhone,
			@Size(max = 150) String insurancePayer,
			@Size(max = 60) String memberId,
			@Size(max = 100) String authorizationNumber,
			@NotBlank(message = "Enter the service needed.") @Size(max = 150) String serviceRequested,
			@NotBlank(message = "Enter the reason.") @Size(max = 4000) String reason,
			@Size(max = 255) String diagnosisCodes,
			boolean urgent,
			@NotBlank(message = "Enter your office name.") @Size(max = 255) String officeName,
			@NotBlank(message = "Enter the referring doctor.") @Size(max = 150) String referringProviderName,
			@Pattern(regexp = "|\\d{10}", message = "An NPI has 10 digits.") String referringProviderNpi,
			@NotBlank(message = "Enter your office phone.") @Size(max = 50) String officePhone,
			@Size(max = 50) String officeFax,
			@AssertTrue(message = "Please confirm that you may share this information.") boolean mayShare) {
	}

	public record FormSent(String reference, String practiceName) {
	}

	/** The practice's own settings page. */
	public record FormSettings(boolean enabled, String intro, String address, String problem, String warning) {
	}

	public record FormSettingsBody(boolean enabled, @Size(max = 500, message = "The text can be up to 500 characters.") String intro) {
	}

	/** What the sender typed, for the "create referral" form. */
	public record FormAnswers(String officeEmail, WebReferral form) {
	}
}
