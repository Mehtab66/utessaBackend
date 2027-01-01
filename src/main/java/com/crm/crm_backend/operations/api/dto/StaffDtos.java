package com.crm.crm_backend.operations.api.dto;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.crm.crm_backend.operations.domain.EmploymentStatus;
import com.crm.crm_backend.shared.validation.PersonName;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public final class StaffDtos {

	private StaffDtos() {
	}

	public record StaffRequest(
			@PersonName(field = "First name") String firstName,
			@Size(max = 100) String middleName,
			@PersonName(field = "Last name") String lastName,
			@Size(max = 100) String preferredName,
			LocalDate dateOfBirth,
			@Size(max = 255) String languages,
			@Size(max = 255) String street,
			@Size(max = 50) String apt,
			@Size(max = 100) String city,
			@Size(max = 50) String state,
			@Size(max = 20) String zip,
			@Size(max = 50) String homePhone,
			@Size(max = 50) String mobilePhone,
			@Size(max = 50) String workPhone,
			@Size(max = 255) String personalEmail,
			@Size(max = 255) String email,
			@Size(max = 150) String emergencyName,
			@Size(max = 100) String emergencyRelationship,
			@Size(max = 50) String emergencyPhone,
			@NotBlank @Size(max = 150) String jobTitle,
			@Size(max = 150) String department,
			@Size(max = 80) String designation,
			@Size(max = 150) String managerName,
			@NotBlank @Size(max = 80) String category,
			boolean provider,
			EmploymentStatus status,
			@Size(max = 50) String employmentType,
			@Size(max = 20) String fte,
			@Size(max = 20) String hoursPerWeek,
			@Size(max = 50) String shift,
			@Size(max = 50) String workArrangement,
			@Size(max = 50) String payType,
			@Size(max = 50) String payRate,
			@Size(max = 50) String payFrequency,
			@Size(max = 50) String evalPlan,
			@Size(max = 50) String accessRole,
			Boolean createLogin,
			@Size(max = 150) String specialty,
			@Size(max = 150) String subspecialty,
			@Size(max = 80) String boardStatus,
			@Size(max = 150) String boardName,
			LocalDate boardExpiresOn,
			@Size(max = 150) String populationFocus,
			@Size(max = 150) String supervisorName,
			@Size(max = 20) String npi,
			@Size(max = 50) String deaNumber,
			LocalDate deaExpiresOn,
			@Size(max = 50) String taxonomyCode,
			@Size(max = 50) String caqhId,
			@Size(max = 100) String licenseType,
			@Size(max = 100) String licenseNumber,
			@jakarta.validation.constraints.Pattern(regexp = "^$|^[A-Z]{2}$", message = "Use a two-letter state.") String licenseState,
			LocalDate licenseExpiresOn,
			@Size(max = 150) String location,
			LocalDate startDate,
			LocalDate termDate,
			LocalDate lastDayWorked,
			@Size(max = 80) String separationType,
			@Size(max = 80) String rehireEligibility,
			String separationNotes,
			@Size(max = 4000, message = "Notes can be up to 4000 characters.") String notes,
			List<Map<String, Object>> credentials
	) {
	}

	public record StaffResponse(
			UUID id,
			String firstName,
			String middleName,
			String lastName,
			String preferredName,
			LocalDate dateOfBirth,
			String languages,
			String street,
			String apt,
			String city,
			String state,
			String zip,
			String homePhone,
			String mobilePhone,
			String workPhone,
			String personalEmail,
			String email,
			String emergencyName,
			String emergencyRelationship,
			String emergencyPhone,
			String jobTitle,
			String department,
			String designation,
			String managerName,
			String category,
			boolean provider,
			EmploymentStatus status,
			String employmentType,
			String fte,
			String hoursPerWeek,
			String shift,
			String workArrangement,
			String payType,
			String payRate,
			String payFrequency,
			String evalPlan,
			String accessRole,
			boolean createLogin,
			String specialty,
			String subspecialty,
			String boardStatus,
			String boardName,
			LocalDate boardExpiresOn,
			String populationFocus,
			String supervisorName,
			String npi,
			String deaNumber,
			LocalDate deaExpiresOn,
			String taxonomyCode,
			String caqhId,
			String licenseType,
			String licenseNumber,
			String licenseState,
			LocalDate licenseExpiresOn,
			String location,
			LocalDate startDate,
			LocalDate termDate,
			LocalDate lastDayWorked,
			String separationType,
			String rehireEligibility,
			String separationNotes,
			String notes,
			List<Map<String, Object>> credentials,
			Instant createdAt,
			Instant updatedAt,
			/** Document types this person should have on file. */
			List<String> requiredDocuments
	) {
	}

	public record CredentialChangeResponse(UUID id, String field, String oldValue, String newValue, String changedBy, Instant createdAt) {
	}

	public record InactiveImpact(long bookedVisits, long enrollments) {
	}
}
