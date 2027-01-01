package com.crm.crm_backend.crm.application;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.crm.api.dto.ActivityDtos.ActivityResponse;
import com.crm.crm_backend.crm.api.dto.PatientDtos.PatientRequest;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.PartnerRequest;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.PartnerResponse;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.ReferralRequest;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.ReferralResponse;
import com.crm.crm_backend.crm.domain.ActivityType;
import com.crm.crm_backend.crm.domain.Appointment;
import com.crm.crm_backend.crm.domain.Fax;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.domain.Priority;
import com.crm.crm_backend.crm.domain.Referral;
import com.crm.crm_backend.crm.domain.ReferralPartner;
import com.crm.crm_backend.crm.domain.ReferralStatus;
import com.crm.crm_backend.crm.infrastructure.ActivityRepository;
import com.crm.crm_backend.crm.infrastructure.FaxRepository;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.crm.infrastructure.ReferralPartnerRepository;
import com.crm.crm_backend.crm.infrastructure.ReferralRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.shared.validation.PersonNames;

/**
 * Referral partners and the referral record itself: create, edit, list and the one place that changes a
 * status ({@link #move}). The steps staff take are in {@link ReferralFlowService}.
 */
@Service
public class ReferralService {

	private final ReferralRepository repository;
	private final ReferralPartnerRepository partnerRepository;
	private final PatientRepository patientRepository;
	private final ActivityRepository activityRepository;
	private final FaxRepository faxRepository;
	private final PatientService patientService;
	private final TaskService taskService;
	private final CrmSupport support;
	private final ReferralTimes times;
	private final JdbcTemplate jdbc;
	private final ReferralLinks links;
	private final ReferralShares shares;
	private final NetworkPractices practices;
	private final ApplicationEventPublisher events;

	public ReferralService(
			ReferralRepository repository,
			ReferralPartnerRepository partnerRepository,
			PatientRepository patientRepository,
			ActivityRepository activityRepository,
			FaxRepository faxRepository,
			PatientService patientService,
			TaskService taskService,
			CrmSupport support,
			ReferralTimes times,
			JdbcTemplate jdbc,
			ReferralLinks links,
			ReferralShares shares,
			NetworkPractices practices,
			ApplicationEventPublisher events
	) {
		this.shares = shares;
		this.practices = practices;
		this.events = events;
		this.links = links;
		this.times = times;
		this.jdbc = jdbc;
		this.repository = repository;
		this.partnerRepository = partnerRepository;
		this.patientRepository = patientRepository;
		this.activityRepository = activityRepository;
		this.faxRepository = faxRepository;
		this.patientService = patientService;
		this.taskService = taskService;
		this.support = support;
	}

	/** A status changed. Published in the same transaction, for the other practice of a shared referral. */
	public record StatusMoved(UserPrincipal principal, Referral referral, ReferralStatus before, String source, String subject) {
	}

	/** Staff corrected the details. */
	public record DetailsChanged(UserPrincipal principal, Referral referral, List<ReferralField.Change> changes) {
	}

	// ── partners ────────────────────────────────────────────────────────

	@Transactional(readOnly = true)
	public List<PartnerResponse> partners(UserPrincipal principal) {
		support.requireAccess(principal); // partner pickers appear on several CRM pages
		UUID orgId = support.orgId();
		List<Referral> referrals = repository.findByOrganizationIdOrderByReceivedOnDescCreatedAtDesc(orgId);
		Map<UUID, List<Referral>> byPartner = referrals.stream()
				.filter(r -> r.getReferralPartnerId() != null)
				.collect(Collectors.groupingBy(Referral::getReferralPartnerId));
		Map<UUID, String> onUtessa = practices.verified();
		Map<UUID, Long> patientsByPartner = patientRepository.findByOrganizationIdOrderByCreatedAtDesc(orgId).stream()
				.filter(p -> p.getReferralPartnerId() != null)
				.collect(Collectors.groupingBy(Patient::getReferralPartnerId, Collectors.counting()));
		return partnerRepository.findByOrganizationIdOrderByNameAsc(orgId).stream()
				.map(p -> toPartner(p, byPartner.getOrDefault(p.getId(), List.of()), patientsByPartner.getOrDefault(p.getId(), 0L), onUtessa))
				.toList();
	}

