package com.crm.crm_backend.projects.application;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;
import com.crm.crm_backend.projects.domain.PmProject;
import com.crm.crm_backend.projects.domain.PmSettings;
import com.crm.crm_backend.projects.domain.PmTask;
import com.crm.crm_backend.projects.infrastructure.PmProjectRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskRepository;

/**
 * Reminders and Phase 2 healthcare jobs for every practice that uses Projects.
 */
@Configuration
public class ProjectJobs {

	private static final Logger log = LoggerFactory.getLogger(ProjectJobs.class);
	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US);

	private final PmTaskRepository tasks;
	private final PmProjectRepository projects;
	private final PmSupport support;
	private final PmAlertService alerts;
	private final TaskService taskService;
	private final TrashService trash;
	private final HealthcareOpsService healthcare;
	private final AutomationService automation;
	private final PmAiService ai;
	private final TransactionTemplate tx;
	private final AtomicBoolean running = new AtomicBoolean(false);

	public ProjectJobs(PmTaskRepository tasks, PmProjectRepository projects, PmSupport support, PmAlertService alerts,
			TaskService taskService, TrashService trash, HealthcareOpsService healthcare, AutomationService automation,
			PmAiService ai, TransactionTemplate tx) {
		this.tasks = tasks;
		this.projects = projects;
		this.support = support;
		this.alerts = alerts;
		this.taskService = taskService;
		this.trash = trash;
		this.healthcare = healthcare;
		this.automation = automation;
		this.ai = ai;
		this.tx = tx;
	}

	/** Every night: removes projects and tasks that have been in the trash for 30 days. */
	@ScheduledJob(key = "projects-trash", name = "Empty old trash", group = "Projects", cron = "${projects.trash-cron:0 30 3 * * *}",
			about = "Removes projects and tasks that have been in the trash for 30 days.")
	public void emptyOldTrash() {
		try {
			int n = trash.purgeExpired();
			JobRun.ok(n);
			if (n > 0) {
				log.info("Projects trash: removed {} items older than {} days", n, TrashService.KEEP_DAYS);
			}
		} catch (RuntimeException ex) {
			JobRun.failed(ex);
			log.warn("Projects trash clean-up failed: {}", ex.getMessage());
		}
	}

	@ScheduledJob(key = "projects", name = "Task reminders and healthcare work", group = "Projects", every = "${projects.jobs-interval-ms:900000}",
			about = "Sends due, overdue and SLA alerts, creates repeating tasks and runs rules.")
	public void run() {
		if (!running.compareAndSet(false, true)) {
			return;
		}
		try {
			for (UUID org : tasks.organizationsWithOpenDueTasks()) {
				try {
					tx.executeWithoutResult(s -> JobRun.ok(remind(org)));
				} catch (RuntimeException ex) {
					JobRun.problem(org, ex);
					log.warn("Projects reminders failed for practice {}: {}", org, ex.getMessage());
				}
			}
			tx.executeWithoutResult(s -> {
				try {
					healthcare.runSlaForAll();
				} catch (RuntimeException ex) {
					JobRun.failed(ex);
					log.warn("Projects SLA job failed: {}", ex.getMessage());
				}
			});
			tx.executeWithoutResult(s -> {
				try {
					LocalDate horizon = LocalDate.now().plusDays(1);
					healthcare.spawnRecurrences(horizon);
					healthcare.generateCompliance(horizon);
					healthcare.ensureDailyRuns();
				} catch (RuntimeException ex) {
					JobRun.failed(ex);
					log.warn("Projects healthcare jobs failed: {}", ex.getMessage());
				}
			});
			tx.executeWithoutResult(s -> {
				try {
					automation.runOverdueRules();
					automation.sendDailySummaries();
					ai.scanDeadlineRisks();
				} catch (RuntimeException ex) {
					JobRun.failed(ex);
					log.warn("Projects automation jobs failed: {}", ex.getMessage());
				}
			});
		} finally {
			running.set(false);
		}
	}

	/** Sends the due-soon and overdue alerts for one practice. Returns how many tasks were looked at. */
	public int remind(UUID org) {
		PmSettings settings = support.settings(org);
		if (!settings.isReminders() || !support.moduleOn(org, BillingModule.PROJECTS)) {
			return 0;
		}
		LocalDate today = support.today(org);
		List<PmTask> due = tasks.findOpenDueBy(org, today.plusDays(settings.getDueSoonDays()));
		if (due.isEmpty()) {
			return 0;
		}
		Map<UUID, PmProject> byId = projects.findAllById(due.stream().map(PmTask::getProjectId).distinct().toList()).stream()
				.collect(Collectors.toMap(PmProject::getId, Function.identity()));
		Map<UUID, List<UUID>> assignees = taskService.assigneesOf(due.stream().map(PmTask::getId).toList());
		for (PmTask t : due) {
			PmProject pr = byId.get(t.getProjectId());
			List<UUID> to = assignees.getOrDefault(t.getId(), List.of());
			if (pr == null || pr.isArchived() || to.isEmpty()) {
				continue;
			}
			String where = " in " + pr.getName();
			if (t.getDueDate().isBefore(today)) {
				alerts.notify(org, to, null, PmAlertService.safeAlert("OVERDUE",
						"Overdue: " + t.getTitle(), "This task" + where + " was due " + DAY.format(t.getDueDate()) + ".",
						TaskService.link(t), "overdue:" + t.getId() + ":" + t.getDueDate(), t));
			} else {
				String when = t.getDueDate().equals(today) ? "today" : t.getDueDate().equals(today.plusDays(1)) ? "tomorrow"
						: DAY.format(t.getDueDate());
				alerts.notify(org, to, null, PmAlertService.safeAlert("DUE_SOON",
						"Due " + when + ": " + t.getTitle(), "This task" + where + " is due " + when + ".",
						TaskService.link(t), "due:" + t.getId() + ":" + t.getDueDate(), t));
			}
		}
		return due.size();
	}
}
