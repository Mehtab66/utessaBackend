package com.crm.crm_backend.crm.application;

import com.crm.crm_backend.billing.application.EntitlementService;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import com.crm.crm_backend.crm.api.dto.AppointmentDtos.AppointmentRequest;
import com.crm.crm_backend.crm.api.dto.AppointmentDtos.AppointmentStatusRequest;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.FaxInfo;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.ReasonCount;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.ReferralAction;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.ReferralDashboard;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.ReferralDetail;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.ReferralResponse;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.TimesRequest;
import com.crm.crm_backend.crm.application.ReferralLinks.Link;
import com.crm.crm_backend.crm.application.ReferralTimes.Times;
import com.crm.crm_backend.crm.domain.ActivityType;
import com.crm.crm_backend.crm.domain.Appointment;
import com.crm.crm_backend.crm.domain.AppointmentStatus;
import com.crm.crm_backend.crm.domain.Fax;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.domain.Priority;
import com.crm.crm_backend.crm.domain.Referral;
import com.crm.crm_backend.crm.domain.ReferralPartner;
import com.crm.crm_backend.crm.domain.ReferralStatus;
import com.crm.crm_backend.crm.infrastructure.AppointmentRepository;
import com.crm.crm_backend.crm.infrastructure.FaxRepository;
import com.crm.crm_backend.crm.infrastructure.ReferralPartnerRepository;
import com.crm.crm_backend.crm.infrastructure.ReferralRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.shared.tenant.TenantContext;

/**
 * The steps staff take on a referral. Every step locks the referral, checks it is allowed from the
 * current status, and changes the status through {@link ReferralService#move}.
 *
 * <pre>
 * Outgoing: DRAFT → SENT → DELIVERED → ACCEPTED → SCHEDULED → SEEN → REPORT_RECEIVED → COMPLETED
 * Incoming: RECEIVED → INSURANCE_VERIFICATION → CONTACTING_PATIENT → SCHEDULED → SEEN → COMPLETED
 * </pre>
 */
@Service
public class ReferralFlowService {

	private static final Set<ReferralStatus> CAN_SEND = EnumSet.of(ReferralStatus.DRAFT, ReferralStatus.FAX_FAILED,
			ReferralStatus.NEEDS_INFO, ReferralStatus.DELIVERED);
	/** Answers staff may record for an outgoing referral. */
	private static final Set<ReferralStatus> ANSWERS = EnumSet.of(ReferralStatus.ACCEPTED, ReferralStatus.SCHEDULED, ReferralStatus.SEEN,
			ReferralStatus.NEEDS_INFO, ReferralStatus.DECLINED, ReferralStatus.NO_SHOW, ReferralStatus.UNREACHABLE);
	private static final Set<String> SOURCES = Set.of("STAFF_CALL", "RETURNED_FAX", "PATIENT");
	private static final Map<String, String> OTHER_WAYS = Map.of("PORTAL", "the office's website or EHR", "OTHER_FAX", "another fax machine",
			"MAIL", "mail", "PHONE", "phone", "OTHER", "another way");

	private final ReferralService referrals;
	private final ReferralRepository repository;
	private final ReferralPartnerRepository partners;
	private final ReferralDocuments documents;
	private final ReferralTimes times;
	private final ReferralPdf pdf;
	private final PracticeLetterhead letterheads;
	private final FaxOutbox outbox;
	private final FaxRepository faxes;
	private final AppointmentService appointments;
	private final AppointmentRepository appointmentRepository;
	private final TaskService tasks;
	private final CrmSupport support;
	private final JdbcTemplate jdbc;
	private final ReferralLinks links;
	private final ReferralMessages messages;
	private final ReferralNetwork network;
	private final NetworkPractices practices;
	private final EntitlementService entitlements;

	public ReferralFlowService(ReferralService referrals, ReferralRepository repository, ReferralPartnerRepository partners,
			ReferralDocuments documents, ReferralTimes times, ReferralPdf pdf, PracticeLetterhead letterheads, FaxOutbox outbox,
			FaxRepository faxes, AppointmentService appointments, AppointmentRepository appointmentRepository, TaskService tasks,
			CrmSupport support, JdbcTemplate jdbc, ReferralLinks links, ReferralMessages messages,
			ReferralNetwork network, NetworkPractices practices, EntitlementService entitlements) {
		this.network = network;
		this.practices = practices;
		this.entitlements = entitlements;
		this.links = links;
		this.messages = messages;
		this.referrals = referrals;
		this.repository = repository;
		this.partners = partners;
		this.documents = documents;
		this.times = times;
		this.pdf = pdf;
		this.letterheads = letterheads;
		this.outbox = outbox;
		this.faxes = faxes;
		this.appointments = appointments;
		this.appointmentRepository = appointmentRepository;
		this.tasks = tasks;
		this.support = support;
		this.jdbc = jdbc;
	}

	// ── reading ─────────────────────────────────────────────────────────

	@Transactional(readOnly = true)
	public ReferralDetail detail(UserPrincipal principal, UUID id) {
		ReferralResponse r = referrals.get(principal, id);
		UUID org = support.orgId();
		List<FaxInfo> sent = jdbc.query("SELECT id, purpose, status, fax_number, pages, attempts, error_text, created_at, finished_at "
				+ "FROM crm_faxes WHERE organization_id = ? AND referral_id = ? AND direction = 'OUT' ORDER BY created_at DESC",
				(rs, i) -> {
					Timestamp end = rs.getTimestamp("finished_at");
					return new FaxInfo(rs.getObject("id", UUID.class), rs.getString("purpose"), rs.getString("status"), rs.getString("fax_number"),
							(Integer) rs.getObject("pages"), rs.getInt("attempts"), rs.getString("error_text"),
							rs.getTimestamp("created_at").toInstant(), end == null ? null : end.toInstant());
				}, org, id);
		return new ReferralDetail(r, documents.list(org, id),
				"OUTBOUND".equals(r.direction()) ? ReferralDocuments.requiredFor(r.specialty(), r.serviceRequested()) : List.of(),
				sent, referrals.timeline(principal, id), outbox.canSend(org), RoleGuard.has(principal, CrmSupport.PERM_CRM_ADMIN),
				links.info(org, id), messages.list(org, id), links.problem(), links.warning(), network.info(org, id),
				"DRAFT".equals(r.status().name()) ? practices.sendProblem(org) : null, canMoveVisit(org, r));
	}

	/** The date can be changed here when no appointment is behind it. Otherwise the Appointments page is the place. */
	private boolean canMoveVisit(UUID org, ReferralResponse r) {
		return "INBOUND".equals(r.direction()) && r.status() == ReferralStatus.SCHEDULED && activeVisit(org, r.id()) == null;
	}

	private Appointment activeVisit(UUID org, UUID referralId) {
		return appointmentRepository.findByOrganizationIdAndReferralIdOrderByStartsAtDesc(org, referralId).stream()
				.filter(Appointment::isActive).findFirst().orElse(null);
	}