	@Transactional
	public PartnerResponse createPartner(UserPrincipal principal, PartnerRequest request) {
		support.require(principal, "referrals");
		ReferralPartner partner = new ReferralPartner();
		applyPartner(partner, request);
		if (partner.getOwnerUserId() == null) {
			partner.setOwnerUserId(principal.userId());
			partner.setOwnerName(support.actorName(principal));
		}
		return toPartner(partnerRepository.save(partner), List.of(), 0, practices.verified());
	}

	@Transactional
	public PartnerResponse updatePartner(UserPrincipal principal, UUID id, PartnerRequest request) {
		support.require(principal, "referrals");
		ReferralPartner partner = support.requirePartner(id);
		applyPartner(partner, request);
		ReferralPartner saved = partnerRepository.save(partner);
		List<Referral> referrals = repository.findByOrganizationIdOrderByReceivedOnDescCreatedAtDesc(support.orgId())
				.stream().filter(r -> id.equals(r.getReferralPartnerId())).toList();
		long patients = patientRepository.findByOrganizationIdOrderByCreatedAtDesc(support.orgId()).stream()
				.filter(p -> id.equals(p.getReferralPartnerId())).count();
		return toPartner(saved, referrals, patients, practices.verified());
	}

	@Transactional
	public void deletePartner(UserPrincipal principal, UUID id) {
		support.requireAdmin(principal);
		partnerRepository.delete(support.requirePartner(id));
	}

	// ── referrals ───────────────────────────────────────────────────────

	@Transactional(readOnly = true)
	public List<ReferralResponse> list(
			UserPrincipal principal,
			ReferralStatus status,
			UUID partnerId,
			UUID patientId,
			boolean openOnly,
			String q
	) {
		support.require(principal, "referrals");
		UUID orgId = support.orgId();
		List<Referral> rows = patientId != null
				? repository.findByOrganizationIdAndPatientIdOrderByReceivedOnDesc(orgId, patientId)
				: repository.findByOrganizationIdOrderByReceivedOnDescCreatedAtDesc(orgId);
		Map<UUID, Patient> patients = support.patients(rows.stream().map(Referral::getPatientId).toList());
		Map<UUID, ReferralPartner> partners = support.partners();
		String needle = q == null || q.isBlank() ? null : q.trim().toLowerCase();
		return rows.stream()
				.filter(r -> status == null || r.getStatus() == status)
				.filter(r -> partnerId == null || partnerId.equals(r.getReferralPartnerId()))
				.filter(r -> !openOnly || r.isOpen())
				.filter(r -> needle == null || matches(r, patients.get(r.getPatientId()), partners.get(r.getReferralPartnerId()), needle))
				.map(r -> CrmMapper.referral(r, patients.get(r.getPatientId()), partners.get(r.getReferralPartnerId())))
				.toList();
	}

	@Transactional(readOnly = true)
	public ReferralResponse get(UserPrincipal principal, UUID id) {
		support.require(principal, "referrals");
		return toResponse(require(id));
	}

	@Transactional(readOnly = true)
	public List<ActivityResponse> timeline(UserPrincipal principal, UUID id) {
		support.require(principal, "referrals");
		Referral referral = require(id);
		Patient patient = patientRepository.findById(referral.getPatientId()).orElse(null);
		return activityRepository.findByOrganizationIdAndReferralIdOrderByOccurredAtDesc(support.orgId(), id).stream()
				.map(a -> CrmMapper.activity(a, patient))
				.toList();
	}

