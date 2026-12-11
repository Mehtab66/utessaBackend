package com.crm.crm_backend.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import com.crm.crm_backend.calendar.application.GoogleClient.GoogleApiException;
import com.crm.crm_backend.calendar.application.GoogleSyncJob;
import com.crm.crm_backend.calendar.application.GoogleSyncService;
import com.crm.crm_backend.calendar.domain.CalCalendar;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.infrastructure.CalCalendarRepository;
import com.crm.crm_backend.calendar.infrastructure.CalEventRepository;
import com.crm.crm_backend.calendar.infrastructure.CalSyncLogRepository;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Phase 2: Google → Utessa sync (full, change-only, expired token, back-off), the events API, privacy, and
 * hiding calendars. Google answers come from a small fake keyed by request path.
 */
class GoogleCalendarSyncIntegrationTest extends GoogleCalendarTestBase {

	@Autowired
	GoogleSyncService sync;
	@Autowired
	GoogleSyncJob job;
	@Autowired
	CalCalendarRepository calendars;
	@Autowired
	CalEventRepository events;
	@Autowired
	CalSyncLogRepository syncLog;

	static final String PRIMARY = "dana@practice.example";
	static final String TEAM = "team@group.calendar.google.com";

	/** Fake Google: first matching rule (path contains key) answers. */
	final Map<String, Function<String, JsonNode>> rules = new ConcurrentHashMap<>();
	final List<String> calls = new ArrayList<>();

	final Instant base = Instant.now().truncatedTo(ChronoUnit.HOURS).plus(Duration.ofDays(1));

	@BeforeEach
	void fakeGoogle() throws Exception {
		connect(owner, "sub-1");
		when(google.calendarGet(anyString(), anyString())).thenAnswer(inv -> {
			String path = inv.getArgument(1);
			synchronized (calls) {
				calls.add(path);
			}
			if (path.startsWith("/users/me/calendarList")) {
				return calendarList();
			}
			for (var r : rules.entrySet()) {
				if (path.contains(r.getKey())) {
					return r.getValue().apply(path);
				}
			}
			return json.readTree("{\"items\":[],\"nextSyncToken\":\"empty\"}");
		});
	}