	@Transactional(readOnly = true)
	public ReferralDocuments.Stored document(UserPrincipal principal, UUID id, UUID documentId) {
		support.require(principal, "referrals");
		return documents.file(support.orgId(), id, documentId);
	}

	/** The exact pages "Send referral" would fax. */
	@Transactional(readOnly = true)
	public byte[] preview(UserPrincipal principal, UUID id) {
		support.require(principal, "referrals");
		Referral r = repository.findByIdAndOrganizationId(id, support.orgId()).orElseThrow(() -> ApiException.notFound("Referral not found."));
		return packet(r, null, null);
	}

	// ── documents ───────────────────────────────────────────────────────

	@Transactional
	public void addDocument(UserPrincipal principal, UUID id, String documentType, MultipartFile file) {
		Referral r = open(principal, id);
		UUID added = documents.add(support.orgId(), id, "DOCUMENT", documentType, file, support.actorName(principal));
		referrals.logAs(principal, ActivityType.SYSTEM, r,
				"Document added: " + (CrmSupport.clean(documentType) == null ? "Document" : documentType.trim()), null);
		network.documentAdded(principal, r, added);
	}

	@Transactional
	public void removeDocument(UserPrincipal principal, UUID id, UUID documentId) {
		Referral r = open(principal, id);
		if (r.isOutbound() && network.share(r) != null) {
			throw ApiException.conflict("The other practice already has this document, so it can't be removed.");
		}
		String type = documents.file(support.orgId(), id, documentId).documentType();
		documents.remove(support.orgId(), id, documentId);
		referrals.logAs(principal, ActivityType.SYSTEM, r, "Document removed: " + type, null);
	}

	// ── steps ───────────────────────────────────────────────────────────

	@Transactional
	public ReferralResponse act(UserPrincipal principal, UUID id, String action, ReferralAction a) {
		Referral r = open(principal, id);
		return referrals.toResponse(switch (action) {
			case "send" -> send(principal, r, a);
			case "send-utessa" -> sendInUtessa(principal, r, a);
			case "send-link" -> sendLink(principal, r, a);
			case "email-link" -> emailLink(principal, r);
			case "cancel-link" -> cancelLink(principal, r);
			case "sent-another-way" -> sentAnotherWay(principal, r, a);
			case "answer" -> answer(principal, r, a);
			case "ask-report" -> askReport(principal, r, a);
			case "review" -> review(principal, r);
			case "cancel" -> cancel(principal, r, a);
			case "accept" -> accept(principal, r, a);
			case "decline" -> decline(principal, r, a);
			case "ask-info" -> askInfo(principal, r, a);
			case "insurance" -> insurance(principal, r, a);
			case "authorization" -> authorization(principal, r, a);
			case "no-answer" -> noAnswer(principal, r);
			case "schedule" -> schedule(principal, r, a);
			case "seen" -> visitResult(principal, r, AppointmentStatus.COMPLETED);
			case "no-show" -> visitResult(principal, r, AppointmentStatus.NO_SHOW);
			default -> throw ApiException.notFound("Unknown step.");
		});
	}

	/** Sent by link or another way and no answer yet: it may go out once more. A fax on its way may not. */
	private void canSend(Referral r) {
		outgoing(r);
		if (network.share(r) != null) {
			throw ApiException.conflict("The other practice already has this referral in Utessa.");
		}
		freeLimit(r);
		if (r.getStatus() != ReferralStatus.SENT || r.getSentHow() == null) {
			allowed(r, CAN_SEND);
		}
	}

	/** The first time a referral goes out. Accounts without a paid plan have a monthly limit. */
	private void freeLimit(Referral r) {
		String problem = r.getStatus() == ReferralStatus.DRAFT ? practices.sendProblem(r.getOrganizationId()) : null;
		if (problem != null) {
			throw ApiException.conflict(problem);
		}
	}

	/** Straight into the other practice's own Utessa account. No link, no fax. */
	private Referral sendInUtessa(UserPrincipal principal, Referral r, ReferralAction a) {
		outgoing(r);
		if (network.share(r) == null) {
			canSend(r);
		}
		return inUtessa(principal, r, null, a.note());
	}

	private Referral inUtessa(UserPrincipal principal, Referral r, NetworkPractices.Practice there, String note) {
		boolean firstTime = network.share(r) == null;
		links.revoke(support.orgId(), r.getId());
		Referral saved = network.send(principal, r, there, note);
		if (firstTime) {
			urgentCall(principal, r);
		}
		return saved;
	}

	private Referral sendLink(UserPrincipal principal, Referral r, ReferralAction a) {
		canSend(r);
		String email = email(a);
		NetworkPractices.Practice there = network.behindEmail(email);
		if (there != null) {
			// This office has Utessa now: the referral belongs in its own list, not behind a link
			return inUtessa(principal, r, there, a.note());
		}
		r.setNeedsInfo(null);
		r.setSentHow("LINK");
		rememberEmail(r, email);
		Link link = links.ensure(support.orgId(), r.getId(), ReferralLinks.RECEIVER, email, officeName(r), support.actorName(principal));
		if (CrmSupport.clean(a.note()) != null) {
			messages.add(support.orgId(), r.getId(), false, support.actorName(principal), a.note());
		}
		Referral saved = referrals.move(principal, r, ReferralStatus.SENT, "STAFF", "Referral sent by secure link", join("To " + email, a.note()));
		urgentCall(principal, r);
		String practice = letterheads.of(support.orgId()).name();
		// Last, so nothing is saved when the email can't go out
		links.mailNow(link, "You have a referral from " + practice, practice + " sent your office a patient referral. Open it to see the details and answer: "
				+ "accept, decline or send the visit date. If your office is new to Utessa, you make a free account first. It takes about a minute.", "Open the referral");
		return saved;
	}

	/** The same email again, or a new link when the old one expired or is locked. */
	private Referral emailLink(UserPrincipal principal, Referral r) {
		var last = links.info(support.orgId(), r.getId());
		if (last == null || "CANCELLED".equals(last.state())) {
			throw ApiException.conflict("This referral has no secure link. Refresh the page.");
		}
		Link link = links.ensure(support.orgId(), r.getId(), r.isOutbound() ? ReferralLinks.RECEIVER : ReferralLinks.SENDER, last.email(), officeName(r),
				support.actorName(principal));
		referrals.logAs(principal, ActivityType.SYSTEM, r, "Secure link emailed again", "To " + last.email());
		String practice = letterheads.of(support.orgId()).name();
		links.mailNow(link, r.isOutbound() ? "Reminder: a referral from " + practice : "Your referral to " + practice,
				r.isOutbound() ? "A patient referral is waiting for your answer." : "Open the page to see the status of a patient you referred.",
				"Open the referral");
		return r;
	}

	private Referral cancelLink(UserPrincipal principal, Referral r) {
		links.revoke(support.orgId(), r.getId());
		referrals.logAs(principal, ActivityType.SYSTEM, r, "Secure link cancelled", null);
		return r;
	}

