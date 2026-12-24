package com.crm.crm_backend.crm.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.crm.api.dto.NetworkDtos.NetworkInfo;
import com.crm.crm_backend.crm.api.dto.NetworkDtos.PossibleDuplicate;
import com.crm.crm_backend.crm.api.dto.PatientDtos.PatientRequest;
import com.crm.crm_backend.crm.application.NetworkPractices.Practice;
import com.crm.crm_backend.crm.application.NetworkPractices.PracticeVerified;
import com.crm.crm_backend.crm.application.ReferralField.Change;
import com.crm.crm_backend.crm.application.ReferralService.DetailsChanged;
import com.crm.crm_backend.crm.application.ReferralService.StatusMoved;
import com.crm.crm_backend.crm.application.ReferralShares.Share;
import com.crm.crm_backend.crm.domain.ActivityType;
import com.crm.crm_backend.crm.domain.LeadStatus;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.domain.Priority;
import com.crm.crm_backend.crm.domain.Referral;
import com.crm.crm_backend.crm.domain.ReferralPartner;
import com.crm.crm_backend.crm.domain.ReferralStatus;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.crm.infrastructure.ReferralPartnerRepository;
import com.crm.crm_backend.crm.infrastructure.ReferralRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.shared.tenant.TenantContext;

/**
 * Referrals between two practices that both use Utessa. Each practice has its own private referral; a share connects
 * them. Only this class crosses from one practice to the other, always through a share, and only with:
 * <ul>
 * <li>the referral's details, its documents and messages (to the receiver)</li>
 * <li>the shared status, visit date, reason for declining, what is needed, messages and the report (to the sender)</li>
 * </ul>
 * Internal notes, step notes, owners and tasks never cross.
 */
@Service
public class ReferralNetwork {

	private static final Logger log = LoggerFactory.getLogger(ReferralNetwork.class);

	/** Marks changes that came from the other practice, so they are not sent back again. */
	static final String SOURCE = "NETWORK";

	private static final Set<ReferralStatus> INSIDE_STEPS = EnumSet.of(ReferralStatus.INSURANCE_VERIFICATION, ReferralStatus.AUTHORIZATION_PENDING,
			ReferralStatus.CONTACTING_PATIENT);
	private static final Set<ReferralStatus> WAITING_FOR_ANSWER = EnumSet.of(ReferralStatus.RECEIVED, ReferralStatus.IN_REVIEW);

	private final ReferralShares shares;
	private final NetworkPractices practices;
	private final ReferralService referrals;
	private final ReferralRepository repository;
	private final ReferralPartnerRepository partners;
	private final PatientRepository patientRepository;
	private final PatientService patients;
	private final ReferralDocuments documents;
	private final ReferralMessages messages;
	private final ReferralLinks links;
	private final TaskService tasks;
	private final CrmSupport support;
	private final AccessLog access;
	private final JdbcTemplate jdbc;
	private final TransactionTemplate tx;

	public ReferralNetwork(ReferralShares shares, NetworkPractices practices, ReferralService referrals, ReferralRepository repository,
			ReferralPartnerRepository partners, PatientRepository patientRepository, PatientService patients, ReferralDocuments documents,
			ReferralMessages messages, ReferralLinks links, TaskService tasks, CrmSupport support, AccessLog access, JdbcTemplate jdbc,
			PlatformTransactionManager tm) {
		this.tx = new TransactionTemplate(tm);
		this.shares = shares;
		this.practices = practices;
		this.referrals = referrals;
		this.repository = repository;
		this.partners = partners;
		this.patientRepository = patientRepository;
		this.patients = patients;
		this.documents = documents;
		this.messages = messages;
		this.links = links;
		this.tasks = tasks;
		this.support = support;
		this.access = access;
		this.jdbc = jdbc;
	}

	// ── reading ─────────────────────────────────────────────────────────

	/** The shared record of one of our referrals, or null. */
	public Share share(Referral r) {
		return shares.of(r.getOrganizationId(), r.getId());
	}