	@Transactional
	public ReferralResponse create(UserPrincipal principal, ReferralRequest request) {
		support.require(principal, "referrals");
		ReferralPartner partner = request.referralPartnerId() == null ? null : support.requirePartner(request.referralPartnerId());
		Fax fax = null;
		if (request.sourceFaxId() != null) {
			fax = faxRepository.findByIdAndOrganizationId(request.sourceFaxId(), support.orgId())
					.orElseThrow(() -> ApiException.notFound("Fax not found."));
			if (!"IN".equals(fax.getDirection())) {
				throw ApiException.badRequest("Only a received fax can become a referral.");
			}
			if ("SPLIT".equals(fax.getStatus()) || "NOT_NEEDED".equals(fax.getStatus())) {
				throw ApiException.conflict("This fax was split or marked as not needed. Refresh the page.");
			}
		}
		boolean outbound = "OUTBOUND".equalsIgnoreCase(request.direction());
		if (outbound && request.patientId() == null) {
			throw ApiException.badRequest("Choose the patient you are referring.");
		}
		Patient patient = resolvePatient(principal, request, partner);

		Referral referral = new Referral();
		referral.setPatientId(patient.getId());
		referral.setDirection(outbound ? "OUTBOUND" : "INBOUND");
		referral.setStatus(outbound ? ReferralStatus.DRAFT : ReferralStatus.RECEIVED);
		apply(referral, request);
		if (outbound && (referral.getServiceRequested() == null || referral.getReason() == null)) {
			throw ApiException.badRequest("Enter the service and the reason.");
		}
		if (outbound && partner == null && referral.getOfficeName() == null) {
			throw ApiException.badRequest("Choose the specialist's office.");
		}
		if (referral.getInsurancePayer() == null) {
			referral.setInsurancePayer(patient.getInsurancePayer());
		}
		// The record's member ID only belongs to the record's own insurance
		if (referral.getMemberId() == null && referral.getInsurancePayer() != null
				&& referral.getInsurancePayer().equalsIgnoreCase(CrmSupport.clean(patient.getInsurancePayer()))) {
			referral.setMemberId(patient.getInsuranceMemberId());
		}
		if (fax != null) {
			referral.setSourceFaxId(fax.getId());
			if (referral.getOfficeFax() == null && (partner == null || partner.getFax() == null)) {
				referral.setOfficeFax(fax.getFaxNumber());
			}
		}
		if (referral.getAssignedUserId() == null) {
			UUID assignee = outbound || patient.getOwnerUserId() == null ? principal.userId() : patient.getOwnerUserId();
			referral.setAssignedUserId(assignee);
			referral.setAssignedName(support.memberName(assignee));
		}
		referral.setStatusChangedAt(Instant.now());
		if (referral.getDueOn() == null) {
			referral.setDueOn(times.dueOn(referral));
		}
		Referral saved = repository.saveAndFlush(referral);
		recordEvent(principal, null, saved, null, "STAFF");
		fillPatientInsurance(principal, saved, patient);
		if (fax != null && fax.isWebForm() && !outbound) {
			links.formBecameReferral(support.orgId(), fax.getId(), saved.getId());
		}

		if (partner != null) {
			partner.setLastTouchAt(Instant.now());
			partnerRepository.save(partner);
		}
		String office = partner != null ? partner.getName() : saved.getOfficeName() != null ? saved.getOfficeName()
				: saved.getReferringProviderName() != null ? saved.getReferringProviderName() : "an outside provider";
		support.log(principal, ActivityType.SYSTEM, patient.getId(), null, saved.getId(),
				outbound ? "Referral to " + office + " created" : (fax != null ? fax.isWebForm() ? "Referral received by web form from " : "Referral received by fax from " : "Referral received from ") + office,
				saved.getServiceRequested() == null ? saved.getReason() : "Requested: " + saved.getServiceRequested());
		if (fax != null && fax.getPatientId() == null) {
			// file the fax to the referred patient (a fax already filed elsewhere, e.g. a batch with
			// several patients, keeps its first patient and is just linked)
			fax.setPatientId(patient.getId());
			fax.setDocumentType("Referral");
			fax.setStatus("FILED");
			fax.setFiledAt(Instant.now());
			fax.setFiledByName(support.actorName(principal));
			faxRepository.save(fax);
		}
		if (!outbound) {
			taskService.createSystemTask(principal, patient.getId(), null, saved.getId(),
					TaskService.REFERRAL_PREFIX + "accept or decline " + patient.getFullName(), "FOLLOW_UP",
					saved.getPriority(), morningOf(saved.getDueOn()), saved.getAssignedUserId());
		}
		return toResponse(saved);
	}

