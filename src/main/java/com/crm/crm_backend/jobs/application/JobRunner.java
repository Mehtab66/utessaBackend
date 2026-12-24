package com.crm.crm_backend.jobs.application;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.jobs.application.JobRegistry.Job;
import com.crm.crm_backend.shared.tenant.TenantContext;

/**
 * Runs the {@link ScheduledJob} methods. The database says what is due, so several servers can share the work: a server
 * first takes the job's lock, renews it while the job runs and saves the result. Several jobs run side by side.
 */
@Component
public class JobRunner implements SmartLifecycle {

	private static final Logger log = LoggerFactory.getLogger(JobRunner.class);
	/** A server that stops renewing loses the lock after this many seconds. */
	private static final int LEASE = 180;

	private final JobRegistry registry;
	private final JobAlerts alerts;
	private final JdbcTemplate jdbc;
	private final boolean enabled;
	private final long startupDelay;
	private final int workerCount;
	private final Semaphore slots;
	/** Locks of the jobs that run on this server. */
	private final Map<String, UUID> running = new ConcurrentHashMap<>();
	private ExecutorService workers;
	private ScheduledExecutorService timers;

	private record Claim(UUID token, Instant started, String requestedBy) {
	}

	private record Old(UUID token, Timestamp since, String requestedBy, Timestamp started) {
	}

	public JobRunner(JobRegistry registry, JobAlerts alerts, JdbcTemplate jdbc, @Value("${jobs.enabled:true}") boolean enabled,
			@Value("${jobs.workers:5}") int workerCount, @Value("${jobs.startup-delay-ms:20000}") long startupDelay) {
		this.registry = registry;
		this.alerts = alerts;
		this.jdbc = jdbc;
		this.enabled = enabled;
		this.workerCount = Math.max(1, workerCount);
		this.startupDelay = startupDelay;
		this.slots = new Semaphore(this.workerCount);
	}

	// ── starting and stopping ───────────────────────────────────────────

	@Override
	public void start() {
		if (!enabled) {
			return;
		}
		register(Instant.now());
		AtomicInteger n = new AtomicInteger();
		workers = Executors.newFixedThreadPool(workerCount, r -> new Thread(r, "job-" + n.incrementAndGet()));
		timers = Executors.newScheduledThreadPool(3, r -> {
			Thread t = new Thread(r, "job-timer");
			t.setDaemon(true);
			return t;
		});
		timers.scheduleWithFixedDelay(safe(this::startDue), startupDelay, 2000, TimeUnit.MILLISECONDS);
		timers.scheduleWithFixedDelay(safe(this::renew), 30, 30, TimeUnit.SECONDS);
		timers.scheduleWithFixedDelay(safe(() -> alerts.check(Instant.now())), 60, 60, TimeUnit.SECONDS);
		log.info("{} scheduled jobs, {} at the same time", registry.all().size(), workerCount);
	}