	/** For the referral page. Null when the office is not on Utessa. */
	public NetworkInfo info(UUID org, UUID referralId) {
		Referral r = repository.findByIdAndOrganizationId(referralId, org).orElseThrow(() -> ApiException.notFound("Referral not found."));
		Share s = shares.of(org, referralId);
		if (s != null) {
			Practice there = practices.party(s.otherOrg(org));
			boolean otherOpen = repository.findByIdAndOrganizationId(s.otherReferral(org), s.otherOrg(org)).map(Referral::isOpen).orElse(false);
			return new NetworkInfo(true, there.displayName(), there.legalName(), there.npi(), there.address(), there.verified(), there.acceptingNew(), false, null,
					s.createdAt(), s.openedAt(), s.openedBy(), reachable(s, there) && (r.isOpen() || otherOpen),
					s.checkPatient() && !s.sentBy(org) ? duplicates(org, r.getPatientId()) : List.of());
		}
		Practice there = r.isOutbound() ? practices.of(partner(r)) : null;
		if (there == null) {
			return null;
		}
		String problem = practices.isVerified(org) ? r.getStatus() == ReferralStatus.DRAFT ? practices.sendProblem(org) : null
				: "This office is on Utessa. Join the Utessa network to send it there.";
		return new NetworkInfo(false, there.displayName(), there.legalName(), there.npi(), there.address(), true, there.acceptingNew(), problem == null, problem,
				null, null, null, false, List.of());
	}

	/** The sender sees who opened it first, and when. */
	@Transactional
	public void opened(UserPrincipal principal, UUID referralId) {
		UUID org = support.orgId();
		String who = support.actorName(principal);
		if (!shares.opened(org, referralId, who)) {
			return;
		}
		Share s = shares.of(org, referralId);
		Practice here = practices.party(org);
		TenantContext.callAs(s.senderOrg(), () -> {
			repository.findByIdAndOrganizationId(s.senderReferral(), s.senderOrg()).ifPresent(r -> referrals.logAs(null, signed(who, here),
					ActivityType.SYSTEM, r, "Referral opened by " + here.displayName(), null));
			return null;
		});
	}

	// ── sending ─────────────────────────────────────────────────────────

	/** The verified practice behind an email. We don't have to join for this: the referral belongs in its list, not behind a link. */
	Practice behindEmail(String email) {
		Practice there = practices.byOwnerEmail(email);
		return there == null || there.orgId().equals(support.orgId()) || practices.party(support.orgId()).refused() ? null : there;
	}

	/** Puts our referral into the partner's own Utessa account, or sends it again after they asked for something. */
	Referral send(UserPrincipal principal, Referral r, Practice chosen, String note) {
		Share s = share(r);
		return s == null ? first(principal, r, chosen, note) : again(principal, r, s, note);
	}

	private Referral first(UserPrincipal principal, Referral r, Practice chosen, String note) {
		UUID org = support.orgId();
		Practice here = practices.party(org);
		Practice there = chosen != null ? chosen : practices.of(partner(r));
		if (there == null) {
			throw ApiException.conflict("This office is not in the Utessa network. Send the referral by secure link or fax.");
		}
		if (chosen == null && !here.verified()) {
			throw ApiException.conflict("Join the Utessa network first. An owner or admin can do it on the Referrals page.");
		}
		String actor = signed(support.actorName(principal), here);
		r.setNeedsInfo(null);
		connect(r, here, there, actor, ReferralStatus.RECEIVED);
		if (CrmSupport.clean(note) != null) {
			message(r, share(r), support.actorName(principal), note);
		}
		Referral saved = referrals.move(principal, r, ReferralStatus.DELIVERED, "STAFF", "Referral sent in Utessa to " + there.displayName(), null);
		links.noticeLater(there.orgId(), there.notifyEmail(), "New referral from " + here.displayName(), here.displayName()
				+ " sent your practice a patient referral. Sign in to accept it, decline it or ask for information.", "Open Utessa", page(share(r).receiverReferral()));
		return saved;
	}