	/** Edits the details. The direction and the status only change through the steps. */
	@Transactional
	public ReferralResponse update(UserPrincipal principal, UUID id, ReferralRequest request) {
		support.require(principal, "referrals");
		Referral referral = lock(id);
		if (request.referralPartnerId() != null) {
			support.requirePartner(request.referralPartnerId());
		}
		boolean samePatient = true;
		boolean shared = shares.of(support.orgId(), id) != null;
		if (shared && !Objects.equals(request.referralPartnerId(), referral.getReferralPartnerId())) {
			throw ApiException.badRequest("This referral is shared with the other practice in Utessa, so the office can't be changed.");
		}
		if (request.patientId() != null && !request.patientId().equals(referral.getPatientId())) {
			if (shared) {
				throw ApiException.badRequest("This referral is shared with the other practice in Utessa, so the patient can't be changed. Cancel it and send a new one.");
			}
			support.requirePatient(request.patientId());
			referral.setPatientId(request.patientId());
			samePatient = false;
			// The other office must not see a different patient through a link it already has
			links.revoke(support.orgId(), id);
		}
		if (referral.isOutbound() && !Objects.equals(request.referralPartnerId(), referral.getReferralPartnerId())
				&& referral.getStatus() != ReferralStatus.DRAFT) {
			throw ApiException.badRequest("This referral was already sent. Use “Send to another specialist” instead.");
		}
		String emailBefore = referral.getOfficeEmail();
		Map<ReferralField, String> before = ReferralField.values(referral);
		apply(referral, request);
		if (emailBefore != null && !emailBefore.equalsIgnoreCase(String.valueOf(referral.getOfficeEmail()))) {
			links.revoke(support.orgId(), id);
		}
		support.log(principal, ActivityType.SYSTEM, referral.getPatientId(), null, referral.getId(), "Referral details changed", null);
		if (samePatient) { // otherwise the insurance may still be the earlier patient's
			fillPatientInsurance(principal, referral, support.requirePatient(referral.getPatientId()));
		}
		return toResponse(saveDetails(principal, referral, before));
	}

	/** Saves changed details; when the other practice has this referral in Utessa it gets the ones both share. */
	Referral saveDetails(UserPrincipal principal, Referral r, Map<ReferralField, String> before) {
		Referral saved = repository.saveAndFlush(r);
		events.publishEvent(new DetailsChanged(principal, saved, ReferralField.changes(before, saved)));
		return saved;
	}

	/** Gives the ticked referrals to one person (or nobody). */
	@Transactional
	public void changeOwner(UserPrincipal principal, List<UUID> ids, UUID userId) {
		support.require(principal, "referrals");
		String name = support.memberName(userId);
		for (UUID id : ids) {
			Referral r = lock(id);
			if (Objects.equals(r.getAssignedUserId(), userId)) {
				continue;
			}
			r.setAssignedUserId(userId);
			r.setAssignedName(name);
			repository.save(r);
			support.log(principal, ActivityType.SYSTEM, r.getPatientId(), null, r.getId(),
					name == null ? "Owner removed" : "Owner changed to " + name, null);
		}
	}

	// ── status changes ──────────────────────────────────────────────────

