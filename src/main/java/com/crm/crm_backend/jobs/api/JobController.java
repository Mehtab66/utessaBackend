package com.crm.crm_backend.jobs.api;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.jobs.application.JobRegistry;
import com.crm.crm_backend.jobs.application.JobRegistry.Job;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** The Scheduled jobs page of the platform admins. */
@RestController
@RequestMapping("/api/v1/platform/jobs")
public class JobController {

	private static final Logger log = LoggerFactory.getLogger(JobController.class);

	/** {@code status}: NEVER, RUNNING, PAUSED, or the result of the last run: OK, PROBLEMS, FAILED. */
	public record JobRow(String key, String name, String group, String about, Long everyMs, String cron, String status, Instant nextRunAt,
			Instant lastStartedAt, Long lastMs, int items, int problems, String error, Instant lastOkAt, int failures, String pausedByName, Instant pausedAt) {
	}

	public record RunRow(long id, Instant startedAt, long ms, String status, int items, int problems, String error, String requestedByName) {
	}

	private final JobRegistry registry;
	private final JdbcTemplate jdbc;
	private final UserRepository users;

	public JobController(JobRegistry registry, JdbcTemplate jdbc, UserRepository users) {
		this.registry = registry;
		this.jdbc = jdbc;
		this.users = users;
	}

	@GetMapping
	public List<JobRow> list(@AuthenticationPrincipal UserPrincipal p) {
		requireAdmin(p);
		Map<String, JobRow> saved = new HashMap<>();
		jdbc.query("SELECT *, locked_until > NOW() AS running FROM scheduled_jobs", rs -> {
			Job j = registry.get(rs.getString("job_key"));
			if (j != null) {
				saved.put(j.key(), row(j, rs));
			}
		});
		return registry.all().stream().map(j -> saved.getOrDefault(j.key(), new JobRow(j.key(), j.name(), j.group(), j.about(), every(j), cron(j),
				"NEVER", null, null, null, 0, 0, null, null, 0, null, null)))
				.sorted(Comparator.comparing(JobRow::group).thenComparing(JobRow::name)).toList();
	}

	@GetMapping("/{key}/runs")
	public List<RunRow> runs(@AuthenticationPrincipal UserPrincipal p, @PathVariable String key) {
		requireAdmin(p);
		require(key);
		return jdbc.query("SELECT * FROM scheduled_job_runs WHERE job_key = ? ORDER BY started_at DESC, id DESC LIMIT 100", (rs, i) -> new RunRow(rs.getLong("id"),
				at(rs, "started_at"), at(rs, "finished_at").toEpochMilli() - at(rs, "started_at").toEpochMilli(), rs.getString("status"), rs.getInt("items"),
				rs.getInt("problems"), rs.getString("error"), rs.getString("requested_by_name")), key);
	}

	@PostMapping("/{key}/run")
	public void run(@AuthenticationPrincipal UserPrincipal p, @PathVariable String key) {
		String who = requireAdmin(p);
		require(key);
		if (jdbc.update("UPDATE scheduled_jobs SET next_run_at = NOW(), requested_by_name = ? WHERE job_key = ? AND paused_at IS NULL "
				+ "AND (locked_until IS NULL OR locked_until < NOW())", who, key) == 0) {
			throw ApiException.conflict(jdbc.queryForList("SELECT 1 FROM scheduled_jobs WHERE job_key = ? AND paused_at IS NOT NULL", key).isEmpty()
					? "This job is already running." : "This job is paused. Resume it first.");
		}
		log.info("Scheduled job {} was started by user {}", key, p.userId());
	}

	/** A run that is going on is finished first. */
	@PostMapping("/{key}/pause")
	public void pause(@AuthenticationPrincipal UserPrincipal p, @PathVariable String key) {
		String who = requireAdmin(p);
		require(key);
		jdbc.update("UPDATE scheduled_jobs SET paused_at = NOW(), paused_by_name = ? WHERE job_key = ? AND paused_at IS NULL", who, key);
		log.info("Scheduled job {} was paused by user {}", key, p.userId());
	}

	/** Runs that were missed are not made up for. */
	@PostMapping("/{key}/resume")
	public void resume(@AuthenticationPrincipal UserPrincipal p, @PathVariable String key) {
		requireAdmin(p);
		Job j = require(key);
		Instant now = Instant.now();
		jdbc.update("UPDATE scheduled_jobs SET paused_at = NULL, paused_by_name = NULL, requested_by_name = NULL, next_run_at = ? WHERE job_key = ? AND paused_at IS NOT NULL",
				Timestamp.from(j.nextAfterPause(now)), key);
		log.info("Scheduled job {} was resumed by user {}", key, p.userId());
	}

	private JobRow row(Job j, ResultSet rs) throws SQLException {
		Instant started = at(rs, "last_started_at");
		Instant finished = at(rs, "last_finished_at");
		String last = rs.getString("last_status");
		String status = rs.getBoolean("running") ? "RUNNING" : at(rs, "paused_at") != null ? "PAUSED" : last == null ? "NEVER" : last;
		return new JobRow(j.key(), j.name(), j.group(), j.about(), every(j), cron(j), status, at(rs, "next_run_at"), started,
				started == null || finished == null || finished.isBefore(started) ? null : finished.toEpochMilli() - started.toEpochMilli(),
				rs.getInt("last_items"), rs.getInt("last_problems"), rs.getString("last_error"), at(rs, "last_ok_at"), rs.getInt("failures"),
				rs.getString("paused_by_name"), at(rs, "paused_at"));
	}

	private static Long every(Job j) {
		return j.every() == null ? null : j.every().toMillis();
	}

	private static String cron(Job j) {
		return Objects.toString(j.cron(), null);
	}

	private static Instant at(ResultSet rs, String column) throws SQLException {
		Timestamp t = rs.getTimestamp(column);
		return t == null ? null : t.toInstant();
	}

	private Job require(String key) {
		Job j = registry.get(key);
		if (j == null) {
			throw ApiException.notFound("Job not found.");
		}
		return j;
	}

	/** The person's name, for the history. */
	private String requireAdmin(UserPrincipal p) {
		if (p == null || !p.superAdmin()) {
			throw ApiException.forbidden("Platform console is for super admins only.");
		}
		return users.findById(p.userId()).map(User::getFullName).orElse("Platform admin");
	}
}