	private Referral again(UserPrincipal principal, Referral r, Share s, String note) {
		if (r.getStatus() != ReferralStatus.NEEDS_INFO) {
			throw ApiException.conflict("This referral is already in Utessa at the other practice. Use a message for anything new.");
		}
		Practice there = active(s, s.receiverOrg());
		String who = support.actorName(principal);
		String actor = signed(who, practices.party(s.senderOrg()));
		if (CrmSupport.clean(note) != null) {
			message(r, s, who, note);
		}
		r.setNeedsInfo(null);
		Referral saved = referrals.move(principal, r, ReferralStatus.DELIVERED, "STAFF", "Answered " + there.displayName() + " in Utessa", null);
		inOther(s, s.receiverOrg(), q -> {
			if (q.getStatus() == ReferralStatus.NEEDS_INFO) {
				q.setNeedsInfo(null);
				referrals.move(null, actor, q, ReferralStatus.IN_REVIEW, SOURCE, "The sender answered your question", null);
			}
			task(q, TaskService.REFERRAL_PREFIX + "the sender answered about " + patientName(q), Instant.now());
		});
		notice(there, "An answer about a referral", practices.party(s.senderOrg()).displayName() + " answered your question about a referral.", s.receiverReferral());
		return saved;
	}

	/**
	 * Makes the receiver's own copy of the referral and the share between the two. Runs as the sending practice.
	 * {@code as}: the receiver's first status (a referral that moves from a secure link can be further along).
	 */
	private void connect(Referral r, Practice here, Practice there, String actor, ReferralStatus as) {
		ReferralPartner ours = partner(r);
		if (ours == null) {
			ours = practices.partnerFor(there);
			r.setReferralPartnerId(ours.getId());
		} else {
			practices.connectPartner(ours, there);
		}
		r.setSentHow("UTESSA");
		repository.saveAndFlush(r);
		Patient p = support.requirePatient(r.getPatientId());
		UUID share = TenantContext.callAs(there.orgId(), () -> {
			ReferralPartner sender = practices.partnerFor(here);
			Patient known = samePatient(there.orgId(), p);
			Patient patient = known != null ? known : newPatient(p, r, sender);
			Referral q = new Referral();
			q.setPatientId(patient.getId());
			q.setReferralPartnerId(sender.getId());
			q.setDirection("INBOUND");
			q.setSentHow("UTESSA");
			q.setPriority(r.getPriority());
			q.setReceivedOn(LocalDate.now());
			q.setServiceRequested(r.getServiceRequested());
			q.setReason(r.getReason());
			q.setDiagnosisCodes(r.getDiagnosisCodes());
			q.setReferringProviderName(r.getReferringProviderName());
			q.setReferringProviderNpi(r.getReferringProviderNpi());
			q.setReferredToProvider(r.getReferredToProvider());
			q.setInsurancePayer(r.getInsurancePayer() != null ? r.getInsurancePayer() : p.getInsurancePayer());
			q.setMemberId(r.getMemberId() != null ? r.getMemberId() : p.getInsuranceMemberId());
			q.setAuthorizationNumber(r.getAuthorizationNumber());
			q.setAuthorizationExpiresOn(r.getAuthorizationExpiresOn());
			q.setAppointmentAt(r.getAppointmentAt());
			q.setAppointmentProvider(r.getAppointmentProvider());
			q.setNeedsInfo(as == ReferralStatus.NEEDS_INFO ? r.getNeedsInfo() : null);
			UUID owner = support.memberNameOrNull(there.ownerUserId()) != null ? there.ownerUserId() : practiceOwner(there.orgId());
			q.setAssignedUserId(owner);
			q.setAssignedName(support.memberNameOrNull(owner));
			Referral saved = referrals.move(null, actor, q, as, SOURCE, "Referral received in Utessa from " + here.displayName(),
					saying("Requested: ", r.getServiceRequested()));
			UUID id = shares.create(here.orgId(), r.getId(), there.orgId(), saved.getId(),
					known == null && !duplicates(there.orgId(), patient.getId()).isEmpty());
			if (WAITING_FOR_ANSWER.contains(as)) {
				task(saved, TaskService.REFERRAL_PREFIX + "accept or decline " + patient.getFullName(), ReferralService.morningOf(saved.getDueOn()));
			}
			access.writeOutside(there.orgId(), actor, "CREATE", "REFERRAL", saved.getId(), saved.getId(), patient.getId(), "Sent the referral in Utessa");
			return id;
		});
		documents.give(here.orgId(), r.getId(), there.orgId(), shares.of(here.orgId(), r.getId()).receiverReferral(), share, "DOCUMENT", null);
	}

	// ── one practice changed something: tell the other ──────────────────

