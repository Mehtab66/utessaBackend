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

/** A small in-memory Google Calendar for meeting tests, plus a few practice members and helpers. */
abstract class GoogleMeetingFakeTestBase extends GoogleCalendarTestBase {

	@Autowired
	CalEventRepository events;
	@Autowired
	GoogleSyncService sync;
	@Autowired
	PmProjectRepository projects;
	@Autowired
	PmProjectMemberRepository projectMembers;

	final Map<String, ObjectNode> store = new ConcurrentHashMap<>();
	volatile String listJson = "{\"items\":[],\"nextSyncToken\":\"t1\"}";
	Instant start = Instant.now().truncatedTo(ChronoUnit.HOURS).plus(Duration.ofDays(2));

	Person colleague;
	Person outsiderMember;

	@BeforeEach
	void fakeGoogle() throws Exception {
		connect(owner, "sub-" + UUID.randomUUID());
		colleague = person(org, "CLINICAL");
		outsiderMember = person(org, "FRONT");
		when(google.calendarSend(anyString(), anyString(), anyString(), any(), any())).thenAnswer(inv -> {
			String method = inv.getArgument(1);
			String path = inv.getArgument(2);
			JsonNode body = inv.getArgument(3);
			String base = path.split("\\?")[0];
			String id = base.substring(base.lastIndexOf('/') + 1);
			if ("DELETE".equals(method)) {
				store.remove(id);
				return json.createObjectNode();
			}
			ObjectNode e = "POST".equals(method) ? body.deepCopy() : store.get(id).deepCopy();
			if (!"POST".equals(method)) {
				body.fields().forEachRemaining(f -> e.set(f.getKey(), f.getValue()));
			}
			e.put("etag", "\"e" + UUID.randomUUID() + "\"").put("status", "confirmed");
			e.put("iCalUID", e.path("id").asText() + "@google.com");
			e.putObject("organizer").put("email", "dana@practice.example").put("self", true);
			if (!e.path("conferenceData").path("createRequest").isMissingNode() && !e.has("hangoutLink")) {
				e.put("hangoutLink", "https://meet.google.com/abc-defg-hij");
				((ObjectNode) e.get("conferenceData")).putObject("createRequest").set("status",
						json.createObjectNode().put("statusCode", "success"));
			}
			store.put(e.path("id").asText(), e);
			return e.deepCopy();
		});
		when(google.calendarGet(anyString(), anyString())).thenAnswer(inv -> {
			String path = inv.getArgument(1);
			if (path.startsWith("/users/me/calendarList")) {
				return calendarList();
			}
			if (path.contains("/events?")) {
				return json.readTree(listJson);
			}
			throw new GoogleApiException(404, "Not Found", "notFound");
		});
	}

	// ── helpers ──────────────────────────────────────────────────────────

	JsonNode call(Person who, MockHttpServletRequestBuilder req, Object body, int expected) throws Exception {
		if (body != null) {
			req.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
		}
		String out = mvc.perform(req.cookie(who.cookie())).andExpect(status().is(expected)).andReturn().getResponse().getContentAsString();
		return out.isBlank() ? null : json.readTree(out);
	}

	Map<String, Object> meeting(String kind, List<String> guests, Object... extra) {
		Map<String, Object> m = new HashMap<>(Map.of(
				"title", "Weekly huddle",
				"start", LocalDateTime.ofInstant(start, ZoneOffset.UTC).toString(),
				"end", LocalDateTime.ofInstant(start.plus(Duration.ofMinutes(30)), ZoneOffset.UTC).toString(),
				"timeZone", "UTC",
				"meet", true,
				"attendees", guests.stream().map(g -> Map.of("email", g)).toList()));
		if (kind != null) {
			m.put("kind", kind);
		}
		for (int i = 0; i + 1 < extra.length; i += 2) {
			m.put((String) extra[i], extra[i + 1]);
		}
		return m;
	}

	ResultActions create(Person who, Map<String, Object> body) throws Exception {
		return mvc.perform(post("/api/v1/calendar/meetings").cookie(who.cookie())
				.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
	}

	JsonNode created(Map<String, Object> body) throws Exception {
		return json.readTree(create(owner, body).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
	}

	String message(ResultActions r) throws Exception {
		return json.readTree(r.andReturn().getResponse().getContentAsString()).path("message").asText();
	}

	PmProject project(boolean privateProject, Person... members) {
		TenantContext.set(org, owner.userId(), "OWNER");
		try {
			PmProject pr = new PmProject();
			pr.setOrganizationId(org);
			pr.setName("Front desk refresh");
			pr.setOwnerUserId(owner.userId());
			pr.setVisibility(privateProject ? "PRIVATE" : "OPEN");
			pr = projects.saveAndFlush(pr);
			for (Person m : members) {
				PmProjectMember pm = new PmProjectMember();
				pm.setOrganizationId(org);
				pm.setProjectId(pr.getId());
				pm.setUserId(m.userId());
				projectMembers.saveAndFlush(pm);
			}
			return pr;
		} finally {
			TenantContext.clear();
		}
	}

	JsonNode teamList(Person who, String query) throws Exception {
		String from = Instant.now().minus(Duration.ofDays(1)).toString();
		String to = Instant.now().plus(Duration.ofDays(30)).toString();
		return call(who, get("/api/v1/calendar/meetings/team?from=" + from + "&to=" + to + (query == null ? "" : "&" + query)), null, 200);
	}

}
