package com.crm.crm_backend.calendar.application;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.crm.crm_backend.calendar.api.CalendarDtos.AttendeeInput;
import com.crm.crm_backend.calendar.api.CalendarDtos.MeetingCrm;
import com.crm.crm_backend.calendar.api.CalendarDtos.MeetingLinks;
import com.crm.crm_backend.calendar.application.CalendarSettingsService.PatientRules;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.domain.CalEvent;
import com.crm.crm_backend.crm.domain.Appointment;
import com.crm.crm_backend.crm.domain.Opportunity;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.domain.Referral;
import com.crm.crm_backend.crm.infrastructure.AppointmentRepository;
import com.crm.crm_backend.crm.infrastructure.OpportunityRepository;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.crm.infrastructure.ReferralRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * CRM links on meetings and the practice's rules for patient meetings.
 * <ul>
 * <li>Linking needs the page of that record: patients (or appointments) for a patient/lead, opportunities,
 * referrals, appointments.</li>
 * <li>Any CRM link makes it a patient meeting: the practice must have confirmed Google's BAA, the account must be
 * Google Workspace (unless the practice allows personal accounts), and with neutral titles Google sees only
 * "Telehealth visit · Utessa" / "Appointment · Utessa" and no details.</li>
 * <li>The patient is invited by email only with email consent on file, or when staff tick that the patient
 * agreed (recorded). Never when the record says do not contact.</li>
 * </ul>
 * Never creates patients or other CRM rows.
 */
@Service
public class MeetingLinkService {

	public static final String INVITE_ON_FILE = "ON_FILE";
	public static final String INVITE_AGREED = "AGREED";

	static final String NEUTRAL_VIDEO = "Telehealth visit · Utessa";
	static final String NEUTRAL_OTHER = "Appointment · Utessa";

	private final PatientRepository patients;
	private final OpportunityRepository opportunities;
	private final ReferralRepository referrals;
	private final AppointmentRepository appointments;
	private final CalendarSettingsService settings;

	public MeetingLinkService(PatientRepository patients, OpportunityRepository opportunities, ReferralRepository referrals,
			AppointmentRepository appointments, CalendarSettingsService settings) {
		this.patients = patients;
		this.opportunities = opportunities;
		this.referrals = referrals;
		this.appointments = appointments;
		this.settings = settings;
	}

	/** Validated links for a meeting, with the patient they concern. */
	public record Resolved(UUID patientId, UUID opportunityId, UUID referralId, UUID appointmentId, Patient patient,
			boolean neutral) {

		public boolean any() {
			return patientId != null || opportunityId != null || referralId != null || appointmentId != null;
		}

		static Resolved none() {
			return new Resolved(null, null, null, null, null, false);
		}
	}

	// ── permissions ──────────────────────────────────────────────────────

	static boolean canPatient(UserPrincipal p) {
		return RoleGuard.has(p, "patients") || RoleGuard.has(p, "appointments");
	}

	/** True when the person may see every record this meeting is linked to (and so its real title and notes). */
	public boolean canSee(UserPrincipal p, CalEvent e) {
		return (e.getPatientId() == null || canPatient(p))
				&& (e.getOpportunityId() == null || RoleGuard.has(p, "opportunities"))
				&& (e.getReferralId() == null || RoleGuard.has(p, "referrals"))
				&& (e.getAppointmentId() == null || RoleGuard.has(p, "appointments"));
	}

	/** May link or change links of this kind ("patients", "opportunities", "referrals" or "appointments"). */
	static boolean canLink(UserPrincipal p, String kind) {
		return "patients".equals(kind) ? canPatient(p) : RoleGuard.has(p, kind);
	}

	// ── resolving and checking ───────────────────────────────────────────

	/**
	 * Checks the requested links. A link of a kind the person can't open is kept as it was on {@code existing}
	 * (they can't see it, so they can't change it). The patient comes from the opportunity, referral or appointment
	 * when not given, and must match when it is.
	 */
	public Resolved resolve(UserPrincipal p, CalConnection c, MeetingLinks in, CalEvent existing, boolean meet) {
		MeetingLinks want = in == null ? new MeetingLinks(null, null, null, null) : in;
		UUID org = p.organizationId();
		UUID patientId = pick(p, "patients", want.patientId(), existing == null ? null : existing.getPatientId());
		UUID oppId = pick(p, "opportunities", want.opportunityId(), existing == null ? null : existing.getOpportunityId());
		UUID refId = pick(p, "referrals", want.referralId(), existing == null ? null : existing.getReferralId());
		UUID apptId = pick(p, "appointments", want.appointmentId(), existing == null ? null : existing.getAppointmentId());
		if (patientId == null && oppId == null && refId == null && apptId == null) {
			return Resolved.none();
		}
		UUID derived = null;
		if (oppId != null) {
			Opportunity o = opportunities.findByIdAndOrganizationId(oppId, org)
					.orElseThrow(() -> ApiException.badRequest("That opportunity was not found."));
			derived = samePatient(derived, o.getPatientId());
		}
		if (refId != null) {
			Referral r = referrals.findByIdAndOrganizationId(refId, org)
					.orElseThrow(() -> ApiException.badRequest("That referral was not found."));
			derived = samePatient(derived, r.getPatientId());
		}
		if (apptId != null) {
			Appointment a = appointments.findByIdAndOrganizationId(apptId, org)
					.orElseThrow(() -> ApiException.badRequest("That appointment was not found."));
			derived = samePatient(derived, a.getPatientId());
		}
		if (patientId == null) {
			patientId = derived;
		} else if (derived != null && !derived.equals(patientId)) {
			throw ApiException.badRequest("The linked records belong to different patients.");
		}
		Patient patient = null;
		if (patientId != null) {
			UUID pid = patientId;
			patient = patients.findByIdAndOrganizationId(pid, org)
					.orElseThrow(() -> ApiException.badRequest("That patient or lead was not found."));
		}
		PatientRules rules = settings.patientRules(org);
		if (!rules.baaConfirmed()) {
			throw ApiException.badRequest("Meetings can't be linked to patients yet. An owner or admin must first confirm in "
					+ "Calendar settings that the practice has signed Google's BAA (Business Associate Agreement).");
		}
		if (rules.workspaceOnly() && c.getHostedDomain() == null) {
			throw ApiException.badRequest("Patient meetings need a Google Workspace account. You are connected with a personal "
					+ "Google account (" + c.getAccountEmail() + "), which Google's BAA does not cover.");
		}
		return new Resolved(patientId, oppId, refId, apptId, patient, rules.neutralTitles());
	}

