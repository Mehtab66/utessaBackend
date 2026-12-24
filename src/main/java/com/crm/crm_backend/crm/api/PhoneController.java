package com.crm.crm_backend.crm.api;

import java.util.List;
import java.util.Map;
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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.crm.crm_backend.crm.api.dto.PhoneDtos.AttachFaxRequest;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.CloseFaxRequest;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.ConfigRequest;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.FaxMatch;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.FaxReading;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.FaxReceiving;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.FaxResponse;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.FileFaxRequest;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.ForwardFaxRequest;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.LogVoicemailRequest;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.MessageResponse;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.PhoneContact;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.PhoneOverview;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.SendTextRequest;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.SplitFaxRequest;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.ThreadResponse;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.ThreadSummary;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.VoicemailResponse;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.ReferralResponse;
import com.crm.crm_backend.crm.application.AccessLog;
import com.crm.crm_backend.crm.application.FaxInboxService;
import com.crm.crm_backend.crm.application.PhoneService;
import com.crm.crm_backend.crm.application.ReferralPdf;
import com.crm.crm_backend.crm.domain.Fax;
import com.crm.crm_backend.shared.security.UserPrincipal;

import jakarta.validation.Valid;

/** Phone workspace: overview, contacts, texts, voicemail, fax and call-handling settings. */
@RestController
@RequestMapping("/api/v1/crm/phone")
public class PhoneController {

	private final PhoneService phone;
	private final AccessLog access;
	private final FaxInboxService inbox;
	private final ReferralPdf pdf;

	private final com.crm.crm_backend.crm.application.WebFormService forms;

	public PhoneController(PhoneService phone, AccessLog access, FaxInboxService inbox, ReferralPdf pdf, com.crm.crm_backend.crm.application.WebFormService forms) {
		this.forms = forms;
		this.inbox = inbox;
		this.pdf = pdf;
		this.access = access;
		this.phone = phone;
	}

	@GetMapping
	public PhoneOverview overview(@AuthenticationPrincipal UserPrincipal principal) {
		return phone.overview(principal);
	}

	@PutMapping("/config/me")
	public Map<String, Object> saveMine(@AuthenticationPrincipal UserPrincipal principal, @Valid @RequestBody ConfigRequest request) {
		return phone.saveMyConfig(principal, request);
	}

	@PutMapping("/config/practice")
	public Map<String, Object> savePractice(@AuthenticationPrincipal UserPrincipal principal, @Valid @RequestBody ConfigRequest request) {
		return phone.savePracticeConfig(principal, request);
	}

	@GetMapping("/contacts")
	public List<PhoneContact> contacts(
			@AuthenticationPrincipal UserPrincipal principal,
			@RequestParam(required = false) String q,
			@RequestParam(required = false) String group
	) {
		return phone.contacts(principal, q, group);
	}

	// ── texts ───────────────────────────────────────────────────────────

	@GetMapping("/threads")
	public List<ThreadSummary> threads(@AuthenticationPrincipal UserPrincipal principal) {
		return phone.threads(principal);
	}

	@GetMapping("/threads/{phone}")
	public ThreadResponse thread(@AuthenticationPrincipal UserPrincipal principal, @PathVariable("phone") String number) {
		return phone.thread(principal, number);
	}

	@PostMapping("/threads/{phone}/read")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void read(@AuthenticationPrincipal UserPrincipal principal, @PathVariable("phone") String number) {
		phone.markRead(principal, number);
	}

	@PostMapping("/messages")
	@ResponseStatus(HttpStatus.CREATED)
	public MessageResponse send(@AuthenticationPrincipal UserPrincipal principal, @Valid @RequestBody SendTextRequest request) {
		return phone.sendText(principal, request);
	}

	// ── voicemail ───────────────────────────────────────────────────────

	@GetMapping("/voicemails")
	public List<VoicemailResponse> voicemails(@AuthenticationPrincipal UserPrincipal principal) {
		return phone.voicemails(principal);
	}

	@PostMapping("/voicemails")
	@ResponseStatus(HttpStatus.CREATED)
	public VoicemailResponse logVoicemail(@AuthenticationPrincipal UserPrincipal principal, @Valid @RequestBody LogVoicemailRequest request) {
		return phone.logVoicemail(principal, request);
	}

	@PostMapping("/voicemails/{id}/status")
	public VoicemailResponse voicemailStatus(
			@AuthenticationPrincipal UserPrincipal principal,
			@PathVariable UUID id,
			@RequestParam String status
	) {
		return phone.setVoicemailStatus(principal, id, status);
	}

	// ── fax ─────────────────────────────────────────────────────────────

	@GetMapping("/faxes")
	public List<FaxResponse> faxes(@AuthenticationPrincipal UserPrincipal principal) {
		return phone.faxes(principal);
	}

