package com.crm.crm_backend.crm.application;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.crm.api.dto.AppointmentDtos.AppointmentRequest;
import com.crm.crm_backend.crm.api.dto.AppointmentDtos.AppointmentResponse;
import com.crm.crm_backend.crm.api.dto.AppointmentDtos.AppointmentStatusRequest;
import com.crm.crm_backend.crm.api.dto.AppointmentDtos.BillingCheckRequest;
import com.crm.crm_backend.crm.domain.ActivityType;
import com.crm.crm_backend.crm.domain.Appointment;
import com.crm.crm_backend.crm.domain.AppointmentStatus;
import com.crm.crm_backend.crm.domain.LeadStatus;
import com.crm.crm_backend.crm.domain.OpportunityStage;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.domain.Priority;
import com.crm.crm_backend.crm.domain.Recall;
import com.crm.crm_backend.crm.domain.Referral;
import com.crm.crm_backend.crm.infrastructure.AppointmentRepository;
import com.crm.crm_backend.crm.infrastructure.RecallRepository;
import com.crm.crm_backend.crm.infrastructure.ReferralRepository;
import com.crm.crm_backend.operations.application.BillingCheck;
import com.crm.crm_backend.operations.application.OpsSupport;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Appointments and meetings booked from the CRM. Booking / completing a visit advances the
 * lead, the linked opportunity and the linked referral; no-shows and cancellations create
 * recovery follow-ups automatically.
 */
@Service
public class AppointmentService {

	private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("EEE MMM d, h:mm a");
	private static final DateTimeFormatter WHEN_WITH_YEAR = DateTimeFormatter.ofPattern("EEE MMM d, yyyy, h:mm a");

	private final AppointmentRepository repository;
	private final RecallRepository recallRepository;
	private final PatientService patientService;
	private final OpportunityService opportunityService;
	private final ReferralService referralService;
	private final TaskService taskService;
	private final IntegrationService integrationService;
	private final CrmSupport support;
	private final ReferralRepository referrals;
	private final BillingCheck billing;

	public AppointmentService(
			AppointmentRepository repository,
			RecallRepository recallRepository,
			PatientService patientService,
			OpportunityService opportunityService,
			ReferralService referralService,
			TaskService taskService,
			IntegrationService integrationService,
			CrmSupport support,
			ReferralRepository referrals,
			BillingCheck billing
	) {
		this.referrals = referrals;
		this.billing = billing;
		this.repository = repository;
		this.recallRepository = recallRepository;
		this.patientService = patientService;
		this.opportunityService = opportunityService;
		this.referralService = referralService;
		this.taskService = taskService;
		this.integrationService = integrationService;
		this.support = support;
	}

	@Transactional(readOnly = true)
	public List<AppointmentResponse> list(
			UserPrincipal principal,
			Instant from,
			Instant to,
			AppointmentStatus status,
			UUID patientId,
			String provider
	) {
		support.require(principal, "appointments");
		UUID orgId = support.orgId();
		List<Appointment> rows;
		if (patientId != null) {
			rows = repository.findByOrganizationIdAndPatientIdOrderByStartsAtDesc(orgId, patientId);
		} else if (from != null && to != null) {
			rows = repository.findByOrganizationIdAndStartsAtBetweenOrderByStartsAtAsc(orgId, from, to);
		} else {
			rows = repository.findByOrganizationIdOrderByStartsAtAsc(orgId);
		}
		String providerNeedle = provider == null || provider.isBlank() ? null : provider.trim().toLowerCase();
		List<Appointment> filtered = rows.stream()
				.filter(a -> status == null || a.getStatus() == status)
				.filter(a -> from == null || patientId != null || !a.getStartsAt().isBefore(from))
				.filter(a -> to == null || patientId != null || a.getStartsAt().isBefore(to))
				.filter(a -> providerNeedle == null
						|| (a.getProviderName() != null && a.getProviderName().toLowerCase().contains(providerNeedle)))
				.toList();
		Map<UUID, Patient> patients = support.patients(filtered.stream().map(Appointment::getPatientId).toList());
		return filtered.stream().map(a -> CrmMapper.appointment(a, patients.get(a.getPatientId()))).toList();
	}

	@Transactional
	public AppointmentResponse create(UserPrincipal principal, AppointmentRequest request) {
		support.require(principal, "appointments");
		Patient patient = support.requirePatient(request.patientId());
		Appointment a = new Appointment();
		apply(a, request, patient);
		if (a.getAssignedUserId() == null) {
			a.setAssignedUserId(principal.userId());
			a.setAssignedName(support.actorName(principal));
		}
		checkPatientDuplicate(a, patient);
		checkConflict(a);
		if (integrationService.syncEhrAppointments()) {
			a.setEhrSyncStatus(IntegrationService.SYNC_PENDING);
		}
		Appointment saved = repository.save(a);
		support.log(principal, ActivityType.MEETING, patient.getId(), saved.getOpportunityId(), saved.getReferralId(),
				"Appointment booked: " + saved.getTitle(),
				describe(saved));
		logNotInNetwork(principal, saved, patient);
		afterBooked(principal, saved, patient);
		return CrmMapper.appointment(saved, patient);
	}