	private void urgentCall(UserPrincipal principal, Referral r) {
		if (r.getPriority() == Priority.URGENT) {
			tasks.createSystemTask(principal, r.getPatientId(), null, r.getId(),
					"Urgent referral: call " + officeName(r) + " today to confirm they have it", "CALL", Priority.URGENT, Instant.now(),
					r.getAssignedUserId());
		}
	}

	private Referral send(UserPrincipal principal, Referral r, ReferralAction a) {
		canSend(r);
		String number = faxNumber(a.faxNumber());
		if (!a.numberChecked()) {
			throw ApiException.badRequest("Please confirm the fax number.");
		}
		requireFaxLine();
		r.setNeedsInfo(null);
		r.setSentHow(null);
		rememberFax(r, number);
		byte[] file = packet(r, number, a.note());
		queue(principal, r, number, "REFERRAL", "Referral", file);
		Referral saved = referrals.move(principal, r, ReferralStatus.SENT, "STAFF", "Referral sent by fax", join("To " + RingCentralService.formatPhone(number), a.note()));
		urgentCall(principal, r);
		return saved;
	}

	/** Sent by portal, mail, phone or another machine: Utessa has no delivery report for it. */
	private Referral sentAnotherWay(UserPrincipal principal, Referral r, ReferralAction a) {
		canSend(r);
		otherWay(a.how());
		r.setNeedsInfo(null);
		r.setSentHow(a.how());
		return referrals.move(principal, r, ReferralStatus.SENT, "STAFF", "Referral sent by " + otherWay(a.how()), a.note());
	}

	private Referral answer(UserPrincipal principal, Referral r, ReferralAction a) {
		outgoing(r);
		if (r.getStatus() == ReferralStatus.DRAFT || r.getStatus() == ReferralStatus.FAX_FAILED
				|| r.getStatus() == ReferralStatus.REPORT_RECEIVED) {
			throw wrongStep(r);
		}
		if (!SOURCES.contains(a.source() == null ? "" : a.source())) {
			throw ApiException.badRequest("Choose how you know.");
		}
		return saveAnswer(principal, null, r, a, a.source());
	}

	/** Saves the specialist's answer, whoever it came from. */
	private Referral saveAnswer(UserPrincipal principal, String actor, Referral r, ReferralAction a, String source) {
		if (a.status() == null || !ANSWERS.contains(a.status())) {
			throw ApiException.badRequest("Choose the new status.");
		}
		r.setDeclineReason(null);
		r.setNeedsInfo(null);
		String subject = null;
		switch (a.status()) {
			case SCHEDULED -> {
				if (a.appointmentAt() == null) {
					throw ApiException.badRequest("Enter the appointment date and time.");
				}
				r.setAppointmentAt(a.appointmentAt());
				if (CrmSupport.clean(a.providerName()) != null) {
					r.setAppointmentProvider(a.providerName().trim());
				}
				subject = "Scheduled for " + ReferralPdf.when(a.appointmentAt(), zone(a));
			}
			case NEEDS_INFO -> {
				r.setNeedsInfo(required(a.info(), "Enter what they need."));
				subject = "Needs information: " + r.getNeedsInfo();
			}
			case DECLINED -> {
				r.setDeclineReason(required(a.reason(), "Choose the reason."));
				subject = "Declined: " + r.getDeclineReason();
			}
			case SEEN -> subject = "Patient was seen";
			case NO_SHOW -> subject = "Patient did not come";
			default -> {
				// Accepted and Could not reach patient need nothing more
			}
		}
		return referrals.move(principal, actor, r, a.status(), source, subject, a.note());
	}

	private Referral askReport(UserPrincipal principal, Referral r, ReferralAction a) {
		outgoing(r);
		allowed(r, EnumSet.of(ReferralStatus.SEEN));
		ReferralShares.Share share = network.share(r);
		if (share != null) {
			network.askReport(share);
			return reportAsked(principal, r, "Asked for the report in Utessa", null);
		}
		if (byLink(a)) {
			String email = email(a);
			rememberEmail(r, email);
			Link link = links.ensure(support.orgId(), r.getId(), ReferralLinks.RECEIVER, email, officeName(r), support.actorName(principal));
			Referral saved = reportAsked(principal, r, "Asked for the report by secure link", "To " + email);
			String practice = letterheads.of(support.orgId()).name();
			links.mailNow(link, practice + " is waiting for your report", "You saw a patient referred by " + practice
					+ ". Please open the referral and add your visit note or report.", "Add the report");
			return saved;
		}
		String number = faxNumber(a.faxNumber());
		requireFaxLine();
		rememberFax(r, number);
		letter(principal, r, number, "REPORT_REQUEST", "Please send your report", List.of(
				"You saw this patient after our referral. Please fax us your visit note or report so we can continue their care.", "Thank you."));
		return reportAsked(principal, r, "Asked for the report by fax", "To " + RingCentralService.formatPhone(number));
	}

	private Referral reportAsked(UserPrincipal principal, Referral r, String subject, String body) {
		r.setReportRequestedAt(Instant.now());
		r.setDueOn(ReferralTimes.plus(LocalDate.now(), 2));
		referrals.logAs(principal, ActivityType.SYSTEM, r, subject, body);
		tasks.completeReferralTasks(principal, r.getPatientId(), r.getId());
		return repository.save(r);
	}

	/** The specialist's report came back: save it and ask a person to review it. */
	@Transactional
	public ReferralResponse attachReport(UserPrincipal principal, UUID id, MultipartFile file, UUID reviewerId) {
		return report(principal, id, reviewerId, () -> documents.add(support.orgId(), id, "REPORT", "Report", file, support.actorName(principal)));
	}

	/** The report came by fax and is already in the fax inbox. */
	@Transactional
	public ReferralResponse attachReport(UserPrincipal principal, UUID id, com.crm.crm_backend.crm.domain.Fax fax, UUID reviewerId) {
		return report(principal, id, reviewerId, () -> keep(principal, id, "REPORT", "Report", fax));
	}

	/** The office's answer, read from the fax they sent back. The fax is kept on the referral. */
	@Transactional
	public ReferralResponse answerFromFax(UserPrincipal principal, UUID id, com.crm.crm_backend.crm.domain.Fax fax, ReferralAction a) {
		Referral r = open(principal, id);
		Referral saved = answer(principal, r, new ReferralAction(null, false, a.status(), "RETURNED_FAX", null, a.appointmentAt(), a.providerName(),
				a.reason(), a.info(), a.note(), null, null, null, false, null, a.timeZone(), null, null));
		keep(principal, id, "REPLY", "Reply from the office", fax);
		return referrals.toResponse(saved);
	}

	/** Extra pages for a referral. On an outgoing one they are kept as a reply, so they are never faxed out again. */
	@Transactional
	public ReferralResponse attachPages(UserPrincipal principal, UUID id, com.crm.crm_backend.crm.domain.Fax fax, String documentType) {
		Referral r = open(principal, id);
		keep(principal, id, r.isOutbound() && r.getStatus() != ReferralStatus.DRAFT ? "REPLY" : "DOCUMENT", documentType, fax);
		referrals.logAs(principal, ActivityType.SYSTEM, r, "Fax added: " + documentType, null);
		return referrals.toResponse(r);
	}