	@PostMapping(value = "/faxes", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	@ResponseStatus(HttpStatus.CREATED)
	public FaxResponse createFax(
			@AuthenticationPrincipal UserPrincipal principal,
			@RequestParam(defaultValue = "OUT") String direction,
			@RequestParam String faxNumber,
			@RequestParam(required = false) String partyName,
			@RequestParam(required = false) UUID patientId,
			@RequestParam(required = false) String subject,
			@RequestParam(required = false) String documentType,
			@RequestParam(defaultValue = "false") boolean coverPage,
			@RequestParam(required = false) String coverNote,
			@RequestParam("file") MultipartFile file
	) {
		FaxResponse f = phone.createFax(principal, direction, faxNumber, partyName, patientId, subject, documentType, coverPage, coverNote, file);
		access.write(principal, "OUT".equalsIgnoreCase(direction) ? "SEND" : "CREATE", "FAX", f.id(), null, patientId, "Fax " + faxNumber);
		return f;
	}

	@PostMapping("/faxes/{id}/file")
	public FaxResponse fileFax(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id, @Valid @RequestBody FileFaxRequest request) {
		FaxResponse f = phone.fileFax(principal, id, request);
		access.write(principal, "CHANGE", "FAX", id, null, f.patientId(), "Filed a fax to the chart");
		return f;
	}

	// ── fax inbox ───────────────────────────────────────────────────────

	@GetMapping("/faxes/waiting")
	public Map<String, Long> waitingFaxes(@AuthenticationPrincipal UserPrincipal principal) {
		return Map.of("count", inbox.waiting(principal));
	}

	@GetMapping("/faxes/receiving")
	public FaxReceiving receiving(@AuthenticationPrincipal UserPrincipal principal) {
		return inbox.receiving(principal);
	}

	@PostMapping(value = "/faxes/received", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	@ResponseStatus(HttpStatus.CREATED)
	public FaxResponse uploadReceived(@AuthenticationPrincipal UserPrincipal principal, @RequestParam("file") MultipartFile file,
			@RequestParam(required = false) String faxNumber) {
		FaxResponse f = inbox.upload(principal, file, faxNumber);
		access.write(principal, "CREATE", "FAX", f.id(), null, null, "Uploaded a received fax");
		return f;
	}

	@PostMapping("/faxes/{id}/split")
	public List<FaxResponse> split(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id, @Valid @RequestBody SplitFaxRequest request) {
		List<FaxResponse> parts = inbox.split(principal, id, request.starts());
		access.write(principal, "CHANGE", "FAX", id, null, null, "Split a fax into " + parts.size() + " parts");
		return parts;
	}

	@PostMapping("/faxes/{id}/not-needed")
	public FaxResponse notNeeded(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id, @Valid @RequestBody CloseFaxRequest request) {
		FaxResponse f = inbox.close(principal, id, request);
		access.write(principal, request.tellSender() ? "SEND" : "CHANGE", "FAX", id, null, null,
				"Marked a fax as not needed" + (request.tellSender() ? " and told the sender" : ""));
		return f;
	}

	@PostMapping("/faxes/{id}/reopen")
	public FaxResponse reopen(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id) {
		FaxResponse f = inbox.reopen(principal, id);
		access.write(principal, "CHANGE", "FAX", id, null, null, "Put a fax back in the inbox");
		return f;
	}

	@GetMapping("/faxes/{id}/matches")
	public List<FaxMatch> matches(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id, @RequestParam(required = false) String q) {
		return inbox.matches(principal, id, q);
	}

	@PostMapping("/faxes/{id}/attach")
	public ReferralResponse attach(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id, @Valid @RequestBody AttachFaxRequest request) {
		ReferralResponse r = inbox.attach(principal, id, request);
		access.write(principal, "CHANGE", "FAX", id, r.id(), r.patientId(), "Attached a received fax. Status: " + r.status().label());
		return r;
	}

	@PostMapping("/faxes/{id}/read")
	public FaxReading read(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id) {
		FaxReading r = inbox.read(principal, id);
		access.write(principal, "VIEW", "FAX", id, null, null, "Read a fax with AI");
		return r;
	}

	/** The reading Utessa got by itself after the AI failed at first. */
	@GetMapping("/faxes/{id}/reading")
	public FaxReading reading(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id) {
		FaxReading r = inbox.reading(principal, id);
		access.write(principal, "VIEW", "FAX", id, null, null, "Opened the AI reading of a fax");
		return r;
	}

	@PostMapping("/faxes/{id}/forward")
	@ResponseStatus(HttpStatus.CREATED)
	public FaxResponse forwardFax(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id, @Valid @RequestBody ForwardFaxRequest request) {
		FaxResponse f = phone.forwardFax(principal, id, request);
		access.write(principal, "SEND", "FAX", f.id(), null, f.patientId(), "Forwarded a fax to " + f.faxNumber());
		return f;
	}

	/** A referral sent with our web form: what the sender typed, to start the referral from. */
	@GetMapping("/faxes/{id}/form")
	public com.crm.crm_backend.crm.api.dto.OutsideDtos.FormAnswers faxForm(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id) {
		var answers = forms.answers(principal, id);
		access.write(principal, "VIEW", "FAX", id, null, null, "Opened a web form");
		return answers;
	}

	@GetMapping("/faxes/{id}/document")
	public ResponseEntity<byte[]> faxDocument(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id,
			@RequestParam(defaultValue = "false") boolean view) {
		Fax f = phone.faxFile(principal, id);
		access.write(principal, "DOWNLOAD", "FAX", id, f.getReferralId(), f.getPatientId(), "Opened a fax");
		// Browsers can't show TIFF pages, so the screen gets them as a PDF; a download keeps the original
		boolean convert = view && "image/tiff".equals(f.getContentType());
		return ResponseEntity.ok()
				.header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline()
						.filename(f.getFileName() == null ? "fax" : f.getFileName()).build().toString())
				.header(HttpHeaders.CACHE_CONTROL, "no-store")
				.header("X-Content-Type-Options", "nosniff")
				.contentType(convert ? MediaType.APPLICATION_PDF : MediaType.parseMediaType(f.getContentType()))
				.body(convert ? pdf.toPdf(f.getFileData(), f.getContentType()) : f.getFileData());
	}
}