	@Transactional
	public AppointmentResponse update(UserPrincipal principal, UUID id, AppointmentRequest request) {
		support.require(principal, "appointments");
		Appointment a = require(id);
		Patient patient = support.requirePatient(request.patientId());
		Instant previousStart = a.getStartsAt();
		AppointmentStatus previousStatus = a.getStatus();
		String previousProvider = a.getProviderName();
		apply(a, request, patient);
		checkPatientDuplicate(a, patient);
		checkConflict(a);
		if (!previousStart.equals(a.getStartsAt())) {
			a.setReminderNote(null);
		}
		Appointment saved = repository.save(a);
		if (!previousStart.equals(saved.getStartsAt())) {
			support.log(principal, ActivityType.MEETING, patient.getId(), saved.getOpportunityId(), saved.getReferralId(),
					"Appointment rescheduled: " + saved.getTitle(),
					"From " + format(previousStart) + " to " + format(saved.getStartsAt()));
			referralService.visitChanged(principal, saved);
		}
		if (!java.util.Objects.equals(previousProvider, saved.getProviderName())) {
			logNotInNetwork(principal, saved, patient);
		}
		if (previousStatus != saved.getStatus()) {
			afterStatusChange(principal, saved, patient, previousStatus);
		}
		return CrmMapper.appointment(saved, patient);
	}

	@Transactional
	public AppointmentResponse changeStatus(UserPrincipal principal, UUID id, AppointmentStatusRequest request) {
		support.require(principal, "appointments");
		Appointment a = require(id);
		Patient patient = support.requirePatient(a.getPatientId());
		AppointmentStatus previous = a.getStatus();
		if (previous == request.status()) {
			return CrmMapper.appointment(a, patient);
		}
		a.setStatus(request.status());
		if (request.status() == AppointmentStatus.CANCELLED || request.status() == AppointmentStatus.NO_SHOW) {
			a.setCancelReason(CrmSupport.clean(request.reason()));
		}
		Appointment saved = repository.save(a);
		afterStatusChange(principal, saved, patient, previous);
		return CrmMapper.appointment(saved, patient);
	}

	@Transactional
	public void delete(UserPrincipal principal, UUID id) {
		support.require(principal, "appointments");
		repository.delete(require(id));
	}

	// ── Can we bill this visit? ─────────────────────────────────────────

	@Transactional(readOnly = true)
	public List<String> payerNames(UserPrincipal principal) {
		support.requireAccess(principal);
		return billing.payerNames(support.orgId());
	}

	@Transactional(readOnly = true)
	public BillingCheck.Answer billingCheck(UserPrincipal principal, BillingCheckRequest r) {
		RoleGuard.requireAny(principal, "appointments", "calls", "recalls", "referrals");
		Patient patient = r.patientId() == null ? null : support.requirePatient(r.patientId());
		Referral referral = r.referralId() == null ? null : referrals.findByIdAndOrganizationId(r.referralId(), support.orgId())
				.filter(x -> patient != null && x.getPatientId().equals(patient.getId())).orElse(null);
		Appointment saved = r.appointmentId() == null ? null : repository.findByIdAndOrganizationId(r.appointmentId(), support.orgId()).orElse(null);
		String provider = CrmSupport.clean(r.providerName());
		UUID providerId = saved != null && provider != null && provider.equalsIgnoreCase(saved.getProviderName()) ? saved.getProviderId() : null;
		return check(providerId, provider, r.appointmentType(), patient, patient == null ? r.insurancePayer() : null, referral, r.visitOn(), r.location(),
				RoleGuard.has(principal, OpsSupport.CREDS));
	}

	/** The same check for the coming visits of a list. */
	@Transactional(readOnly = true)
	public BillingCheck.VisitChecks billingChecks(UserPrincipal principal, Instant from, Instant to, String tz) {
		support.require(principal, "appointments");
		return billing.visits(support.orgId(), from, to, OpsSupport.zone(tz));
	}

	private BillingCheck.Answer check(UUID providerId, String provider, String type, Patient patient, String typed, Referral referral, LocalDate day,
			String location, boolean details) {
		String insurance = typed;
		String plan = null;
		if (patient != null && !"SELF_PAY".equals(patient.getCoverageType())) {
			insurance = CrmSupport.clean(patient.getInsurancePayer());
			plan = patient.getInsurancePlan();
			if (insurance == null && referral != null) {
				insurance = referral.getInsurancePayer();
			}
		}
		if ("CALLBACK".equals(type) || "MEETING".equals(type)) {
			insurance = null; // nothing to bill
		}
		return billing.check(support.orgId(), new BillingCheck.Ask(providerId, provider, insurance, plan, day, location), details);
	}