	private void keep(UserPrincipal principal, UUID id, String kind, String documentType, com.crm.crm_backend.crm.domain.Fax fax) {
		documents.save(support.orgId(), id, kind, documentType, fax.getFileName(), fax.getContentType(), fax.getFileData(), support.actorName(principal));
	}

	private ReferralResponse report(UserPrincipal principal, UUID id, UUID reviewerId, Runnable save) {
		return report(principal, null, open(principal, id), reviewerId, "RETURNED_FAX", save);
	}

	private ReferralResponse report(UserPrincipal principal, String actor, Referral r, UUID reviewerId, String source, Runnable save) {
		UUID id = r.getId();
		outgoing(r);
		if (r.getStatus() == ReferralStatus.DRAFT || r.getStatus() == ReferralStatus.FAX_FAILED) {
			throw wrongStep(r);
		}
		save.run();
		r.setReportReviewerId(reviewerId);
		r.setReportReviewerName(support.memberName(reviewerId));
		Referral saved = referrals.move(principal, actor, r, ReferralStatus.REPORT_RECEIVED, source, "Report received",
				r.getReportReviewerName() == null ? null : r.getReportReviewerName() + " was asked to review it.");
		Patient p = support.requirePatient(r.getPatientId());
		tasks.createSystemTask(principal, p.getId(), null, id, TaskService.REFERRAL_PREFIX + "review the report for " + p.getFullName(),
				"FOLLOW_UP", r.getPriority(), ReferralService.morningOf(saved.getDueOn()), reviewerId == null ? r.getAssignedUserId() : reviewerId);
		return referrals.toResponse(saved);
	}

	private Referral review(UserPrincipal principal, Referral r) {
		outgoing(r);
		allowed(r, EnumSet.of(ReferralStatus.REPORT_RECEIVED));
		return referrals.move(principal, r, ReferralStatus.COMPLETED, "STAFF", "Report reviewed and referral closed", null);
	}

	private Referral cancel(UserPrincipal principal, Referral r, ReferralAction a) {
		r.setClosedReason(required(a.reason(), "Choose the reason."));
		return referrals.move(principal, r, ReferralStatus.CANCELLED, "STAFF", "Referral cancelled: " + r.getClosedReason(), a.note());
	}

	/** Copies a referral the office won't take to another office as a new draft, and closes this one. */
	@Transactional
	public ReferralResponse resend(UserPrincipal principal, UUID id, UUID partnerId) {
		Referral old = open(principal, id);
		outgoing(old);
		allowed(old, EnumSet.of(ReferralStatus.DECLINED));
		if (partnerId == null || partnerId.equals(old.getReferralPartnerId())) {
			throw ApiException.badRequest("Choose another office.");
		}
		ReferralPartner office = support.requirePartner(partnerId);
		String from = officeName(old);
		Referral r = new Referral();
		r.setPatientId(old.getPatientId());
		r.setReferralPartnerId(partnerId);
		r.setDirection("OUTBOUND");
		r.setStatus(ReferralStatus.DRAFT);
		r.setPriority(old.getPriority());
		r.setReferringProviderName(old.getReferringProviderName());
		r.setReferringProviderNpi(old.getReferringProviderNpi());
		r.setServiceRequested(old.getServiceRequested());
		r.setReason(old.getReason());
		r.setDiagnosisCodes(old.getDiagnosisCodes());
		r.setInsurancePayer(old.getInsurancePayer());
		r.setMemberId(old.getMemberId());
		r.setReceivedOn(LocalDate.now());
		r.setAssignedUserId(old.getAssignedUserId());
		r.setAssignedName(old.getAssignedName());
		r.setCopiedFromId(old.getId());
		Referral saved = referrals.move(principal, r, ReferralStatus.DRAFT, "STAFF", "Referral to " + office.getName() + " created",
				"Copied from the referral to " + from + ".");
		documents.copy(support.orgId(), id, saved.getId());
		links.revoke(support.orgId(), id);
		old.setClosedReason("Sent to " + office.getName() + " instead");
		referrals.move(principal, old, ReferralStatus.COMPLETED, "STAFF", "Closed: sent to " + office.getName() + " instead", null);
		return referrals.toResponse(saved);
	}

	// ── incoming steps ──────────────────────────────────────────────────

	private Referral accept(UserPrincipal principal, Referral r, ReferralAction a) {
		incoming(r);
		allowed(r, EnumSet.of(ReferralStatus.RECEIVED, ReferralStatus.IN_REVIEW, ReferralStatus.NEEDS_INFO));
		r.setNeedsInfo(null);
		Referral saved = referrals.move(principal, r, ReferralStatus.INSURANCE_VERIFICATION, "STAFF", "Accepted", a.note());
		tell(principal, saved, a, "Referral accepted", "We accepted this referral. We will contact the patient to book the visit.");
		return saved;
	}

	private Referral decline(UserPrincipal principal, Referral r, ReferralAction a) {
		incoming(r);
		allowed(r, EnumSet.of(ReferralStatus.RECEIVED, ReferralStatus.IN_REVIEW, ReferralStatus.NEEDS_INFO,
				ReferralStatus.INSURANCE_VERIFICATION, ReferralStatus.AUTHORIZATION_PENDING, ReferralStatus.CONTACTING_PATIENT));
		r.setDeclineReason(required(a.reason(), "Choose the reason."));
		r.setClosedReason(r.getDeclineReason());
		Referral saved = referrals.move(principal, r, ReferralStatus.DECLINED, "STAFF", "Declined: " + r.getDeclineReason(), a.note());
		tell(principal, saved, a, "Referral not accepted", "We can't accept this referral. Reason: " + r.getDeclineReason()
				+ ". Please refer the patient to another office.");
		return saved;
	}

	private Referral askInfo(UserPrincipal principal, Referral r, ReferralAction a) {
		incoming(r);
		allowed(r, EnumSet.of(ReferralStatus.RECEIVED, ReferralStatus.IN_REVIEW, ReferralStatus.INSURANCE_VERIFICATION));
		r.setNeedsInfo(required(a.info(), "Enter what you need."));
		Referral saved = referrals.move(principal, r, ReferralStatus.NEEDS_INFO, "STAFF", "Asked for more information", r.getNeedsInfo());
		if (network.share(saved) != null) {
			return saved; // the sender sees it already
		}
		if (a.tellOffice() && byLink(a)) {
			tellByLink(principal, saved, a, "We need more information");
		} else if (a.tellOffice()) {
			String number = officeFax(saved, a);
			requireFaxLine();
			letter(principal, saved, number, "INFO_REQUEST", "We need more information", List.of("Please send us:", saved.getNeedsInfo()));
		}
		return saved;
	}

