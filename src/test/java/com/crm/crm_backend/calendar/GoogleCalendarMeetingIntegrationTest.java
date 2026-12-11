package com.crm.crm_backend.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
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
import org.springframework.test.web.servlet.ResultActions;

import com.crm.crm_backend.calendar.application.GoogleClient.GoogleApiException;
import com.crm.crm_backend.calendar.application.GoogleSyncService;
import com.crm.crm_backend.calendar.application.GoogleWriteJob;
import com.crm.crm_backend.calendar.domain.CalAuditEntry;
import com.crm.crm_backend.calendar.domain.CalEvent;
import com.crm.crm_backend.calendar.infrastructure.CalCalendarRepository;
import com.crm.crm_backend.calendar.infrastructure.CalEventRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Phase 3: meetings made in Utessa reach Google exactly once (fixed event id + Meet request id), edits never
 * overwrite a newer Google version, cancel reaches Google, only the organizer may edit, and free/busy shows
 * busy blocks only for people in the same practice. Google is a small in-memory fake.
 */
class GoogleCalendarMeetingIntegrationTest extends GoogleCalendarTestBase {

	@Autowired
	GoogleWriteJob writeJob;
	@Autowired
	GoogleSyncService sync;
	@Autowired
	CalEventRepository events;
	@Autowired
	CalCalendarRepository calendars;

	static final String CAL = "/calendars/dana%40practice.example/events";

	/** One recorded write call. */
	record Call(String method, String path, JsonNode body, String ifMatch) {
	}

	final List<Call> writes = new ArrayList<>();
	/** Google's copy of each event, by id. */
	final Map<String, ObjectNode> store = new ConcurrentHashMap<>();
	/** Optional failure for the next write calls (consumed in order). */
	final List<Function<Call, RuntimeException>> failures = new ArrayList<>();
	/** Google ids whose writes always fail with 500 while listed (other tests' rows are not affected). */
	final java.util.Set<String> alwaysFail = ConcurrentHashMap.newKeySet();
	/** Events list answer for the sync. */
	volatile String listJson = "{\"items\":[],\"nextSyncToken\":\"t1\"}";
	int etags;

	final Instant start = Instant.now().truncatedTo(ChronoUnit.HOURS).plus(Duration.ofDays(2));

	@BeforeEach
	void fakeGoogle() throws Exception {
		connect(owner, "sub-1");
		when(google.calendarSend(anyString(), anyString(), anyString(), any(), any())).thenAnswer(inv -> {
			Call call = new Call(inv.getArgument(1), inv.getArgument(2), inv.getArgument(3), inv.getArgument(4));
			synchronized (writes) {
				writes.add(call);
			}
			if (alwaysFail.stream().anyMatch(id -> call.path().contains(id) || (call.body() != null && id.equals(call.body().path("id").asText())))) {
				throw new GoogleApiException(500, "Backend Error", "backendError");
			}
			if (!failures.isEmpty()) {
				RuntimeException ex = failures.remove(0).apply(call);
				if (ex != null) {
					throw ex;
				}
			}
			return answer(call);
		});
		when(google.calendarGet(anyString(), anyString())).thenAnswer(inv -> {
			String path = inv.getArgument(1);
			if (path.startsWith("/users/me/calendarList")) {
				return calendarList();
			}
			if (path.contains("/events?")) {
				return json.readTree(listJson);
			}
			String id = path.substring(path.lastIndexOf('/') + 1);
			ObjectNode e = store.get(id);
			if (e == null) {
				throw new GoogleApiException(404, "Not Found", "notFound");
			}
			return e.deepCopy();
		});
	}

