package com.crm.crm_backend.projects.application;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.crm.crm_backend.projects.domain.PmSlaPolicy;
import com.crm.crm_backend.projects.domain.PmTask;
import com.crm.crm_backend.projects.infrastructure.PmSlaPolicyRepository;
import com.crm.crm_backend.shared.exception.ApiException;

/** Picks and applies SLA policies to tasks. */
@Component
public class PmSla {

	private final PmSlaPolicyRepository policies;

	public PmSla(PmSlaPolicyRepository policies) {
		this.policies = policies;
	}

	public PmSlaPolicy get(UUID org, UUID id) {
		return policies.findByIdAndOrganizationId(id, org)
				.orElseThrow(() -> ApiException.badRequest("That SLA policy isn't available any more."));
	}

	/** Best matching active policy: priority+clinical exact beats priority-only beats clinical-only beats catch-all. */
	public PmSlaPolicy match(UUID org, String priority, boolean clinical) {
		List<PmSlaPolicy> list = policies.findByOrganizationIdAndActiveTrueOrderByPositionAsc(org);
		return list.stream()
				.filter(p -> matches(p, priority, clinical))
				.max(Comparator.comparingInt(p -> score(p, priority, clinical)))
				.orElse(null);
	}

	private static boolean matches(PmSlaPolicy p, String priority, boolean clinical) {
		if (p.getMatchPriority() != null && !p.getMatchPriority().equalsIgnoreCase(priority)) {
			return false;
		}
		if (p.getMatchClinical() != null && p.getMatchClinical() != clinical) {
			return false;
		}
		return true;
	}

	private static int score(PmSlaPolicy p, String priority, boolean clinical) {
		int s = 0;
		if (p.getMatchPriority() != null && p.getMatchPriority().equalsIgnoreCase(priority)) {
			s += 2;
		}
		if (p.getMatchClinical() != null && p.getMatchClinical() == clinical) {
			s += 1;
		}
		return s;
	}

	/** Sets or clears SLA fields from the matching policy. Clears breach/escalation when the clock restarts. */
	public void apply(PmTask t) {
		if (t.getCompletedAt() != null) {
			return;
		}
		PmSlaPolicy policy = match(t.getOrganizationId(), t.getPriority(), t.isClinical());
		UUID before = t.getSlaPolicyId();
		Instant beforeDue = t.getSlaDueAt();
		if (policy == null) {
			t.setSlaPolicyId(null);
			t.setSlaDueAt(null);
			t.setSlaBreachedAt(null);
			t.setEscalatedAt(null);
			return;
		}
		Instant due = Instant.now().plus(policy.getCompleteHours(), ChronoUnit.HOURS);
		t.setSlaPolicyId(policy.getId());
		// Restart the clock when the policy changes or there was none yet.
		if (!Objects.equals(before, policy.getId()) || beforeDue == null) {
			t.setSlaDueAt(due);
			t.setSlaBreachedAt(null);
			t.setEscalatedAt(null);
		}
	}

	static String priorityOrNull(String value) {
		if (value == null || value.isBlank()) {
			return null;
		}
		String v = value.trim().toUpperCase(Locale.ROOT);
		if (!PmSupport.PRIORITIES.contains(v)) {
			throw ApiException.badRequest("SLA priority must be low, normal, high, urgent or STAT.");
		}
		return v;
	}
}
