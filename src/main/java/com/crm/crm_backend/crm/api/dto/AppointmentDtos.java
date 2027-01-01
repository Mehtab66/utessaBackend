package com.crm.crm_backend.crm.api.dto;

import java.time.Instant;
import java.util.UUID;

import com.crm.crm_backend.crm.domain.AppointmentStatus;
import com.crm.crm_backend.crm.domain.Lifecycle;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public final class AppointmentDtos {

	private AppointmentDtos() {
	}

	public record AppointmentRequest(
			@NotNull(message = "Select a patient or lead.") UUID patientId,
			UUID opportunityId,
			UUID referralId,
			@Size(max = 255) String title,
			@Size(max = 50) String appointmentType,
			@Size(max = 30) String mode,
			AppointmentStatus status,
			@NotNull(message = "Start date & time is required.") Instant startsAt,
			@Min(value = 5, message = "Duration must be at least 5 minutes.") @Max(value = 600, message = "Duration cannot be more than 600 minutes.") Integer durationMinutes,
			@Size(max = 150) String providerName,
			@Size(max = 150) String location,
			UUID assignedUserId,
			@Size(max = 255) String cancelReason,
			String notes
	) {
	}

	public record AppointmentResponse(
			UUID id,
			UUID patientId,
			String patientName,
			String patientPhone,
			Lifecycle patientLifecycle,
			UUID opportunityId,
			UUID referralId,
			String title,
			String appointmentType,
			String mode,
			AppointmentStatus status,
			Instant startsAt,
			Instant endsAt,
			int durationMinutes,
			String providerName,
			String location,
			UUID assignedUserId,
			String assignedName,
			String ehrAppointmentId,
			String ehrSyncStatus,
			String cancelReason,
			String notes,
			String reminderNote,
			Instant createdAt,
			Instant updatedAt
	) {
	}

	/** A visit that is being booked. With {@code patientId} the insurance comes from the record, else from the form. */
	public record BillingCheckRequest(
			UUID appointmentId,
			UUID patientId,
			UUID referralId,
			@Size(max = 50) String appointmentType,
			@Size(max = 150) String insurancePayer,
			@Size(max = 150) String providerName,
			java.time.LocalDate visitOn,
			@Size(max = 150) String location
	) {
	}

	public record AppointmentStatusRequest(
			@NotNull(message = "Status is required.") AppointmentStatus status,
			@Size(max = 255) String reason
	) {
	}
}
