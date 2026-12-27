package com.crm.crm_backend.operations.api;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.operations.api.dto.OpsDtos.FileResponse;
import com.crm.crm_backend.operations.application.DocumentService;
import com.crm.crm_backend.operations.application.PayerForms;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** Filled payer forms, the papers that go with them, and the text to follow up. */
@RestController
@RequestMapping("/api/v1/operations")
public class PayerFormController {

	public record DateRequest(LocalDate on) {
	}

	private final PayerForms forms;

	public PayerFormController(PayerForms forms) {
		this.forms = forms;
	}

	@GetMapping("/forms")
	public List<PayerForms.FormInfo> forms(@AuthenticationPrincipal UserPrincipal p) {
		return forms.forms(p);
	}

	@PostMapping("/forms/{code}/checked")
	public PayerForms.FormInfo checked(@AuthenticationPrincipal UserPrincipal p, @PathVariable String code) {
		return forms.checked(p, code);
	}

	@GetMapping("/enrollments/{id}/forms")
	public List<PayerForms.FormInfo> formsFor(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return forms.formsFor(p, id);
	}

	@PostMapping("/enrollments/{id}/forms/{code}/preview")
	public PayerForms.Preview preview(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @PathVariable String code, @RequestBody(required = false) PayerForms.Choices body) {
		return forms.preview(p, id, code, body);
	}

	@PostMapping("/enrollments/{id}/forms/{code}")
	@ResponseStatus(HttpStatus.CREATED)
	public FileResponse fill(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @PathVariable String code, @RequestBody PayerForms.Choices body) {
		return forms.fill(p, id, code, body);
	}

	@GetMapping("/enrollments/{id}/papers")
	public List<PayerForms.Paper> papers(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return forms.papers(p, id);
	}

	@GetMapping("/enrollments/{id}/packet")
	public ResponseEntity<byte[]> packet(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		DocumentService.Download d = forms.packet(p, id);
		return ResponseEntity.ok()
				.header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(d.name(), StandardCharsets.UTF_8).build().toString())
				.header(HttpHeaders.CACHE_CONTROL, "no-store")
				.contentType(MediaType.parseMediaType(d.contentType()))
				.body(d.data());
	}

	@PostMapping("/enrollments/{id}/sent")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void sent(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody DateRequest body) {
		forms.sent(p, id, body.on());
	}

	@GetMapping("/enrollments/{id}/follow-up")
	public PayerForms.Letter followUp(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return forms.followUp(p, id);
	}

	/** {@code on} is the next follow-up. */
	@PostMapping("/enrollments/{id}/follow-up")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void followedUp(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody DateRequest body) {
		forms.followedUp(p, id, body.on());
	}

	@GetMapping("/application/{staffId}/copy-sheet")
	public List<PayerForms.Part> copySheet(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID staffId) {
		return forms.copySheet(p, staffId);
	}
}