	/**
	 * The only place a referral's status changes. Sets the next due date, saves the time and source of the
	 * change, writes the history line and closes the automatic tasks of the step that is done.
	 */
	Referral move(UserPrincipal principal, Referral r, ReferralStatus to, String source, String subject, String note) {
		return move(principal, null, r, to, source, subject, note);
	}

	/** {@code actor}: who did it when it was not a user, e.g. "Anna Cole (Heart Center)". */
	Referral move(UserPrincipal principal, String actor, Referral r, ReferralStatus to, String source, String subject, String note) {
		ReferralStatus before = r.getStatus();
		r.setStatus(to);
		if (before != to) {
			r.setPrivateStepId(null);
			r.setPrivateStep(null);
		}
		r.setStatusChangedAt(Instant.now());
		r.setClosedAt(null);
		if (!r.isOpen()) {
			r.setClosedAt(Instant.now());
		}
		r.setDueOn(times.dueOn(r));
		if (to == ReferralStatus.SEEN && before != to && r.getAuthorizationVisits() != null) {
			r.setAuthorizationVisitsUsed(r.getAuthorizationVisitsUsed() + 1);
		}
		Referral saved = repository.saveAndFlush(r);
		recordEvent(principal, actor, saved, before, source);
		if (to == ReferralStatus.CANCELLED) {
			links.revoke(saved.getOrganizationId(), saved.getId());
		}
		String how = sourceLabel(source);
		String body = CrmSupport.clean((note == null ? "" : note + "\n") + (how == null ? "" : how));
		logAs(principal, actor, ActivityType.STATUS_CHANGE, saved, subject == null ? to.label() : subject, body);
		if (!"FAX_REPORT".equals(source)) {
			taskService.completeReferralTasks(principal, saved.getPatientId(), saved.getId());
		}
		events.publishEvent(new StatusMoved(principal, saved, before, source, subject));
		return saved;
	}

	/** History line; changes made by Utessa itself are signed "Utessa". */
	void logAs(UserPrincipal principal, ActivityType type, Referral r, String subject, String body) {
		logAs(principal, null, type, r, subject, body);
	}

	void logAs(UserPrincipal principal, String actor, ActivityType type, Referral r, String subject, String body) {
		var a = support.log(principal, type, r.getPatientId(), null, r.getId(), subject, body);
		if (principal == null) {
			a.setActorName(actor == null ? "Utessa" : actor);
			support.save(a);
		}
	}

	private void recordEvent(UserPrincipal principal, String actor, Referral r, ReferralStatus before, String source) {
		jdbc.update("INSERT INTO crm_referral_events (id, organization_id, referral_id, from_status, to_status, source, actor_user_id, actor_name) "
				+ "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", UUID.randomUUID(), r.getOrganizationId(), r.getId(), before == null ? null : before.name(),
				r.getStatus().name(), source, principal == null ? null : principal.userId(),
				principal == null ? actor == null ? "Utessa" : actor : support.actorName(principal));
	}

	static String sourceLabel(String source) {
		return switch (source == null ? "" : source) {
			case "STAFF_CALL" -> "Entered by your staff after a call";
			case "RETURNED_FAX" -> "From a returned fax";
			case "PATIENT" -> "The patient told us";
			case "FAX_REPORT" -> "Fax delivery report";
			case "OFFICE_LINK" -> "Confirmed by the other office with the secure link";
			case "NETWORK" -> "From the other practice in Utessa";
			case "APPOINTMENT" -> "Updated from the appointment";
			default -> null;
		};
	}