	private Referral insurance(UserPrincipal principal, Referral r, ReferralAction a) {
		incoming(r);
		allowed(r, EnumSet.of(ReferralStatus.INSURANCE_VERIFICATION, ReferralStatus.AUTHORIZATION_PENDING));
		if (!Set.of("ACTIVE", "INACTIVE", "UNCONFIRMED").contains(String.valueOf(a.insuranceStatus()))
				|| !AUTHORIZATION.contains(String.valueOf(a.authorizationStatus()))) {
			throw ApiException.badRequest("Choose the coverage and the authorization.");
		}
		r.setInsuranceStatus(a.insuranceStatus());
		Map<ReferralField, String> before = ReferralField.values(r);
		setAuthorization(r, a);
		boolean active = "ACTIVE".equals(a.insuranceStatus());
		ReferralStatus to = !active ? ReferralStatus.INSURANCE_VERIFICATION
				: WAITS_FOR_INSURER.contains(a.authorizationStatus()) ? ReferralStatus.AUTHORIZATION_PENDING : ReferralStatus.CONTACTING_PATIENT;
		String subject = "Insurance checked: " + (active ? "active" : "INACTIVE".equals(a.insuranceStatus()) ? "not active" : "could not confirm");
		referrals.saveDetails(principal, r, before);
		return referrals.move(principal, r, to, "STAFF", subject, join(authorizationLine(r), a.note()));
	}

	private static final Set<String> AUTHORIZATION = Set.of("NOT_NEEDED", "REQUESTED", "APPROVED", "DENIED");
	private static final Set<String> WAITS_FOR_INSURER = Set.of("REQUESTED", "DENIED");

	/** The authorization on its own, at any time while the referral is open. An approval also ends the wait for it. */
	private Referral authorization(UserPrincipal principal, Referral r, ReferralAction a) {
		if (!AUTHORIZATION.contains(String.valueOf(a.authorizationStatus()))) {
			throw ApiException.badRequest("Choose the authorization status.");
		}
		Map<ReferralField, String> before = ReferralField.values(r);
		setAuthorization(r, a);
		Referral saved = referrals.saveDetails(principal, r, before);
		if (r.getStatus() == ReferralStatus.AUTHORIZATION_PENDING && !r.isOutbound()) {
			return referrals.move(principal, saved, WAITS_FOR_INSURER.contains(a.authorizationStatus()) ? ReferralStatus.AUTHORIZATION_PENDING
					: ReferralStatus.CONTACTING_PATIENT, "STAFF", authorizationLine(r), a.note());
		}
		referrals.logAs(principal, ActivityType.SYSTEM, saved, authorizationLine(r), a.note());
		return saved;
	}

	private static void setAuthorization(Referral r, ReferralAction a) {
		String status = a.authorizationStatus();
		boolean again = !status.equals(r.getAuthorizationStatus());
		r.setAuthorizationStatus(status);
		if (CrmSupport.clean(a.authorizationNumber()) != null) {
			r.setAuthorizationNumber(a.authorizationNumber().trim());
		} else if (a.authorization() != null) {
			r.setAuthorizationNumber(null);
		}
		if (a.authorization() != null) {
			var d = a.authorization();
			if (d.startsOn() != null && d.expiresOn() != null && d.expiresOn().isBefore(d.startsOn())) {
				throw ApiException.badRequest("The authorization can't end before it starts.");
			}
			r.setAuthorizationRequestedOn(d.requestedOn());
			r.setAuthorizationStartsOn(d.startsOn());
			r.setAuthorizationExpiresOn(d.expiresOn());
			r.setAuthorizationVisits(d.visits());
			r.setAuthorizationVisitsUsed(d.visits() == null || d.visitsUsed() == null ? 0 : d.visitsUsed());
		}
		if ("REQUESTED".equals(status) && again && r.getAuthorizationRequestedOn() == null) {
			r.setAuthorizationRequestedOn(LocalDate.now());
		}
	}

	private static String authorizationLine(Referral r) {
		return "Authorization: " + switch (r.getAuthorizationStatus()) {
			case "REQUESTED" -> "needed, requested";
			case "APPROVED" -> "approved";
			case "DENIED" -> "denied";
			default -> "not needed";
		} + (r.getAuthorizationNumber() == null ? "" : ", " + r.getAuthorizationNumber());
	}

	private Referral noAnswer(UserPrincipal principal, Referral r) {
		incoming(r);
		allowed(r, EnumSet.of(ReferralStatus.CONTACTING_PATIENT));
		r.setCallAttempts(r.getCallAttempts() + 1);
		r.setDueOn(ReferralTimes.plus(LocalDate.now(), 1));
		referrals.logAs(principal, ActivityType.CALL_OUTBOUND, r, "Called patient: no answer", "Call " + r.getCallAttempts());
		tasks.completeReferralTasks(principal, r.getPatientId(), r.getId());
		return repository.save(r);
	}

	/** Books a real appointment when the person may use Appointments; otherwise saves the date on the referral only. */
	private Referral schedule(UserPrincipal principal, Referral r, ReferralAction a) {
		incoming(r);
		if (r.getStatus() != ReferralStatus.SCHEDULED || activeVisit(support.orgId(), r.getId()) != null) {
			allowed(r, EnumSet.of(ReferralStatus.CONTACTING_PATIENT, ReferralStatus.NO_SHOW));
		}
		if (a.appointmentAt() == null) {
			throw ApiException.badRequest("Enter the date and time.");
		}
		if (a.appointmentAt().isBefore(Instant.now().minusSeconds(3600))) {
			throw ApiException.badRequest("Choose a date and time in the future.");
		}
		String provider = CrmSupport.clean(a.providerName());
		// Without a paid plan there is no Appointments page, so the date stays on the referral
		if (RoleGuard.has(principal, "appointments") && !entitlements.forOrganization(support.orgId()).referralsOnly()) {
			appointments.create(principal, new AppointmentRequest(r.getPatientId(), null, r.getId(),
					r.getServiceRequested() == null ? "Referral visit" : r.getServiceRequested(), "NEW_PATIENT", "IN_PERSON",
					AppointmentStatus.SCHEDULED, a.appointmentAt(), 30, provider, null, null, null, null));
		} else {
			r.setAppointmentAt(a.appointmentAt());
			r.setAppointmentProvider(provider);
			referrals.move(principal, r, ReferralStatus.SCHEDULED, "STAFF", "Scheduled for " + ReferralPdf.when(a.appointmentAt(), zone(a)), a.note());
		}
		tell(principal, r, a, "Visit scheduled", "The patient's visit is booked for " + ReferralPdf.when(a.appointmentAt(), zone(a))
				+ (provider == null ? "" : " with " + provider) + ".");
		return r;
	}

	/** Seen or no-show. Also updates the linked appointment, so both pages say the same. */
	private Referral visitResult(UserPrincipal principal, Referral r, AppointmentStatus result) {
		incoming(r);
		allowed(r, EnumSet.of(ReferralStatus.SCHEDULED));
		Appointment linked = activeVisit(support.orgId(), r.getId());
		if (linked != null && RoleGuard.has(principal, "appointments")) {
			appointments.changeStatus(principal, linked.getId(), new AppointmentStatusRequest(result, null));
			return r;
		}
		return result == AppointmentStatus.COMPLETED
				? referrals.move(principal, r, ReferralStatus.SEEN, "STAFF", "Patient was seen", null)
				: referrals.move(principal, r, ReferralStatus.NO_SHOW, "STAFF", "Patient did not come", null);
	}

