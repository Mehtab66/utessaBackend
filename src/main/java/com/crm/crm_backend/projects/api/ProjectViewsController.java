package com.crm.crm_backend.projects.api;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.projects.api.PmDtos.CalendarEvent;
import com.crm.crm_backend.projects.api.PmDtos.CustomFieldRequest;
import com.crm.crm_backend.projects.api.PmDtos.CustomFieldView;
import com.crm.crm_backend.projects.api.PmDtos.CustomValueRequest;
import com.crm.crm_backend.projects.api.PmDtos.CustomValueView;
import com.crm.crm_backend.projects.api.PmDtos.DashboardView;
import com.crm.crm_backend.projects.api.PmDtos.DepRequest;
import com.crm.crm_backend.projects.api.PmDtos.ReportRow;
import com.crm.crm_backend.projects.api.PmDtos.SavedFilterRequest;
import com.crm.crm_backend.projects.api.PmDtos.SavedFilterView;
import com.crm.crm_backend.projects.api.PmDtos.StatusView;
import com.crm.crm_backend.projects.api.PmDtos.StatusesRequest;
import com.crm.crm_backend.projects.api.PmDtos.TimeEntryRequest;
import com.crm.crm_backend.projects.api.PmDtos.TimeEntryView;
import com.crm.crm_backend.projects.api.PmDtos.TimelineView;
import com.crm.crm_backend.projects.api.PmDtos.WorkloadView;
import com.crm.crm_backend.projects.application.ExportService;
import com.crm.crm_backend.projects.application.ProjectService;
import com.crm.crm_backend.projects.application.ViewsReportsService;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** Phase 3 views, reports and export under the Projects module. */
@RestController
@RequestMapping("/api/v1/projects")
public class ProjectViewsController {

	private final ViewsReportsService views;
	private final ExportService exports;
	private final ProjectService projects;

	public ProjectViewsController(ViewsReportsService views, ExportService exports, ProjectService projects) {
		this.views = views;
		this.exports = exports;
		this.projects = projects;
	}

	@GetMapping("/views/calendar")
	public List<CalendarEvent> calendar(@AuthenticationPrincipal UserPrincipal p,
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
		return views.calendar(p, from, to);
	}

	@GetMapping("/{projectId}/timeline")
	public TimelineView timeline(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID projectId) {
		return views.timeline(p, projectId);
	}

	@PostMapping("/{projectId}/deps")
	@ResponseStatus(HttpStatus.CREATED)
	public TimelineView addDep(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID projectId,
			@RequestBody DepRequest body) {
		return views.addDep(p, projectId, body);
	}

	@DeleteMapping("/deps/{id}")
	public TimelineView removeDep(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return views.removeDep(p, id);
	}

	@GetMapping("/views/workload")
	public WorkloadView workload(@AuthenticationPrincipal UserPrincipal p,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
		return views.workload(p, from, to);
	}

	@GetMapping("/filters")
	public List<SavedFilterView> filters(@AuthenticationPrincipal UserPrincipal p) {
		return views.listFilters(p);
	}

	@PostMapping("/filters")
	@ResponseStatus(HttpStatus.CREATED)
	public SavedFilterView createFilter(@AuthenticationPrincipal UserPrincipal p, @RequestBody SavedFilterRequest body) {
		return views.saveFilter(p, null, body);
	}

	@PutMapping("/filters/{id}")
	public SavedFilterView updateFilter(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody SavedFilterRequest body) {
		return views.saveFilter(p, id, body);
	}

	@DeleteMapping("/filters/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteFilter(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		views.deleteFilter(p, id);
	}

	@GetMapping("/tasks/{taskId}/time")
	public List<TimeEntryView> timeForTask(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID taskId) {
		return views.timeForTask(p, taskId);
	}

	@PostMapping("/time")
	@ResponseStatus(HttpStatus.CREATED)
	public TimeEntryView addTime(@AuthenticationPrincipal UserPrincipal p, @RequestBody TimeEntryRequest body) {
		return views.addTime(p, body);
	}

	@DeleteMapping("/time/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteTime(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		views.deleteTime(p, id);
	}

	@GetMapping("/custom-fields")
	public List<CustomFieldView> customFields(@AuthenticationPrincipal UserPrincipal p) {
		return views.listFields(p);
	}

	@PostMapping("/custom-fields")
	@ResponseStatus(HttpStatus.CREATED)
	public CustomFieldView createField(@AuthenticationPrincipal UserPrincipal p, @RequestBody CustomFieldRequest body) {
		return views.saveField(p, null, body);
	}

	@PutMapping("/custom-fields/{id}")
	public CustomFieldView updateField(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody CustomFieldRequest body) {
		return views.saveField(p, id, body);
	}

	@DeleteMapping("/custom-fields/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteField(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		views.deleteField(p, id);
	}

	@GetMapping("/custom-values/{entityType}/{entityId}")
	public List<CustomValueView> customValues(@AuthenticationPrincipal UserPrincipal p, @PathVariable String entityType,
			@PathVariable UUID entityId) {
		return views.valuesFor(p, entityType, entityId);
	}

	@PutMapping("/custom-values/{entityType}/{entityId}")
	public List<CustomValueView> saveCustomValues(@AuthenticationPrincipal UserPrincipal p, @PathVariable String entityType,
			@PathVariable UUID entityId, @RequestBody List<CustomValueRequest> body) {
		return views.saveValues(p, entityType, entityId, body);
	}

	@GetMapping("/{projectId}/statuses")
	public List<StatusView> projectStatuses(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID projectId) {
		return projects.projectStatuses(p, projectId);
	}

	@PutMapping("/{projectId}/statuses")
	public List<StatusView> saveProjectStatuses(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID projectId,
			@RequestBody StatusesRequest body) {
		return projects.saveProjectStatuses(p, projectId, body);
	}

	@GetMapping("/reports/dashboard")
	public DashboardView dashboard(@AuthenticationPrincipal UserPrincipal p) {
		return views.dashboard(p);
	}

	@GetMapping("/reports/by-project")
	public List<ReportRow> reportByProject(@AuthenticationPrincipal UserPrincipal p) {
		return views.reportByProject(p);
	}

	@GetMapping("/export")
	public ResponseEntity<byte[]> export(@AuthenticationPrincipal UserPrincipal p,
			@RequestParam(defaultValue = "tasks") String type,
			@RequestParam(defaultValue = "csv") String format) {
		return exports.export(p, type, format);
	}
}
