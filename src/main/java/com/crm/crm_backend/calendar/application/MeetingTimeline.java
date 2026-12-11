package com.crm.crm_backend.calendar.application;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.crm.crm_backend.calendar.domain.CalEvent;
import com.crm.crm_backend.calendar.infrastructure.CalEventRepository;
import com.crm.crm_backend.crm.application.CrmSupport;
import com.crm.crm_backend.crm.domain.Activity;
import com.crm.crm_backend.crm.domain.ActivityType;
import com.crm.crm_backend.crm.infrastructure.ActivityRepository;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Timeline entries (MEETING activities) on the records a meeting is linked to: booked, moved, cancelled.
 * The timeline keeps this history even after the meeting itself is gone.
 */
@Component
public class MeetingTimeline {

	private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("EEE, MMM d · h:mm a", Locale.US);
	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US);

	private final CrmSupport crm;
	private final ActivityRepository activities;
	private final CalEventRepository events;

	public MeetingTimeline(CrmSupport crm, ActivityRepository activities, CalEventRepository events) {
		this.crm = crm;
		this.activities = activities;
		this.events = events;
	}

	/** What the timeline needs, taken before a meeting is deleted. */
	public record Snapshot(UUID orgId, UUID patientId, UUID opportunityId, UUID referralId, String title, String when,
			boolean meet) {
	}

	public Snapshot snapshot(CalEvent e) {
		return new Snapshot(e.getOrganizationId(), e.getPatientId(), e.getOpportunityId(), e.getReferralId(),
				e.getPrivateTitle() != null ? e.getPrivateTitle() : e.getTitle(), when(e), e.getMeetUrl() != null || e.isMeetWanted());
	}

	public void booked(UserPrincipal p, UUID eventId, String invite) {
		events.findById(eventId).ifPresent(e -> {
			Snapshot s = snapshot(e);
			String body = s.when() + (s.meet() ? " · Google Meet" : "")
					+ (MeetingLinkService.INVITE_AGREED.equals(invite) ? "\nThe patient agreed to an email invite (no email consent on file)." : "")
					+ (MeetingLinkService.INVITE_ON_FILE.equals(invite) ? "\nThe patient was invited by email (consent on file)." : "");
			crm.log(p, ActivityType.MEETING, s.patientId(), s.opportunityId(), s.referralId(), "Meeting booked: " + s.title(), body);
		});
	}

	public void changed(UserPrincipal p, UUID eventId, boolean moved) {
		if (!moved) {
			return;
		}
		events.findById(eventId).ifPresent(e -> {
			Snapshot s = snapshot(e);
			crm.log(p, ActivityType.MEETING, s.patientId(), s.opportunityId(), s.referralId(), "Meeting moved: " + s.title(),
					"Now " + s.when());
		});
	}

	public void cancelled(UserPrincipal p, Snapshot s, String how) {
		crm.log(p, ActivityType.MEETING, s.patientId(), s.opportunityId(), s.referralId(), "Meeting cancelled: " + s.title(),
				s.when() + "\n" + how + ".");
	}

	/** From the sync (no signed-in person): the organizer cancelled the meeting in Google Calendar. */
	public void cancelledInGoogle(CalEvent e) {
		if (!e.hasCrmLink()) {
			return;
		}
		Snapshot s = snapshot(e);
		Activity a = new Activity();
		a.setOrganizationId(s.orgId());
		a.setActivityType(ActivityType.MEETING);
		a.setPatientId(s.patientId());
		a.setOpportunityId(s.opportunityId());
		a.setReferralId(s.referralId());
		a.setSubject(CrmSupport.truncate("Meeting cancelled: " + s.title(), 255));
		a.setBody(s.when() + "\nCancelled in Google Calendar.");
		a.setActorName("Google Calendar");
		activities.save(a);
	}

	static String when(CalEvent e) {
		if (e.isAllDay() && e.getStartDate() != null) {
			LocalDate d = e.getStartDate();
			return DAY.format(d) + " (all day)";
		}
		Instant start = e.getStartsAt();
		if (start == null) {
			return "";
		}
		ZoneId zone = GoogleSyncService.zoneOf(e.getTimeZone());
		return WHEN.format(start.atZone(zone)) + " (" + zone.getId().replace('_', ' ') + ")";
	}
}
