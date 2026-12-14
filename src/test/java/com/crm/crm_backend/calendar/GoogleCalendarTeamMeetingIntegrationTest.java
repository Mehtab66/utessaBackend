package com.crm.crm_backend.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.calendar.application.GoogleClient.GoogleApiException;
import com.crm.crm_backend.calendar.application.GoogleSyncService;
import com.crm.crm_backend.calendar.domain.CalEvent;
import com.crm.crm_backend.calendar.infrastructure.CalEventRepository;
import com.crm.crm_backend.projects.domain.PmProject;
import com.crm.crm_backend.projects.domain.PmProjectMember;
import com.crm.crm_backend.projects.infrastructure.PmProjectMemberRepository;
import com.crm.crm_backend.projects.infrastructure.PmProjectRepository;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Phase 6: team meeting kinds. Only practice members can be internal guests, one-to-ones have one other person,
 * management meetings need a manager, project meetings need the project; the kind survives a sync; the Team
 * meetings list and the bell's "starts soon" reminders reach only the organizer and the invited members.
 */
class GoogleCalendarTeamMeetingIntegrationTest extends GoogleMeetingFakeTestBase {

	// ── tests ────────────────────────────────────────────────────────────

	@Test
	void googleGetsFullTimesWithSeconds() throws Exception {
		// Start on a whole hour in a zone with an offset: Java would print "…T15:00+05:00", which Google refuses.
		java.util.Map<String, Object> m = meeting("TEAM", List.of(colleague.email()), "timeZone", "Asia/Karachi");
		JsonNode d = created(m);
		com.fasterxml.jackson.databind.node.ObjectNode g = store.get(
				events.findById(java.util.UUID.fromString(d.path("event").path("id").asText())).orElseThrow().getProviderEventId());
		assertThat(g.path("start").path("dateTime").asText()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\+05:00");
		assertThat(g.path("end").path("dateTime").asText()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\+05:00");
		assertThat(g.path("start").path("timeZone").asText()).isEqualTo("Asia/Karachi");
	}

	@Test
	void aTeamMeetingInvitesOnlyPracticeMembersAndGoogleKeepsItsType() throws Exception {
		ResultActions outside = create(owner, meeting("TEAM", List.of(colleague.email(), "sam@partner.example")));
		outside.andExpect(status().isBadRequest());
		assertThat(message(outside)).contains("sam@partner.example").contains("practice members only");

		JsonNode d = created(meeting("TEAM", List.of(colleague.email())));
		assertThat(d.at("/event/kind").asText()).isEqualTo("TEAM");
		UUID id = UUID.fromString(d.at("/event/id").asText());
		ObjectNode google = store.get(CalEvent.googleIdFor(id));
		assertThat(google.at("/extendedProperties/private/utessaKind").asText()).isEqualTo("TEAM");

		// A provider meeting may include people from outside the practice.
		created(meeting("PROVIDER", List.of("dr.lee@clinic.example")));
		// A general meeting has no rules about guests.
		JsonNode general = created(meeting(null, List.of("sam@partner.example")));
		assertThat(general.at("/event/kind").isNull()).isTrue();
	}

	@Test
	void oneToOneNeedsExactlyOnePersonAndManagementNeedsAManager() throws Exception {
		ResultActions two = create(owner, meeting("ONE_TO_ONE", List.of(colleague.email(), outsiderMember.email())));
		two.andExpect(status().isBadRequest());
		assertThat(message(two)).contains("exactly one other person");
		created(meeting("ONE_TO_ONE", List.of(colleague.email())));

		connect(outsiderMember, "sub-" + UUID.randomUUID());
		ResultActions front = create(outsiderMember, meeting("MANAGEMENT", List.of(colleague.email())));
		front.andExpect(status().isForbidden());
		created(meeting("MANAGEMENT", List.of(colleague.email())));
	}

	@Test
	void projectMeetingsNeedTheProjectAndItsPeople() throws Exception {
		PmProject open = project(false);
		ResultActions none = create(owner, meeting("PROJECT", List.of(colleague.email())));
		none.andExpect(status().isBadRequest());
		assertThat(message(none)).contains("Choose the project");

		JsonNode d = created(meeting("PROJECT", List.of(colleague.email()), "projectId", open.getId().toString()));
		assertThat(d.at("/event/projectId").asText()).isEqualTo(open.getId().toString());

		// A private project: guests must be able to see it.
		PmProject secret = project(true, owner);
		ResultActions hidden = create(owner, meeting("PROJECT", List.of(colleague.email()), "projectId", secret.getId().toString()));
		hidden.andExpect(status().isBadRequest());
		assertThat(message(hidden)).contains("can't see this project");

		// Someone who can't see the private project can't book or list its meetings.
		connect(colleague, "sub-" + UUID.randomUUID());
		create(colleague, meeting("PROJECT", List.of(), "projectId", secret.getId().toString())).andExpect(status().isNotFound());
		call(colleague, get("/api/v1/calendar/meetings/team?projectId=" + secret.getId() + "&from=" + Instant.now()
				+ "&to=" + Instant.now().plus(Duration.ofDays(5))), null, 404);

		// Project members see every meeting of the project.
		JsonNode list = teamList(colleague, "projectId=" + open.getId());
		assertThat(list).hasSize(1);
		assertThat(list.get(0).path("projectName").asText()).isEqualTo("Front desk refresh");
	}

	@Test
	void theTeamListAndRemindersReachOnlyTheOrganizerAndInvitedMembers() throws Exception {
		// A team meeting starting in 5 minutes, with the colleague invited (the colleague has no Google connection).
		start = Instant.now().plus(Duration.ofMinutes(5)).truncatedTo(ChronoUnit.MINUTES);
		JsonNode d = created(meeting("TEAM", List.of(colleague.email())));
		String id = d.at("/event/id").asText();

		JsonNode mine = teamList(owner, null);
		assertThat(mine).anyMatch(m -> m.path("id").asText().equals(id) && m.path("mine").asBoolean());
		JsonNode theirs = teamList(colleague, "kind=TEAM");
		assertThat(theirs).anyMatch(m -> m.path("id").asText().equals(id) && !m.path("mine").asBoolean()
				&& m.path("meetUrl").asText().startsWith("https://meet.google.com/"));
		assertThat(teamList(outsiderMember, null)).noneMatch(m -> m.path("id").asText().equals(id));
		assertThat(teamList(colleague, "kind=MANAGEMENT")).isEmpty();

		JsonNode ownerBell = call(owner, get("/api/v1/calendar/google/alerts"), null, 200);
		assertThat(ownerBell).anyMatch(a -> a.path("kind").asText().equals("STARTING")
				&& a.path("detail").asText().startsWith("Starts in") && a.path("joinUrl").asText().startsWith("https://meet.google.com/"));
		JsonNode colleagueBell = call(colleague, get("/api/v1/calendar/google/alerts"), null, 200);
		assertThat(colleagueBell).anyMatch(a -> a.path("kind").asText().equals("STARTING") && a.path("title").asText().equals("Weekly huddle"));
		JsonNode otherBell = call(outsiderMember, get("/api/v1/calendar/google/alerts"), null, 200);
		assertThat(otherBell).noneMatch(a -> a.path("kind").asText().equals("STARTING"));
	}

	@Test
	void aDeclinedMeetingGivesNoReminder() throws Exception {
		start = Instant.now().plus(Duration.ofMinutes(8)).truncatedTo(ChronoUnit.MINUTES);
		JsonNode d = created(meeting("TEAM", List.of(colleague.email())));
		UUID id = UUID.fromString(d.at("/event/id").asText());
		TenantContext.set(org, owner.userId(), "OWNER");
		try {
			var guests = attendeeRepo.findByEventIdOrderByOrganizerDescDisplayNameAsc(id);
			guests.stream().filter(a -> a.getEmail().equalsIgnoreCase(colleague.email())).forEach(a -> {
				a.setResponseStatus("declined");
				attendeeRepo.save(a);
			});
		} finally {
			TenantContext.clear();
		}
		JsonNode colleagueBell = call(colleague, get("/api/v1/calendar/google/alerts"), null, 200);
		assertThat(colleagueBell).noneMatch(a -> a.path("kind").asText().equals("STARTING"));
	}

	@Autowired
	com.crm.crm_backend.calendar.infrastructure.CalEventAttendeeRepository attendeeRepo;

	@Test
	void theTypeComesBackWithGooglesCopiesOfASeries() throws Exception {
		JsonNode d = created(meeting("ONE_TO_ONE", List.of(colleague.email())));
		UUID calendarId = UUID.fromString(d.at("/event/calendarId").asText());
		// An occurrence of a repeating meeting made in Utessa arrives from Google with the private properties.
		String occurrence = """
				{"items":[{"id":"series1_20261220T100000Z","recurringEventId":"series1","status":"confirmed","summary":"1:1",
				"start":{"dateTime":"%s"},"end":{"dateTime":"%s"},"etag":"\\"x1\\"",
				"organizer":{"email":"dana@practice.example","self":true},
				"extendedProperties":{"private":{"utessaKind":"ONE_TO_ONE","utessaProject":""}}}],"nextSyncToken":"t2"}
				""".formatted(start.plus(Duration.ofDays(1)), start.plus(Duration.ofDays(1)).plus(Duration.ofMinutes(30)));
		listJson = occurrence;
		sync.syncCalendar(calendarId);
		CalEvent row = events.findByCalendarIdAndProviderEventId(calendarId, "series1_20261220T100000Z").orElseThrow();
		assertThat(row.getMeetingKind()).isEqualTo("ONE_TO_ONE");
		assertThat(row.getProjectId()).isNull();
	}

	@Test
	void changingAMeetingChecksTheTypeAgain() throws Exception {
		JsonNode d = created(meeting("TEAM", List.of(colleague.email())));
		String id = d.at("/event/id").asText();
		Map<String, Object> change = meeting("TEAM", List.of(colleague.email(), "sam@partner.example"));
		ResultActions r = mvc.perform(put("/api/v1/calendar/meetings/" + id).cookie(owner.cookie())
				.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(change)));
		r.andExpect(status().isBadRequest());
		// Turning it into a general meeting is fine.
		JsonNode general = call(owner, put("/api/v1/calendar/meetings/" + id), meeting(null, List.of(colleague.email(), "sam@partner.example")), 200);
		assertThat(general.at("/event/kind").isNull()).isTrue();
		assertThat(store.get(CalEvent.googleIdFor(UUID.fromString(id))).at("/extendedProperties/private/utessaKind").asText()).isEmpty();
	}
}