	@EventListener
	public void statusMoved(StatusMoved e) {
		if (SOURCE.equals(e.source())) {
			return;
		}
		Share s = share(e.referral());
		if (s == null) {
			return;
		}
		Practice here = practices.party(e.referral().getOrganizationId());
		String actor = e.principal() == null ? here.displayName() : signed(support.actorName(e.principal()), here);
		if (s.sentBy(e.referral().getOrganizationId())) {
			inOther(s, s.receiverOrg(), q -> senderMoved(e.referral(), q, here, actor));
		} else {
			inOther(s, s.senderOrg(), q -> receiverMoved(e.referral(), e.before(), e.subject(), q, here, actor));
		}
	}

	/** {@code q}: the receiver's referral. */
	private void senderMoved(Referral r, Referral q, Practice sender, String actor) {
		if (!q.isOpen()) {
			return;
		}
		if (r.getStatus() == ReferralStatus.CANCELLED) {
			boolean booked = q.getStatus() == ReferralStatus.SCHEDULED;
			q.setClosedReason("Cancelled by " + sender.displayName());
			referrals.move(null, actor, q, ReferralStatus.CANCELLED, SOURCE, "The sender cancelled the referral", saying("Reason: ", r.getClosedReason()));
			task(q, sender.displayName() + " cancelled the referral for " + patientName(q) + (booked ? ": a visit is booked, please check it" : ""), Instant.now());
			notice(practices.party(q.getOrganizationId()), "A referral was cancelled", sender.displayName() + " cancelled a referral.", q.getId());
		} else if (r.getStatus() == ReferralStatus.REPORT_RECEIVED && q.getStatus() == ReferralStatus.SEEN) {
			referrals.move(null, actor, q, ReferralStatus.COMPLETED, SOURCE, "The sender has the report, referral closed", null);
		}
	}

	/** {@code q}: the sender's referral. Steps inside the receiving practice show as "accepted" only. */
	private void receiverMoved(Referral r, ReferralStatus before, String subject, Referral q, Practice receiver, String actor) {
		if (!q.isOpen() || q.getStatus() == ReferralStatus.REPORT_RECEIVED) {
			return;
		}
		String office = receiver.displayName();
		ReferralStatus to = r.getStatus();
		if (INSIDE_STEPS.contains(to)) {
			boolean visitGone = before == ReferralStatus.SCHEDULED;
			if (q.getStatus() == ReferralStatus.ACCEPTED) {
				return;
			}
			q.setNeedsInfo(null);
			q.setAppointmentAt(null);
			q.setAppointmentProvider(null);
			referrals.move(null, actor, q, ReferralStatus.ACCEPTED, SOURCE, visitGone ? "Visit cancelled, a new date will follow" : "Accepted", null);
			return;
		}
		switch (to) {
			case SCHEDULED -> {
				q.setNeedsInfo(null);
				q.setAppointmentAt(r.getAppointmentAt());
				q.setAppointmentProvider(r.getAppointmentProvider());
				referrals.move(null, actor, q, to, SOURCE, subject, null); // the date in the receiver's own time zone
			}
			case SEEN -> referrals.move(null, actor, q, to, SOURCE, "Patient was seen", null);
			case NO_SHOW -> {
				referrals.move(null, actor, q, to, SOURCE, "Patient did not come", null);
				task(q, TaskService.REFERRAL_PREFIX + patientName(q) + " did not come to the visit", Instant.now());
			}
			case NEEDS_INFO -> {
				q.setNeedsInfo(r.getNeedsInfo());
				referrals.move(null, actor, q, to, SOURCE, "Needs information: " + r.getNeedsInfo(), null);
				task(q, TaskService.REFERRAL_PREFIX + office + " needs information about " + patientName(q), Instant.now());
				notice(practices.party(q.getOrganizationId()), office + " needs more information", office + " needs more information about a patient you referred.", q.getId());
			}
			case DECLINED, CANCELLED -> {
				String reason = to == ReferralStatus.DECLINED ? r.getDeclineReason() : r.getClosedReason();
				q.setNeedsInfo(null);
				q.setDeclineReason(reason);
				referrals.move(null, actor, q, ReferralStatus.DECLINED, SOURCE, "Declined: " + reason, null);
				task(q, TaskService.REFERRAL_PREFIX + office + " declined " + patientName(q) + ", choose another office", Instant.now());
				notice(practices.party(q.getOrganizationId()), office + " can't accept a referral", office + " declined a patient you referred. Please choose another office.",
						q.getId());
			}
			case COMPLETED -> referrals.logAs(null, actor, ActivityType.SYSTEM, q, office + " closed the referral. The report should reach you another way.", null);
			default -> {
				// Nothing the sender needs to know
			}
		}
	}

