package com.crm.crm_backend.crm.api;

import com.crm.crm_backend.crm.api.dto.NetworkDtos.AccountBody;
import com.crm.crm_backend.shared.security.SessionCookieService;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.crm.crm_backend.crm.api.dto.OutsideDtos.AnswerBody;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.FormCheckBody;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.FormCodeBody;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.FormSent;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.FormTicket;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.FormView;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.LinkPreview;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.MessageBody;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.OpenBody;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.Opened;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.OutsideView;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.ReferenceBody;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.TokenBody;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.WebReferral;
import com.crm.crm_backend.crm.application.OutsideReferralService;
import com.crm.crm_backend.crm.application.ReferralDocuments;
import com.crm.crm_backend.crm.application.WebFormService;
import com.crm.crm_backend.identity.application.SessionService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;

/**
 * Pages for offices without Utessa. No sign-in: the emailed link plus a one-time code start a short session, sent in
 * a header. Secrets travel in the body or a header, never in the address, so they don't end up in server logs.
 */
@RestController
@RequestMapping("/api/v1/public/referrals")
public class PublicReferralController {

	private static final String SESSION = "X-Referral-Session";
	private static final String TICKET = "X-Form-Ticket";

	private final OutsideReferralService service;
	private final WebFormService forms;
	private final SessionCookieService cookies;

	public PublicReferralController(OutsideReferralService service, WebFormService forms, SessionCookieService cookies) {
		this.cookies = cookies;
		this.service = service;
		this.forms = forms;
	}

	/** Nothing here may stay in a browser or proxy cache. */
	@ModelAttribute
	void noStore(HttpServletResponse response) {
		response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
	}

	// ── opening ─────────────────────────────────────────────────────────

	@PostMapping("/link")
	public LinkPreview link(@Valid @RequestBody TokenBody body) {
		return service.preview(body.token());
	}

	@PostMapping("/link/code")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void code(@Valid @RequestBody TokenBody body) {
		service.sendCode(body.token());
	}

	@PostMapping("/link/open")
	public Opened open(@Valid @RequestBody OpenBody body) {
		return service.open(body.token(), body.code(), body.name());
	}

	@PostMapping("/reference")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void reference(@Valid @RequestBody ReferenceBody body, HttpServletRequest request) {
		service.byReference(body.reference(), body.email(), SessionService.ip(request));
	}

	// ── the shared referral ─────────────────────────────────────────────

	@GetMapping("/shared")
	public OutsideView view(@RequestHeader(value = SESSION, required = false) String session) {
		return service.view(session);
	}

	@PostMapping("/shared/answer")
	public OutsideView answer(@RequestHeader(value = SESSION, required = false) String session, @Valid @RequestBody AnswerBody body) {
		return service.answer(session, body);
	}

	@PostMapping("/shared/messages")
	public OutsideView message(@RequestHeader(value = SESSION, required = false) String session, @Valid @RequestBody MessageBody body) {
		return service.message(session, body.text());
	}

	@PostMapping(value = "/shared/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	public OutsideView upload(@RequestHeader(value = SESSION, required = false) String session, @RequestParam("file") MultipartFile file) {
		return service.upload(session, file);
	}

	@GetMapping("/shared/files/{id}")
	public ResponseEntity<byte[]> file(@RequestHeader(value = SESSION, required = false) String session, @PathVariable UUID id) {
		ReferralDocuments.Stored f = service.file(session, id);
		return file(f.data(), f.contentType(), f.fileName());
	}

	@GetMapping("/shared/download")
	public ResponseEntity<byte[]> download(@RequestHeader(value = SESSION, required = false) String session) {
		return file(service.download(session), MediaType.APPLICATION_PDF_VALUE, "referral.pdf");
	}

	/** Makes the office's own free account and signs the person in. The token is only in the cookie, never in the answer. */
	@PostMapping("/shared/account")
	@ResponseStatus(HttpStatus.CREATED)
	public ResponseEntity<Void> account(@RequestHeader(value = SESSION, required = false) String session, @Valid @RequestBody AccountBody body) {
		var auth = service.createAccount(session, body);
		return ResponseEntity.status(HttpStatus.CREATED).header(HttpHeaders.SET_COOKIE, cookies.create(auth.token()).toString()).build();
	}

	// ── the practice's web form ─────────────────────────────────────────

	@GetMapping("/forms/{slug}")
	public FormView form(@PathVariable String slug) {
		return forms.view(slug);
	}

	@PostMapping("/forms/{slug}/code")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void formCode(@PathVariable String slug, @Valid @RequestBody FormCodeBody body, HttpServletRequest request) {
		forms.sendCode(slug, body.email(), SessionService.ip(request));
	}

	@PostMapping("/forms/{slug}/check")
	public FormTicket formCheck(@PathVariable String slug, @Valid @RequestBody FormCheckBody body) {
		return forms.check(slug, body.email(), body.code());
	}

	@PostMapping(value = "/forms/{slug}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	public FormSent formSend(@PathVariable String slug, @RequestHeader(value = TICKET, required = false) String ticket,
			@Valid @RequestPart("form") WebReferral form, @RequestPart(value = "files", required = false) List<MultipartFile> files) {
		return forms.send(slug, ticket, form, files);
	}

	private static ResponseEntity<byte[]> file(byte[] data, String type, String name) {
		return ResponseEntity.ok()
				.header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline().filename(name, StandardCharsets.UTF_8).build().toString())
				.header("X-Content-Type-Options", "nosniff")
				.contentType(MediaType.parseMediaType(type))
				.body(data);
	}
}
