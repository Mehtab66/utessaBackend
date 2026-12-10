package com.crm.crm_backend.projects.api;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.crm.crm_backend.projects.api.PmDtos.AuditView;
import com.crm.crm_backend.projects.api.PmDtos.BulkRequest;
import com.crm.crm_backend.projects.api.PmDtos.BulkResult;
import com.crm.crm_backend.projects.api.PmDtos.LinkRequest;
import com.crm.crm_backend.projects.api.PmDtos.MemberRequest;
import com.crm.crm_backend.projects.api.PmDtos.MemberView;
import com.crm.crm_backend.projects.api.PmDtos.MilestoneRequest;
import com.crm.crm_backend.projects.api.PmDtos.MilestoneView;
import com.crm.crm_backend.projects.api.PmDtos.NewOptionRequest;
import com.crm.crm_backend.projects.api.PmDtos.OptionView;
import com.crm.crm_backend.projects.api.PmDtos.OptionsRequest;
import com.crm.crm_backend.projects.api.PmDtos.ProjectBulkRequest;
import com.crm.crm_backend.projects.api.PmDtos.ProjectDetail;
import com.crm.crm_backend.projects.api.PmDtos.TaskDetail;
import com.crm.crm_backend.projects.api.PmDtos.TrashItem;
import com.crm.crm_backend.projects.application.AttachmentService;
import com.crm.crm_backend.projects.application.AttachmentService.Download;
import com.crm.crm_backend.projects.application.OptionService;
import com.crm.crm_backend.projects.application.ProjectPartsService;
import com.crm.crm_backend.projects.application.ProjectService;
import com.crm.crm_backend.projects.application.TaskService;
import com.crm.crm_backend.projects.application.TrashService;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Projects: members, milestones, archive, bulk changes, practice lists, attachments, trash and audit trail.
 * Gated to the "pm" module by ModuleAccessInterceptor; each call checks the role.
 */
@RestController
@RequestMapping("/api/v1/projects")
public class ProjectPartsController {

	private final ProjectService projects;
	private final ProjectPartsService parts;
	private final TaskService tasks;
	private final OptionService options;
	private final AttachmentService files;
	private final TrashService trash;

	public ProjectPartsController(ProjectService projects, ProjectPartsService parts, TaskService tasks, OptionService options,
			AttachmentService files, TrashService trash) {
		this.projects = projects;
		this.parts = parts;
		this.tasks = tasks;
		this.options = options;
		this.files = files;
		this.trash = trash;
	}

	/* ── Projects ───────────────────────────────────────────────────── */

	@PostMapping("/{id}/archive")
	public ProjectDetail archive(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return projects.archive(p, id, true);
	}

	@PostMapping("/{id}/unarchive")
	public ProjectDetail unarchive(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return projects.archive(p, id, false);
	}

	@PostMapping("/bulk")
	public BulkResult bulkProjects(@AuthenticationPrincipal UserPrincipal p, @RequestBody ProjectBulkRequest body) {
		return projects.bulk(p, body);
	}

	/* ── Members ────────────────────────────────────────────────────── */

	@PostMapping("/{id}/members")
	public List<MemberView> addMember(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody MemberRequest body) {
		return parts.addMember(p, id, body);
	}

	@PutMapping("/{id}/members/{userId}")
	public List<MemberView> updateMember(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @PathVariable UUID userId,
			@RequestBody MemberRequest body) {
		return parts.updateMember(p, id, userId, body);
	}

	@DeleteMapping("/{id}/members/{userId}")
	public List<MemberView> removeMember(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @PathVariable UUID userId) {
		return parts.removeMember(p, id, userId);
	}

	/* ── Milestones ─────────────────────────────────────────────────── */

	@PostMapping("/{id}/milestones")
	public List<MilestoneView> addMilestone(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody MilestoneRequest body) {
		return parts.addMilestone(p, id, body);
	}

	@PutMapping("/milestones/{id}")
	public List<MilestoneView> updateMilestone(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody MilestoneRequest body) {
		return parts.updateMilestone(p, id, body);
	}