	/** Staff may book anyway. The timeline keeps who did, in the words they saw. */
	private void logNotInNetwork(UserPrincipal principal, Appointment a, Patient patient) {
		if (!a.isActive() || a.getProviderName() == null) {
			return;
		}
		Referral referral = a.getReferralId() == null ? null : referrals.findByIdAndOrganizationId(a.getReferralId(), support.orgId()).orElse(null);
		BillingCheck.Answer answer = check(a.getProviderId(), a.getProviderName(), a.getAppointmentType(), patient, null, referral,
				LocalDate.ofInstant(a.getStartsAt(), ZoneId.systemDefault()), a.getLocation(), false);
		if (answer.level() == BillingCheck.Level.RED) {
			support.log(principal, ActivityType.SYSTEM, patient.getId(), a.getOpportunityId(), a.getReferralId(), "Booked with a provider who is not in network",
					answer.message());
		}
	}

	// ── automation ──────────────────────────────────────────────────────

	private void afterBooked(UserPrincipal principal, Appointment a, Patient patient) {
		patientService.advanceForAppointment(principal, patient, LeadStatus.APPOINTMENT_SCHEDULED);
		opportunityService.advance(principal, a.getOpportunityId(), OpportunityStage.CONSULT_SCHEDULED);
		referralService.visitChanged(principal, a);
	}

	private void afterStatusChange(UserPrincipal principal, Appointment a, Patient patient, AppointmentStatus previous) {
		String reason = a.getCancelReason() == null ? null : "Reason: " + a.getCancelReason();
		support.log(principal, ActivityType.STATUS_CHANGE, patient.getId(), a.getOpportunityId(), a.getReferralId(),
				a.getTitle() + ": " + CrmSupport.humanize(previous) + " → " + CrmSupport.humanize(a.getStatus()), reason);
		referralService.visitChanged(principal, a);
		switch (a.getStatus()) {
			case COMPLETED, CHECKED_IN -> {
				patientService.advanceForAppointment(principal, patient, LeadStatus.SHOWED);
				if (a.getStatus() == AppointmentStatus.COMPLETED) {
					opportunityService.advance(principal, a.getOpportunityId(), OpportunityStage.CONSULT_COMPLETED);
				}
			}
			case NO_SHOW, CANCELLED -> addToRecallList(principal, a, patient);
			default -> {
			}
		}
	}

	/** Missed and cancelled visits go onto the recall call list (once per visit). */
	private void addToRecallList(UserPrincipal principal, Appointment a, Patient patient) {
		if (recallRepository.findByOrganizationIdAndAppointmentId(support.orgId(), a.getId()).isPresent()) {
			return;
		}
		Recall recall = new Recall();
		recall.setPatientId(patient.getId());
		recall.setAppointmentId(a.getId());
		recall.setMissedAt(a.getStartsAt());
		recall.setMissType(a.getStatus() == AppointmentStatus.NO_SHOW ? "NO_SHOW" : "CANCELLED");
		recall.setVisitType(typeLabel(a.getAppointmentType()));
		recall.setProviderName(a.getProviderName());
		recall.setSource("UTESSA");
		recall.setNextAttemptOn(LocalDate.now(ZoneId.systemDefault()));
		recall.setNotes(a.getCancelReason());
		recallRepository.save(recall);
		support.log(principal, ActivityType.SYSTEM, patient.getId(), a.getOpportunityId(), a.getReferralId(),
				"Added to the no-shows & cancellations call list", null);
	}

	/**
	 * One patient can't hold two active appointments at overlapping times — booking the same
	 * slot twice (e.g. from the header "Schedule" and the Appointments tab) is refused with a
	 * pointer to the existing booking instead of silently creating a duplicate.
	 */
	private void checkPatientDuplicate(Appointment a, Patient patient) {
		if (!a.isActive() || a.getStartsAt() == null) {
			return;
		}
		Instant start = a.getStartsAt();
		Instant end = start.plusSeconds(Math.max(1, a.getDurationMinutes()) * 60L);
		for (Appointment other : repository.findByOrganizationIdAndPatientIdOrderByStartsAtDesc(support.orgId(), patient.getId())) {
			if (java.util.Objects.equals(other.getId(), a.getId()) || !other.isActive() || other.getStartsAt() == null) {
				continue;
			}
			Instant otherEnd = other.getStartsAt().plusSeconds(Math.max(1, other.getDurationMinutes()) * 60L);
			if (other.getStartsAt().isBefore(end) && otherEnd.isAfter(start)) {
				throw ApiException.conflict(patient.getFullName() + " already has \"" + other.getTitle() + "\" booked at "
						+ format(other.getStartsAt()) + ". Open that appointment to change it instead of booking it again.");
			}
		}
	}

