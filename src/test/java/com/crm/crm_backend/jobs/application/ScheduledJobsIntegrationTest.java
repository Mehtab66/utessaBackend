package com.crm.crm_backend.jobs.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.billing.application.StripeCallException;
import com.crm.crm_backend.billing.application.StripeWebhookRetryJob;
import com.crm.crm_backend.billing.domain.StripeWebhookEvent;
import com.crm.crm_backend.billing.domain.WebhookProcessingStatus;
import com.crm.crm_backend.billing.infrastructure.StripeWebhookEventRepository;
import com.crm.crm_backend.identity.domain.PlatformRole;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.organization.domain.Organization;
import com.crm.crm_backend.shared.security.SessionCookieService;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.crm.crm_backend.timeclock.application.TcSupport;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.servlet.http.Cookie;

/** One run at a time over all servers, a saved result, one email to platform admins, and the page's buttons. */
@AutoConfigureMockMvc
@Import(ScheduledJobsIntegrationTest.Jobs.class)
class ScheduledJobsIntegrationTest extends BillingIntegrationTestBase {

	private static final String KEY = "test-job";
	private static final String URL = "/api/v1/platform/jobs/" + KEY;

	static class TestJob {
		final AtomicInteger runs = new AtomicInteger();
		volatile Runnable work = () -> { };

		@ScheduledJob(key = KEY, name = "Test job", group = "Tests", about = "Only for tests.", every = "60000")
		public void run() {
			runs.incrementAndGet();
			work.run();
		}

		@ScheduledJob(key = "test-daily", name = "Test daily", group = "Tests", about = "Only for tests.", cron = "0 0 4 * * *")
		public void daily() {
		}
	}

	@TestConfiguration
	static class Jobs {
		@Bean
		TestJob testJob() {
			return new TestJob();
		}
	}

	@MockitoBean
	JavaMailSender mail;
	@Autowired
	TestJob job;
	@Autowired
	JobRegistry registry;
	@Autowired
	JobRunner runner;
	@Autowired
	JobAlerts alerts;
	@Autowired
	JdbcTemplate jdbc;
	@Autowired
	MockMvc mvc;
	@Autowired
	TcSupport timeClock;
	@Autowired
	StripeWebhookRetryJob stripeJob;
	@Autowired
	StripeWebhookEventRepository stripeEvents;

	Cookie admin;

	@BeforeEach
	void fresh() {
		jdbc.update("DELETE FROM scheduled_jobs");
		jdbc.update("DELETE FROM scheduled_job_runs");
		runner.register(Instant.now());
		// The daily and other jobs are not due, so only the test job can alert
		jdbc.update("UPDATE scheduled_jobs SET next_run_at = NOW() + INTERVAL '1 day' WHERE job_key <> ?", KEY);
		job.runs.set(0);
		job.work = () -> { };
		when(mail.createMimeMessage()).thenAnswer(i -> new MimeMessage(Session.getInstance(new Properties())));
		User u = new User();
		u.setEmail("admin-" + UUID.randomUUID() + "@example.test");
		u.setPasswordHash("x");
		u.setFullName("Pat Admin");
		u.setPlatformRole(PlatformRole.SUPERADMIN);
		u = userRepository.saveAndFlush(u);
		admin = new Cookie(SessionCookieService.COOKIE_NAME, jwtService.generateToken(u.getId(), null, u.getEmail(), "SUPERADMIN", true, true));
	}

	private Map<String, Object> row() {
		return jdbc.queryForMap("SELECT * FROM scheduled_jobs WHERE job_key = ?", KEY);
	}

	private List<Map<String, Object>> history() {
		return jdbc.queryForList("SELECT * FROM scheduled_job_runs WHERE job_key = ? ORDER BY id", KEY);
	}

	private boolean again() {
		jdbc.update("UPDATE scheduled_jobs SET next_run_at = NOW() WHERE job_key = ?", KEY);
		return runner.runIfDue(KEY);
	}

	@Test
	void everyJobIsFoundWithItsTime() {
		assertThat(registry.all().stream().filter(j -> !j.group().equals("Tests"))).as("38, without the two fax jobs, which are off in tests").hasSize(36)
				.allSatisfy(j -> assertThat(j.every() == null).isNotEqualTo(j.cron() == null));
		assertThat(registry.get("fax-send")).isNull(); // turned off in tests
	}

