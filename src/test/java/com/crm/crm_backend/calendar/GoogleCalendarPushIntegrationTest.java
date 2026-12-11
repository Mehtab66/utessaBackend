package com.crm.crm_backend.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

import com.crm.crm_backend.calendar.application.GoogleClient.GoogleApiException;
import com.crm.crm_backend.calendar.application.GoogleConfig;
import com.crm.crm_backend.calendar.application.GooglePushJob;
import com.crm.crm_backend.calendar.application.GooglePushService;
import com.crm.crm_backend.calendar.application.GoogleSyncJob;
import com.crm.crm_backend.calendar.application.GoogleSyncService;
import com.crm.crm_backend.calendar.domain.CalCalendar;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.domain.CalEvent;
import com.crm.crm_backend.calendar.infrastructure.CalCalendarRepository;
import com.crm.crm_backend.calendar.infrastructure.CalEventRepository;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Phase 4: Google push notifications. Channels are opened, renewed and stopped; a notice is accepted only with
 * the right channel token, handled once, and leads to a quick sync; the poll still works; bell alerts and the
 * sync history show only the person's own connection.
 */
@TestPropertySource(properties = "google.webhook-base-url=https://hooks.example.test")
class GoogleCalendarPushIntegrationTest extends GoogleCalendarTestBase {

	@Autowired
	GooglePushService push;
	@Autowired
	GooglePushJob pushJob;
	@Autowired
	GoogleSyncJob syncJob;
	@Autowired
	GoogleSyncService sync;
	@Autowired
	CalCalendarRepository calendars;
	@Autowired
	CalEventRepository events;
	@Autowired
	JdbcTemplate jdbc;

	/** watch / stop calls made to Google. */
	final List<JsonNode> watches = new ArrayList<>();
	final List<JsonNode> stops = new ArrayList<>();
	int resources;
	volatile Instant expiration = Instant.now().plus(Duration.ofDays(7));

	CalCalendar primary;

	@BeforeEach
	void connectAndFakeGoogle() throws Exception {
		connect(owner, "sub-" + UUID.randomUUID());
		when(google.calendarSend(anyString(), eq("POST"), contains("/events/watch"), any(), any())).thenAnswer(inv -> {
			JsonNode body = inv.getArgument(3);
			synchronized (watches) {
				watches.add(body);
			}
			return json.createObjectNode().put("kind", "api#channel").put("id", body.path("id").asText())
					.put("resourceId", "res-" + (++resources)).put("expiration", String.valueOf(expiration.toEpochMilli()));
		});
		when(google.calendarSend(anyString(), eq("POST"), eq("/channels/stop"), any(), any())).thenAnswer(inv -> {
			synchronized (stops) {
				stops.add(inv.getArgument(3));
			}
			return json.createObjectNode();
		});
		when(google.calendarGet(anyString(), contains("/events?"))).thenReturn(json.readTree("{\"items\":[],\"nextSyncToken\":\"t1\"}"));
		primary = mine().stream().filter(CalCalendar::isPrimary).findFirst().orElseThrow();
	}