	/** Keeps the referral in step with its appointment: booked, moved, done, missed or cancelled. */
	public void visitChanged(UserPrincipal principal, Appointment a) {
		if (a.getReferralId() == null) {
			return;
		}
		shares.lock(a.getReferralId());
		Referral r = repository.lock(a.getReferralId(), support.orgId()).orElse(null);
		if (r == null || !r.isOpen() || BEFORE_OR_AFTER_VISIT.contains(r.getStatus())) {
			return;
		}
		switch (a.getStatus()) {
			case COMPLETED -> move(principal, r, ReferralStatus.SEEN, "APPOINTMENT", "Patient was seen", null);
			case NO_SHOW -> move(principal, r, ReferralStatus.NO_SHOW, "APPOINTMENT", "Patient did not come", null);
			case CANCELLED -> {
				if (r.getStatus() == ReferralStatus.SCHEDULED && a.getStartsAt().equals(r.getAppointmentAt())) {
					r.setAppointmentAt(null);
					r.setAppointmentProvider(null);
					move(principal, r, r.isOutbound() ? ReferralStatus.ACCEPTED : ReferralStatus.CONTACTING_PATIENT, "APPOINTMENT",
							"Visit cancelled", null);
				}
			}
			default -> {
				if (a.isActive()) {
					boolean same = r.getStatus() == ReferralStatus.SCHEDULED && a.getStartsAt().equals(r.getAppointmentAt());
					r.setAppointmentAt(a.getStartsAt());
					r.setAppointmentProvider(a.getProviderName());
					if (!same) {
						move(principal, r, ReferralStatus.SCHEDULED, "APPOINTMENT",
								"Scheduled for " + ReferralPdf.when(a.getStartsAt(), ZoneId.systemDefault()), null);
					}
				}
			}
		}
	}

	private static final java.util.Set<ReferralStatus> BEFORE_OR_AFTER_VISIT = java.util.EnumSet.of(
			ReferralStatus.DRAFT, ReferralStatus.FAX_FAILED, ReferralStatus.DECLINED, ReferralStatus.SEEN, ReferralStatus.REPORT_RECEIVED);

	static Instant morningOf(LocalDate day) {
		return (day == null ? LocalDate.now() : day).atTime(LocalTime.of(9, 0)).atZone(ZoneId.systemDefault()).toInstant();
	}

	// ── internals ───────────────────────────────────────────────────────

	/**
	 * Insurance typed on an outgoing referral also goes to the patient record, but only into what is empty there.
	 * Incoming referrals keep it on the referral until someone confirms it on the insurance card.
	 */
	private void fillPatientInsurance(UserPrincipal principal, Referral r, Patient p) {
		String payer = CrmSupport.clean(r.getInsurancePayer());
		String member = CrmSupport.clean(r.getMemberId());
		String ownPayer = CrmSupport.clean(p.getInsurancePayer());
		String ownMember = CrmSupport.clean(p.getInsuranceMemberId());
		if (!r.isOutbound() || payer == null || "SELF_PAY".equals(p.getCoverageType())
				|| (ownPayer != null && !ownPayer.equalsIgnoreCase(payer)) || (ownMember != null && !ownMember.equalsIgnoreCase(member))
				|| (ownPayer != null && (ownMember != null || member == null))) {
			return;
		}
		if (ownPayer == null) {
			p.setInsurancePayer(payer);
		}
		if (ownMember == null) {
			p.setInsuranceMemberId(member);
		}
		p.setInsuranceVerified(false);
		patientRepository.save(p);
		support.log(principal, ActivityType.SYSTEM, p.getId(), null, r.getId(), "Insurance added from the referral", payer);
	}