	private JsonNode j(String text) {
		try {
			return json.readTree(text);
		} catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private String at(Duration plus) {
		return base.plus(plus).toString();
	}

	private UUID calendarId(String providerId) {
		return calendars.findAll().stream()
				.filter(c -> c.getProviderCalendarId().equals(providerId))
				.filter(c -> connections.findById(c.getConnectionId()).map(x -> x.getUserId().equals(owner.userId())).orElse(false))
				.findFirst().orElseThrow().getId();
	}

	private String range() {
		return "?from=" + base.minus(Duration.ofDays(2)) + "&to=" + base.plus(Duration.ofDays(30));
	}

	private void stubFullSync() {
		String primaryPath = "/calendars/dana%40practice.example/events";
		rules.put(primaryPath + "?singleEvents=true&maxResults=250&timeMin=", path -> path.contains("pageToken=p2")
				? j("""
						{"items":[
						 {"id":"allday1","status":"confirmed","etag":"\\"a1\\"","summary":"Conference","start":{"date":"%s"},"end":{"date":"%s"},"iCalUID":"allday1@google.com"},
						 {"id":"private1","status":"confirmed","etag":"\\"p1\\"","visibility":"private","start":{"dateTime":"%s"},"end":{"dateTime":"%s"}},
						 {"id":"series1_1","status":"confirmed","etag":"\\"s1\\"","summary":"Weekly huddle","recurringEventId":"series1","start":{"dateTime":"%s"},"end":{"dateTime":"%s"}},
						 {"id":"series1_2","status":"confirmed","etag":"\\"s2\\"","summary":"Weekly huddle","recurringEventId":"series1","start":{"dateTime":"%s"},"end":{"dateTime":"%s"}}
						],"nextSyncToken":"tok1"}""".formatted(
						LocalDate.ofInstant(base, ZoneId.of("America/Chicago")).plusDays(3),
						LocalDate.ofInstant(base, ZoneId.of("America/Chicago")).plusDays(5),
						at(Duration.ofHours(5)), at(Duration.ofHours(6)),
						at(Duration.ofDays(2)), at(Duration.ofDays(2).plusMinutes(15)),
						at(Duration.ofDays(9)), at(Duration.ofDays(9).plusMinutes(15))))
				: j("""
						{"items":[
						 {"id":"meet1","status":"confirmed","etag":"\\"m1\\"","summary":"Billing review","description":"<p>Agenda:<br>Claims &amp; denials</p>",
						  "start":{"dateTime":"%s","timeZone":"America/Chicago"},"end":{"dateTime":"%s"},"iCalUID":"meet1@google.com",
						  "organizer":{"email":"dana@practice.example","self":true},"hangoutLink":"https://meet.google.com/abc-defg-hij",
						  "attendees":[{"email":"dana@practice.example","self":true,"organizer":true,"responseStatus":"accepted"},
						               {"email":"sam@practice.example","displayName":"Sam","responseStatus":"tentative"},
						               {"email":"room@resource.calendar.google.com","resource":true,"responseStatus":"accepted"}]}
						],"nextPageToken":"p2"}""".formatted(at(Duration.ZERO), at(Duration.ofMinutes(30)))));
		rules.put("/calendars/team%40group.calendar.google.com/events?singleEvents=true&maxResults=250&timeMin=", path -> j("""
				{"items":[
				 {"id":"meet1copy","status":"confirmed","etag":"\\"c1\\"","summary":"Billing review","start":{"dateTime":"%s"},"end":{"dateTime":"%s"},"iCalUID":"meet1@google.com"}
				],"nextSyncToken":"team1"}""".formatted(at(Duration.ZERO), at(Duration.ofMinutes(30)))));
	}

	@Test
	void fullSyncThenChangesFromGoogle() throws Exception {
		stubFullSync();
		JsonNode summary = json.readTree(mvc.perform(post("/api/v1/calendar/google/sync").cookie(owner.cookie()))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
		// Primary and Team are shown; Holidays is not, so it is never read.
		assertThat(summary.get("calendars").asInt()).isEqualTo(2);
		assertThat(summary.get("failed").asInt()).isZero();
		assertThat(calls).noneMatch(c -> c.contains("holidays"));

		JsonNode list = getJson(owner, "/api/v1/calendar/events" + range());
		// 5 in primary + 1 copy in Team; the copy is shown once.
		assertThat(list).hasSize(5);
		JsonNode meet = list.get(0);
		assertThat(meet.get("title").asText()).isEqualTo("Billing review");
		assertThat(meet.get("calendarName").asText()).isEqualTo("Dana");
		assertThat(meet.get("meetUrl").asText()).isEqualTo("https://meet.google.com/abc-defg-hij");
		assertThat(meet.get("myResponse").asText()).isEqualTo("accepted");
		assertThat(meet.get("guestCount").asInt()).isEqualTo(3);
		JsonNode priv = find(list, "private1");
		assertThat(priv.get("title").isNull()).isTrue();
		assertThat(priv.get("privateEvent").asBoolean()).isTrue();
		JsonNode allDay = find(list, "allday1");
		assertThat(allDay.get("allDay").asBoolean()).isTrue();
		assertThat(allDay.get("endDate").asText()).isEqualTo(LocalDate.ofInstant(base, ZoneId.of("America/Chicago")).plusDays(5).toString());
		assertThat(find(list, "series1_1").get("recurring").asBoolean()).isTrue();

		JsonNode detail = getJson(owner, "/api/v1/calendar/events/" + meet.get("id").asText());
		assertThat(detail.get("description").asText()).isEqualTo("Agenda:\nClaims & denials");
		assertThat(detail.get("attendees")).hasSize(2); // the meeting room is left out
		assertThat(detail.toString()).doesNotContain("<p>");

		// Change-only sync: one event renamed, the all-day one deleted, the whole weekly series deleted.
		rules.put("syncToken=tok1", path -> j("""
				{"items":[
				 {"id":"meet1","status":"confirmed","etag":"\\"m2\\"","summary":"Billing review (moved)","start":{"dateTime":"%s"},"end":{"dateTime":"%s"},"iCalUID":"meet1@google.com"},
				 {"id":"allday1","status":"cancelled"},
				 {"id":"series1","status":"cancelled"}
				],"nextSyncToken":"tok2"}""".formatted(at(Duration.ofHours(1)), at(Duration.ofHours(2)))));
		var outcome = sync.syncCalendar(calendarId(PRIMARY));
		assertThat(outcome.ok()).isTrue();
		assertThat(outcome.changed()).isEqualTo(1);
		assertThat(outcome.removed()).isEqualTo(3);
		assertThat(calls).anyMatch(c -> c.contains("syncToken=tok1"));
		assertThat(calendars.findById(calendarId(PRIMARY)).orElseThrow().getSyncToken()).isEqualTo("tok2");

		JsonNode after = getJson(owner, "/api/v1/calendar/events" + range());
		assertThat(after.toString()).contains("Billing review (moved)").doesNotContain("Conference").doesNotContain("Weekly huddle");
		// The renamed copy no longer matches the Team copy's start, so both show; same series id still de-dupes by start.
		assertThat(syncLog.findTop50ByConnectionIdOrderByCreatedAtDesc(connections.findAll().stream()
				.filter(c -> c.getUserId().equals(owner.userId())).findFirst().orElseThrow().getId()))
				.anyMatch(l -> l.getAction().equals("INCREMENTAL") && l.getResult().equals("OK"));
	}

	private static JsonNode find(JsonNode list, String providerId) {
		// The API has no provider ids; match by what each fake event looks like.
		for (JsonNode e : list) {
			String title = e.path("title").asText("");
			if (providerId.equals("private1") && e.path("title").isNull()) {
				return e;
			}
			if (providerId.equals("allday1") && title.equals("Conference")) {
				return e;
			}
			if (providerId.startsWith("series1") && title.equals("Weekly huddle")) {
				return e;
			}
		}
		throw new AssertionError("Not found: " + providerId);
	}

	@Test
	void expiredSyncTokenRunsAFullSyncAndDropsVanishedEvents() throws Exception {
		stubFullSync();
		sync.syncCalendar(calendarId(PRIMARY));
		assertThat(events.findIdsByCalendarId(calendarId(PRIMARY))).hasSize(5);

		rules.clear();
		rules.put("syncToken=tok1", path -> {
			throw new GoogleApiException(410, "Sync token is no longer valid, a full sync is required.", "fullSyncRequired");
		});
		rules.put("/calendars/dana%40practice.example/events?singleEvents=true&maxResults=250&timeMin=", path -> j("""
				{"items":[{"id":"meet1","status":"confirmed","etag":"\\"m9\\"","summary":"Only one left","start":{"dateTime":"%s"},"end":{"dateTime":"%s"}}],
				 "nextSyncToken":"fresh"}""".formatted(at(Duration.ZERO), at(Duration.ofMinutes(30)))));

		var outcome = sync.syncCalendar(calendarId(PRIMARY));
		assertThat(outcome.ok()).isTrue();
		assertThat(events.findIdsByCalendarId(calendarId(PRIMARY))).hasSize(1);
		CalCalendar cal = calendars.findById(calendarId(PRIMARY)).orElseThrow();
		assertThat(cal.getSyncToken()).isEqualTo("fresh");
		assertThat(syncLog.findAll()).anyMatch(l -> l.getCalendarId() != null && l.getCalendarId().equals(cal.getId()) && l.getAction().equals("RESYNC"));
	}

	@Test
	void rateLimitBacksOffAndShowsTheError() throws Exception {
		rules.put("/calendars/dana%40practice.example/events", path -> {
			throw new GoogleApiException(403, "Rate Limit Exceeded", "userRateLimitExceeded");
		});
		var outcome = sync.syncCalendar(calendarId(PRIMARY));
		assertThat(outcome.ok()).isFalse();
		CalCalendar cal = calendars.findById(calendarId(PRIMARY)).orElseThrow();
		assertThat(cal.getSyncStatus()).isEqualTo("ERROR");
		assertThat(cal.getNextSyncAfter()).isAfter(Instant.now());
		assertThat(cal.getLastSyncError()).contains("slow down");
		assertThat(getJson(owner, "/api/v1/calendar/google/status").get("syncError").asText()).contains("slow down");

		// The job leaves it alone until the back-off ends, but syncs the never-synced Team calendar.
		int before = calls.size();
		job.runOnce(Instant.now());
		assertThat(calls.subList(before, calls.size())).noneMatch(c -> c.contains("dana%40practice.example/events"));
		assertThat(calendars.findById(calendarId(TEAM)).orElseThrow().getSyncStatus()).isEqualTo("OK");
		// After the back-off, the job tries again.
		int again = calls.size();
		job.runOnce(Instant.now().plus(Duration.ofHours(2)));
		assertThat(calls.subList(again, calls.size())).anyMatch(c -> c.contains("dana%40practice.example/events"));
	}

	@Test
	void eventsArePrivateToTheirOwner() throws Exception {
		stubFullSync();
		sync.syncCalendar(calendarId(PRIMARY));
		String eventId = getJson(owner, "/api/v1/calendar/events" + range()).get(0).get("id").asText();

		Person member = person(org, "MEMBER");
		assertThat(getJson(member, "/api/v1/calendar/events" + range())).isEmpty();
		mvc.perform(get("/api/v1/calendar/events/" + eventId).cookie(member.cookie())).andExpect(status().isNotFound());

		Person stranger = person(practice(1).getId(), "OWNER");
		mvc.perform(get("/api/v1/calendar/events/" + eventId).cookie(stranger.cookie())).andExpect(status().isNotFound());

		mvc.perform(get("/api/v1/calendar/events?from=" + base + "&to=" + base.plus(Duration.ofDays(200))).cookie(owner.cookie()))
				.andExpect(status().isBadRequest());
	}

	@Test
	void hidingACalendarDeletesItsCopyAndDisconnectDeletesEverything() throws Exception {
		stubFullSync();
		mvc.perform(post("/api/v1/calendar/google/sync").cookie(owner.cookie())).andExpect(status().isOk());
		UUID team = calendarId(TEAM);
		assertThat(events.findIdsByCalendarId(team)).hasSize(1);

		mvc.perform(put("/api/v1/calendar/google/calendars/" + team).cookie(owner.cookie())
				.contentType(MediaType.APPLICATION_JSON).content("{\"shown\":false}")).andExpect(status().isOk());
		assertThat(events.findIdsByCalendarId(team)).isEmpty();
		CalCalendar hidden = calendars.findById(team).orElseThrow();
		assertThat(hidden.getSyncToken()).isNull();
		assertThat(hidden.getSyncStatus()).isEqualTo("NOT_SYNCED");
		// A hidden calendar is never synced.
		assertThat(sync.syncCalendar(team).skipped()).isTrue();

		mvc.perform(post("/api/v1/calendar/google/disconnect").cookie(owner.cookie())).andExpect(status().isNoContent());
		assertThat(events.findAll().stream().filter(e -> e.getOrganizationId().equals(org))).isEmpty();
		assertThat(connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), CalConnection.PROVIDER_GOOGLE)).isEmpty();
	}

	@Test
	void jobSyncsOnlyWhatIsDue() throws Exception {
		stubFullSync();
		// (Other tests' practices share this database, so look only at this person's calendars.)
		// Never synced: both shown calendars are due.
		job.runOnce(Instant.now());
		Instant first = calendars.findById(calendarId(PRIMARY)).orElseThrow().getLastSyncedAt();
		assertThat(first).isNotNull();
		assertThat(calendars.findById(calendarId(TEAM)).orElseThrow().getLastSyncedAt()).isNotNull();
		assertThat(calendars.findById(calendarId("holidays@group.v.calendar.google.com")).orElseThrow().getLastSyncedAt()).isNull();
		// Just synced: nothing is due until the poll interval passes.
		job.runOnce(Instant.now());
		assertThat(calendars.findById(calendarId(PRIMARY)).orElseThrow().getLastSyncedAt()).isEqualTo(first);
		job.runOnce(Instant.now().plus(Duration.ofMinutes(11)));
		assertThat(calendars.findById(calendarId(PRIMARY)).orElseThrow().getLastSyncedAt()).isAfter(first);
	}
}
