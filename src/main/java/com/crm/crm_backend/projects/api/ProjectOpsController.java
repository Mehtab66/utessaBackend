package com.crm.crm_backend.projects.api;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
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

import com.crm.crm_backend.projects.api.PmDtos.ChecklistRunItemRequest;
import com.crm.crm_backend.projects.api.PmDtos.ChecklistRunView;
import com.crm.crm_backend.projects.api.PmDtos.ChecklistTemplateRequest;
import com.crm.crm_backend.projects.api.PmDtos.ChecklistTemplateView;
import com.crm.crm_backend.projects.api.PmDtos.ComplianceItemRequest;
import com.crm.crm_backend.projects.api.PmDtos.ComplianceItemView;
import com.crm.crm_backend.projects.api.PmDtos.HandoverRequest;
import com.crm.crm_backend.projects.api.PmDtos.HandoverView;
import com.crm.crm_backend.projects.api.PmDtos.QueueRequest;
import com.crm.crm_backend.projects.api.PmDtos.QueueView;
import com.crm.crm_backend.projects.api.PmDtos.RecurrenceRequest;
import com.crm.crm_backend.projects.api.PmDtos.RecurrenceView;
import com.crm.crm_backend.projects.api.PmDtos.SlaPolicyRequest;
import com.crm.crm_backend.projects.api.PmDtos.SlaPolicyView;
import com.crm.crm_backend.projects.api.PmDtos.TaskDetail;
import com.crm.crm_backend.projects.api.PmDtos.TaskView;
import com.crm.crm_backend.projects.application.HealthcareOpsService;
import com.crm.crm_backend.projects.application.QueueService;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** Phase 2 healthcare operations endpoints under the Projects module. */
@RestController
@RequestMapping("/api/v1/projects")
public class ProjectOpsController {

	private final QueueService queues;
	private final HealthcareOpsService ops;

	public ProjectOpsController(QueueService queues, HealthcareOpsService ops) {
		this.queues = queues;
		this.ops = ops;
	}

	/* ── Queues ─────────────────────────────────────────────────────── */

	@GetMapping("/queues")
	public List<QueueView> queues(@AuthenticationPrincipal UserPrincipal p) {
		return queues.list(p);
	}

	@PostMapping("/queues")
	@ResponseStatus(HttpStatus.CREATED)
	public QueueView createQueue(@AuthenticationPrincipal UserPrincipal p, @RequestBody QueueRequest body) {
		return queues.create(p, body);
	}

	@PutMapping("/queues/{id}")
	public QueueView updateQueue(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody QueueRequest body) {
		return queues.update(p, id, body);
	}

	@DeleteMapping("/queues/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteQueue(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		queues.delete(p, id);
	}

	@GetMapping("/queues/tasks")
	public List<TaskView> queueTasks(@AuthenticationPrincipal UserPrincipal p) {
		return queues.myQueueTasks(p);
	}

	@PostMapping("/tasks/{id}/claim")
	public TaskDetail claim(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return queues.claim(p, id);
	}

	/* ── SLA ────────────────────────────────────────────────────────── */

	@GetMapping("/sla-policies")
	public List<SlaPolicyView> sla(@AuthenticationPrincipal UserPrincipal p) {
		return ops.listSla(p);
	}

	@PostMapping("/sla-policies")
	@ResponseStatus(HttpStatus.CREATED)
	public SlaPolicyView createSla(@AuthenticationPrincipal UserPrincipal p, @RequestBody SlaPolicyRequest body) {
		return ops.saveSla(p, null, body);
	}

	@PutMapping("/sla-policies/{id}")
	public SlaPolicyView updateSla(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody SlaPolicyRequest body) {
		return ops.saveSla(p, id, body);
	}

	@DeleteMapping("/sla-policies/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteSla(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		ops.deleteSla(p, id);
	}

	/* ── Recurring ──────────────────────────────────────────────────── */

	@GetMapping("/{projectId}/recurrences")
	public List<RecurrenceView> recurrences(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID projectId) {
		return ops.listRecurrences(p, projectId);
	}

	@PostMapping("/{projectId}/recurrences")
	@ResponseStatus(HttpStatus.CREATED)
	public RecurrenceView createRecurrence(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID projectId,
			@RequestBody RecurrenceRequest body) {
		return ops.createRecurrence(p, projectId, body);
	}

	@PutMapping("/recurrences/{id}")
	public RecurrenceView updateRecurrence(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody RecurrenceRequest body) {
		return ops.updateRecurrence(p, id, body);
	}

	@DeleteMapping("/recurrences/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteRecurrence(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		ops.deleteRecurrence(p, id);
	}

	/* ── Daily checklists ───────────────────────────────────────────── */

	@GetMapping("/checklist-templates")
	public List<ChecklistTemplateView> checklistTemplates(@AuthenticationPrincipal UserPrincipal p) {
		return ops.listTemplates(p);
	}

	@PostMapping("/checklist-templates")
	@ResponseStatus(HttpStatus.CREATED)
	public ChecklistTemplateView createChecklistTemplate(@AuthenticationPrincipal UserPrincipal p,
			@RequestBody ChecklistTemplateRequest body) {
		return ops.saveTemplate(p, null, body);
	}

	@PutMapping("/checklist-templates/{id}")
	public ChecklistTemplateView updateChecklistTemplate(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody ChecklistTemplateRequest body) {
		return ops.saveTemplate(p, id, body);
	}

	@DeleteMapping("/checklist-templates/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteChecklistTemplate(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		ops.deleteTemplate(p, id);
	}

	@GetMapping("/checklists/today")
	public List<ChecklistRunView> todaysChecklists(@AuthenticationPrincipal UserPrincipal p) {
		return ops.todaysRuns(p);
	}

	@PutMapping("/checklist-items/{id}")
	public ChecklistRunView updateChecklistItem(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody ChecklistRunItemRequest body) {
		return ops.updateRunItem(p, id, body);
	}

	/* ── Handovers ──────────────────────────────────────────────────── */

	@GetMapping("/handovers")
	public List<HandoverView> handovers(@AuthenticationPrincipal UserPrincipal p) {
		return ops.listHandovers(p);
	}

	@PostMapping("/handovers")
	@ResponseStatus(HttpStatus.CREATED)
	public HandoverView createHandover(@AuthenticationPrincipal UserPrincipal p, @RequestBody HandoverRequest body) {
		return ops.createHandover(p, body);
	}

	@PostMapping("/handovers/{id}/acknowledge")
	public HandoverView acknowledge(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return ops.acknowledge(p, id);
	}

	/* ── Compliance calendar ────────────────────────────────────────── */

	@GetMapping("/compliance")
	public List<ComplianceItemView> compliance(@AuthenticationPrincipal UserPrincipal p,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
		return ops.listCompliance(p, from, to);
	}

	@PostMapping("/compliance")
	@ResponseStatus(HttpStatus.CREATED)
	public ComplianceItemView createCompliance(@AuthenticationPrincipal UserPrincipal p,
			@RequestBody ComplianceItemRequest body) {
		return ops.saveCompliance(p, null, body);
	}

	@PutMapping("/compliance/{id}")
	public ComplianceItemView updateCompliance(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody ComplianceItemRequest body) {
		return ops.saveCompliance(p, id, body);
	}

	@DeleteMapping("/compliance/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteCompliance(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		ops.deleteCompliance(p, id);
	}
}