	private Patient resolvePatient(UserPrincipal principal, ReferralRequest request, ReferralPartner partner) {
		if (request.patientId() != null) {
			return support.requirePatient(request.patientId());
		}
		String first = PersonNames.require(request.patientFirstName(), true, "First name");
		if (CrmSupport.normalizePhone(request.patientPhone()) == null) {
			throw ApiException.badRequest("Select an existing patient, or enter the referred patient's first name and phone.");
		}
		// Re-use an existing record when the phone number already belongs to someone.
		List<Patient> existing = patientRepository.findByPhone(support.orgId(), CrmSupport.normalizePhone(request.patientPhone()));
		String lastName = PersonNames.require(request.patientLastName(), false, "Last name");
		for (Patient p : existing) {
			if (p.getFirstName() != null && p.getFirstName().equalsIgnoreCase(first)
					&& Objects.equals(lower(p.getLastName()), lower(lastName))
					// same name and phone but another birth date: a parent and child, not one person
					&& (p.getDateOfBirth() == null || request.patientDateOfBirth() == null
							|| p.getDateOfBirth().equals(request.patientDateOfBirth()))) {
				return p;
			}
		}
		PatientRequest lead = new PatientRequest(
				first, lastName, null, request.patientDateOfBirth(), null, request.patientPhone(), null,
				CrmSupport.clean(request.patientEmail()), "Mobile", null, null, true, false, false, false,
				null, null, null, null, "Referral",
				partner != null ? partner.getName() : CrmSupport.clean(request.referringProviderName()), null,
				partner == null ? null : partner.getId(), CrmSupport.clean(request.serviceRequested()),
				CrmSupport.clean(request.referredToProvider()), null, CrmSupport.clean(request.reason()),
				CrmSupport.clean(request.insurancePayer()), null, CrmSupport.clean(request.memberId()), false, null, null,
				request.priority() == null ? Priority.MEDIUM : request.priority(),
				request.assignedUserId(), null, null, null, null, null, null, null, null, null);
		return patientService.createRecord(principal, lead, true, false);
	}

	private void apply(Referral r, ReferralRequest req) {
		java.util.ArrayList<String> problems = new java.util.ArrayList<>();
		addProblem(problems, com.crm.crm_backend.shared.validation.ContactChecks.phoneError(req.officeFax(), false, "Office fax", false));
		addProblem(problems, com.crm.crm_backend.shared.validation.ContactChecks.npiError(req.referringProviderNpi(), false, "NPI"));
		addProblem(problems, com.crm.crm_backend.shared.validation.ContactChecks.icd10Error(req.diagnosisCodes(), false, "Diagnosis (ICD-10)"));
		if (!problems.isEmpty()) {
			throw ApiException.badRequest(String.join(" ", problems));
		}
		r.setReferralPartnerId(req.referralPartnerId());
		r.setOfficeName(CrmSupport.clean(req.officeName()));
		r.setOfficeFax(CrmSupport.clean(req.officeFax()));
		r.setOfficeEmail(CrmSupport.clean(req.officeEmail()));
		r.setMemberId(CrmSupport.clean(req.memberId()));
		r.setPriority(req.priority() == null ? Priority.MEDIUM : req.priority());
		r.setReferringProviderName(CrmSupport.clean(req.referringProviderName()));
		r.setReferringProviderNpi(CrmSupport.clean(req.referringProviderNpi()));
		r.setReferredToProvider(CrmSupport.clean(req.referredToProvider()));
		r.setServiceRequested(CrmSupport.clean(req.serviceRequested()));
		r.setReason(CrmSupport.clean(req.reason()));
		r.setDiagnosisCodes(CrmSupport.clean(req.diagnosisCodes()));
		r.setInsurancePayer(CrmSupport.clean(req.insurancePayer()));
		r.setAuthorizationNumber(CrmSupport.clean(req.authorizationNumber()));
		r.setAuthorizationExpiresOn(req.authorizationExpiresOn());
		r.setReceivedOn(req.receivedOn() == null ? (r.getReceivedOn() == null ? LocalDate.now() : r.getReceivedOn()) : req.receivedOn());
		if (req.dueOn() != null) {
			r.setDueOn(req.dueOn());
		}
		if (req.assignedUserId() != null || r.getId() != null) {
			r.setAssignedUserId(req.assignedUserId());
			r.setAssignedName(support.memberName(req.assignedUserId()));
		}
		r.setNotes(CrmSupport.clean(req.notes()));
	}