	private JsonNode answer(Call call) {
		if (call.path().equals("/freeBusy")) {
			ObjectNode res = json.createObjectNode();
			ObjectNode cals = res.putObject("calendars");
			call.body().path("items").forEach(i -> {
				String id = i.path("id").asText();
				if (id.startsWith("hidden")) {
					cals.putObject(id).putArray("errors").addObject().put("reason", "notFound");
				} else {
					cals.putObject(id).putArray("busy").addObject()
							.put("start", start.toString()).put("end", start.plus(Duration.ofHours(1)).toString());
				}
			});
			return res;
		}
		String base = call.path().split("\\?")[0];
		if ("POST".equals(call.method())) {
			ObjectNode e = call.body().deepCopy();
			String id = e.path("id").asText();
			if (store.containsKey(id)) {
				throw new GoogleApiException(409, "The requested identifier already exists.", "duplicate");
			}
			finish(e);
			store.put(id, e);
			return e.deepCopy();
		}
		String id = base.substring(base.lastIndexOf('/') + 1);
		ObjectNode current = store.get(id);
		if (current == null) {
			throw new GoogleApiException(404, "Not Found", "notFound");
		}
		if ("DELETE".equals(call.method())) {
			store.remove(id);
			return json.createObjectNode();
		}
		if (call.ifMatch() != null && !call.ifMatch().equals(current.path("etag").asText())) {
			throw new GoogleApiException(412, "Precondition Failed", "conditionNotMet");
		}
		ObjectNode merged = current.deepCopy();
		call.body().fields().forEachRemaining(f -> merged.set(f.getKey(), f.getValue()));
		if (call.body().has("conferenceData") && call.body().get("conferenceData").isNull()) {
			merged.remove("conferenceData");
			merged.remove("hangoutLink");
		}
		finish(merged);
		store.put(id, merged);
		return merged.deepCopy();
	}

	/** What Google adds: etag, status, organizer, a Meet link when one was asked for. */
	private void finish(ObjectNode e) {
		e.put("etag", "\"e" + (++etags) + "\"");
		e.put("status", "confirmed");
		e.put("iCalUID", e.path("id").asText() + "@google.com");
		e.putObject("organizer").put("email", "dana@practice.example").put("self", true);
		JsonNode create = e.path("conferenceData").path("createRequest");
		if (!create.isMissingNode() && !e.has("hangoutLink")) {
			e.put("hangoutLink", "https://meet.google.com/" + create.path("requestId").asText().hashCode());
			((ObjectNode) e.get("conferenceData")).putObject("createRequest").set("status",
					json.createObjectNode().put("statusCode", "success"));
		}
	}

	private String meeting(Map<String, Object> extra) throws Exception {
		Map<String, Object> m = new java.util.HashMap<>(Map.of(
				"title", "Billing review",
				"description", "Claims and denials",
				"start", LocalDateTime.ofInstant(start, java.time.ZoneOffset.UTC).toString(),
				"end", LocalDateTime.ofInstant(start.plus(Duration.ofMinutes(30)), java.time.ZoneOffset.UTC).toString(),
				"timeZone", "UTC",
				"meet", true,
				"attendees", List.of(Map.of("email", "Sam@Partner.example"), Map.of("email", "dana@practice.example"))));
		m.putAll(extra);
		return json.writeValueAsString(m);
	}

	private ResultActions create(Person who, String body) throws Exception {
		return mvc.perform(post("/api/v1/calendar/meetings").cookie(who.cookie()).contentType(MediaType.APPLICATION_JSON).content(body));
	}