	/** The sender corrected the details after sending. The receiver gets only what changed; the old values stay in the history. */
	@EventListener
	public void detailsChanged(DetailsChanged e) {
		Share s = share(e.referral());
		if (s == null || !s.sentBy(e.referral().getOrganizationId()) || e.changes().isEmpty()) {
			return;
		}
		active(s, s.receiverOrg());
		Referral r = e.referral();
		Practice here = practices.party(s.senderOrg());
		String actor = signed(support.actorName(e.principal()), here);
		inOther(s, s.receiverOrg(), q -> {
			if (!q.isOpen()) {
				return;
			}
			for (Change c : e.changes()) {
				c.field().copy(r, q);
			}
			repository.save(q);
			referrals.logAs(null, actor, ActivityType.SYSTEM, q, "The sender changed the referral", String.join("\n", e.changes().stream()
					.map(c -> c.field().label() + ": " + (c.before() == null ? "empty" : c.before()) + " → " + (c.after() == null ? "empty" : c.after())).toList()));
			task(q, "Referral for " + patientName(q) + " was changed by " + here.displayName() + ": check the details", Instant.now());
		});
	}

	// ── documents, messages, report ─────────────────────────────────────

	/** A document added to a referral we sent goes to the receiver at once. */
	void documentAdded(UserPrincipal principal, Referral r, UUID documentId) {
		Share s = share(r);
		if (s == null || !s.sentBy(r.getOrganizationId())) {
			return;
		}
		Practice here = practices.party(s.senderOrg());
		active(s, s.receiverOrg());
		documents.give(s.senderOrg(), r.getId(), s.receiverOrg(), s.receiverReferral(), s.id(), "DOCUMENT", documentId);
		inOther(s, s.receiverOrg(), q -> {
			referrals.logAs(null, signed(support.actorName(principal), here), ActivityType.SYSTEM, q, "Document added by the sender", null);
			task(q, TaskService.REFERRAL_PREFIX + "new document for " + patientName(q), Instant.now());
		});
	}

	/** True when the referral is shared, so the message reached the other practice. */
	boolean message(UserPrincipal principal, Referral r, String text) {
		Share s = share(r);
		if (s == null) {
			return false;
		}
		UUID org = r.getOrganizationId();
		Practice there = active(s, s.otherOrg(org));
		boolean otherOpen = repository.findByIdAndOrganizationId(s.otherReferral(org), s.otherOrg(org)).map(Referral::isOpen).orElse(false);
		if (!r.isOpen() && !otherOpen) {
			throw ApiException.conflict("This referral is closed in both practices.");
		}
		message(r, s, support.actorName(principal), text);
		referrals.logAs(principal, ActivityType.SYSTEM, r, "Message sent to " + there.displayName(), null);
		Practice here = practices.party(org);
		inOther(s, there.orgId(), q -> task(q, "Message from " + here.displayName() + " about " + patientName(q) + ": read and answer", Instant.now()));
		notice(there, "New message from " + here.displayName(), here.displayName() + " sent you a message about a referral.", s.otherReferral(org));
		return true;
	}

	private void message(Referral r, Share s, String author, String text) {
		UUID org = r.getOrganizationId();
		messages.add(org, r.getId(), false, author, text);
		messages.add(s.otherOrg(org), s.otherReferral(org), true, author, text);
	}

	/** Our people read the messages: the other practice sees that. */
	void messagesRead(UUID org, UUID referralId) {
		Share s = shares.of(org, referralId);
		if (s != null) {
			messages.read(s.otherOrg(org), s.otherReferral(org), true);
		}
	}

	/** Copies our newest report to the sender. The caller then records it on the sender's referral. */
	void giveReport(Share s) {
		UUID newest = jdbc.queryForObject("SELECT id FROM crm_referral_documents WHERE organization_id = ? AND referral_id = ? AND kind = 'REPORT' "
				+ "ORDER BY created_at DESC LIMIT 1", UUID.class, s.receiverOrg(), s.receiverReferral());
		documents.give(s.receiverOrg(), s.receiverReferral(), s.senderOrg(), s.senderReferral(), s.id(), "REPORT", newest);
		notice(practices.party(s.senderOrg()), practices.party(s.receiverOrg()).displayName() + " sent you a report",
				"The report for a patient you referred is in Utessa.", s.senderReferral());
	}