	@Test
	void aJobRunsOnceAndThenWaitsForItsNextTime() {
		assertThat(runner.runIfDue(KEY)).isTrue();
		assertThat(runner.runIfDue(KEY)).isFalse();
		assertThat(job.runs).hasValue(1);
		assertThat(row()).containsEntry("last_status", "OK").containsEntry("lock_token", null);
		assertThat(history()).as("a quiet run of a frequent job").isEmpty();
		job.work = () -> JobRun.ok(3);
		again();
		assertThat(history()).singleElement().satisfies(r -> assertThat(r).containsEntry("items", 3).containsEntry("status", "OK"));
	}

	@Test
	void twoServersNeverRunTheSameJobAtTheSameTime() throws Exception {
		CountDownLatch inside = new CountDownLatch(1);
		CountDownLatch leave = new CountDownLatch(1);
		job.work = () -> {
			inside.countDown();
			try {
				leave.await(20, TimeUnit.SECONDS);
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
		};
		Thread first = new Thread(() -> runner.runIfDue(KEY));
		first.start();
		assertThat(inside.await(20, TimeUnit.SECONDS)).isTrue();
		assertThat(again()).isFalse();
		mvc.perform(post(URL + "/run").cookie(admin)).andExpect(status().isConflict());
		leave.countDown();
		first.join(20000);
		assertThat(job.runs).hasValue(1);
	}

	@Test
	void whenAServerDiesTheJobStartsAgainAndTheHistoryShowsIt() {
		jdbc.update("UPDATE scheduled_jobs SET lock_token = ?, locked_until = NOW() - INTERVAL '1 second', running_since = NOW() - INTERVAL '5 minutes' WHERE job_key = ?",
				UUID.randomUUID(), KEY);
		assertThat(runner.runIfDue(KEY)).isTrue();
		assertThat(history()).singleElement().satisfies(r -> assertThat(r).containsEntry("status", "INTERRUPTED"));
	}

	@Test
	void errorsAreSavedWithoutTheirMessageAndThePracticeIsForgotten() {
		job.work = () -> {
			TenantContext.set(UUID.randomUUID(), null, null);
			throw new IllegalStateException("Patient Jane Roe, 555-0100");
		};
		assertThat(runner.runIfDue(KEY)).isTrue();
		assertThat(row()).containsEntry("last_status", "FAILED").containsEntry("failures", 1);
		assertThat((String) row().get("last_error")).startsWith("IllegalStateException in ScheduledJobsIntegrationTest").doesNotContain("Jane");
		assertThat(TenantContext.getOrganizationId()).isNull();
	}

	@Test
	void aProblemOfOnePracticeIsNotAFailureButNothingWorkingIs() {
		job.work = () -> {
			JobRun.ok(1);
			JobRun.problem(UUID.randomUUID(), new RuntimeException());
		};
		again();
		assertThat(row()).containsEntry("last_status", "PROBLEMS").containsEntry("failures", 0);
		job.work = () -> {
			JobRun.problem(UUID.randomUUID(), new RuntimeException());
			JobRun.problem(UUID.randomUUID(), new RuntimeException());
		};
		again();
		assertThat(row()).containsEntry("last_status", "FAILED").containsEntry("last_practices", 2);
	}

	@Test
	void adminsGetOneEmailAfterThreeFailuresAndOneWhenItWorksAgain() throws Exception {
		int admins = jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE platform_role = 'SUPERADMIN'", Integer.class);
		job.work = () -> {
			throw new IllegalStateException("secret");
		};
		again();
		again();
		alerts.check(Instant.now());
		verify(mail, times(0)).send(any(MimeMessage.class));
		again();
		// The mail server is down first: it is tried again
		doThrow(new MailSendException("down")).when(mail).send(any(MimeMessage.class));
		alerts.check(Instant.now());
		assertThat(row().get("alerted_at")).isNull();
		doNothing().when(mail).send(any(MimeMessage.class));
		alerts.check(Instant.now());
		again();
		alerts.check(Instant.now());
		verify(mail, times(admins * 2)).send(any(MimeMessage.class));
		job.work = () -> { };
		again();
		alerts.check(Instant.now());
		alerts.check(Instant.now());
		ArgumentCaptor<MimeMessage> sent = ArgumentCaptor.forClass(MimeMessage.class);
		verify(mail, times(admins * 3)).send(sent.capture());
		assertThat(sent.getAllValues().get(admins).getSubject()).isEqualTo("Utessa job failing: Test job");
		assertThat(sent.getValue().getSubject()).isEqualTo("Working again: Test job");
		assertThat(row().get("first_failed_at")).isNull();
	}

	@Test
	void adminsHearAboutAJobThatStopped() throws Exception {
		jdbc.update("UPDATE scheduled_jobs SET running_since = NOW() - INTERVAL '2 hours', locked_until = NOW() + INTERVAL '2 minutes', lock_token = ? WHERE job_key = ?",
				UUID.randomUUID(), KEY);
		alerts.check(Instant.now());
		ArgumentCaptor<MimeMessage> sent = ArgumentCaptor.forClass(MimeMessage.class);
		verify(mail, org.mockito.Mockito.atLeastOnce()).send(sent.capture());
		assertThat(sent.getValue().getSubject()).isEqualTo("Utessa job stopped: Test job");
	}

	@Test
	void aDailyJobMissedTodayStillRunsButOneMissedEarlierWaits() {
		Instant noon = java.time.LocalDate.now().atTime(12, 0).atZone(java.time.ZoneId.systemDefault()).toInstant();
		String next = "SELECT next_run_at FROM scheduled_jobs WHERE job_key = 'test-daily'";
		for (long daysAgo : new long[] { 0, 1 }) {
			Instant missed = noon.minus(Duration.ofHours(8)).minus(Duration.ofDays(daysAgo));
			jdbc.update("UPDATE scheduled_jobs SET next_run_at = ? WHERE job_key = 'test-daily'", java.sql.Timestamp.from(missed));
			runner.register(noon);
			Instant planned = jdbc.queryForObject(next, java.sql.Timestamp.class).toInstant();
			assertThat(planned).isEqualTo(daysAgo == 0 ? missed : registry.get("test-daily").next(noon));
		}
	}

	@Test
	void theButtonsWorkForPlatformAdminsOnly() throws Exception {
		Organization o = practice(1);
		Cookie owner = memberSession(o.getId(), "OWNER");
		mvc.perform(get("/api/v1/platform/jobs").cookie(owner)).andExpect(status().isForbidden());
		mvc.perform(post(URL + "/pause").cookie(owner)).andExpect(status().isForbidden());

		mvc.perform(post(URL + "/pause").cookie(admin)).andExpect(status().isOk());
		assertThat(again()).as("paused").isFalse();
		mvc.perform(post(URL + "/run").cookie(admin)).andExpect(status().isConflict());
		mvc.perform(get("/api/v1/platform/jobs").cookie(admin)).andExpect(status().isOk())
				.andExpect(jsonPath("$[?(@.key == 'test-job')].status").value("PAUSED"))
				.andExpect(jsonPath("$[?(@.key == 'test-job')].pausedByName").value("Pat Admin"));
		mvc.perform(post(URL + "/resume").cookie(admin)).andExpect(status().isOk());

		assertThat(runner.runIfDue(KEY)).isTrue();
		assertThat(runner.runIfDue(KEY)).isFalse();
		mvc.perform(post(URL + "/run").cookie(admin)).andExpect(status().isOk());
		assertThat(runner.runIfDue(KEY)).isTrue();
		mvc.perform(get(URL + "/runs").cookie(admin)).andExpect(status().isOk()).andExpect(jsonPath("$[0].requestedByName").value("Pat Admin"));
		mvc.perform(post("/api/v1/platform/jobs/nothing/run").cookie(admin)).andExpect(status().isNotFound());
	}

	@Test
	void aMessageThatStripeNoLongerHasIsNotTriedForever() {
		jdbc.update("UPDATE stripe_webhook_events SET attempts = 10 WHERE processing_status <> 'PROCESSED'");
		StripeWebhookEvent e = new StripeWebhookEvent();
		e.setStripeEventId("evt_" + UUID.randomUUID());
		e.setEventType("customer.subscription.updated");
		e.setProcessingStatus(WebhookProcessingStatus.FAILED);
		e = stripeEvents.saveAndFlush(e);
		jdbc.update("UPDATE stripe_webhook_events SET updated_at = NOW() - INTERVAL '1 hour' WHERE stripe_event_id = ?", e.getStripeEventId());
		when(gateway.retrieveEvent(e.getStripeEventId())).thenThrow(new StripeCallException(StripeCallException.Outcome.REJECTED,
				org.springframework.http.HttpStatus.BAD_REQUEST, "resource_missing", "No such event", null, null));
		stripeJob.run();
		stripeJob.run();
		verify(gateway, times(1)).retrieveEvent(e.getStripeEventId());
	}

	@Test
	void jobsLeaveOutPracticesWithoutTheModule() {
		assertThat(timeClock.moduleOn(practice(1).getId())).as("in the trial").isTrue();
		assertThat(timeClock.moduleOn(practice(30).getId())).as("the trial ended").isFalse();
	}
}
