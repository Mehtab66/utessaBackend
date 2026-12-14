package com.crm.crm_backend.tools.api;

import java.io.IOException;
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

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.tools.application.AiClient;
import com.crm.crm_backend.tools.application.AiWriterService;
import com.crm.crm_backend.tools.application.DirectoryService;
import com.crm.crm_backend.tools.application.DocumentReaderService;

/** Workspace tools every practice gets: Practice directory, AI Writer and AI Document reader. */
@RestController
@RequestMapping("/api/v1/tools")
public class ToolsController {

	/** Whether the AI tools can run, and whether this person may confirm the AI provider BAA. */
	public record AiStatus(boolean configured, boolean baaConfirmed, boolean canConfirmBaa) {
	}

	public record BaaRequest(boolean confirmed) {
	}

	private final com.crm.crm_backend.calendar.application.CalendarSettingsService calendarSettings;
	private final AiClient ai;
	private final com.crm.crm_backend.tools.application.IncidentService incidents;
	private final DirectoryService directory;
	private final AiWriterService writer;
	private final DocumentReaderService reader;

	public ToolsController(AiClient ai, DirectoryService directory, AiWriterService writer, DocumentReaderService reader,
			com.crm.crm_backend.calendar.application.CalendarSettingsService calendarSettings,
			com.crm.crm_backend.tools.application.IncidentService incidents) {
		this.incidents = incidents;
		this.calendarSettings = calendarSettings;
		this.ai = ai;
		this.directory = directory;
		this.writer = writer;
		this.reader = reader;
	}

	@GetMapping("/ai-status")
	public AiStatus aiStatus(@AuthenticationPrincipal UserPrincipal p) {
		AiClient.Status s = ai.status(p.organizationId());
		return new AiStatus(s.configured(), s.baaConfirmed(), RoleGuard.has(p, "settings"));
	}

	/** Owner or admin confirms the practice signed a BAA with the AI provider (same setting as AI meeting notes). */
	@PutMapping("/ai-baa")
	public AiStatus confirmBaa(@AuthenticationPrincipal UserPrincipal p, @RequestBody BaaRequest body) {
		calendarSettings.setAiBaa(p, body != null && body.confirmed());
		return aiStatus(p);
	}

	@GetMapping("/directory")
	public List<DirectoryService.Entry> directory(@AuthenticationPrincipal UserPrincipal p) {
		return directory.list(p);
	}

	@GetMapping("/directory/contacts/{id}")
	public DirectoryService.Contact contact(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return directory.get(p, id);
	}

	@PostMapping("/directory/contacts")
	@ResponseStatus(HttpStatus.CREATED)
	public DirectoryService.Contact addContact(@AuthenticationPrincipal UserPrincipal p, @RequestBody DirectoryService.ContactRequest body) {
		return directory.create(p, body);
	}

	@PutMapping("/directory/contacts/{id}")
	public DirectoryService.Contact updateContact(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody DirectoryService.ContactRequest body) {
		return directory.update(p, id, body);
	}

	@DeleteMapping("/directory/contacts/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteContact(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		directory.delete(p, id);
	}

	@PostMapping("/writer/draft")
	public AiWriterService.Draft draft(@AuthenticationPrincipal UserPrincipal p, @RequestBody AiWriterService.DraftRequest body,
			@RequestParam(required = false) String tz) {
		return writer.draft(p, body, tz);
	}

	@PostMapping("/writer/revise")
	public AiWriterService.Revised revise(@AuthenticationPrincipal UserPrincipal p, @RequestBody AiWriterService.ReviseRequest body) {
		return writer.revise(p, body);
	}

	@GetMapping("/writer/drafts")
	public List<AiWriterService.Draft> drafts(@AuthenticationPrincipal UserPrincipal p) {
		return writer.drafts(p);
	}

	@DeleteMapping("/writer/drafts/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteDraft(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		writer.deleteDraft(p, id);
	}

	@PostMapping("/reader")
	public DocumentReaderService.Reading read(@AuthenticationPrincipal UserPrincipal p, @RequestParam("file") MultipartFile file,
			@RequestParam(value = "question", required = false) String question) {
		try {
			return reader.read(p, file.getBytes(), question);
		} catch (IOException ex) {
			throw ApiException.badRequest("The file could not be read.");
		}
	}

	@GetMapping("/incidents")
	public com.crm.crm_backend.tools.application.IncidentService.ListResponse incidents(@AuthenticationPrincipal UserPrincipal p) {
		return incidents.list(p);
	}

	@GetMapping("/incidents/alerts")
	public List<com.crm.crm_backend.tools.application.IncidentService.Alert> incidentAlerts(@AuthenticationPrincipal UserPrincipal p) {
		return incidents.alerts(p);
	}

	@GetMapping("/incidents/{id}")
	public com.crm.crm_backend.tools.application.IncidentService.Incident incident(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return incidents.get(p, id);
	}

	@PostMapping("/incidents")
	@ResponseStatus(HttpStatus.CREATED)
	public com.crm.crm_backend.tools.application.IncidentService.Incident report(@AuthenticationPrincipal UserPrincipal p,
			@RequestBody com.crm.crm_backend.tools.application.IncidentService.ReportRequest body) {
		return incidents.report(p, body);
	}

	@PutMapping("/incidents/{id}")
	public com.crm.crm_backend.tools.application.IncidentService.Incident review(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody com.crm.crm_backend.tools.application.IncidentService.ReviewRequest body) {
		return incidents.review(p, id, body);
	}

	@PostMapping("/incidents/{id}/notes")
	public com.crm.crm_backend.tools.application.IncidentService.Incident note(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody com.crm.crm_backend.tools.application.IncidentService.CommentRequest body) {
		return incidents.comment(p, id, body);
	}
}