	/** Sends our visit report back. By fax, the referral closes when the fax is delivered, not before. */
	@Transactional
	public ReferralResponse sendReport(UserPrincipal principal, UUID id, MultipartFile file, String rawNumber, String email, boolean checked, String how) {
		Referral r = open(principal, id);
		incoming(r);
		allowed(r, EnumSet.of(ReferralStatus.SEEN));
		Fax last = faxes.findFirstByReferralIdAndPurposeOrderByCreatedAtDesc(id, "REPORT").orElse(null);
		if (last != null && Set.of("QUEUED", "SENDING").contains(last.getStatus())) {
			throw ApiException.conflict("The report is already being sent.");
		}
		if (file != null && !file.isEmpty()) {
			documents.add(support.orgId(), id, "REPORT", "Visit report", file, support.actorName(principal));
		}
		ReferralShares.Share share = network.share(r);
		if (share != null && "UTESSA".equals(how)) {
			return referrals.toResponse(reportInUtessa(principal, r, share));
		}
		if ("LINK".equals(how)) {
			return referrals.toResponse(reportByLink(principal, r, email, checked));
		}
		if (how != null && !"FAX".equals(how)) {
			return referrals.toResponse(referrals.move(principal, r, ReferralStatus.COMPLETED, "STAFF",
					"Report sent by " + otherWay(how) + " and referral closed", null));
		}
		List<byte[]> reports = documents.pdfs(support.orgId(), id, "REPORT");
		if (reports.isEmpty()) {
			throw ApiException.badRequest("Choose the report file.");
		}
		String number = faxNumber(rawNumber);
		if (!checked) {
			throw ApiException.badRequest("Please confirm the fax number.");
		}
		requireFaxLine();
		rememberFax(r, number);
		byte[] pages = pdf.withCover(letterheads.of(support.orgId()), officeName(r), number, r.getReferringProviderName(),
				reports.get(reports.size() - 1), "Report for referral " + ReferralPdf.reference(r));
		queue(principal, r, number, "REPORT", "Visit report", pages);
		referrals.logAs(principal, ActivityType.SYSTEM, r, "Report sent by fax", "To " + RingCentralService.formatPhone(number) + ". The referral closes when it is delivered.");
		return referrals.toResponse(repository.save(r));
	}

	/** Our report goes straight into the sender's referral, and ours is done. */
	private Referral reportInUtessa(UserPrincipal principal, Referral r, ReferralShares.Share share) {
		if (documents.pdfs(support.orgId(), r.getId(), "REPORT").isEmpty()) {
			throw ApiException.badRequest("Choose the report file.");
		}
		String actor = network.signature(principal);
		TenantContext.callAs(share.senderOrg(), () -> {
			Referral theirs = referrals.lock(share.senderReferral());
			if (!theirs.isOpen()) {
				throw ApiException.conflict("The sender already closed this referral. Please send the report another way.");
			}
			return report(null, actor, theirs, null, ReferralNetwork.SOURCE, () -> network.giveReport(share));
		});
		return referrals.move(principal, r, ReferralStatus.COMPLETED, "STAFF", "Report sent in Utessa and referral closed", null);
	}

	/** Our report behind the sender's secure link. The referral closes when they open it. */
	private Referral reportByLink(UserPrincipal principal, Referral r, String rawEmail, boolean checked) {
		UUID org = support.orgId();
		if (documents.pdfs(org, r.getId(), "REPORT").isEmpty()) {
			throw ApiException.badRequest("Choose the report file.");
		}
		String email = email(new ReferralAction(null, checked, null, null, "LINK", null, null, null, null, null, null, null, null, false, null, null, rawEmail, null));
		rememberEmail(r, email);
		documents.shareReport(org, r.getId());
		r.setReportSharedAt(Instant.now());
		r.setDueOn(ReferralTimes.plus(LocalDate.now(), 3));
		Link link = links.ensure(org, r.getId(), ReferralLinks.SENDER, email, officeName(r), support.actorName(principal));
		referrals.logAs(principal, ActivityType.SYSTEM, r, "Report sent by secure link", "To " + email + ". The referral closes when they open it.");
		tasks.completeReferralTasks(principal, r.getPatientId(), r.getId());
		Referral saved = repository.saveAndFlush(r);
		String practice = letterheads.of(org).name();
		links.mailNow(link, practice + " sent you a report", "The visit report for a patient you referred to " + practice + " is ready.", "Open the report");
		return saved;
	}

	// ── messages ────────────────────────────────────────────────────────

	@Transactional
	public void message(UserPrincipal principal, UUID id, String text) {
		support.require(principal, "referrals");
		Referral r = referrals.lock(id);
		if (network.message(principal, r, text)) {
			return;
		}
		Link link = links.active(support.orgId(), id);
		if (link == null) {
			throw ApiException.conflict("The office has no working secure link, so it can't read messages. Send the link first.");
		}
		messages.add(support.orgId(), id, false, support.actorName(principal), text);
		referrals.logAs(principal, ActivityType.SYSTEM, r, "Message sent to " + officeName(r), null);
		String practice = letterheads.of(support.orgId()).name();
		links.mailLater(link, "New message from " + practice, practice + " sent you a message about a referral.", "Read the message");
	}

	@Transactional
	public void messagesRead(UserPrincipal principal, UUID id) {
		support.require(principal, "referrals");
		messages.read(support.orgId(), id, false);
		network.messagesRead(support.orgId(), id);
	}

	// ── outside offices (no account; the caller checked the link and the code) ──

	/** Answers an office may give: not once it declined, sent its report, or the referral is closed. */
	static boolean canAnswer(Referral r) {
		return r.isOutbound() && r.isOpen() && !EnumSet.of(ReferralStatus.DRAFT, ReferralStatus.DECLINED, ReferralStatus.REPORT_RECEIVED)
				.contains(r.getStatus());
	}

	/** The office opened our referral: better proof than a fax delivery report. */
	void openedByOffice(Referral r, String actor, boolean joined) {
		if (r.isOutbound() && (r.getStatus() == ReferralStatus.SENT || r.getStatus() == ReferralStatus.FAX_FAILED)) {
			referrals.move(null, actor, r, ReferralStatus.DELIVERED, "OFFICE_LINK",
					joined ? "Referral opened by the office" : "The office opened the link, but has no Utessa account yet", null);
		}
	}

	void answerFromOffice(Referral r, String actor, ReferralAction a) {
		if (!canAnswer(r)) {
			throw ApiException.conflict("This referral can't be answered any more. Please call the practice.");
		}
		if (a.status() == ReferralStatus.SCHEDULED && a.appointmentAt() != null && a.appointmentAt().isBefore(Instant.now().minusSeconds(86400))) {
			throw ApiException.badRequest("Choose a date and time in the future.");
		}
		Referral saved = saveAnswer(null, actor, r, a, "OFFICE_LINK");
		if (saved.needsAttention()) {
			tasks.createSystemTask(null, r.getPatientId(), null, r.getId(), TaskService.REFERRAL_PREFIX + patientName(r) + ". " + ReferralTimes.nextStep(saved),
					"FOLLOW_UP", r.getPriority(), Instant.now(), r.getAssignedUserId());
		}
	}

