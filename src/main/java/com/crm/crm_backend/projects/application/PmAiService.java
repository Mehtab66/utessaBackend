package com.crm.crm_backend.projects.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.projects.api.PmDtos.AiSummaryView;
import com.crm.crm_backend.projects.domain.PmAiSummary;
import com.crm.crm_backend.projects.domain.PmProject;
import com.crm.crm_backend.projects.domain.PmSettings;
import com.crm.crm_backend.projects.domain.PmTask;
import com.crm.crm_backend.projects.infrastructure.PmAiSummaryRepository;
import com.crm.crm_backend.projects.infrastructure.PmProjectRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.net.SystemTrust;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Task / project AI summaries and deadline-risk warnings. Uses Anthropic when configured;
 * otherwise a deterministic heuristic so the feature still works in local/dev.
 */
@Service
public class PmAiService {

	private static final Logger log = LoggerFactory.getLogger(PmAiService.class);

	private final PmAiSummaryRepository summaries;
	private final PmTaskRepository tasks;
	private final PmProjectRepository projects;
	private final PmSupport support;
	private final PmAccess access;
	private final PmAlertService alerts;
	private final String model;
	private final AnthropicClient client;

	public PmAiService(PmAiSummaryRepository summaries, PmTaskRepository tasks, PmProjectRepository projects,
			PmSupport support, PmAccess access, PmAlertService alerts,
			@Value("${assistant.api-key:}") String apiKey,
			@Value("${assistant.model:claude-opus-5-5}") String model) {
		this.summaries = summaries;
		this.tasks = tasks;
		this.projects = projects;
		this.support = support;
		this.access = access;
		this.alerts = alerts;
		this.model = model;
		this.client = apiKey == null || apiKey.isBlank() ? null
				: AnthropicOkHttpClient.builder()
						.apiKey(apiKey.trim())
						.sslSocketFactory(SystemTrust.sslContext().getSocketFactory())
						.trustManager(SystemTrust.trustManager())
						.timeout(Duration.ofSeconds(60))
						.build();
	}

	@Transactional
	public AiSummaryView summarizeTask(UserPrincipal p, UUID taskId) {
		support.require(p);
		UUID org = p.organizationId();
		PmSettings settings = support.settings(org);
		if (!settings.isAiTaskSummaries()) {
			throw ApiException.badRequest("Turn on AI task summaries in Customize → Reminders.");
		}
		PmTask t = tasks.findByIdAndOrganizationId(taskId, org)
				.orElseThrow(() -> ApiException.notFound("Task not found."));
		PmProject pr = projects.findByIdAndOrganizationId(t.getProjectId(), org)
				.orElseThrow(() -> ApiException.notFound("Project not found."));
		access.project(p, pr.getId());
		String hash = hash(t.getTitle() + "|" + nullSafe(t.getNotes()) + "|" + t.getPriority() + "|" + t.getDueDate());
		return upsert(org, "TASK", t.getId(), "SUMMARY", hash, () -> summarizeText(t, pr), null);
	}

	@Transactional
	public AiSummaryView deadlineRisk(UserPrincipal p, UUID taskId) {
		support.require(p);
		UUID org = p.organizationId();
		PmSettings settings = support.settings(org);
		if (!settings.isAiDeadlineWarnings()) {
			throw ApiException.badRequest("Turn on AI deadline warnings in Customize → Reminders.");
		}
		PmTask t = tasks.findByIdAndOrganizationId(taskId, org)
				.orElseThrow(() -> ApiException.notFound("Task not found."));
		PmProject pr = projects.findByIdAndOrganizationId(t.getProjectId(), org)
				.orElseThrow(() -> ApiException.notFound("Project not found."));
		access.project(p, pr.getId());
		String risk = heuristicRisk(org, t);
		String hash = hash(t.getTitle() + "|" + t.getDueDate() + "|" + t.getPriority() + "|" + risk);
		String text = "Deadline risk " + risk + " for \"" + t.getTitle() + "\" in " + pr.getName()
				+ (t.getDueDate() == null ? " (no due date)." : " (due " + t.getDueDate() + ").");
		return upsert(org, "TASK", t.getId(), "DEADLINE_RISK", hash, () -> text, risk);
	}

	/** Scans open tasks and alerts leads when risk is HIGH. */
	@Transactional
	public int scanDeadlineRisks() {
		int n = 0;
		for (UUID org : projects.findDistinctOrganizationIds()) {
			PmSettings s = support.settings(org);
			if (!s.isAiDeadlineWarnings() || !support.moduleOn(org, BillingModule.PROJECTS)) {
				continue;
			}
			LocalDate today = support.today(org);
			List<PmTask> due = tasks.findOpenDueBy(org, today.plusDays(3));
			for (PmTask t : due) {
				String risk = heuristicRisk(org, t);
				if (!"HIGH".equals(risk)) {
					continue;
				}
				PmProject pr = projects.findById(t.getProjectId()).orElse(null);
				if (pr == null || pr.isArchived()) {
					continue;
				}
				String text = "High deadline risk: \"" + t.getTitle() + "\" in " + pr.getName()
						+ (t.getDueDate() == null ? "." : " due " + t.getDueDate() + ".");
				upsert(org, "TASK", t.getId(), "DEADLINE_RISK",
						hash(t.getId() + "|" + t.getDueDate() + "|" + risk), () -> text, risk);
				alerts.notify(org, access.leads(pr), null, PmAlertService.safeAlert("DEADLINE_RISK",
						"Deadline risk: " + t.getTitle(), text, TaskService.link(t),
						"risk:" + t.getId() + ":" + t.getDueDate(), t));
				n++;
			}
		}
		return n;
	}

