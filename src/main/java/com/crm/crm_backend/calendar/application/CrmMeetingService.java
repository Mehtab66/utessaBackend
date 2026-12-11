package com.crm.crm_backend.calendar.application;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.calendar.api.CalendarDtos.AppointmentMeetingRequest;
import com.crm.crm_backend.calendar.api.CalendarDtos.AttendeeInput;
import com.crm.crm_backend.calendar.api.CalendarDtos.EventDetail;
import com.crm.crm_backend.calendar.api.CalendarDtos.LinkedMeeting;
import com.crm.crm_backend.calendar.api.CalendarDtos.MeetingFollowUpRequest;
import com.crm.crm_backend.calendar.api.CalendarDtos.MeetingLinks;
import com.crm.crm_backend.calendar.api.CalendarDtos.MeetingNotesRequest;
import com.crm.crm_backend.calendar.api.CalendarDtos.MeetingRequest;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.domain.CalEvent;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.calendar.infrastructure.CalEventRepository;
import com.crm.crm_backend.crm.application.CrmSupport;
import com.crm.crm_backend.crm.application.TaskService;
import com.crm.crm_backend.crm.domain.ActivityType;
import com.crm.crm_backend.crm.domain.Appointment;
import com.crm.crm_backend.crm.domain.AppointmentStatus;
import com.crm.crm_backend.crm.domain.CrmTask;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.domain.Priority;
import com.crm.crm_backend.crm.infrastructure.AppointmentRepository;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Meetings seen from CRM records: the Meetings list on a patient / opportunity / referral / appointment,
 * "Add notes" (a MEETING activity on the linked records), "Add follow-up" (a CRM task), and a Google Meet for a
 * telehealth appointment. Notes and follow-ups stay in Utessa and never go to Google.
 */
@Service
public class CrmMeetingService {

	private final CalEventRepository events;
	private final CalConnectionRepository connections;
	private final MeetingLinkService links;
	private final GoogleMeetingService meetings;
	private final CrmSupport crm;
	private final TaskService tasks;
	private final AppointmentRepository appointments;
	private final PatientRepository patients;

	public CrmMeetingService(CalEventRepository events, CalConnectionRepository connections, MeetingLinkService links,
			GoogleMeetingService meetings, CrmSupport crm, TaskService tasks, AppointmentRepository appointments,
			PatientRepository patients) {
		this.events = events;
		this.connections = connections;
		this.links = links;
		this.meetings = meetings;
		this.crm = crm;
		this.tasks = tasks;
		this.appointments = appointments;
		this.patients = patients;
	}

	/** Meetings linked to one record, from anyone's calendar in the practice. Kind: patient, opportunity, referral, appointment. */
	@Transactional(readOnly = true)
	public List<LinkedMeeting> linked(UserPrincipal p, String kind, UUID id) {
		String page = switch (kind == null ? "" : kind) {
			case "patient" -> "patients";
			case "opportunity" -> "opportunities";
			case "referral" -> "referrals";
			case "appointment" -> "appointments";
			default -> throw ApiException.badRequest("Choose patient, opportunity, referral or appointment.");
		};
		if (!MeetingLinkService.canLink(p, page)) {
			throw ApiException.forbidden("You can't open these records.");
		}
		if (id == null) {
			throw ApiException.badRequest("Choose a record.");
		}
		UUID mine = connections.findByOrganizationIdAndUserIdAndProvider(p.organizationId(), p.userId(), CalConnection.PROVIDER_GOOGLE)
				.map(CalConnection::getId).orElse(null);
		return events.findLinked(p.organizationId(), kind, id).stream()
				.filter(e -> links.canSee(p, e))
				.map(e -> new LinkedMeeting(e.getId(), links.titleFor(p, e), e.getStartsAt(), e.getEndsAt(), e.isAllDay(),
						e.getStartDate(), e.getMeetUrl(), e.getOrganizerName(), e.getOrganizerEmail(),
						e.getConnectionId().equals(mine), e.getStatus(), e.getWriteStatus(),
						e.getPatientId(), e.getOpportunityId(), e.getReferralId(), e.getAppointmentId()))
				.toList();
	}