	private static UUID pick(UserPrincipal p, String kind, UUID wanted, UUID current) {
		if (Objects.equals(wanted, current)) {
			return current;
		}
		if (!canLink(p, kind)) {
			if (wanted != null) {
				throw ApiException.forbidden("You can't link meetings to " + label(kind) + ".");
			}
			// Can't see it, so the request can't have meant to remove it.
			return current;
		}
		return wanted;
	}

	private static String label(String kind) {
		return switch (kind) {
			case "patients" -> "patients or leads";
			default -> kind;
		};
	}

	private static UUID samePatient(UUID so_far, UUID next) {
		if (so_far != null && next != null && !so_far.equals(next)) {
			throw ApiException.badRequest("The linked records belong to different patients.");
		}
		return so_far != null ? so_far : next;
	}

	/**
	 * The patient may only be a guest with email consent on file, or when staff ticked that the patient agreed.
	 * Returns ON_FILE / AGREED when the patient is invited, otherwise null.
	 */
	public String checkPatientInvite(Resolved r, List<AttendeeInput> guests, boolean agreed) {
		if (r.patient() == null || r.patient().getEmail() == null || r.patient().getEmail().isBlank()) {
			return null;
		}
		String email = r.patient().getEmail().trim();
		boolean invited = guests.stream().anyMatch(g -> g.email() != null && g.email().trim().equalsIgnoreCase(email));
		if (!invited) {
			return null;
		}
		if (r.patient().isDoNotContact()) {
			throw ApiException.badRequest("This patient is marked do not contact. Remove their email from the guests.");
		}
		if (r.patient().isConsentEmail()) {
			return INVITE_ON_FILE;
		}
		if (agreed) {
			return INVITE_AGREED;
		}
		throw ApiException.badRequest("This patient has no email consent on file. Tick \"The patient agreed to an email invite\" "
				+ "if they did, or remove their email from the guests.");
	}

	/** What Google sees as the title of a patient meeting when neutral titles are on. */
	static String neutralTitle(boolean meet) {
		return meet ? NEUTRAL_VIDEO : NEUTRAL_OTHER;
	}

	// ── view ─────────────────────────────────────────────────────────────

	/** The CRM side for the detail panel, or null when there are no links or the person can't see them. */
	public MeetingCrm view(UserPrincipal p, CalEvent e) {
		if (!e.hasCrmLink() || !canSee(p, e)) {
			return null;
		}
		UUID org = p.organizationId();
		Patient patient = e.getPatientId() == null ? null : patients.findByIdAndOrganizationId(e.getPatientId(), org).orElse(null);
		String oppName = e.getOpportunityId() == null ? null
				: opportunities.findByIdAndOrganizationId(e.getOpportunityId(), org).map(Opportunity::getName).orElse(null);
		String refLabel = e.getReferralId() == null ? null
				: referrals.findByIdAndOrganizationId(e.getReferralId(), org)
						.map(r -> "Referral" + (r.getServiceRequested() == null ? "" : " · " + r.getServiceRequested()))
						.orElse(null);
		String apptLabel = e.getAppointmentId() == null ? null
				: appointments.findByIdAndOrganizationId(e.getAppointmentId(), org)
						.map(a -> a.getTitle() == null ? "Appointment" : a.getTitle())
						.orElse(null);
		return new MeetingCrm(e.getPatientId(), patient == null ? null : patient.getFullName(),
				patient == null ? null : patient.getEmail(), patient != null && patient.isConsentEmail(),
				patient != null && patient.isDoNotContact(), e.getOpportunityId(), oppName, e.getReferralId(), refLabel,
				e.getAppointmentId(), apptLabel, e.getPrivateTitle() != null, e.getPatientInvite());
	}

	/** The title a person sees: the real one when they may see the linked records, otherwise what Google has. */
	public String titleFor(UserPrincipal p, CalEvent e) {
		return e.getPrivateTitle() != null && canSee(p, e) ? e.getPrivateTitle() : e.getTitle();
	}
}
