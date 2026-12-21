package com.crm.crm_backend.crm.api;

import com.crm.crm_backend.crm.api.dto.NetworkDtos.SamePatientBody;
import com.crm.crm_backend.crm.application.ReferralNetwork;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.crm.crm_backend.crm.api.dto.ActivityDtos.ActivityResponse;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.FormSettings;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.FormSettingsBody;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.MessageRequest;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.OwnerRequest;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.PartnerRequest;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.PartnerResponse;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.ReferralAction;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.ReferralDashboard;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.ReferralDetail;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.ReferralRequest;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.ReferralResponse;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.TimesRequest;
import com.crm.crm_backend.crm.api.dto.ReferralReportDtos.PrivateStep;
import com.crm.crm_backend.crm.api.dto.ReferralReportDtos.PrivateStepChoice;
import com.crm.crm_backend.crm.api.dto.ReferralReportDtos.PrivateStepsBody;
import com.crm.crm_backend.crm.application.AccessLog;
import com.crm.crm_backend.crm.application.CrmSupport;
import com.crm.crm_backend.crm.application.ReferralDocuments;
import com.crm.crm_backend.crm.application.ReferralFlowService;
import com.crm.crm_backend.crm.application.ReferralPrivateSteps;
import com.crm.crm_backend.crm.application.ReferralService;
import com.crm.crm_backend.crm.application.RingCentralService;
import com.crm.crm_backend.crm.application.ReferralTimes.Times;
import com.crm.crm_backend.crm.application.WebFormService;
import com.crm.crm_backend.crm.domain.ReferralStatus;
import com.crm.crm_backend.shared.security.UserPrincipal;

import jakarta.validation.Valid;

/** Referrals in and out, their documents and steps, and the partner directory. Opening, sending and changing is logged. */
@RestController
@RequestMapping("/api/v1/crm")
public class ReferralController {

	/** Steps that put patient information on a fax. */
	private static final Set<String> SENDS = Set.of("send", "ask-report");

	private final ReferralService service;
	private final ReferralFlowService flow;
	private final AccessLog access;
	private final CrmSupport support;
	private final WebFormService forms;
	private final ReferralNetwork network;
	private final ReferralPrivateSteps privateSteps;

	public ReferralController(ReferralService service, ReferralFlowService flow, AccessLog access, CrmSupport support,
			WebFormService forms, ReferralNetwork network, ReferralPrivateSteps privateSteps) {
		this.privateSteps = privateSteps;
		this.network = network;
		this.forms = forms;
		this.service = service;
		this.flow = flow;
		this.access = access;
		this.support = support;
	}

	// ── referral partners ───────────────────────────────────────────────

	@GetMapping("/referral-partners")
	public List<PartnerResponse> partners(@AuthenticationPrincipal UserPrincipal principal) {
		return service.partners(principal);
	}

	@PostMapping("/referral-partners")
	@ResponseStatus(HttpStatus.CREATED)
	public PartnerResponse createPartner(@AuthenticationPrincipal UserPrincipal principal, @Valid @RequestBody PartnerRequest request) {
		return service.createPartner(principal, request);
	}

	@PutMapping("/referral-partners/{id}")
	public PartnerResponse updatePartner(
			@AuthenticationPrincipal UserPrincipal principal,
			@PathVariable UUID id,
			@Valid @RequestBody PartnerRequest request
	) {
		return service.updatePartner(principal, id, request);
	}

	@DeleteMapping("/referral-partners/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deletePartner(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id) {
		service.deletePartner(principal, id);
	}

	// ── referrals ───────────────────────────────────────────────────────

	@GetMapping("/referrals")
	public List<ReferralResponse> list(
			@AuthenticationPrincipal UserPrincipal principal,
			@RequestParam(required = false) ReferralStatus status,
			@RequestParam(required = false) UUID partnerId,
			@RequestParam(required = false) UUID patientId,
			@RequestParam(defaultValue = "false") boolean openOnly,
			@RequestParam(required = false) String q
	) {
		return service.list(principal, status, partnerId, patientId, openOnly, q);
	}

	@GetMapping("/referrals/dashboard")
	public ReferralDashboard dashboard(@AuthenticationPrincipal UserPrincipal principal) {
		return flow.dashboard(principal);
	}

	@GetMapping("/referrals/times")
	public Times times(@AuthenticationPrincipal UserPrincipal principal) {
		return flow.times(principal);
	}

	@PutMapping("/referrals/times")
	public Times saveTimes(@AuthenticationPrincipal UserPrincipal principal, @Valid @RequestBody TimesRequest request) {
		return flow.saveTimes(principal, request);
	}

	/** The practice's public referral form: on or off, its text and its address. */
	@GetMapping("/referrals/web-form")
	public FormSettings webForm(@AuthenticationPrincipal UserPrincipal principal) {
		return forms.settings(principal);
	}

