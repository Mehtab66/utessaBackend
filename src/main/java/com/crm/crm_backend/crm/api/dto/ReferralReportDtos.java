package com.crm.crm_backend.crm.api.dto;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.crm.crm_backend.crm.domain.ReferralStatus;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public final class ReferralReportDtos {

	private ReferralReportDtos() {
	}

	/** used: referrals that are on this step now. */
	public record PrivateStep(UUID id, @Size(max = 60, message = "A step name can have up to 60 letters.") String name,
			@Min(value = 1, message = "Days must be at least 1.") @Max(value = 60, message = "Days can be up to 60.") Integer dueDays, int used) {
	}

	public record PrivateStepsBody(@NotNull List<@Valid @NotNull PrivateStep> steps) {
	}

	public record PrivateStepChoice(@NotNull @Size(min = 1, max = 200) List<@NotNull UUID> ids, UUID stepId) {
	}

	/** One office, doctor, service … previous: the same number of days before. Averages are null when there is nothing to measure. */
	public record Line(String id, String label, int count, int previous, int booked, int seen, int lost, int declined, int reportsBack, Double replyDays,
			Double scheduleDays) {
	}

	public record Month(String month, int received, int sent) {
	}

	/** A patient without a visit. open = somebody can still save it. */
	public record LostPatient(UUID id, String patientName, String direction, String office, String service, String reason, ReferralStatus status, boolean open,
			Instant since, String nextStep) {
	}

	/** sources and destinations: what the lines are grouped by → the lines. */
	public record Report(LocalDate from, LocalDate to, Line received, Line sent, Map<String, List<Line>> sources, Map<String, List<Line>> destinations,
			List<Month> months, List<LostPatient> lost) {
	}

	/** before and after: referrals in the 90 days before and after the first contact; null when the provider can't be matched. daysAfter: how many have passed. */
	public record Outreach(UUID id, String name, String organizationName, String ownerName, int visits, int otherContacts, LocalDate firstContact,
			LocalDate lastContact, Integer before, Integer after, int daysAfter, Integer booked) {
	}
}