	/** "Add notes": a MEETING activity on the meeting's records. */
	@Transactional
	public void addNotes(UserPrincipal p, UUID eventId, MeetingNotesRequest r) {
		CalEvent e = linkedEvent(p, eventId);
		String text = r == null || r.text() == null ? "" : r.text().strip();
		if (text.isEmpty()) {
			throw ApiException.badRequest("Write the notes first.");
		}
		if (text.length() > 8000) {
			throw ApiException.badRequest("Keep the notes under 8,000 characters.");
		}
		crm.log(p, ActivityType.MEETING, e.getPatientId(), e.getOpportunityId(), e.getReferralId(),
				"Meeting notes: " + links.titleFor(p, e), MeetingTimeline.when(e) + "\n\n" + text);
	}

	/** "Add follow-up": a CRM task on the meeting's records, given to the person who adds it. */
	@Transactional
	public UUID addFollowUp(UserPrincipal p, UUID eventId, MeetingFollowUpRequest r) {
		CalEvent e = linkedEvent(p, eventId);
		RoleGuard.requireOrgAccess(p, "crmtasks");
		String title = r == null || r.title() == null ? "" : r.title().strip();
		if (title.isEmpty()) {
			throw ApiException.badRequest("Give the follow-up a title.");
		}
		CrmTask task = tasks.createSystemTask(p, e.getPatientId(), e.getOpportunityId(), e.getReferralId(),
				CrmSupport.truncate(title, 255), "FOLLOW_UP", Priority.MEDIUM, r.dueAt(), p.userId());
		return task.getId();
	}

	/** A Google Meet for a telehealth appointment, linked to it (the appointment itself is not changed). */
	public EventDetail forAppointment(UserPrincipal p, UUID appointmentId, AppointmentMeetingRequest r) {
		RoleGuard.requireOrgAccess(p, "appointments");
		Appointment a = appointments.findByIdAndOrganizationId(appointmentId, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Appointment not found."));
		if (!"TELEHEALTH".equals(a.getMode())) {
			throw ApiException.badRequest("Only telehealth appointments get a Google Meet link.");
		}
		if (a.getStatus() == AppointmentStatus.CANCELLED || a.getStatus() == AppointmentStatus.NO_SHOW) {
			throw ApiException.badRequest("This appointment is cancelled.");
		}
		if (!events.findLinked(p.organizationId(), "appointment", appointmentId).isEmpty()) {
			throw ApiException.conflict("This appointment already has a Google meeting. Open it from the patient's Meetings tab.");
		}
		CalConnection c = connections.findByOrganizationIdAndUserIdAndProvider(p.organizationId(), p.userId(), CalConnection.PROVIDER_GOOGLE)
				.filter(CalConnection::isConnected)
				.orElseThrow(() -> ApiException.conflict("Connect your Google Calendar first (My profile)."));
		ZoneId zone = GoogleSyncService.zoneOf(c.getTimeZone());
		LocalDateTime start = LocalDateTime.ofInstant(a.getStartsAt(), zone);
		LocalDateTime end = start.plusMinutes(Math.max(5, a.getDurationMinutes()));
		List<AttendeeInput> guests = List.of();
		if (r != null && r.invitePatient()) {
			Patient patient = patients.findByIdAndOrganizationId(a.getPatientId(), p.organizationId()).orElse(null);
			if (patient == null || patient.getEmail() == null || patient.getEmail().isBlank()) {
				throw ApiException.badRequest("This patient has no email address to invite.");
			}
			guests = List.of(new AttendeeInput(patient.getEmail().trim(), false));
		}
		String title = a.getTitle() == null || a.getTitle().isBlank() ? "Telehealth visit" : a.getTitle();
		// Appointment notes stay in Utessa: the meeting gets no details.
		MeetingRequest req = new MeetingRequest(null, title, null, null, false, start, end, null, null, zone.getId(),
				guests, true, Boolean.TRUE, null, null,
				new MeetingLinks(a.getPatientId(), a.getOpportunityId(), a.getReferralId(), a.getId()),
				r != null && Boolean.TRUE.equals(r.patientAgreedToEmail()));
		return meetings.create(p, req);
	}

	/** A meeting in this practice that is linked to CRM records the person can open. */
	private CalEvent linkedEvent(UserPrincipal p, UUID eventId) {
		CalEvent e = events.findById(eventId)
				.filter(x -> x.getOrganizationId().equals(p.organizationId()))
				.filter(CalEvent::hasCrmLink)
				.orElseThrow(() -> ApiException.notFound("Meeting not found."));
		if (!links.canSee(p, e)) {
			throw ApiException.notFound("Meeting not found.");
		}
		return e;
	}
}
