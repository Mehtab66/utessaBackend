package com.crm.crm_backend.crm.application;

import com.crm.crm_backend.crm.api.dto.NetworkDtos.AccountBody;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.WaitingOpened;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.identity.api.dto.AuthResponse;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiFunction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import com.crm.crm_backend.crm.api.dto.OutsideDtos.AnswerBody;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.LinkPreview;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.Opened;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.OutsideMessage;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.OutsideView;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.WebReferral;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.ReferralAction;
import com.crm.crm_backend.crm.application.ReferralLinks.Link;
import com.crm.crm_backend.crm.application.ReferralLinks.Session;
import com.crm.crm_backend.crm.domain.ActivityType;
import com.crm.crm_backend.crm.domain.Fax;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.domain.Priority;
import com.crm.crm_backend.crm.domain.Referral;
import com.crm.crm_backend.crm.domain.ReferralStatus;
import com.crm.crm_backend.crm.infrastructure.FaxRepository;
import com.crm.crm_backend.identity.application.PasswordResetService;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.PreDestroy;

/**
 * What an office without Utessa can do with its secure link. Every call after the code needs the session that the
 * code started. The practice and the referral always come from that session, never from the request, so an office
 * can only ever reach its own referral. An office that got our referral makes its free Utessa account first: until
 * then it sees who sent it and for which service, never the patient.
 */
@Service
public class OutsideReferralService {

	private static final Logger log = LoggerFactory.getLogger(OutsideReferralService.class);
	private static final int MAX_FILES_PER_DAY = 20;