	void reportFromOffice(Referral r, String actor, Link link, byte[] file, String name) {
		if (!r.isOpen() || r.getStatus() == ReferralStatus.DECLINED) {
			throw ApiException.conflict("This referral is closed. Please call the practice.");
		}
		report(null, actor, r, null, "OFFICE_LINK", () -> documents.save(r.getOrganizationId(), r.getId(), "REPORT", "Report", name, "application/pdf",
				file, actor, link.id()));
	}

	/** The office that sent the patient adds a document, usually one we asked for. */
	void documentFromOffice(Referral r, String actor, Link link, byte[] file, String name) {
		if (r.isOutbound() || !r.isOpen()) {
			throw ApiException.conflict("This referral is closed. Please call the practice.");
		}
		documents.save(r.getOrganizationId(), r.getId(), "DOCUMENT", "From the referring office", name, "application/pdf", file, actor, link.id());
		referrals.logAs(null, actor, ActivityType.SYSTEM, r, "Document added by the referring office", null);
		tasks.createSystemTask(null, r.getPatientId(), null, r.getId(), TaskService.REFERRAL_PREFIX + "new document for " + patientName(r), "FOLLOW_UP",
				r.getPriority(), Instant.now(), r.getAssignedUserId());
	}

	void messageFromOffice(Referral r, String actor, String text) {
		messages.add(r.getOrganizationId(), r.getId(), true, actor, text);
		referrals.logAs(null, actor, ActivityType.SYSTEM, r, "Message from the other office", null);
		tasks.createSystemTask(null, r.getPatientId(), null, r.getId(), "Message from " + officeName(r) + " about " + patientName(r) + ": read and answer",
				"FOLLOW_UP", r.getPriority(), Instant.now(), r.getAssignedUserId());
	}

	/** The sender opened our shared report: nothing is left to do. */
	void reportOpened(Referral r, String actor) {
		if (!r.isOutbound() && r.getStatus() == ReferralStatus.SEEN && r.getReportSharedAt() != null) {
			referrals.move(null, actor, r, ReferralStatus.COMPLETED, "OFFICE_LINK", "Report opened by the office and referral closed", null);
		}
	}

	/** The referral and its documents as one PDF, without the fax cover and reply page. */
	byte[] download(Referral r) {
		return pdf.download(letterheads.of(r.getOrganizationId()), r, support.requirePatient(r.getPatientId()), officeName(r),
				documents.pdfs(r.getOrganizationId(), r.getId(), "DOCUMENT"));
	}

	private String patientName(Referral r) {
		return support.requirePatient(r.getPatientId()).getFullName();
	}

	// ── settings and dashboard ──────────────────────────────────────────

	@Transactional(readOnly = true)
	public Times times(UserPrincipal principal) {
		support.require(principal, "referrals");
		return times.get(support.orgId());
	}

	@Transactional
	public Times saveTimes(UserPrincipal principal, TimesRequest t) {
		support.requireAdmin(principal);
		return times.save(support.orgId(), new Times(t.answerDays(), t.scheduleDays(), t.reportDays(), t.newDays()));
	}

	@Transactional(readOnly = true)
	public ReferralDashboard dashboard(UserPrincipal principal) {
		UUID org = support.orgId();
		List<ReferralResponse> all = referrals.list(principal, null, null, null, false, null);
		List<ReferralResponse> late = all.stream().filter(ReferralResponse::attention)
				.sorted(Comparator.comparing(ReferralResponse::dueOn, Comparator.nullsLast(Comparator.naturalOrder()))).toList();
		LocalDate since = LocalDate.now().minusDays(90);
		Timestamp from = Timestamp.from(since.atStartOfDay().toInstant(ZoneOffset.UTC));
		List<ReferralResponse> recent = all.stream().filter(r -> !r.receivedOn().isBefore(since) && r.status() != ReferralStatus.DRAFT
				&& (r.closedReason() == null || !ReferralReports.MISTAKES.contains(r.closedReason()))).toList();

		Set<ReferralStatus> booked = EnumSet.of(ReferralStatus.SCHEDULED, ReferralStatus.SEEN, ReferralStatus.NO_SHOW, ReferralStatus.COMPLETED);
		List<ReferralResponse> received = recent.stream().filter(r -> "INBOUND".equals(r.direction())).toList();
		long bookedCount = received.stream().filter(r -> booked.contains(r.status()) || r.appointmentAt() != null).count();

		// First booking recorded as it happened; lines written by the upgrade have no real time
		List<Double> days = jdbc.queryForList("SELECT EXTRACT(EPOCH FROM (MIN(e.created_at) - r.created_at)) / 86400.0 FROM crm_referrals r "
				+ "JOIN crm_referral_events e ON e.referral_id = r.id AND e.to_status = 'SCHEDULED' AND e.source <> 'UPGRADE' "
				+ "WHERE r.organization_id = ? AND r.created_at >= ? GROUP BY r.id, r.created_at", Double.class, org, from);
		Double average = days.isEmpty() ? null
				: Math.round(days.stream().filter(Objects::nonNull).mapToDouble(Double::doubleValue).average().orElse(0) * 10) / 10.0;

		List<ReferralResponse> sent = recent.stream().filter(r -> "OUTBOUND".equals(r.direction())).toList();
		Set<UUID> withReport = Set.copyOf(jdbc.queryForList(
				"SELECT DISTINCT referral_id FROM crm_referral_documents WHERE organization_id = ? AND kind = 'REPORT'", UUID.class, org));
		List<ReferralResponse> seen = sent.stream().filter(r -> r.status() == ReferralStatus.SEEN || withReport.contains(r.id())).toList();
		long back = seen.stream().filter(r -> withReport.contains(r.id())).count();

		List<ReasonCount> reasons = sent.stream().filter(r -> r.declineReason() != null)
				.collect(Collectors.groupingBy(ReferralResponse::declineReason, Collectors.counting()))
				.entrySet().stream().map(e -> new ReasonCount(e.getKey(), e.getValue()))
				.sorted(Comparator.comparingLong(ReasonCount::count).reversed()).toList();
		return new ReferralDashboard(late, percent(bookedCount, received.size()), received.size(), average, days.size(),
				percent(back, seen.size()), seen.size(), reasons);
	}

	private static Integer percent(long part, int whole) {
		return whole == 0 ? null : (int) Math.round(part * 100.0 / whole);
	}

	// ── internals ───────────────────────────────────────────────────────

	private Referral open(UserPrincipal principal, UUID id) {
		support.require(principal, "referrals");
		Referral r = referrals.lock(id);
		if (!r.isOpen()) {
			throw ApiException.conflict("This referral is closed.");
		}
		return r;
	}

	private static void allowed(Referral r, Set<ReferralStatus> from) {
		if (!from.contains(r.getStatus())) {
			throw wrongStep(r);
		}
	}