	/** Gives running jobs a moment to finish. The lock of one that doesn't runs out by itself. */
	@Override
	public void stop() {
		if (timers == null) {
			return;
		}
		timers.shutdownNow();
		workers.shutdown();
		try {
			if (!workers.awaitTermination(20, TimeUnit.SECONDS)) {
				workers.shutdownNow();
			}
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
		timers = null;
	}

	@Override
	public boolean isRunning() {
		return timers != null;
	}

	/** An error must not end the timer. */
	private static Runnable safe(Runnable r) {
		return () -> {
			try {
				r.run();
			} catch (RuntimeException ex) {
				log.warn("Scheduled jobs: {}", ex.toString());
			}
		};
	}

	/** New jobs get a row. A daily job that was missed today still runs; one missed on an earlier day waits for its next time. */
	void register(Instant now) {
		for (Job j : registry.all()) {
			Timestamp next = Timestamp.from(j.every() != null ? now : j.next(now));
			int added = jdbc.update("INSERT INTO scheduled_jobs (job_key, next_run_at) VALUES (?, ?) ON CONFLICT DO NOTHING", j.key(), next);
			if (added > 0) {
				continue;
			}
			if (j.every() != null) {
				// The timer may have been made shorter
				jdbc.update("UPDATE scheduled_jobs SET next_run_at = LEAST(next_run_at, ?) WHERE job_key = ?", Timestamp.from(j.next(now)), j.key());
			} else {
				Instant planned = jdbc.queryForObject("SELECT next_run_at FROM scheduled_jobs WHERE job_key = ?", Timestamp.class, j.key()).toInstant();
				if (planned.isAfter(now) || !day(planned).equals(day(now))) {
					jdbc.update("UPDATE scheduled_jobs SET next_run_at = ? WHERE job_key = ? AND next_run_at = ?", next, j.key(), Timestamp.from(planned));
				}
			}
		}
	}

	private static LocalDate day(Instant at) {
		return LocalDate.ofInstant(at, ZoneId.systemDefault());
	}

	// ── running ─────────────────────────────────────────────────────────

	/** Starts what is due, the longest waiting first, while a worker is free. */
	private void startDue() {
		for (String key : jdbc.queryForList("SELECT job_key FROM scheduled_jobs WHERE next_run_at <= NOW() AND paused_at IS NULL "
				+ "AND (locked_until IS NULL OR locked_until < NOW()) ORDER BY next_run_at", String.class)) {
			Job j = registry.get(key);
			if (j == null) {
				continue;
			}
			if (!slots.tryAcquire()) {
				return;
			}
			boolean handed = false;
			try {
				Claim c = claim(j);
				if (c != null) {
					workers.execute(() -> {
						try {
							run(j, c);
						} finally {
							slots.release();
						}
					});
					handed = true;
				}
			} finally {
				if (!handed) {
					slots.release();
				}
			}
		}
	}

	/** Runs the job on this thread when it is due and free. For tests. */
	boolean runIfDue(String key) {
		Job j = registry.get(key);
		Claim c = claim(j);
		if (c == null) {
			return false;
		}
		run(j, c);
		return true;
	}

	/** Takes the lock, or null when the job is not due, is paused or runs somewhere else. */
	private Claim claim(Job j) {
		UUID token = UUID.randomUUID();
		List<Old> found = jdbc.query("UPDATE scheduled_jobs j SET lock_token = ?, locked_until = NOW() + make_interval(secs => ?), running_since = NOW(), "
				+ "last_started_at = NOW(), requested_by_name = NULL FROM (SELECT job_key, lock_token, running_since, requested_by_name FROM scheduled_jobs "
				+ "WHERE job_key = ? AND next_run_at <= NOW() AND paused_at IS NULL AND (locked_until IS NULL OR locked_until < NOW()) FOR UPDATE) o "
				+ "WHERE j.job_key = o.job_key RETURNING o.lock_token, o.running_since, o.requested_by_name, j.running_since",
				(rs, i) -> new Old(rs.getObject(1, UUID.class), rs.getTimestamp(2), rs.getString(3), rs.getTimestamp(4)), token, LEASE, j.key());
		if (found.isEmpty()) {
			return null;
		}
		Old old = found.get(0);
		running.put(j.key(), token);
		if (old.token() != null) {
			jdbc.update("INSERT INTO scheduled_job_runs (job_key, started_at, finished_at, status) VALUES (?, ?, NOW(), 'INTERRUPTED')", j.key(), old.since());
		}
		return new Claim(token, old.started().toInstant(), old.requestedBy());
	}

	private void run(Job j, Claim c) {
		JobRun r = JobRun.begin();
		try {
			j.call();
		} catch (Throwable ex) {
			JobRun.failed(ex);
			log.warn("Scheduled job {} failed", j.key(), ex);
		} finally {
			JobRun.end();
			TenantContext.clear();
			try {
				finish(j, c, r);
			} catch (RuntimeException ex) {
				// The lock runs out and the job starts again
				log.warn("The result of scheduled job {} could not be saved: {}", j.key(), ex.toString());
			} finally {
				running.remove(j.key(), c.token());
			}
		}
	}

	private void finish(Job j, Claim c, JobRun r) {
		boolean bad = "FAILED".equals(r.status());
		int kept = jdbc.update("UPDATE scheduled_jobs SET lock_token = NULL, locked_until = NULL, running_since = NULL, last_finished_at = NOW(), next_run_at = ?, "
				+ "last_status = ?, last_items = ?, last_problems = ?, last_practices = ?, last_error = ?, "
				+ (bad ? "failures = failures + 1, first_failed_at = CASE WHEN failures = 0 THEN NOW() ELSE first_failed_at END"
						: "failures = 0, last_ok_at = NOW(), first_failed_at = CASE WHEN alerted_at IS NULL THEN NULL ELSE first_failed_at END")
				+ " WHERE job_key = ? AND lock_token = ?", Timestamp.from(j.next(Instant.now())), r.status(), r.items(), r.problems(), r.practices(), r.error(),
				j.key(), c.token());
		if (kept == 0) {
			log.warn("Scheduled job {} lost its lock while it was running", j.key());
		}
		if (!j.frequent() || r.items() > 0 || r.problems() > 0 || c.requestedBy() != null) {
			jdbc.update("INSERT INTO scheduled_job_runs (job_key, started_at, finished_at, status, items, problems, error, requested_by_name) "
					+ "VALUES (?, ?, NOW(), ?, ?, ?, ?, ?)", j.key(), Timestamp.from(c.started()), r.status(), r.items(), r.problems(), r.error(), c.requestedBy());
		}
	}

	private void renew() {
		running.forEach((key, token) -> jdbc.update("UPDATE scheduled_jobs SET locked_until = NOW() + make_interval(secs => ?) WHERE job_key = ? AND lock_token = ?",
				LEASE, key, token));
	}

	/** History stays 90 days; good runs of the jobs that run every few seconds or minutes stay 7 days. */
	public int prune() {
		int gone = jdbc.update("DELETE FROM scheduled_job_runs WHERE started_at < NOW() - INTERVAL '90 days'");
		for (Job j : registry.all()) {
			if (j.frequent()) {
				gone += jdbc.update("DELETE FROM scheduled_job_runs WHERE job_key = ? AND status = 'OK' AND started_at < NOW() - INTERVAL '7 days'", j.key());
			}
		}
		return gone;
	}
}