	private List<CalCalendar> mine() {
		UUID conn = connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), CalConnection.PROVIDER_GOOGLE).orElseThrow().getId();
		return calendars.findByConnectionIdOrderByPrimaryDescNameAsc(conn);
	}

	private CalCalendar reload(CalCalendar c) {
		return calendars.findById(c.getId()).orElseThrow();
	}

	private ResultActions notice(String channel, String token, String resource, String state, long number) throws Exception {
		var req = post("/api/v1/calendar/google/push")
				.header("X-Goog-Resource-State", state).header("X-Goog-Message-Number", String.valueOf(number));
		if (channel != null) {
			req.header("X-Goog-Channel-ID", channel);
		}
		if (token != null) {
			req.header("X-Goog-Channel-Token", token);
		}
		if (resource != null) {
			req.header("X-Goog-Resource-ID", resource);
		}
		// No Utessa cookie: Google calls this address directly.
		return mvc.perform(req);
	}

	private JsonNode watchFor(String channelId) {
		return watches.stream().filter(w -> w.path("id").asText().equals(channelId)).findFirst().orElseThrow();
	}

	@Test
	void channelsAreOpenedAndANoticeSyncsTheCalendarOnce() throws Exception {
		push.renewDue(Instant.now());
		CalCalendar cal = reload(primary);
		assertThat(cal.getPushChannelId()).isNotNull();
		assertThat(cal.hasLivePush(Instant.now())).isTrue();
		JsonNode watch = watchFor(cal.getPushChannelId());
		assertThat(watch.path("address").asText()).isEqualTo("https://hooks.example.test/api/v1/calendar/google/push");
		assertThat(watch.path("type").asText()).isEqualTo("web_hook");
		String token = watch.path("token").asText();
		// Only a hash of the secret is stored.
		assertThat(cal.getPushTokenHash()).isNotEqualTo(token).hasSize(64);
		// Busy-only and hidden calendars get no channel; shown calendars Utessa can read do.
		assertThat(mine()).allSatisfy(c -> assertThat(c.getPushChannelId() != null).isEqualTo(c.isShown() && c.canReadEvents()));

		// The first "sync" notice of a channel needs nothing.
		notice(cal.getPushChannelId(), token, cal.getPushResourceId(), "sync", 1).andExpect(status().isOk());
		assertThat(reload(cal).getSyncRequestedAt()).isNull();

		// A change: the calendar is flagged, a repeat of the same notice is ignored.
		notice(cal.getPushChannelId(), token, cal.getPushResourceId(), "exists", 2).andExpect(status().isOk());
		Instant flagged = reload(cal).getSyncRequestedAt();
		assertThat(flagged).isNotNull();
		notice(cal.getPushChannelId(), token, cal.getPushResourceId(), "exists", 2).andExpect(status().isOk());
		assertThat(jdbc.queryForObject("select count(*) from cal_push_notifications where channel_id = ?", Long.class,
				cal.getPushChannelId())).isEqualTo(2);

		pushJob.runRequested(Instant.now());
		CalCalendar after = reload(cal);
		assertThat(after.getSyncRequestedAt()).isNull();
		assertThat(after.getSyncStatus()).isEqualTo("OK");
		assertThat(after.getSyncToken()).isEqualTo("t1");
	}

	@Test
	void forgedOrUnknownNoticesChangeNothing() throws Exception {
		push.renewDue(Instant.now());
		CalCalendar cal = reload(primary);
		String token = watchFor(cal.getPushChannelId()).path("token").asText();

		notice(cal.getPushChannelId(), "guessed-token", cal.getPushResourceId(), "exists", 5).andExpect(status().isForbidden());
		notice(cal.getPushChannelId(), null, cal.getPushResourceId(), "exists", 6).andExpect(status().isForbidden());
		notice(cal.getPushChannelId(), token, "someone-elses-resource", "exists", 7).andExpect(status().isForbidden());
		notice(UUID.randomUUID().toString(), token, cal.getPushResourceId(), "exists", 8).andExpect(status().isOk());
		notice(null, null, null, "exists", 9).andExpect(status().isOk());
		assertThat(reload(cal).getSyncRequestedAt()).isNull();
		assertThat(jdbc.queryForObject("select count(*) from cal_push_notifications where channel_id = ?", Long.class,
				cal.getPushChannelId())).isZero();
	}

	@Test
	void channelsAreRenewedBeforeTheyExpireAndTheOldOneIsStopped() throws Exception {
		push.renewDue(Instant.now());
		CalCalendar first = reload(primary);
		int before = watches.size();

		// Not due yet: nothing new.
		push.renewDue(Instant.now());
		assertThat(watches).hasSize(before);
		assertThat(reload(primary).getPushChannelId()).isEqualTo(first.getPushChannelId());

		// Less than a day left: a new channel, and the old one is closed at Google.
		push.renewDue(first.getPushExpiresAt().minus(Duration.ofHours(2)));
		CalCalendar renewed = reload(primary);
		assertThat(renewed.getPushChannelId()).isNotEqualTo(first.getPushChannelId());
		assertThat(stops).anyMatch(s -> s.path("id").asText().equals(first.getPushChannelId())
				&& s.path("resourceId").asText().equals(first.getPushResourceId()));
		// Notices for the old channel are now ignored.
		String oldToken = watchFor(first.getPushChannelId()).path("token").asText();
		notice(first.getPushChannelId(), oldToken, first.getPushResourceId(), "exists", 3).andExpect(status().isOk());
		assertThat(reload(primary).getSyncRequestedAt()).isNull();
	}

	@Test
	void hidingACalendarOrDisconnectingStopsItsChannels() throws Exception {
		push.renewDue(Instant.now());
		CalCalendar team = mine().stream().filter(c -> c.getName().equals("Team")).findFirst().orElseThrow();
		String teamChannel = team.getPushChannelId();
		assertThat(teamChannel).isNotNull();

		mvc.perform(put("/api/v1/calendar/google/calendars/" + team.getId()).cookie(owner.cookie())
				.contentType(MediaType.APPLICATION_JSON).content("{\"shown\":false}")).andExpect(status().isOk());
		assertThat(stops).anyMatch(s -> s.path("id").asText().equals(teamChannel));
		assertThat(reload(team).getPushChannelId()).isNull();

		String primaryChannel = reload(primary).getPushChannelId();
		mvc.perform(post("/api/v1/calendar/google/disconnect").cookie(owner.cookie())).andExpect(status().is2xxSuccessful());
		assertThat(stops).anyMatch(s -> s.path("id").asText().equals(primaryChannel));
		assertThat(calendars.findByPushChannelId(primaryChannel)).isEmpty();
	}

	@Test
	void whenGoogleRefusesAChannelThePollCarriesOnAndItIsTriedLater() throws Exception {
		when(google.calendarSend(anyString(), eq("POST"), contains("/events/watch"), any(), any()))
				.thenThrow(new GoogleApiException(400, "Unauthorized WebHook callback channel", "push.webhookUrlUnauthorized"));
		Instant now = Instant.now();
		push.renewDue(now);
		CalCalendar cal = reload(primary);
		assertThat(cal.getPushChannelId()).isNull();
		assertThat(cal.getPushError()).contains("Unauthorized WebHook");
		assertThat(cal.getPushRetryAt()).isAfter(now.plus(Duration.ofMinutes(59)));
		JsonNode list = getJson(owner, "/api/v1/calendar/google/calendars");
		assertThat(list.toString()).contains("\"liveUpdates\":false").contains("Live updates not available");

		// No channel: the ten-minute poll still runs.
		cal.setLastSyncedAt(now.minus(Duration.ofMinutes(11)));
		assertThat(syncJob.isDue(cal, now)).isTrue();
	}

	@Test
	void withALiveChannelThePollIsOnlyAnHourlyBackstop() {
		Instant now = Instant.now();
		CalCalendar cal = new CalCalendar();
		cal.setPushChannelId("c");
		cal.setPushExpiresAt(now.plus(Duration.ofDays(3)));
		cal.setLastSyncedAt(now.minus(Duration.ofMinutes(20)));
		assertThat(syncJob.isDue(cal, now)).isFalse();
		cal.setLastSyncedAt(now.minus(Duration.ofMinutes(61)));
		assertThat(syncJob.isDue(cal, now)).isTrue();
		// An expired channel counts as none.
		cal.setPushExpiresAt(now.minusSeconds(1));
		cal.setLastSyncedAt(now.minus(Duration.ofMinutes(11)));
		assertThat(syncJob.isDue(cal, now)).isTrue();
	}

	@Test
	void pushNeedsAPublicHttpsAddress() {
		assertThat(config("https://api.example.com/").pushAddress()).isEqualTo("https://api.example.com/api/v1/calendar/google/push");
		assertThat(config("https://api.example.com").pushEnabled()).isTrue();
		assertThat(config("").pushEnabled()).isFalse();
		assertThat(config("http://api.example.com").pushEnabled()).isFalse();
		assertThat(config("https://localhost:8080").pushEnabled()).isFalse();
	}

	private static GoogleConfig config(String hook) {
		return new GoogleConfig("true", "id.apps.googleusercontent.com", "secret", "", "", hook, "8080", "");
	}

	@Test
	void rateLimitedSyncWaitsAtLeastFifteenMinutes() throws Exception {
		when(google.calendarGet(anyString(), contains("/events?")))
				.thenThrow(new GoogleApiException(403, "Rate Limit Exceeded", "rateLimitExceeded"));
		Instant before = Instant.now();
		sync.syncCalendar(primary.getId());
		CalCalendar cal = reload(primary);
		assertThat(cal.getSyncStatus()).isEqualTo("ERROR");
		assertThat(cal.getNextSyncAfter()).isAfter(before.plus(Duration.ofMinutes(14)));
		// A flagged calendar waits for the back-off too.
		calendars.requestSync(cal.getId(), Instant.now());
		pushJob.runRequested(Instant.now());
		assertThat(reload(cal).getSyncRequestedAt()).isNotNull();
	}

	@Test
	void bellAlertsAndSyncHistoryAreYourOwn() throws Exception {
		CalConnection c = connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), CalConnection.PROVIDER_GOOGLE).orElseThrow();
		sync.syncCalendar(primary.getId());
		assertThat(getJson(owner, "/api/v1/calendar/google/alerts")).isEmpty();
		JsonNode history = getJson(owner, "/api/v1/calendar/google/sync-history");
		assertThat(history).isNotEmpty();
		assertThat(history.get(0).path("calendarName").asText()).isEqualTo("Dana");
		assertThat(history.get(0).path("direction").asText()).isEqualTo("IN");

		CalEvent failed = new CalEvent();
		failed.setOrganizationId(org);
		failed.setConnectionId(c.getId());
		failed.setCalendarId(primary.getId());
		failed.setProviderEventId(UUID.randomUUID().toString().replace("-", ""));
		failed.setTitle("Payer follow-up");
		failed.setStartsAt(Instant.now().plus(Duration.ofDays(1)));
		failed.setEndsAt(Instant.now().plus(Duration.ofDays(1)).plus(Duration.ofMinutes(30)));
		failed.setOrigin(CalEvent.ORIGIN_UTESSA);
		failed.setWriteStatus(CalEvent.WRITE_FAILED);
		failed.setWriteAction(CalEvent.ACTION_CREATE);
		failed = events.save(failed);
		c.setStatus(CalConnection.NEEDS_RECONNECT);
		connections.save(c);

		JsonNode alerts = getJson(owner, "/api/v1/calendar/google/alerts");
		assertThat(alerts).hasSize(2);
		assertThat(alerts.get(0).path("kind").asText()).isEqualTo("RECONNECT");
		assertThat(alerts.get(1).path("kind").asText()).isEqualTo("NOT_SAVED");
		assertThat(alerts.get(1).path("title").asText()).contains("Payer follow-up");
		assertThat(alerts.get(1).path("link").asText()).isEqualTo("/app/calendar?event=" + failed.getId());

		// A teammate and another practice see none of it.
		Person member = person(org, "MEMBER");
		assertThat(getJson(member, "/api/v1/calendar/google/alerts")).isEmpty();
		assertThat(getJson(member, "/api/v1/calendar/google/sync-history")).isEmpty();
		Person stranger = person(practice(1).getId(), "OWNER");
		assertThat(getJson(stranger, "/api/v1/calendar/google/alerts")).isEmpty();
	}
}
