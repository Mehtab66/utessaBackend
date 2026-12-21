package com.crm.crm_backend.crm.application;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.crm.api.dto.ReferralReportDtos.PrivateStep;
import com.crm.crm_backend.crm.domain.ActivityType;
import com.crm.crm_backend.crm.domain.Referral;
import com.crm.crm_backend.crm.infrastructure.ReferralRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Steps a practice names itself for incoming referrals, such as "Waiting for MRI". Only its own team sees them.
 * The status both offices share does not change, and the step is removed when that status moves on.
 */
@Service
public class ReferralPrivateSteps {

	private static final int MAX = 20;

	private final JdbcTemplate jdbc;
	private final CrmSupport support;
	private final ReferralService referrals;
	private final ReferralRepository repository;
	private final ReferralTimes times;
	private final TaskService tasks;

	public ReferralPrivateSteps(JdbcTemplate jdbc, CrmSupport support, ReferralService referrals, ReferralRepository repository, ReferralTimes times,
			TaskService tasks) {
		this.jdbc = jdbc;
		this.support = support;
		this.referrals = referrals;
		this.repository = repository;
		this.times = times;
		this.tasks = tasks;
	}

	@Transactional(readOnly = true)
	public List<PrivateStep> list(UserPrincipal principal) {
		support.require(principal, "referrals");
		return all(support.orgId());
	}

	private List<PrivateStep> all(UUID org) {
		return jdbc.query("SELECT s.id, s.name, s.due_days, (SELECT COUNT(*) FROM crm_referrals r WHERE r.private_step_id = s.id) AS used "
				+ "FROM crm_referral_private_steps s WHERE s.organization_id = ? ORDER BY s.position, s.name",
				(rs, i) -> new PrivateStep(rs.getObject("id", UUID.class), rs.getString("name"), (Integer) rs.getObject("due_days"), rs.getInt("used")), org);
	}

	/** The whole list in its new order. Steps that are missing from it are removed, also from the referrals that have them. */
	@Transactional
	public List<PrivateStep> save(UserPrincipal principal, List<PrivateStep> steps) {
		support.requireAdmin(principal);
		UUID org = support.orgId();
		if (steps.size() > MAX) {
			throw ApiException.badRequest("You can have up to " + MAX + " steps.");
		}
		Set<UUID> have = new HashSet<>(all(org).stream().map(PrivateStep::id).toList());
		Set<String> names = new HashSet<>();
		Set<UUID> kept = new HashSet<>();
		int position = 0;
		for (PrivateStep s : steps) {
			String name = CrmSupport.clean(s.name());
			if (name == null) {
				throw ApiException.badRequest("Every step needs a name.");
			}
			if (!names.add(name.toLowerCase())) {
				throw ApiException.badRequest("Two steps have the name “" + name + "”.");
			}
			if (s.id() != null && have.contains(s.id())) {
				kept.add(s.id());
				jdbc.update("UPDATE crm_referral_private_steps SET name = ?, due_days = ?, position = ? WHERE id = ? AND organization_id = ?", name, s.dueDays(),
						position++, s.id(), org);
				jdbc.update("UPDATE crm_referrals SET private_step = ? WHERE private_step_id = ? AND organization_id = ?", name, s.id(), org);
			} else {
				jdbc.update("INSERT INTO crm_referral_private_steps (id, organization_id, name, due_days, position) VALUES (?, ?, ?, ?, ?)", UUID.randomUUID(), org,
						name, s.dueDays(), position++);
			}
		}
		for (UUID gone : new ArrayList<>(have)) {
			if (!kept.contains(gone)) {
				jdbc.update("UPDATE crm_referrals SET private_step = NULL, private_step_id = NULL WHERE private_step_id = ? AND organization_id = ?", gone, org);
				jdbc.update("DELETE FROM crm_referral_private_steps WHERE id = ? AND organization_id = ?", gone, org);
			}
		}
		return all(org);
	}

	/** Puts the referrals on one step, or on none. All of them or nothing. */
	@Transactional
	public void set(UserPrincipal principal, List<UUID> ids, UUID stepId) {
		support.require(principal, "referrals");
		PrivateStep step = stepId == null ? null : all(support.orgId()).stream().filter(s -> s.id().equals(stepId)).findFirst()
				.orElseThrow(() -> ApiException.notFound("This step was removed. Refresh the page."));
		for (UUID id : new TreeSet<>(ids)) {
			Referral r = referrals.lock(id);
			if (r.isOutbound()) {
				throw ApiException.badRequest("Private steps are for incoming referrals.");
			}
			if (!r.isOpen()) {
				throw ApiException.conflict("A closed referral can't have a private step.");
			}
			if (Objects.equals(r.getPrivateStepId(), stepId)) {
				continue;
			}
			r.setPrivateStepId(stepId);
			r.setPrivateStep(step == null ? null : step.name());
			r.setDueOn(step != null && step.dueDays() != null ? ReferralTimes.plus(LocalDate.now(), step.dueDays()) : times.dueOn(r));
			repository.save(r);
			tasks.completeReferralTasks(principal, r.getPatientId(), id);
			support.log(principal, ActivityType.SYSTEM, r.getPatientId(), null, id, step == null ? "Private step removed" : "Private step: " + step.name(),
					"Only your team sees this.");
		}
	}
}