	private AiSummaryView upsert(UUID org, String entityType, UUID entityId, String kind, String hash,
			java.util.function.Supplier<String> textFn, String risk) {
		var existing = summaries.findByEntityTypeAndEntityIdAndKind(entityType, entityId, kind);
		if (existing.isPresent() && hash.equals(existing.get().getSourceHash())) {
			PmAiSummary e = existing.get();
			return new AiSummaryView(e.getEntityId(), e.getEntityType(), e.getKind(), e.getSummaryText(), e.getRiskLevel(),
					e.getModel(), e.getUpdatedAt(), e.getModel() != null && !"heuristic".equals(e.getModel()));
		}
		String text = textFn.get();
		PmAiSummary row = existing.orElseGet(PmAiSummary::new);
		if (row.getId() == null) {
			row.setOrganizationId(org);
			row.setEntityType(entityType);
			row.setEntityId(entityId);
			row.setKind(kind);
		}
		row.setSummaryText(PmSupport.clean(text, 8000));
		row.setRiskLevel(risk);
		row.setSourceHash(hash);
		row.setModel(client == null ? "heuristic" : model);
		summaries.save(row);
		return new AiSummaryView(row.getEntityId(), row.getEntityType(), row.getKind(), row.getSummaryText(),
				row.getRiskLevel(), row.getModel(), row.getUpdatedAt(), client != null);
	}

	private String summarizeText(PmTask t, PmProject pr) {
		String prompt = """
				Summarize this practice project task in 2 short sentences for clinic staff. \
				Never invent patient names or PHI. Task title: %s. Project: %s. Priority: %s. Due: %s. Notes: %s
				""".formatted(t.getTitle(), pr.getName(), t.getPriority(),
				t.getDueDate() == null ? "none" : t.getDueDate().toString(),
				nullSafe(t.getNotes()).isBlank() ? "(none)" : scrub(nullSafe(t.getNotes())));
		if (client == null) {
			return heuristicSummary(t, pr);
		}
		try {
			MessageCreateParams params = MessageCreateParams.builder()
					.model(model)
					.maxTokens(300L)
					.addUserMessage(prompt)
					.build();
			Message msg = client.messages().create(params);
			String out = msg.content().stream()
					.flatMap(b -> b.text().stream())
					.map(tb -> tb.text())
					.collect(Collectors.joining("\n"))
					.trim();
			return out.isBlank() ? heuristicSummary(t, pr) : out;
		} catch (Exception ex) {
			log.warn("Projects AI summary failed: {}", ex.getMessage());
			return heuristicSummary(t, pr);
		}
	}

	private static String heuristicSummary(PmTask t, PmProject pr) {
		StringBuilder sb = new StringBuilder();
		sb.append('"').append(t.getTitle()).append("\" in ").append(pr.getName()).append('.');
		if ("STAT".equals(t.getPriority())) {
			sb.append(" Marked STAT — needs attention now.");
		} else if (t.getDueDate() != null) {
			sb.append(" Due ").append(t.getDueDate()).append('.');
		}
		if (t.isClinical()) {
			sb.append(" Clinical flag is on (alerts stay PHI-safe).");
		}
		return sb.toString();
	}

	private String heuristicRisk(UUID org, PmTask t) {
		LocalDate today = support.today(org);
		if ("STAT".equals(t.getPriority())) {
			return "HIGH";
		}
		if (t.getDueDate() == null) {
			return "LOW";
		}
		if (t.getDueDate().isBefore(today)) {
			return "HIGH";
		}
		if (!t.getDueDate().isAfter(today.plusDays(1)) && List.of("HIGH", "URGENT").contains(t.getPriority())) {
			return "HIGH";
		}
		if (!t.getDueDate().isAfter(today.plusDays(3))) {
			return "MED";
		}
		return "LOW";
	}

	private static String scrub(String text) {
		return text.replaceAll("(?i)patient\\s*[:=]\\s*[^.;\\n]+", "linked patient")
				.replaceAll("(?i)\\bMRN\\s*[:=]?\\s*\\S+", "record");
	}

	private static String nullSafe(String s) {
		return s == null ? "" : s;
	}

	private static String hash(String raw) {
		try {
			byte[] dig = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(dig).substring(0, 32);
		} catch (Exception e) {
			return Integer.toHexString(raw.hashCode());
		}
	}
}