	@PutMapping("/referrals/web-form")
	public FormSettings saveWebForm(@AuthenticationPrincipal UserPrincipal principal, @Valid @RequestBody FormSettingsBody body) {
		return forms.save(principal, body);
	}

	/** Documents this kind of office usually asks for (the checklist in the new-referral form). */
	@GetMapping("/referrals/required-documents")
	public List<String> requiredDocuments(
			@AuthenticationPrincipal UserPrincipal principal,
			@RequestParam(required = false) String specialty,
			@RequestParam(required = false) String service
	) {
		support.require(principal, "referrals");
		return ReferralDocuments.requiredFor(specialty, service);
	}

	@PostMapping("/referrals/owner")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void changeOwner(@AuthenticationPrincipal UserPrincipal principal, @Valid @RequestBody OwnerRequest request) {
		service.changeOwner(principal, request.ids(), request.userId());
	}

	@GetMapping("/referrals/private-steps")
	public List<PrivateStep> privateSteps(@AuthenticationPrincipal UserPrincipal principal) {
		return privateSteps.list(principal);
	}

	@PutMapping("/referrals/private-steps")
	public List<PrivateStep> savePrivateSteps(@AuthenticationPrincipal UserPrincipal principal, @Valid @RequestBody PrivateStepsBody body) {
		return privateSteps.save(principal, body.steps());
	}

	@PostMapping("/referrals/private-step")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void setPrivateStep(@AuthenticationPrincipal UserPrincipal principal, @Valid @RequestBody PrivateStepChoice body) {
		privateSteps.set(principal, body.ids(), body.stepId());
	}

	@GetMapping("/referrals/{id}")
	public ReferralResponse get(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id) {
		ReferralResponse r = service.get(principal, id);
		log(principal, "VIEW", r, "Opened the referral");
		return r;
	}

	/** Everything on the referral page. {@code refresh=true} (the page checking for a fax result) is not logged again. */
	@GetMapping("/referrals/{id}/detail")
	public ReferralDetail detail(
			@AuthenticationPrincipal UserPrincipal principal,
			@PathVariable UUID id,
			@RequestParam(defaultValue = "false") boolean refresh
	) {
		ReferralDetail d = flow.detail(principal, id);
		if (!refresh) {
			network.opened(principal, id);
			log(principal, "VIEW", d.referral(), "Opened the referral");
		}
		return d;
	}

	@GetMapping("/referrals/{id}/timeline")
	public List<ActivityResponse> timeline(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id) {
		return service.timeline(principal, id);
	}

	@GetMapping("/referrals/{id}/access-log")
	public List<AccessLog.Entry> accessLog(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id) {
		support.requireAdmin(principal);
		return access.forReferral(principal.organizationId(), id);
	}

	@PostMapping("/referrals")
	@ResponseStatus(HttpStatus.CREATED)
	public ReferralResponse create(@AuthenticationPrincipal UserPrincipal principal, @Valid @RequestBody ReferralRequest request) {
		ReferralResponse r = service.create(principal, request);
		log(principal, "CREATE", r, "Created the referral");
		return r;
	}

	@PutMapping("/referrals/{id}")
	public ReferralResponse update(
			@AuthenticationPrincipal UserPrincipal principal,
			@PathVariable UUID id,
			@Valid @RequestBody ReferralRequest request
	) {
		ReferralResponse r = service.update(principal, id, request);
		log(principal, "CHANGE", r, "Changed the details");
		return r;
	}

	// ── steps ───────────────────────────────────────────────────────────

	@PostMapping("/referrals/{id}/steps/{step}")
	public ReferralResponse step(
			@AuthenticationPrincipal UserPrincipal principal,
			@PathVariable UUID id,
			@PathVariable String step,
			@Valid @RequestBody ReferralAction action
	) {
		ReferralResponse r = flow.act(principal, id, step, action);
		boolean link = "send-link".equals(step) || "email-link".equals(step);
		boolean inUtessa = "UTESSA".equals(r.sentHow()) && ("send-utessa".equals(step) || link);
		boolean shared = "UTESSA".equals(r.sentHow());
		boolean sent = link || inUtessa || SENDS.contains(step) || action.tellOffice() && !shared;
		log(principal, sent ? "SEND" : "CHANGE", r, !sent ? "cancel-link".equals(step) ? "Cancelled the secure link" : "Status: " + r.status().label()
				: shared ? "ask-report".equals(step) ? "Asked for the report in Utessa" : "Sent in Utessa to " + r.officeName()
				: link || "LINK".equals(action.how()) ? "Sent a secure link to " + r.officeEmail() : "Sent a fax to " + RingCentralService.formatPhone(r.officeFax()));
		return r;
	}

	@PostMapping("/referrals/{id}/resend")
	public ReferralResponse resend(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id, @Valid @RequestBody ReferralAction action) {
		ReferralResponse r = flow.resend(principal, id, action.partnerId());
		access.write(principal, "CHANGE", "REFERRAL", id, id, r.patientId(), "Closed, copied to another office");
		log(principal, "CREATE", r, "Created as a copy for another office");
		return r;
	}