	private void checkConflict(Appointment a) {
		if (a.getProviderName() == null || !a.isActive()) {
			return;
		}
		Instant start = a.getStartsAt();
		Instant end = start.plusSeconds(a.getDurationMinutes() * 60L);
		List<Appointment> sameWindow = repository.findByOrganizationIdAndStartsAtBetweenOrderByStartsAtAsc(
				support.orgId(), start.minusSeconds(12 * 3600L), end);
		for (Appointment other : sameWindow) {
			if (other.getId().equals(a.getId()) || !other.isActive() || other.getProviderName() == null
					|| !(other.getProviderName().equalsIgnoreCase(a.getProviderName())
							|| a.getProviderId() != null && a.getProviderId().equals(other.getProviderId()))) {
				continue;
			}
			Instant otherEnd = other.getStartsAt().plusSeconds(other.getDurationMinutes() * 60L);
			if (other.getStartsAt().isBefore(end) && otherEnd.isAfter(start)) {
				throw ApiException.conflict(other.getProviderName() + " is already booked at " + format(other.getStartsAt())
						+ " (" + other.getTitle() + "). Pick another time or provider.");
			}
		}
	}

	private void apply(Appointment a, AppointmentRequest r, Patient patient) {
		a.setPatientId(patient.getId());
		a.setOpportunityId(r.opportunityId());
		a.setReferralId(r.referralId());
		String type = r.appointmentType() == null || r.appointmentType().isBlank() ? "NEW_PATIENT" : r.appointmentType().trim();
		a.setAppointmentType(type);
		String title = CrmSupport.clean(r.title());
		a.setTitle(title != null ? title : typeLabel(type) + " · " + patient.getFullName());
		a.setMode(r.mode() == null || r.mode().isBlank() ? "IN_PERSON" : r.mode().trim());
		a.setStatus(r.status() == null ? AppointmentStatus.SCHEDULED : r.status());
		int duration = r.durationMinutes() == null ? 30 : r.durationMinutes();
		if (duration < 5) {
			throw ApiException.badRequest("Duration must be at least 5 minutes.");
		}
		if (duration > 600) {
			throw ApiException.badRequest("Duration cannot be more than 600 minutes.");
		}
		if (r.startsAt() != null && r.startsAt().isBefore(Instant.now())
				&& a.getStatus() == AppointmentStatus.SCHEDULED) {
			throw ApiException.badRequest("A scheduled appointment cannot be in the past. Use Completed or No-show for a past visit.");
		}
		a.setStartsAt(r.startsAt());
		a.setDurationMinutes(duration);
		String provider = CrmSupport.clean(r.providerName());
		// The same name keeps its provider, also after that provider was renamed
		if (a.getProviderId() == null || provider == null || !provider.equalsIgnoreCase(a.getProviderName())) {
			a.setProviderId(billing.providerId(support.orgId(), provider));
		}
		a.setProviderName(provider);
		a.setLocation(CrmSupport.clean(r.location()));
		if (r.assignedUserId() != null || a.getId() != null) {
			a.setAssignedUserId(r.assignedUserId());
			a.setAssignedName(support.memberName(r.assignedUserId()));
		}
		a.setCancelReason(CrmSupport.clean(r.cancelReason()));
		a.setNotes(CrmSupport.clean(r.notes()));
	}

	private Appointment require(UUID id) {
		return repository.findByIdAndOrganizationId(id, support.orgId())
				.orElseThrow(() -> ApiException.notFound("Appointment not found."));
	}

	private static String describe(Appointment a) {
		StringBuilder sb = new StringBuilder(format(a.getStartsAt())).append(" · ").append(a.getDurationMinutes()).append(" min");
		if (a.getProviderName() != null) {
			sb.append(" · with ").append(a.getProviderName());
		}
		if (a.getLocation() != null) {
			sb.append(" · ").append(a.getLocation());
		}
		return sb.toString();
	}

	private static String format(Instant instant) {
		var zoned = instant.atZone(ZoneId.systemDefault());
		return (zoned.getYear() == LocalDate.now(ZoneId.systemDefault()).getYear() ? WHEN : WHEN_WITH_YEAR).format(zoned);
	}

	static String typeLabel(String type) {
		return switch (type) {
			case "NEW_PATIENT" -> "New patient visit";
			case "CONSULTATION" -> "Consultation";
			case "FOLLOW_UP" -> "Follow-up visit";
			case "TELEHEALTH" -> "Telehealth visit";
			case "CALLBACK" -> "Scheduled callback";
			case "MEETING" -> "Meeting";
			default -> "Appointment";
		};
	}
}
