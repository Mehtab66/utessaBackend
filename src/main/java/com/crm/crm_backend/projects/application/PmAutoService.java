package com.crm.crm_backend.projects.application;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.projects.domain.PmProject;
import com.crm.crm_backend.projects.domain.PmSettings;
import com.crm.crm_backend.projects.domain.PmStatus;
import com.crm.crm_backend.projects.domain.PmTask;
import com.crm.crm_backend.projects.domain.PmTaskPerson;
import com.crm.crm_backend.projects.infrastructure.PmProjectRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskPersonRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskRepository;

/**
 * Creates Projects tasks from CRM and Operations events. Titles and alerts never include patient names.
 */
@Service
public class PmAutoService {

	private static final Logger log = LoggerFactory.getLogger(PmAutoService.class);

	private final PmSupport support;
	private final PmAccess access;
	private final PmSla sla;
	private final PmProjectRepository projects;
	private final PmTaskRepository tasks;
	private final PmTaskPersonRepository people;
	private final PmAlertService alerts;

	public PmAutoService(PmSupport support, PmAccess access, PmSla sla, PmProjectRepository projects, PmTaskRepository tasks,
			PmTaskPersonRepository people, PmAlertService alerts) {
		this.support = support;
		this.access = access;
		this.sla = sla;
		this.projects = projects;
		this.tasks = tasks;
		this.people = people;
		this.alerts = alerts;
	}

	/**
	 * CRM follow-up → PM task. {@code crmTaskId} makes the create idempotent. Patient id is stored as a link;
	 * {@code patientLabel} is kept for in-app display only and is never put in alerts.
	 */
	@Transactional
	public UUID fromCrmFollowUp(UUID org, UUID crmTaskId, UUID patientId, String patientLabel, String followUpTitle,
			Instant dueAt, UUID assigneeUserId) {
		if (org == null || crmTaskId == null || !support.moduleOn(org, BillingModule.PROJECTS)) {
			return null;
		}
		PmSettings settings = support.settings(org);
		if (!settings.isAutoFromCrm() || settings.getAutoProjectId() == null) {
			return null;
		}
		String source = "crm-task:" + crmTaskId;
		var existing = tasks.findByOrganizationIdAndSourceKey(org, source);
		if (existing.isPresent()) {
			return existing.get().getId();
		}
		PmProject pr = projects.findById(settings.getAutoProjectId()).orElse(null);
		if (pr == null || !org.equals(pr.getOrganizationId()) || pr.isArchived()) {
			log.debug("Projects auto CRM skipped: auto project missing for org {}", org);
			return null;
		}
		String title = "CRM follow-up";
		if (followUpTitle != null && !followUpTitle.isBlank()) {
			// Keep the CRM task type/theme but drop anything that looks like a patient name dump.
			title = PmSupport.clean("CRM: " + followUpTitle, 300);
		}
		PmTask t = baseTask(org, pr, title, "HIGH", true);
		t.setSourceKey(source);
		if (dueAt != null) {
			t.setDueDate(LocalDate.ofInstant(dueAt, ZoneOffset.UTC));
		}
		if (patientId != null) {
			t.setLinkType("PATIENT");
			t.setLinkId(patientId);
			t.setLinkLabel(PmSupport.clean(patientLabel == null ? "Linked patient" : patientLabel, 200));
		}
		sla.apply(t);
		tasks.save(t);
		assign(pr, t, assigneeUserId);
		notifyNew(org, pr, t, assigneeUserId, "CRM follow-up task created in " + pr.getName() + ".");
		return t.getId();
	}

	/** Operations credential / compliance due → PM task. */
	@Transactional
	public UUID fromOpsCompliance(UUID org, String sourceKey, String title, UUID providerId, String providerLabel,
			LocalDate due, UUID assigneeUserId) {
		if (org == null || sourceKey == null || !support.moduleOn(org, BillingModule.PROJECTS)) {
			return null;
		}
		PmSettings settings = support.settings(org);
		if (!settings.isAutoFromOps() || settings.getAutoProjectId() == null) {
			return null;
		}
		String source = sourceKey.startsWith("ops-") ? sourceKey : "ops-" + sourceKey;
		var existing = tasks.findByOrganizationIdAndSourceKey(org, source);
		if (existing.isPresent()) {
			return existing.get().getId();
		}
		if (tasks.madeBefore(org, source)) {
			return null;
		}
		PmProject pr = projects.findById(settings.getAutoProjectId()).orElse(null);
		if (pr == null || !org.equals(pr.getOrganizationId()) || pr.isArchived()) {
			return null;
		}
		PmTask t = baseTask(org, pr, PmSupport.clean(title == null ? "Credential due soon" : title, 300), "HIGH", false);
		t.setSourceKey(source);
		t.setDueDate(due);
		if (providerId != null) {
			t.setLinkType("PROVIDER");
			t.setLinkId(providerId);
			t.setLinkLabel(PmSupport.clean(providerLabel == null ? "Provider" : providerLabel, 200));
		}
		sla.apply(t);
		tasks.save(t);
		assign(pr, t, assigneeUserId);
		notifyNew(org, pr, t, assigneeUserId, "Operations compliance task created in " + pr.getName() + ".");
		return t.getId();
	}

	private PmTask baseTask(UUID org, PmProject pr, String title, String priority, boolean clinical) {
		PmStatus status = support.firstOpen(org);
		PmTask t = new PmTask();
		t.setOrganizationId(org);
		t.setProjectId(pr.getId());
		t.setTitle(title);
		t.setPriority(priority);
		t.setClinical(clinical);
		t.setStatusId(status.getId());
		t.setPosition(tasks.maxPosition(pr.getId(), status.getId()) + 1);
		return t;
	}

	private void assign(PmProject pr, PmTask t, UUID assigneeUserId) {
		if (assigneeUserId == null || !support.canUse(pr.getOrganizationId(), assigneeUserId)) {
			return;
		}
		PmTaskPerson a = new PmTaskPerson();
		a.setOrganizationId(pr.getOrganizationId());
		a.setTaskId(t.getId());
		a.setUserId(assigneeUserId);
		a.setKind(PmTaskPerson.ASSIGNEE);
		people.save(a);
		access.ensureMember(pr, assigneeUserId);
	}

	private void notifyNew(UUID org, PmProject pr, PmTask t, UUID assigneeUserId, String body) {
		Set<UUID> to = new HashSet<>();
		if (assigneeUserId != null) {
			to.add(assigneeUserId);
		}
		to.add(pr.getOwnerUserId());
		alerts.notify(org, to, null, PmAlertService.safeAlert("AUTO", t.getTitle(), body, TaskService.link(t),
				t.getSourceKey(), t));
	}
}