	/** Asks the receiver for its report. */
	void askReport(Share s) {
		Practice here = practices.party(s.senderOrg());
		Practice there = active(s, s.receiverOrg());
		inOther(s, s.receiverOrg(), q -> {
			referrals.logAs(null, here.displayName(), ActivityType.SYSTEM, q, "The sender asked for the report", null);
			task(q, "Send the report for " + patientName(q) + " to " + here.displayName(), Instant.now());
		});
		notice(there, here.displayName() + " is waiting for your report", "You saw a patient referred by " + here.displayName()
				+ ". Please send your visit note or report.", s.receiverReferral());
	}

	/** Signs the history of the other practice, e.g. "Anna Cole (Heart Center)". */
	String signature(UserPrincipal principal) {
		return signed(support.actorName(principal), practices.party(support.orgId()));
	}

	// ── the same patient? ───────────────────────────────────────────────

	/** A record we already marked as the extra copy of another one. */
	private static final String KNOWN_DUPLICATE = "lead_status = 'LOST' AND COALESCE(lost_reason, '') LIKE 'Duplicate of %'";

	/** One existing record with the same first name, last name and birth date, and no different phone. Otherwise null. */
	private Patient samePatient(UUID org, Patient p) {
		if (p.getDateOfBirth() == null || p.getLastName() == null) {
			return null;
		}
		List<UUID> same = jdbc.queryForList("SELECT id FROM crm_patients WHERE organization_id = ? AND LOWER(TRIM(first_name)) = LOWER(?) "
				+ "AND LOWER(TRIM(last_name)) = LOWER(?) AND date_of_birth = ? AND (?::text IS NULL OR phone_normalized IS NULL OR phone_normalized = ? "
				+ "OR alt_phone_normalized = ?) AND NOT (" + KNOWN_DUPLICATE + ")", UUID.class, org, p.getFirstName().trim(), p.getLastName().trim(), p.getDateOfBirth(), p.getPhoneNormalized(),
				p.getPhoneNormalized(), p.getPhoneNormalized());
		return same.size() == 1 ? patientRepository.findById(same.get(0)).orElse(null) : null;
	}

	private Patient newPatient(Patient p, Referral r, ReferralPartner sender) {
		return patients.createRecord(null, new PatientRequest(
				p.getFirstName(), p.getLastName(), p.getPreferredName(), p.getDateOfBirth(), p.getGender(), p.getPhone(), p.getAltPhone(),
				p.getEmail(), null, p.getPreferredLanguage(), null, true, false, false, false,
				null, null, null, null, "Referral", sender.getName(), null,
				sender.getId(), r.getServiceRequested(), r.getReferredToProvider(), null, r.getReason(),
				r.getInsurancePayer() != null ? r.getInsurancePayer() : p.getInsurancePayer(), p.getInsurancePlan(),
				r.getMemberId() != null ? r.getMemberId() : p.getInsuranceMemberId(), false, null, null, r.getPriority(),
				null, null, null, null, null, null, p.getCoverageType(), p.getInsuranceGroup(), p.getPolicyHolder(), null), true, false);
	}