	private void applyPartner(ReferralPartner p, PartnerRequest r) {
		p.setName(r.name().trim());
		p.setPartnerType(r.partnerType() == null || r.partnerType().isBlank() ? "PHYSICIAN" : r.partnerType().trim());
		p.setRelationshipStatus(r.relationshipStatus() == null || r.relationshipStatus().isBlank() ? "ACTIVE" : r.relationshipStatus().trim());
		p.setNpi(CrmSupport.clean(r.npi()));
		p.setSpecialty(CrmSupport.clean(r.specialty()));
		p.setContactName(CrmSupport.clean(r.contactName()));
		p.setPhone(CrmSupport.clean(r.phone()));
		p.setFax(CrmSupport.clean(r.fax()));
		p.setEmail(CrmSupport.clean(r.email()));
		p.setStreet(CrmSupport.clean(r.street()));
		p.setCity(CrmSupport.clean(r.city()));
		p.setState(CrmSupport.clean(r.state()));
		p.setZip(CrmSupport.clean(r.zip()));
		if (r.ownerUserId() != null || p.getId() != null) {
			p.setOwnerUserId(r.ownerUserId());
			p.setOwnerName(support.memberName(r.ownerUserId()));
		}
		p.setNotes(CrmSupport.clean(r.notes()));
	}

	ReferralResponse toResponse(Referral r) {
		Patient patient = patientRepository.findById(r.getPatientId()).orElse(null);
		ReferralPartner partner = r.getReferralPartnerId() == null ? null
				: partnerRepository.findById(r.getReferralPartnerId()).orElse(null);
		return CrmMapper.referral(r, patient, partner);
	}

	Referral lock(UUID id) {
		shares.lock(id);
		return repository.lock(id, support.orgId()).orElseThrow(() -> ApiException.notFound("Referral not found."));
	}

	private Referral require(UUID id) {
		return repository.findByIdAndOrganizationId(id, support.orgId())
				.orElseThrow(() -> ApiException.notFound("Referral not found."));
	}

	private PartnerResponse toPartner(ReferralPartner p, List<Referral> referrals, long patients, Map<UUID, String> onUtessa) {
		LocalDate cutoff = LocalDate.now().minusDays(90);
		long open = referrals.stream().filter(Referral::isOpen).count();
		long recent = referrals.stream().filter(r -> !r.getReceivedOn().isBefore(cutoff)).count();
		return new PartnerResponse(
				p.getId(), p.getName(), p.getPartnerType(), p.getRelationshipStatus(), p.getNpi(), p.getSpecialty(),
				p.getContactName(), p.getPhone(), p.getFax(), p.getEmail(), p.getStreet(), p.getCity(), p.getState(),
				p.getZip(), p.getOwnerUserId(), p.getOwnerName(), p.getLastTouchAt(), p.getNotes(),
				referrals.size(), open, recent, patients, p.getCreatedAt(), p.getUpdatedAt(),
				p.getNetworkOrgId() != null && onUtessa.containsKey(p.getNetworkOrgId())
						|| p.getNpi() != null && onUtessa.containsValue(p.getNpi().trim()) && !p.getNpi().trim().equals(onUtessa.get(p.getOrganizationId()))
		);
	}

	private static boolean matches(Referral r, Patient p, ReferralPartner partner, String needle) {
		return (p != null && p.getFullName().toLowerCase().contains(needle))
				|| (partner != null && partner.getName().toLowerCase().contains(needle))
				|| (r.getOfficeName() != null && r.getOfficeName().toLowerCase().contains(needle))
				|| (r.getReferringProviderName() != null && r.getReferringProviderName().toLowerCase().contains(needle))
				|| (r.getServiceRequested() != null && r.getServiceRequested().toLowerCase().contains(needle));
	}

	private static String lower(String value) {
		return value == null ? null : value.toLowerCase();
	}

	private static void addProblem(java.util.List<String> problems, String message) {
		if (message != null && !message.isBlank()) {
			problems.add(message);
		}
	}
}