	private JsonNode created(String body) throws Exception {
		return json.readTree(create(owner, body).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
	}

	private List<Call> posts() {
		return writes.stream().filter(c -> "POST".equals(c.method()) && c.path().startsWith(CAL)).toList();
	}

	@Test
	void createSendsOneEventWithAMeetLinkAndRecordsOutsideGuests() throws Exception {
		JsonNode d = created(meeting(Map.of()));
		JsonNode e = d.get("event");
		assertThat(e.get("writeStatus").asText()).isEqualTo("NONE");
		assertThat(e.get("meetStatus").asText()).isEqualTo("READY");
		assertThat(e.get("meetUrl").asText()).startsWith("https://meet.google.com/");
		assertThat(e.get("canEdit").asBoolean()).isTrue();

		Call call = posts().get(0);
		UUID id = UUID.fromString(e.get("id").asText());
		assertThat(call.path()).contains("conferenceDataVersion=1").contains("sendUpdates=all");
		assertThat(call.body().get("id").asText()).isEqualTo(CalEvent.googleIdFor(id));
		assertThat(call.body().at("/conferenceData/createRequest/requestId").asText()).isEqualTo(CalEvent.googleIdFor(id) + "-m1");
		assertThat(call.body().at("/extendedProperties/private/utessaEventId").asText()).isEqualTo(id.toString());
		// The organizer's own address is not added as a guest; addresses are cleaned.
		assertThat(call.body().get("attendees").toString()).contains("sam@partner.example").doesNotContain("Sam@Partner");
		assertThat(d.get("description").asText()).isEqualTo("Claims and denials");

		List<CalAuditEntry> rows = audit.findTop50ByOrganizationIdOrderByCreatedAtDesc(org);
		assertThat(rows).anyMatch(a -> a.getAction().equals("MEETING_CREATED") && a.getDetail().contains("1 outside the practice")
				&& !a.getDetail().contains("Billing"));
	}

	@Test
	void networkFailureIsRetriedWithoutEverMakingADuplicate() throws Exception {
		// The first send reaches Google but the answer is lost.
		failures.add(call -> {
			answer(call);
			return new GoogleApiException(0, "Google could not be reached.", "network");
		});
		JsonNode e = created(meeting(Map.of())).get("event");
		assertThat(e.get("writeStatus").asText()).isEqualTo("PENDING");
		UUID id = UUID.fromString(e.get("id").asText());

		// The job tries again: Google says "already exists" and Utessa takes Google's copy.
		writeJob.runOnce(Instant.now().plus(Duration.ofMinutes(2)));
		CalEvent row = events.findById(id).orElseThrow();
		assertThat(row.getWriteStatus()).isEqualTo("NONE");
		assertThat(row.getMeetUrl()).isNotNull();
		List<Call> ours = posts().stream().filter(c -> c.body().path("id").asText().equals(CalEvent.googleIdFor(id))).toList();
		assertThat(ours).hasSize(2);
		assertThat(ours.get(0).body().at("/conferenceData/createRequest/requestId"))
				.isEqualTo(ours.get(1).body().at("/conferenceData/createRequest/requestId"));
		assertThat(store.keySet().stream().filter(k -> k.equals(CalEvent.googleIdFor(id)))).hasSize(1);
	}

	@Test
	void aMeetingWaitingForGoogleSurvivesAFullSync() throws Exception {
		failures.add(call -> new GoogleApiException(503, "Backend Error", "backendError"));
		UUID id = UUID.fromString(created(meeting(Map.of())).at("/event/id").asText());
		sync.syncCalendar(events.findById(id).orElseThrow().getCalendarId());
		assertThat(events.findById(id)).isPresent();
	}

	@Test
	void gaveUpAfterRetriesThenRetryButtonWorks() throws Exception {
		failures.add(call -> new GoogleApiException(500, "Backend Error", "backendError"));
		UUID id = UUID.fromString(created(meeting(Map.of())).at("/event/id").asText());
		alwaysFail.add(CalEvent.googleIdFor(id));
		for (int i = 0; i < 4; i++) {
			writeJob.runOnce(Instant.now().plus(Duration.ofHours(3)));
			events.findById(id).ifPresent(r -> {
				r.setNextWriteAt(Instant.now().minusSeconds(1));
				events.save(r);
			});
		}
		CalEvent row = events.findById(id).orElseThrow();
		assertThat(row.getWriteStatus()).isEqualTo("FAILED");
		assertThat(row.getWriteError()).startsWith("Not saved to Google");
		alwaysFail.clear();

		JsonNode after = json.readTree(mvc.perform(post("/api/v1/calendar/meetings/" + id + "/retry").cookie(owner.cookie()))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
		assertThat(after.at("/event/writeStatus").asText()).isEqualTo("NONE");
		assertThat(store).containsKey(CalEvent.googleIdFor(id));
	}

	@Test
	void googleRefusalLeavesNothingBehind() throws Exception {
		failures.add(call -> new GoogleApiException(400, "Invalid attendee email.", "invalid"));
		create(owner, meeting(Map.of())).andExpect(status().isBadRequest());
		assertThat(events.findAll().stream().filter(e -> e.getOrganizationId().equals(org))).isEmpty();
		create(owner, meeting(Map.of("attendees", List.of(Map.of("email", "not-an-email"))))).andExpect(status().isBadRequest());
		create(owner, meeting(Map.of("title", " "))).andExpect(status().isBadRequest());
	}

	@Test
	void editingUsesTheEtagAndNeverOverwritesAGoogleChange() throws Exception {
		UUID id = UUID.fromString(created(meeting(Map.of())).at("/event/id").asText());
		String gid = CalEvent.googleIdFor(id);

		// Normal edit: etag sent, Meet removed, guest answers kept.
		store.get(gid).withArray("attendees").forEach(a -> ((ObjectNode) a).put("responseStatus", "accepted"));
		store.get(gid).put("etag", "\"g-edit\"");
		events.findById(id).ifPresent(r -> {
			r.setEtag("\"g-edit\"");
			events.save(r);
		});
		JsonNode updated = json.readTree(mvc.perform(put("/api/v1/calendar/meetings/" + id).cookie(owner.cookie())
				.contentType(MediaType.APPLICATION_JSON).content(meeting(Map.of("title", "Billing review (moved)", "meet", false, "notifyGuests", false))))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
		Call patch = writes.stream().filter(c -> "PATCH".equals(c.method())).findFirst().orElseThrow();
		assertThat(patch.ifMatch()).isEqualTo("\"g-edit\"");
		assertThat(patch.path()).contains("sendUpdates=none");
		assertThat(patch.body().get("conferenceData").isNull()).isTrue();
		assertThat(updated.at("/event/title").asText()).isEqualTo("Billing review (moved)");
		assertThat(updated.at("/event/meetUrl").isNull()).isTrue();

		// Someone changes it in Google; Utessa's stale edit is refused and Google's version is shown.
		store.get(gid).put("summary", "Changed in Google").put("etag", "\"newer\"");
		mvc.perform(put("/api/v1/calendar/meetings/" + id).cookie(owner.cookie())
				.contentType(MediaType.APPLICATION_JSON).content(meeting(Map.of("title", "My stale edit"))))
				.andExpect(status().isConflict());
		CalEvent row = events.findById(id).orElseThrow();
		assertThat(row.getTitle()).isEqualTo("Changed in Google");
		assertThat(row.getWriteStatus()).isEqualTo("NONE");
		assertThat(store.get(gid).get("summary").asText()).isEqualTo("Changed in Google");
	}

	@Test
	void cancelReachesGoogleAndRemovesTheMeeting() throws Exception {
		UUID id = UUID.fromString(created(meeting(Map.of())).at("/event/id").asText());
		mvc.perform(delete("/api/v1/calendar/meetings/" + id).param("notify", "false").cookie(owner.cookie()))
				.andExpect(status().isNoContent());
		Call del = writes.stream().filter(c -> "DELETE".equals(c.method())).findFirst().orElseThrow();
		assertThat(del.path()).endsWith(CalEvent.googleIdFor(id) + "?sendUpdates=none");
		assertThat(store).isEmpty();
		assertThat(events.findById(id)).isEmpty();
		assertThat(audit.findTop50ByOrganizationIdOrderByCreatedAtDesc(org)).anyMatch(a -> a.getAction().equals("MEETING_CANCELLED"));
	}

	@Test
	void onlyTheOrganizerMayChangeAndNobodyElseCanSeeIt() throws Exception {
		// A meeting someone else organised, synced from Google.
		listJson = """
				{"items":[{"id":"theirs","status":"confirmed","etag":"\\"x\\"","summary":"Their meeting",
				 "start":{"dateTime":"%s"},"end":{"dateTime":"%s"},
				 "organizer":{"email":"boss@other.example"}}],"nextSyncToken":"t1"}""".formatted(start, start.plus(Duration.ofHours(1)));
		UUID calId = calendars.findAll().stream()
				.filter(c -> c.getProviderCalendarId().equals("dana@practice.example"))
				.filter(c -> connections.findById(c.getConnectionId()).map(x -> x.getUserId().equals(owner.userId())).orElse(false))
				.findFirst().orElseThrow().getId();
		sync.syncCalendar(calId);
		UUID theirs = events.findIdsByCalendarId(calId).get(0);
		mvc.perform(put("/api/v1/calendar/meetings/" + theirs).cookie(owner.cookie())
				.contentType(MediaType.APPLICATION_JSON).content(meeting(Map.of()))).andExpect(status().isForbidden());
		mvc.perform(delete("/api/v1/calendar/meetings/" + theirs).cookie(owner.cookie())).andExpect(status().isForbidden());

		UUID mine = UUID.fromString(created(meeting(Map.of())).at("/event/id").asText());
		Person member = person(org, "MEMBER");
		// A teammate (not connected) and a stranger can't touch it.
		mvc.perform(put("/api/v1/calendar/meetings/" + mine).cookie(member.cookie())
				.contentType(MediaType.APPLICATION_JSON).content(meeting(Map.of()))).andExpect(status().isConflict());
		Person stranger = person(practice(1).getId(), "OWNER");
		mvc.perform(delete("/api/v1/calendar/meetings/" + mine).cookie(stranger.cookie())).andExpect(status().isConflict());
		assertThat(events.findById(mine)).isPresent();
	}

	@Test
	void freeBusyIsBusyBlocksForPracticeMembersOnly() throws Exception {
		Person member = person(org, "MEMBER");
		Person stranger = person(practice(1).getId(), "OWNER");
		String body = json.writeValueAsString(Map.of(
				"userIds", List.of(owner.userId(), member.userId(), stranger.userId()),
				"from", start.toString(), "to", start.plus(Duration.ofDays(1)).toString()));
		JsonNode res = json.readTree(mvc.perform(post("/api/v1/calendar/freebusy").cookie(owner.cookie())
				.contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
		assertThat(res).hasSize(2);
		assertThat(res.toString()).doesNotContain(stranger.email()).doesNotContain("summary");
		assertThat(res.get(0).get("busy")).hasSize(1);
		Call call = writes.stream().filter(c -> c.path().equals("/freeBusy")).findFirst().orElseThrow();
		assertThat(call.body().get("items").toString()).contains("primary").contains(member.email()).doesNotContain(stranger.email());

		mvc.perform(post("/api/v1/calendar/freebusy").cookie(owner.cookie()).contentType(MediaType.APPLICATION_JSON)
				.content(json.writeValueAsString(Map.of("userIds", List.of(member.userId()), "from", start.toString(),
						"to", start.plus(Duration.ofDays(30)).toString())))).andExpect(status().isBadRequest());
	}

	@Test
	void repeatingMeetingSendsASafeRule() throws Exception {
		created(meeting(Map.of("repeat", Map.of("frequency", "WEEKDAYS", "count", 10), "meet", false)));
		Call call = posts().get(0);
		assertThat(call.body().get("recurrence").get(0).asText()).isEqualTo("RRULE:FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR;COUNT=10");
		// The local placeholder goes; Google's own copies arrive with the sync.
		assertThat(events.findAll().stream().filter(e -> e.getOrganizationId().equals(org) && e.getRecurrence() != null)).isEmpty();
		create(owner, meeting(Map.of("repeat", Map.of("frequency", "HOURLY")))).andExpect(status().isBadRequest());
	}
}