	@DeleteMapping("/milestones/{id}")
	public List<MilestoneView> deleteMilestone(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return parts.deleteMilestone(p, id);
	}

	/* ── Tasks ──────────────────────────────────────────────────────── */

	@PostMapping("/tasks/bulk")
	public BulkResult bulkTasks(@AuthenticationPrincipal UserPrincipal p, @RequestBody BulkRequest body) {
		return tasks.bulk(p, body);
	}

	@PostMapping("/tasks/{id}/watch")
	public TaskDetail watch(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return tasks.watch(p, id, true);
	}

	@DeleteMapping("/tasks/{id}/watch")
	public TaskDetail unwatch(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return tasks.watch(p, id, false);
	}

	/* ── Attachments ────────────────────────────────────────────────── */

	@PostMapping(value = "/tasks/{id}/attachments", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	@ResponseStatus(HttpStatus.CREATED)
	public TaskDetail upload(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestPart("file") MultipartFile file) {
		return files.upload(p, id, file);
	}

	@PostMapping("/tasks/{id}/links")
	@ResponseStatus(HttpStatus.CREATED)
	public TaskDetail addLink(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody LinkRequest body) {
		return files.addLink(p, id, body);
	}

	@GetMapping("/attachments/{id}/content")
	public ResponseEntity<byte[]> content(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestParam(defaultValue = "false") boolean download) {
		Download d = files.content(p, id);
		ContentDisposition disposition = (download ? ContentDisposition.attachment() : ContentDisposition.inline())
				.filename(d.name(), StandardCharsets.UTF_8).build();
		MediaType type;
		try {
			type = MediaType.parseMediaType(d.contentType());
		} catch (RuntimeException ex) {
			type = MediaType.APPLICATION_OCTET_STREAM;
		}
		return ResponseEntity.ok()
				.header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
				.header(HttpHeaders.CACHE_CONTROL, "no-store")
				.header("X-Content-Type-Options", "nosniff")
				.header("Content-Security-Policy", "sandbox")
				.contentType(type)
				.body(d.data());
	}

	@DeleteMapping("/attachments/{id}")
	public TaskDetail deleteAttachment(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return files.delete(p, id);
	}

	/* ── Practice lists ─────────────────────────────────────────────── */

	@GetMapping("/options")
	public List<OptionView> options(@AuthenticationPrincipal UserPrincipal p) {
		return options.list(p);
	}

	@PostMapping("/options")
	@ResponseStatus(HttpStatus.CREATED)
	public OptionView addOption(@AuthenticationPrincipal UserPrincipal p, @RequestBody NewOptionRequest body) {
		return options.add(p, body);
	}

	@PutMapping("/options/{kind}")
	public List<OptionView> saveOptions(@AuthenticationPrincipal UserPrincipal p, @PathVariable String kind,
			@RequestBody OptionsRequest body) {
		return options.save(p, kind, body);
	}

	/* ── Trash ──────────────────────────────────────────────────────── */

	@GetMapping("/trash")
	public List<TrashItem> trash(@AuthenticationPrincipal UserPrincipal p) {
		return trash.list(p);
	}

	@PostMapping("/trash/projects/{id}/restore")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void restoreProject(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		trash.restoreProject(p, id);
	}

	@PostMapping("/trash/tasks/{id}/restore")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void restoreTask(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		trash.restoreTask(p, id);
	}

	@DeleteMapping("/trash/{type}/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void purge(@AuthenticationPrincipal UserPrincipal p, @PathVariable String type, @PathVariable UUID id) {
		trash.purge(p, "projects".equalsIgnoreCase(type) ? "PROJECT" : "TASK", id);
	}

	@DeleteMapping("/trash")
	public Map<String, Integer> empty(@AuthenticationPrincipal UserPrincipal p) {
		return Map.of("removed", trash.empty(p));
	}

	/* ── Audit trail ────────────────────────────────────────────────── */

	@GetMapping("/audit")
	public List<AuditView> audit(@AuthenticationPrincipal UserPrincipal p, @RequestParam(required = false) UUID projectId,
			@RequestParam(required = false) UUID taskId) {
		return trash.audit(p, projectId, taskId);
	}
}