	private static ApiException wrongStep(Referral r) {
		return ApiException.conflict("This referral is now “" + r.getStatus().label() + "”, so this step isn't possible. Refresh the page.");
	}

	private static void outgoing(Referral r) {
		if (!r.isOutbound()) {
			throw ApiException.badRequest("This step is for outgoing referrals.");
		}
	}

	private static void incoming(Referral r) {
		if (r.isOutbound()) {
			throw ApiException.badRequest("This step is for incoming referrals.");
		}
	}

	private static String otherWay(String how) {
		String way = OTHER_WAYS.get(how == null ? "" : how);
		if (way == null) {
			throw ApiException.badRequest("Choose how it was sent.");
		}
		return way;
	}

	private void requireFaxLine() {
		if (!outbox.canSend(support.orgId())) {
			throw ApiException.conflict(entitlements.forOrganization(support.orgId()).referralsOnly()
					? "Sending faxes from Utessa needs the paid Patient Access plan."
					: "Utessa can't send faxes yet. Connect RingCentral on the Phone page first.");
		}
	}

	/** A one-page answer to the referring office, when staff ticked "Tell the office". Never includes internal notes. */
	private void tell(UserPrincipal principal, Referral r, ReferralAction a, String title, String text) {
		if (!a.tellOffice() || network.share(r) != null) {
			return;
		}
		if (byLink(a)) {
			tellByLink(principal, r, a, title);
			return;
		}
		String number = officeFax(r, a);
		requireFaxLine();
		letter(principal, r, number, "STATUS", title, List.of(text));
		referrals.logAs(principal, ActivityType.SYSTEM, r, "Status sent by fax to " + officeName(r), "To " + RingCentralService.formatPhone(number));
	}

	/** The status itself is on the secure page. The email only says that something changed. */
	private void tellByLink(UserPrincipal principal, Referral r, ReferralAction a, String title) {
		String email = email(a);
		links.requireReady();
		rememberEmail(r, email);
		Link link = links.ensure(support.orgId(), r.getId(), ReferralLinks.SENDER, email, officeName(r), support.actorName(principal));
		referrals.logAs(principal, ActivityType.SYSTEM, r, "Status shared by secure link with " + officeName(r), "To " + email);
		String practice = letterheads.of(support.orgId()).name();
		links.mailLater(link, "Update on your referral to " + practice, ("We need more information".equals(title)
				? practice + " needs more information about a patient you referred." : "There is news about a patient you referred to " + practice + "."),
				"See the update");
	}

	private static boolean byLink(ReferralAction a) {
		return "LINK".equals(a.how());
	}

	private static String email(ReferralAction a) {
		String e = CrmSupport.clean(a.email());
		if (e == null) {
			throw ApiException.badRequest("Enter the office's email.");
		}
		if (!a.numberChecked()) {
			throw ApiException.badRequest("Please confirm the email address.");
		}
		return e.toLowerCase(Locale.ROOT);
	}

	/** Like the fax number: kept on the referral, and fills an empty email on the partner. */
	private void rememberEmail(Referral r, String email) {
		r.setOfficeEmail(email);
		ReferralPartner p = partner(r);
		if (p != null && CrmSupport.clean(p.getEmail()) == null) {
			p.setEmail(email);
			partners.save(p);
		}
	}

	private void letter(UserPrincipal principal, Referral r, String number, String purpose, String title, List<String> lines) {
		byte[] file = pdf.letter(letterheads.of(support.orgId()), r, support.requirePatient(r.getPatientId()), officeName(r), number, title, lines);
		queue(principal, r, number, purpose, title, file);
	}

	private void queue(UserPrincipal principal, Referral r, String number, String purpose, String subject, byte[] file) {
		Fax f = new Fax();
		FaxOutbox.queue(f, principal.userId());
		f.setFaxNumber(number);
		f.setPartyName(CrmSupport.truncate(officeName(r), 150));
		f.setPatientId(r.getPatientId());
		f.setReferralId(r.getId());
		f.setPurpose(purpose);
		f.setSubject(subject);
		f.setDocumentType("Referral");
		f.setFileName(purpose.toLowerCase(Locale.ROOT).replace('_', '-') + "-" + ReferralPdf.reference(r) + ".pdf");
		f.setContentType("application/pdf");
		f.setFileData(file);
		f.setFileSize(file.length);
		f.setPages(pdf.pages(file));
		f.setCreatedByName(support.actorName(principal));
		faxes.save(f);
	}

	private byte[] packet(Referral r, String number, String note) {
		return pdf.referral(letterheads.of(support.orgId()), r, support.requirePatient(r.getPatientId()), officeName(r),
				number == null ? currentFax(r) : number, note, documents.pdfs(support.orgId(), r.getId(), "DOCUMENT"), links.answerAddress());
	}

	private ReferralPartner partner(Referral r) {
		return r.getReferralPartnerId() == null ? null : partners.findById(r.getReferralPartnerId()).orElse(null);
	}

	String officeName(Referral r) {
		ReferralPartner p = partner(r);
		return p != null ? p.getName() : r.getOfficeName() != null ? r.getOfficeName()
				: r.getReferringProviderName() != null ? r.getReferringProviderName() : "the other office";
	}

	private String currentFax(Referral r) {
		ReferralPartner p = partner(r);
		return r.getOfficeFax() != null ? r.getOfficeFax() : p == null ? null : p.getFax();
	}

	/** The number typed and checked just now, otherwise the one on the referral. */
	private String officeFax(Referral r, ReferralAction a) {
		if (a.numberChecked() && CrmSupport.clean(a.faxNumber()) != null) {
			String typed = faxNumber(a.faxNumber());
			rememberFax(r, typed);
			return typed;
		}
		String n = CrmSupport.clean(currentFax(r));
		if (n == null) {
			throw ApiException.badRequest("There is no fax number for this office. Add it to the referral first.");
		}
		return faxNumber(n);
	}

	/** The number staff confirmed. It also fills an empty fax number on the partner, but never replaces one. */
	private void rememberFax(Referral r, String number) {
		r.setOfficeFax(number);
		ReferralPartner p = partner(r);
		if (p != null && CrmSupport.clean(p.getFax()) == null) {
			p.setFax(number);
			partners.save(p);
		}
	}

	private static String faxNumber(String raw) {
		String n = CrmSupport.normalizePhone(raw);
		if (n == null || n.length() != 10 || RingCentralService.toE164(raw) == null) {
			throw ApiException.badRequest("Enter a 10-digit fax number.");
		}
		return raw.trim();
	}

	private static ZoneId zone(ReferralAction a) {
		try {
			return a.timeZone() == null ? ZoneId.systemDefault() : ZoneId.of(a.timeZone());
		} catch (java.time.DateTimeException ex) {
			return ZoneId.systemDefault();
		}
	}

	private static String required(String value, String message) {
		String v = CrmSupport.clean(value);
		if (v == null) {
			throw ApiException.badRequest(message);
		}
		return v;
	}

	private static String join(String a, String b) {
		return CrmSupport.clean(b) == null ? a : a + "\n" + b.trim();
	}
}
