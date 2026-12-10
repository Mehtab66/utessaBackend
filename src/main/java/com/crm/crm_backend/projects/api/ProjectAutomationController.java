package com.crm.crm_backend.projects.api;

import java.util.List;
import java.util.UUID;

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
import org.springframework.web.multipart.MultipartFile;

import com.crm.crm_backend.projects.api.PmDtos.AiSummaryView;
import com.crm.crm_backend.projects.api.PmDtos.ApprovalDecisionRequest;
import com.crm.crm_backend.projects.api.PmDtos.ApprovalView;
import com.crm.crm_backend.projects.api.PmDtos.AutomationRuleRequest;
import com.crm.crm_backend.projects.api.PmDtos.AutomationRuleView;
import com.crm.crm_backend.projects.api.PmDtos.ImportJobView;
import com.crm.crm_backend.projects.application.AutomationService;
import com.crm.crm_backend.projects.application.ImportService;
import com.crm.crm_backend.projects.application.PmAiService;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** Phase 4 automation: rules, approvals, CSV import, AI summaries. */
@RestController
@RequestMapping("/api/v1/projects")
public class ProjectAutomationController {

	private final AutomationService automation;
	private final ImportService imports;
	private final PmAiService ai;

	public ProjectAutomationController(AutomationService automation, ImportService imports, PmAiService ai) {
		this.automation = automation;
		this.imports = imports;
		this.ai = ai;
	}

	@GetMapping("/automation/rules")
	public List<AutomationRuleView> rules(@AuthenticationPrincipal UserPrincipal p) {
		return automation.listRules(p);
	}

	@PostMapping("/automation/rules")
	@ResponseStatus(HttpStatus.CREATED)
	public AutomationRuleView createRule(@AuthenticationPrincipal UserPrincipal p, @RequestBody AutomationRuleRequest body) {
		return automation.saveRule(p, null, body);
	}

	@PutMapping("/automation/rules/{id}")
	public AutomationRuleView updateRule(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody AutomationRuleRequest body) {
		return automation.saveRule(p, id, body);
	}

	@DeleteMapping("/automation/rules/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteRule(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		automation.deleteRule(p, id);
	}

	@GetMapping("/approvals")
	public List<ApprovalView> approvals(@AuthenticationPrincipal UserPrincipal p,
			@RequestParam(required = false) String status) {
		return automation.listApprovals(p, status);
	}

	@PostMapping("/approvals/{id}/approve")
	public ApprovalView approve(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody(required = false) ApprovalDecisionRequest body) {
		return automation.decide(p, id, true, body);
	}

	@PostMapping("/approvals/{id}/reject")
	public ApprovalView reject(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody(required = false) ApprovalDecisionRequest body) {
		return automation.decide(p, id, false, body);
	}

	@GetMapping("/imports")
	public List<ImportJobView> imports(@AuthenticationPrincipal UserPrincipal p) {
		return imports.list(p);
	}

	@GetMapping("/imports/{id}")
	public ImportJobView importJob(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return imports.get(p, id);
	}

	@PostMapping("/{projectId}/import/tasks")
	@ResponseStatus(HttpStatus.CREATED)
	public ImportJobView importTasks(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID projectId,
			@RequestParam("file") MultipartFile file) {
		return imports.importTasks(p, projectId, file);
	}

	@PostMapping("/tasks/{taskId}/ai/summary")
	public AiSummaryView summarize(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID taskId) {
		return ai.summarizeTask(p, taskId);
	}

	@PostMapping("/tasks/{taskId}/ai/deadline-risk")
	public AiSummaryView deadlineRisk(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID taskId) {
		return ai.deadlineRisk(p, taskId);
	}
}
