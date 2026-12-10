package com.crm.crm_backend.projects.api;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.projects.api.PmDtos.AlertsView;
import com.crm.crm_backend.projects.api.PmDtos.CheckRequest;
import com.crm.crm_backend.projects.api.PmDtos.CommentRequest;
import com.crm.crm_backend.projects.api.PmDtos.Meta;
import com.crm.crm_backend.projects.api.PmDtos.MoveRequest;
import com.crm.crm_backend.projects.api.PmDtos.ProjectDetail;
import com.crm.crm_backend.projects.api.PmDtos.ProjectRequest;
import com.crm.crm_backend.projects.api.PmDtos.ProjectRow;
import com.crm.crm_backend.projects.api.PmDtos.SaveTemplateRequest;
import com.crm.crm_backend.projects.api.PmDtos.SettingsRequest;
import com.crm.crm_backend.projects.api.PmDtos.SettingsView;
import com.crm.crm_backend.projects.api.PmDtos.StatusView;
import com.crm.crm_backend.projects.api.PmDtos.StatusesRequest;
import com.crm.crm_backend.projects.api.PmDtos.Summary;
import com.crm.crm_backend.projects.api.PmDtos.TaskDetail;
import com.crm.crm_backend.projects.api.PmDtos.TaskRequest;
import com.crm.crm_backend.projects.api.PmDtos.TaskView;
import com.crm.crm_backend.projects.api.PmDtos.TemplateView;
import com.crm.crm_backend.projects.application.PmAlertService;
import com.crm.crm_backend.projects.application.ProjectService;
import com.crm.crm_backend.projects.application.TaskService;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** Projects module API. Gated to the "pm" module by ModuleAccessInterceptor; each call checks the role. */
@RestController
@RequestMapping("/api/v1/projects")
public class ProjectsController {

	private final ProjectService projects;
	private final TaskService tasks;
	private final PmAlertService alerts;

	public ProjectsController(ProjectService projects, TaskService tasks, PmAlertService alerts) {
		this.projects = projects;
		this.tasks = tasks;
		this.alerts = alerts;
	}

	@GetMapping("/meta")
	public Meta meta(@AuthenticationPrincipal UserPrincipal p) {
		return projects.meta(p);
	}

	/* ── Projects ───────────────────────────────────────────────────── */

	@GetMapping
	public List<ProjectRow> list(@AuthenticationPrincipal UserPrincipal p) {
		return projects.list(p);
	}

	@PostMapping
	@ResponseStatus(HttpStatus.CREATED)
	public ProjectDetail create(@AuthenticationPrincipal UserPrincipal p, @RequestBody ProjectRequest body) {
		return projects.create(p, body);
	}

	@GetMapping("/{id}")
	public ProjectDetail get(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return projects.get(p, id);
	}

	@PutMapping("/{id}")
	public ProjectDetail update(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody ProjectRequest body) {
		return projects.update(p, id, body);
	}

	@DeleteMapping("/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void delete(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		projects.delete(p, id);
	}

	@PostMapping("/{id}/save-template")
	@ResponseStatus(HttpStatus.CREATED)
	public TemplateView saveTemplate(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody SaveTemplateRequest body) {
		return projects.saveAsTemplate(p, id, body);
	}

	@PostMapping("/{id}/tasks")
	@ResponseStatus(HttpStatus.CREATED)
	public TaskDetail createTask(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody TaskRequest body) {
		return tasks.create(p, id, body);
	}

	/* ── Tasks ──────────────────────────────────────────────────────── */

	@GetMapping("/tasks")
	public List<TaskView> tasks(@AuthenticationPrincipal UserPrincipal p,
			@RequestParam(defaultValue = "false") boolean mine,
			@RequestParam(defaultValue = "false") boolean open,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
		return tasks.list(p, mine, open, from, to);
	}

	@GetMapping("/summary")
	public Summary summary(@AuthenticationPrincipal UserPrincipal p) {
		return tasks.summary(p);
	}

	@GetMapping("/tasks/{id}")
	public TaskDetail task(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return tasks.detail(p, id);
	}

	@PutMapping("/tasks/{id}")
	public TaskDetail updateTask(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody TaskRequest body) {
		return tasks.update(p, id, body);
	}

	@PatchMapping("/tasks/{id}/move")
	public TaskView move(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody MoveRequest body) {
		return tasks.move(p, id, body);
	}

	@DeleteMapping("/tasks/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteTask(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		tasks.delete(p, id);
	}

	@PostMapping("/tasks/{id}/checks")
	public TaskDetail addCheck(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody CheckRequest body) {
		return tasks.addCheck(p, id, body);
	}

	@PutMapping("/checks/{id}")
	public TaskDetail updateCheck(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody CheckRequest body) {
		return tasks.updateCheck(p, id, body);
	}

	@DeleteMapping("/checks/{id}")
	public TaskDetail deleteCheck(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return tasks.deleteCheck(p, id);
	}

	@PostMapping("/tasks/{id}/comments")
	public TaskDetail addComment(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody CommentRequest body) {
		return tasks.addComment(p, id, body);
	}

	@DeleteMapping("/comments/{id}")
	public TaskDetail deleteComment(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return tasks.deleteComment(p, id);
	}

	/* ── Customize ──────────────────────────────────────────────────── */

	@GetMapping("/statuses")
	public List<StatusView> statuses(@AuthenticationPrincipal UserPrincipal p) {
		return projects.statuses(p);
	}

	@PutMapping("/statuses")
	public List<StatusView> saveStatuses(@AuthenticationPrincipal UserPrincipal p, @RequestBody StatusesRequest body) {
		return projects.saveStatuses(p, body);
	}

	@GetMapping("/templates")
	public List<TemplateView> templates(@AuthenticationPrincipal UserPrincipal p) {
		return projects.templates(p);
	}

	@DeleteMapping("/templates/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteTemplate(@AuthenticationPrincipal UserPrincipal p, @PathVariable String id) {
		projects.deleteTemplate(p, id);
	}

	@GetMapping("/settings")
	public SettingsView settings(@AuthenticationPrincipal UserPrincipal p) {
		return projects.settings(p);
	}

	@PutMapping("/settings")
	public SettingsView saveSettings(@AuthenticationPrincipal UserPrincipal p, @RequestBody SettingsRequest body) {
		return projects.saveSettings(p, body);
	}

	/* ── Alerts ─────────────────────────────────────────────────────── */

	@GetMapping("/alerts")
	public AlertsView alerts(@AuthenticationPrincipal UserPrincipal p) {
		return alerts.list(p);
	}

	@PostMapping("/alerts/{id}/read")
	public AlertsView readAlert(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return alerts.markRead(p, id);
	}

	@PostMapping("/alerts/read-all")
	public AlertsView readAllAlerts(@AuthenticationPrincipal UserPrincipal p) {
		return alerts.markAllRead(p);
	}
}