	@PostMapping(value = "/referrals/{id}/report", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	public ReferralResponse report(
			@AuthenticationPrincipal UserPrincipal principal,
			@PathVariable UUID id,
			@RequestParam("file") MultipartFile file,
			@RequestParam(required = false) UUID reviewerId
	) {
		ReferralResponse r = flow.attachReport(principal, id, file, reviewerId);
		log(principal, "CHANGE", r, "Added the specialist's report");
		return r;
	}

	@PostMapping(value = "/referrals/{id}/send-report", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	public ReferralResponse sendReport(
			@AuthenticationPrincipal UserPrincipal principal,
			@PathVariable UUID id,
			@RequestParam(value = "file", required = false) MultipartFile file,
			@RequestParam(required = false) String faxNumber,
			@RequestParam(required = false) String email,
			@RequestParam(defaultValue = "false") boolean numberChecked,
			@RequestParam(defaultValue = "FAX") String how
	) {
		ReferralResponse r = flow.sendReport(principal, id, file, faxNumber, email, numberChecked, how);
		log(principal, "SEND", r, "FAX".equals(how) ? "Sent the report by fax to " + RingCentralService.formatPhone(r.officeFax())
				: "UTESSA".equals(how) ? "Sent the report in Utessa to " + r.officeName() : "LINK".equals(how) ? "Shared the report by secure link with " + r.officeEmail() : "Recorded the report as sent");
		return r;
	}

	/** The new patient and one we already had: the same person, or not. */
	@PostMapping("/referrals/{id}/same-patient")
	public ReferralDetail samePatient(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id, @Valid @RequestBody SamePatientBody body) {
		network.samePatient(principal, id, body.patientId());
		ReferralDetail d = flow.detail(principal, id);
		log(principal, "CHANGE", d.referral(), body.patientId() == null ? "Checked the patient" : "Joined the referral with an older patient record");
		return d;
	}

	/** A message to the other office: in its own Utessa account, or on its secure page. */
	@PostMapping("/referrals/{id}/messages")
	public ReferralDetail message(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id, @Valid @RequestBody MessageRequest body) {
		flow.message(principal, id, body.text());
		ReferralDetail d = flow.detail(principal, id);
		log(principal, "SEND", d.referral(), "Sent a message to the office");
		return d;
	}

	@PostMapping("/referrals/{id}/messages/read")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void messagesRead(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id) {
		flow.messagesRead(principal, id);
	}

	// ── documents ───────────────────────────────────────────────────────

	@PostMapping(value = "/referrals/{id}/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	public ReferralDetail addDocument(
			@AuthenticationPrincipal UserPrincipal principal,
			@PathVariable UUID id,
			@RequestParam(required = false) String documentType,
			@RequestParam("file") MultipartFile file
	) {
		flow.addDocument(principal, id, documentType, file);
		ReferralDetail d = flow.detail(principal, id);
		log(principal, "CHANGE", d.referral(), "Added a document");
		return d;
	}

	@DeleteMapping("/referrals/{id}/documents/{documentId}")
	public ReferralDetail removeDocument(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id, @PathVariable UUID documentId) {
		flow.removeDocument(principal, id, documentId);
		ReferralDetail d = flow.detail(principal, id);
		log(principal, "CHANGE", d.referral(), "Removed a document");
		return d;
	}

	@GetMapping("/referrals/{id}/documents/{documentId}/file")
	public ResponseEntity<byte[]> document(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id, @PathVariable UUID documentId) {
		ReferralDocuments.Stored f = flow.document(principal, id, documentId);
		access.write(principal, "DOWNLOAD", "DOCUMENT", documentId, id, service.get(principal, id).patientId(), "Opened " + f.documentType());
		return file(f.data(), f.contentType(), f.fileName());
	}

	/** The pages that would be faxed, to check before sending. */
	@GetMapping("/referrals/{id}/preview")
	public ResponseEntity<byte[]> preview(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id) {
		byte[] pdf = flow.preview(principal, id);
		access.write(principal, "VIEW", "REFERRAL", id, id, service.get(principal, id).patientId(), "Looked at the fax pages");
		return file(pdf, MediaType.APPLICATION_PDF_VALUE, "referral.pdf");
	}

	private static ResponseEntity<byte[]> file(byte[] data, String type, String name) {
		return ResponseEntity.ok()
				.header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline().filename(name, StandardCharsets.UTF_8).build().toString())
				.header(HttpHeaders.CACHE_CONTROL, "no-store")
				.header("X-Content-Type-Options", "nosniff")
				.contentType(MediaType.parseMediaType(type))
				.body(data);
	}

	private void log(UserPrincipal principal, String action, ReferralResponse r, String detail) {
		access.write(principal, action, "REFERRAL", r.id(), r.id(), r.patientId(), detail);
	}
}