	private final ReferralLinks links;
	private final ReferralFlowService flow;
	private final ReferralService referrals;
	private final ReferralDocuments documents;
	private final ReferralMessages messages;
	private final PracticeLetterhead letterheads;
	private final FileGuard guard;
	private final FaxRepository faxes;
	private final CrmSupport support;
	private final AccessLog access;
	private final FreeAccounts accounts;
	private final JdbcTemplate jdbc;
	private final ObjectMapper json;
	private final TransactionTemplate tx;
	/** Answers "is there such a reference" in the background, so the reply time gives nothing away. */
	private final ExecutorService background = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "referral-reference-mail");
		t.setDaemon(true);
		return t;
	});

	public OutsideReferralService(ReferralLinks links, ReferralFlowService flow, ReferralService referrals, ReferralDocuments documents,
			ReferralMessages messages, PracticeLetterhead letterheads, FileGuard guard, FaxRepository faxes, CrmSupport support, AccessLog access,
			JdbcTemplate jdbc, ObjectMapper json, PlatformTransactionManager tm, FreeAccounts accounts) {
		this.accounts = accounts;
		this.links = links;
		this.flow = flow;
		this.referrals = referrals;
		this.documents = documents;
		this.messages = messages;
		this.letterheads = letterheads;
		this.guard = guard;
		this.faxes = faxes;
		this.support = support;
		this.access = access;
		this.jdbc = jdbc;
		this.json = json;
		this.tx = new TransactionTemplate(tm);
	}

	@PreDestroy
	void stop() {
		background.shutdown();
	}

	// ── before the code ─────────────────────────────────────────────────

	public LinkPreview preview(String token) {
		return tx.execute(s -> {
			Link l = links.byToken(token);
			var practice = letterheads.of(l.orgId());
			String state = links.isMoved(l.id()) ? "MOVED" : l.revoked() ? "CANCELLED" : l.locked() ? "LOCKED" : l.usable() ? "READY" : "EXPIRED";
			return new LinkPreview(state, practice.name(), practice.phone(), PasswordResetService.mask(l.email()), l.audience());
		});
	}

	public void sendCode(String token) {
		tx.executeWithoutResult(s -> links.sendCode(links.byToken(token)));
	}

	public Opened open(String token, String code, String name) {
		Object result = tx.execute(s -> {
			Link l = links.byToken(token);
			try {
				return links.open(l, code, name);
			} catch (ApiException ex) {
				return ex; // thrown after the commit, so the wrong try is counted
			}
		});
		if (result instanceof ApiException ex) {
			throw ex;
		}
		return opened((String) result, "with the secure link");
	}

	/** The owner of the office opens it inside Utessa. The sign-in already proved the email, so no code is asked. */
	public WaitingOpened openInside(UserPrincipal principal, UUID linkId) {
		support.require(principal, "referrals");
		if (!"OWNER".equals(principal.role())) {
			throw ApiException.forbidden("Only the practice owner can open this referral. It was sent to the owner's email.");
		}
		UUID org = support.orgId();
		String person = CrmSupport.truncate(support.actorName(principal), 100);
		record Start(String session, UUID movedTo) {
		}
		Start start = tx.execute(s -> {
			ReferralLinks.OwnLink own = links.ownLink(linkId, principal.userId(), org);
			return own.link() == null ? new Start(null, own.movedTo()) : new Start(links.openSignedIn(own.link(), person), null);
		});
		if (start.session() == null) {
			return new WaitingOpened(null, null, start.movedTo());
		}
		// The work runs as the sending practice; callAs puts our own practice back afterwards
		Opened opened = TenantContext.callAs(org, () -> opened(start.session(), "in its Utessa account"));
		return new WaitingOpened(opened.session(), opened.view(), null);
	}

	private Opened opened(String session, String how) {
		boolean joined = joined(tx.execute(s -> links.session(session)).link());
		OutsideView view = inside(session, (o, r) -> {
			if (r != null) {
				flow.openedByOffice(r, o.actor(), joined);
			}
			return view(o, r);
		}, "VIEW", joined ? "Opened the referral " + how : "Opened the secure link. No patient details shown: no Utessa account yet");
		return new Opened(session, view);
	}

	/**
	 * The reference number on a fax opens nothing by itself. When the email is the one the practice saved for this
	 * office, the secure link is sent there. The answer is always the same, so it tells nobody what exists.
	 */
	public void byReference(String rawReference, String rawEmail, String ip) {
		String ref = rawReference.replaceAll("[\\s-]", "").toLowerCase(Locale.ROOT);
		String email = rawEmail.trim().toLowerCase(Locale.ROOT);
		links.limit("reference-ip", String.valueOf(ip), 20, Duration.ofHours(1), "Too many tries. Please wait an hour, or call the practice.");
		links.limit("reference", ref, 5, Duration.ofHours(1), "Too many tries. Please wait an hour, or call the practice.");
		if (!ref.matches("[0-9a-f]{8}")) {
			throw ApiException.badRequest("The reference number has 8 letters and numbers. It is printed on the fax.");
		}
		background.execute(() -> {
			try {
				mailByReference(ref, email);
			} catch (RuntimeException ex) {
				log.warn("Secure link by reference failed: {}", ex.getMessage());
			}
		});
	}

	private void mailByReference(String ref, String email) {
		record Found(UUID id, UUID org) {
		}
		List<Found> found = jdbc.query("SELECT r.id, r.organization_id FROM crm_referrals r LEFT JOIN crm_referral_partners p ON p.id = r.referral_partner_id "
				+ "WHERE r.id BETWEEN ?::uuid AND ?::uuid AND r.direction = 'OUTBOUND' AND r.status NOT IN ('DRAFT', 'COMPLETED', 'CANCELLED') "
				+ "AND LOWER(COALESCE(r.office_email, p.email)) = ?", (rs, i) -> new Found(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)),
				ref + "-0000-0000-0000-000000000000", ref + "-ffff-ffff-ffff-ffffffffffff", email);
		for (Found f : found) {
			TenantContext.set(f.org(), null, null);
			try {
				tx.executeWithoutResult(s -> {
					Referral r = referrals.lock(f.id());
					Link link = links.ensure(f.org(), f.id(), ReferralLinks.RECEIVER, email, flow.officeName(r), null);
					String practice = letterheads.of(f.org()).name();
					links.mailLater(link, "Your link to the referral from " + practice, "You asked to answer a faxed referral online. If your office is new to Utessa, you make a free account first.", "Open the referral");
				});
			} finally {
				TenantContext.clear();
			}
		}
	}

	// ── after the code ──────────────────────────────────────────────────

	public OutsideView view(String session) {
		return inside(session, this::view, null, null);
	}

	public OutsideView answer(String session, AnswerBody a) {
		return inside(session, (o, r) -> {
			flow.answerFromOffice(referral(o, r, true), o.actor(), new ReferralAction(null, false, a.status(), null, null, a.appointmentAt(),
					a.providerName(), a.reason(), a.info(), a.note(), null, null, null, false, null, a.timeZone(), null, null));
			return view(o, r);
		}, "CHANGE", "Answered with the secure link");
	}

	public OutsideView message(String session, String text) {
		return inside(session, (o, r) -> {
			Referral mine = referral(o, r, null);
			if (!mine.isOpen()) {
				throw ApiException.conflict("This referral is closed. Please call the practice.");
			}
			links.limit("message", o.link().id().toString(), 30, Duration.ofHours(1), "Too many messages. Please call the practice.");
			flow.messageFromOffice(mine, o.actor(), text);
			return view(o, mine);
		}, "CHANGE", "Wrote a message with the secure link");
	}

	/** The specialist's report (receiver), or a document for the referral they sent us (sender). */
	public OutsideView upload(String session, MultipartFile file) {
		// Checked and rebuilt before any row is locked: a large file can take a few seconds
		Session who = tx.execute(s -> links.session(session));
		links.limit("upload", who.link().id().toString(), MAX_FILES_PER_DAY, Duration.ofHours(23), "Too many files today. Please call the practice.");
		byte[] clean = guard.fromOutside(bytes(file));
		String name = pdfName(file.getOriginalFilename());
		return inside(session, (o, r) -> {
			Referral mine = referral(o, r, null);
			if (o.link().isReceiver()) {
				flow.reportFromOffice(mine, o.actor(), o.link(), clean, name);
			} else {
				flow.documentFromOffice(mine, o.actor(), o.link(), clean, name);
			}
			return view(o, mine);
		}, "CHANGE", who.link().isReceiver() ? "Sent a report with the secure link" : "Added a document with the secure link");
	}

	public ReferralDocuments.Stored file(String session, UUID documentId) {
		return inside(session, (o, r) -> {
			Referral mine = referral(o, r, null);
			UUID org = o.link().orgId();
			var f = documents.fileForOffice(org, mine.getId(), o.link().id(), o.link().isReceiver(), documentId);
			if (!o.link().isReceiver() && documents.isSharedReport(org, mine.getId(), documentId)) {
				flow.reportOpened(mine, o.actor());
			}
			return f;
		}, "DOWNLOAD", "Opened a document with the secure link");
	}

	public byte[] download(String session) {
		return inside(session, (o, r) -> flow.download(referral(o, r, true)), "DOWNLOAD", "Downloaded the referral with the secure link");
	}

	/** An office that proved its email makes its own free account. Only offices that got a referral are offered one. */
	public AuthResponse createAccount(String session, AccountBody body) {
		Session who = tx.execute(s -> links.session(session));
		if (!who.link().isReceiver()) {
			throw ApiException.notFound("Referral not found.");
		}
		links.limit("account", who.link().email(), 5, Duration.ofHours(1), "Too many tries. Please try again in an hour.");
		AuthResponse made = accounts.create(who.link().email(), body);
		inside(session, (o, r) -> {
			referrals.logAs(null, o.actor(), ActivityType.SYSTEM, referral(o, r, true), "The office made its Utessa account", null);
			return null;
		}, "VIEW", "Made a Utessa account from the secure link");
		return made;
	}

	// ── internals ───────────────────────────────────────────────────────

	/** Runs one call as the practice behind the session, with its referral locked (null while a web form waits), then logs it. */
	private <T> T inside(String token, BiFunction<Session, Referral, T> work, String action, String detail) {
		record Done<R>(Session who, Referral r, R value) {
		}
		try {
			Done<T> done = tx.execute(s -> {
				Session o = links.session(token);
				TenantContext.set(o.link().orgId(), null, null);
				Referral r = o.link().referralId() == null ? null : referrals.lock(o.link().referralId());
				if (r != null && r.isOutbound() != o.link().isReceiver()) {
					throw ApiException.notFound("Referral not found.");
				}
				return new Done<>(o, r, work.apply(o, r));
			});
			if (action != null) {
				Link l = done.who().link();
				access.writeOutside(l.orgId(), done.who().actor(), action, done.r() == null ? "FAX" : "REFERRAL", done.r() == null ? l.faxId() : done.r().getId(),
						done.r() == null ? null : done.r().getId(), done.r() == null ? null : done.r().getPatientId(), detail);
			}
			return done.value();
		} finally {
			TenantContext.clear();
		}
	}

	/** {@code receiver} true: only for an office that got our referral. Null: either side. */
	private Referral referral(Session o, Referral r, Boolean receiver) {
		if (r == null) {
			throw ApiException.conflict("The practice has not reviewed this referral yet. Please try again later, or call them.");
		}
		if (Boolean.TRUE.equals(receiver) && !o.link().isReceiver()) {
			throw ApiException.notFound("Referral not found.");
		}
		if (!joined(o.link())) {
			throw ApiException.conflict("Create your free Utessa account first. Then you can see the referral and answer it.");
		}
		return r;
	}

	/** Only the office that got our referral has to join. Offices that sent us a patient follow it without an account. */
	private boolean joined(Link l) {
		return !l.isReceiver() || accounts.has(l.email());
	}

	private OutsideView view(Session o, Referral r) {
		var practice = letterheads.of(o.link().orgId());
		if (r == null) {
			return waitingForm(o, practice);
		}
		if (!joined(o.link())) {
			return beforeJoining(o, r, practice);
		}
		boolean receiver = o.link().isReceiver();
		UUID org = o.link().orgId();
		Patient p = support.requirePatient(r.getPatientId());
		messages.read(org, r.getId(), true);
		String status = shared(r);
		return new OutsideView(o.link().audience(), practice.name(), practice.phone(), practice.fax(), o.link().officeName(), o.person(),
				ReferralPdf.reference(r), status, words(status, r, practice.name()), r.isOpen(), ReferralFlowService.canAnswer(r), r.getPriority() == Priority.URGENT,
				r.getReceivedOn(), p.getFullName(), p.getDateOfBirth(),
				receiver ? p.getPhone() : null, receiver ? r.getInsurancePayer() : null, receiver ? r.getMemberId() : null,
				receiver ? r.getAuthorizationNumber() : null, r.getServiceRequested(), r.getReason(), r.getDiagnosisCodes(),
				r.getReferringProviderName(), r.getReferringProviderNpi(), r.getReferredToProvider(), r.getAppointmentAt(), r.getAppointmentProvider(),
				r.getStatus() == ReferralStatus.NEEDS_INFO ? r.getNeedsInfo() : null, r.getStatus() == ReferralStatus.DECLINED ? r.getDeclineReason() : null,
				documents.forOffice(org, r.getId(), o.link().id(), receiver),
				messages.list(org, r.getId()).stream().map(m -> new OutsideMessage(m.fromOffice(), m.author(), m.body(), m.createdAt())).toList(),
				receiver ? accounts.offer(o.link()) : null);
	}

	/** Enough to know what waits: no patient, reason, documents or messages. */
	private OutsideView beforeJoining(Session o, Referral r, PracticeLetterhead.Letterhead practice) {
		String status = shared(r);
		return new OutsideView(o.link().audience(), practice.name(), practice.phone(), practice.fax(), o.link().officeName(), o.person(),
				ReferralPdf.reference(r), status, words(status, r, practice.name()), r.isOpen(), false, r.getPriority() == Priority.URGENT,
				r.getReceivedOn(), null, null, null, null, null, null, r.getServiceRequested(), null, null, null, null, null, null, null, null, null,
				List.of(), List.of(), accounts.offer(o.link()));
	}

	/** A web form nobody at the practice has turned into a referral yet. */
	private OutsideView waitingForm(Session o, PracticeLetterhead.Letterhead practice) {
		Fax f = faxes.findByIdAndOrganizationId(o.link().faxId(), o.link().orgId()).orElseThrow(() -> ApiException.notFound("Referral not found."));
		boolean refused = "NOT_NEEDED".equals(f.getStatus());
		WebReferral w = null;
		try {
			w = f.getFormData() == null ? null : json.readValue(f.getFormData(), WebReferral.class);
		} catch (IOException ex) {
			log.warn("Web form {} could not be read: {}", f.getId(), ex.getClass().getSimpleName());
		}
		LocalDate sent = f.getReceivedAt() == null ? null : f.getReceivedAt().atZone(ZoneId.systemDefault()).toLocalDate();
		return new OutsideView(o.link().audience(), practice.name(), practice.phone(), practice.fax(), o.link().officeName(), o.person(),
				WebFormService.reference(f.getId()), refused ? "CLOSED" : "NEW", refused ? practice.name() + " closed this form. Please call them."
						: practice.name() + " received it and will review it.", !refused, false, w != null && w.urgent(), sent,
				w == null ? null : CrmSupport.joinName(w.patientFirstName(), w.patientLastName()), w == null ? null : w.patientDateOfBirth(), null, null, null, null,
				w == null ? null : w.serviceRequested(), w == null ? null : w.reason(), w == null ? null : w.diagnosisCodes(),
				w == null ? null : w.referringProviderName(), w == null ? null : w.referringProviderNpi(), null, null, null, null, null, List.of(), List.of(), null);
	}

	/** The status both offices share. Our inside steps (insurance, calls) show as "accepted" only. */
	private static String shared(Referral r) {
		return switch (r.getStatus()) {
			case DRAFT, SENT, DELIVERED, FAX_FAILED, RECEIVED, IN_REVIEW -> "NEW";
			case ACCEPTED, INSURANCE_VERIFICATION, AUTHORIZATION_PENDING, CONTACTING_PATIENT -> "ACCEPTED";
			case SCHEDULED -> "SCHEDULED";
			case SEEN -> r.getReportSharedAt() != null && !r.isOutbound() ? "REPORT" : "SEEN";
			case NEEDS_INFO -> "NEEDS_INFO";
			case NO_SHOW -> "NO_SHOW";
			case UNREACHABLE -> "UNREACHABLE";
			case DECLINED -> "DECLINED";
			case REPORT_RECEIVED -> "REPORT";
			case COMPLETED, CANCELLED -> "CLOSED";
		};
	}

	private static String words(String status, Referral r, String practice) {
		boolean toThem = r.isOutbound();
		return switch (status) {
			case "NEW" -> toThem ? "Waiting for your answer" : practice + " received it and will review it.";
			case "ACCEPTED" -> toThem ? "You accepted this referral" : practice + " accepted it and will contact the patient.";
			case "SCHEDULED" -> "The visit is booked";
			case "SEEN" -> toThem ? "The patient was seen. Please add your report." : "The patient was seen. The report will follow.";
			case "NEEDS_INFO" -> toThem ? "You asked for more information" : practice + " needs more information from you.";
			case "NO_SHOW" -> "The patient did not come";
			case "UNREACHABLE" -> "The patient could not be reached";
			case "DECLINED" -> toThem ? "You declined this referral" : practice + " can't accept this referral.";
			case "REPORT" -> toThem ? practice + " has your report" : "The report is ready";
			default -> "This referral is closed";
		};
	}

	static byte[] bytes(MultipartFile file) {
		try {
			return file == null ? null : file.getBytes();
		} catch (IOException ex) {
			throw ApiException.badRequest("The file could not be read.");
		}
	}

	/** Files from outside are saved as PDF, whatever they were. Folder names some browsers add are dropped. */
	static String pdfName(String original) {
		String n = CrmSupport.clean(original);
		n = n == null ? "document" : n.replaceAll("^.*[/\\\\]", "").replaceAll("[\\p{Cntrl}\"<>]", "").replaceAll("\\.[A-Za-z0-9]{1,5}$", "");
		return CrmSupport.truncate(n.isBlank() ? "document" : n, 200) + ".pdf";
	}
}