	private List<PossibleDuplicate> duplicates(UUID org, UUID patientId) {
		return jdbc.query("SELECT o.id, o.full_name, o.date_of_birth, o.phone FROM crm_patients p JOIN crm_patients o ON o.organization_id = p.organization_id "
				+ "AND o.id <> p.id WHERE p.id = ? AND p.organization_id = ? AND NOT (" + KNOWN_DUPLICATE.replace("lead_status", "o.lead_status").replace("lost_reason", "o.lost_reason") + ") AND ("
				+ "(LOWER(o.full_name) = LOWER(p.full_name) AND (o.date_of_birth = p.date_of_birth OR o.date_of_birth IS NULL OR p.date_of_birth IS NULL "
				+ "OR o.phone_normalized = p.phone_normalized)) "
				+ "OR (o.date_of_birth = p.date_of_birth AND (LOWER(o.last_name) = LOWER(p.last_name) OR o.phone_normalized = p.phone_normalized))) "
				+ "ORDER BY o.created_at LIMIT 3",
				(rs, i) -> new PossibleDuplicate(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, LocalDate.class), rs.getString(4)), patientId, org);
	}

	/**
	 * A person compared the new patient with the one we had. The same: the referral, its history and tasks go to the
	 * old record, and the new one is marked as a duplicate (not deleted). Different ({@code patientId} null): both stay.
	 */
	@Transactional
	public void samePatient(UserPrincipal principal, UUID id, UUID patientId) {
		support.require(principal, "referrals");
		Referral r = referrals.lock(id);
		Share s = share(r);
		if (s == null || s.sentBy(r.getOrganizationId()) || !s.checkPatient()) {
			throw ApiException.conflict("This was already checked. Refresh the page.");
		}
		shares.patientChecked(s.id());
		Patient extra = support.requirePatient(r.getPatientId());
		if (patientId == null) {
			referrals.logAs(principal, ActivityType.SYSTEM, r, "Checked: not the same person as an older record", null);
			return;
		}
		if (duplicates(r.getOrganizationId(), extra.getId()).stream().noneMatch(d -> d.id().equals(patientId))) {
			throw ApiException.badRequest("Choose one of the listed patients.");
		}
		Patient kept = support.requirePatient(patientId);
		UUID org = r.getOrganizationId();
		r.setPatientId(kept.getId());
		repository.saveAndFlush(r);
		for (String table : List.of("crm_activities", "crm_tasks", "crm_appointments", "crm_faxes")) {
			jdbc.update("UPDATE " + table + " SET patient_id = ? WHERE organization_id = ? AND referral_id = ?", kept.getId(), org, id);
		}
		extra.setLeadStatus(LeadStatus.LOST);
		extra.setLostReason("Duplicate of " + kept.getFullName());
		patientRepository.save(extra);
		referrals.logAs(principal, ActivityType.SYSTEM, r, "Same person as an older record: the referral moved there", null);
	}

	// ── secure links that can move into Utessa ──────────────────────────

	private record Waiting(UUID org, UUID referral, String email) {
	}

	/**
	 * Open referrals behind a secure link whose reader owns a checked practice, whether or not the sender joined.
	 * {@code orgId}: only those this practice sent or received; null = all.
	 */
	private List<Waiting> waitingLinks(UUID orgId) {
		return jdbc.query("SELECT l.organization_id, l.referral_id, l.email FROM crm_referral_links l WHERE l.audience = 'RECEIVER' AND l.referral_id IS NOT NULL "
				+ "AND l.revoked_at IS NULL AND l.locked_at IS NULL AND NOT EXISTS (SELECT 1 FROM network_practices x WHERE x.organization_id = l.organization_id "
				+ "AND x.status = 'REJECTED') AND EXISTS (SELECT 1 FROM memberships m JOIN users u ON u.id = m.user_id JOIN network_practices n "
				+ "ON n.organization_id = m.organization_id AND n.status = 'VERIFIED' WHERE m.role = 'OWNER' AND u.email_verified AND LOWER(u.email) = LOWER(l.email) "
				+ "AND m.organization_id <> l.organization_id AND (?::uuid IS NULL OR ?::uuid IN (m.organization_id, l.organization_id))) ORDER BY l.created_at",
				(rs, i) -> new Waiting(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3)), orgId, orgId);
	}

	private void moveIn(Waiting w) {
		Practice there = practices.byOwnerEmail(w.email());
		if (there != null && !there.orgId().equals(w.org())) {
			TenantContext.callAs(w.org(), () -> {
				moveIn(w.referral(), practices.party(w.org()), there);
				return null;
			});
		}
	}

	/** A practice was verified: open referrals that wait behind a secure link go into the account of the office that got them. */
	@EventListener
	public void practiceVerified(PracticeVerified e) {
		waitingLinks(e.orgId()).forEach(this::moveIn);
	}

	/** Referrals that waited for their sender to join, from before that stopped being needed. One bad one doesn't stop the others. */
	@EventListener(ApplicationReadyEvent.class)
	public void moveInLeftovers() {
		for (Waiting w : waitingLinks(null)) {
			try {
				tx.executeWithoutResult(s -> moveIn(w));
			} catch (RuntimeException ex) {
				log.warn("Referral {} could not move into the receiver's account: {}", w.referral(), ex.getMessage());
			}
		}
	}

	/** Runs as the sending practice. Keeps the status, messages and files the two offices already exchanged. */
	private void moveIn(UUID referralId, Practice here, Practice there) {
		Referral r = referrals.lock(referralId);
		if (!r.isOutbound() || !r.isOpen() || share(r) != null) {
			return;
		}
		ReferralStatus as = switch (r.getStatus()) {
			case SENT, DELIVERED, FAX_FAILED -> ReferralStatus.RECEIVED;
			case ACCEPTED -> ReferralStatus.INSURANCE_VERIFICATION;
			case UNREACHABLE -> ReferralStatus.CONTACTING_PATIENT;
			case NEEDS_INFO, SCHEDULED, SEEN, NO_SHOW -> r.getStatus();
			default -> null;
		};
		if (as == null) {
			return;
		}
		connect(r, here, there, here.displayName(), as);
		Share s = share(r);
		messages.give(r.getOrganizationId(), r.getId(), s.receiverOrg(), s.receiverReferral());
		links.moved(r.getOrganizationId(), r.getId());
		if (r.getStatus() == ReferralStatus.SENT || r.getStatus() == ReferralStatus.FAX_FAILED) {
			referrals.move(null, "Utessa", r, ReferralStatus.DELIVERED, SOURCE, "Now in " + there.displayName() + "'s own Utessa account", null);
		} else {
			referrals.logAs(null, ActivityType.SYSTEM, r, "Now in " + there.displayName() + "'s own Utessa account", null);
		}
		log.info("Referral {} moved from a secure link into practice {}", referralId, there.orgId());
	}

	// ── internals ───────────────────────────────────────────────────────

	private interface Work {
		void on(Referral other);
	}

	/** Runs {@code work} on the other practice's referral, inside that practice. */
	private void inOther(Share s, UUID otherOrg, Work work) {
		Supplier<Void> run = () -> {
			work.on(referrals.lock(otherOrg.equals(s.senderOrg()) ? s.senderReferral() : s.receiverReferral()));
			return null;
		};
		TenantContext.callAs(otherOrg, run);
	}

	/** Patients go only to a practice Utessa checked. Answers go back to the sender of its own referral, joined or not, unless Utessa refused it. */
	private static boolean reachable(Share s, Practice p) {
		return s.sentBy(p.orgId()) ? !p.refused() : p.verified();
	}

	private Practice active(Share s, UUID orgId) {
		Practice p = practices.party(orgId);
		if (!reachable(s, p)) {
			throw ApiException.conflict(p.displayName() + " can't receive anything in Utessa right now. Please call them.");
		}
		return p;
	}

	private void task(Referral r, String title, Instant due) {
		tasks.createSystemTask(null, r.getPatientId(), null, r.getId(), title, "FOLLOW_UP", r.getPriority() == null ? Priority.MEDIUM : r.getPriority(), due,
				r.getAssignedUserId());
	}

	/** An email that says something happened, never about whom. */
	private void notice(Practice to, String subject, String text, UUID referralId) {
		if (to != null) {
			links.noticeLater(to.orgId(), to.notifyEmail(), subject, text, "Open Utessa", page(referralId));
		}
	}

	private static String page(UUID referralId) {
		return "/app/crm/referrals/" + referralId;
	}

	private String patientName(Referral r) {
		return support.requirePatient(r.getPatientId()).getFullName();
	}

	private ReferralPartner partner(Referral r) {
		return r.getReferralPartnerId() == null ? null : partners.findById(r.getReferralPartnerId()).orElse(null);
	}

	private UUID practiceOwner(UUID org) {
		return jdbc.queryForList("SELECT user_id FROM memberships WHERE organization_id = ? AND role = 'OWNER' ORDER BY created_at LIMIT 1", UUID.class, org)
				.stream().findFirst().orElse(null);
	}

	private static String signed(String who, Practice p) {
		return CrmSupport.truncate(Objects.requireNonNullElse(who, "Utessa") + " (" + p.displayName() + ")", 150);
	}

	private static String saying(String label, String value) {
		return CrmSupport.clean(value) == null ? null : label + value.trim();
	}
}
