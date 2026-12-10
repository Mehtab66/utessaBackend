package com.crm.crm_backend.projects.application;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import com.crm.crm_backend.projects.api.PmDtos.ImportJobView;
import com.crm.crm_backend.projects.api.PmDtos.ImportLogView;
import com.crm.crm_backend.projects.domain.PmImportJob;
import com.crm.crm_backend.projects.domain.PmImportLog;
import com.crm.crm_backend.projects.domain.PmProject;
import com.crm.crm_backend.projects.domain.PmStatus;
import com.crm.crm_backend.projects.domain.PmTask;
import com.crm.crm_backend.projects.infrastructure.PmImportJobRepository;
import com.crm.crm_backend.projects.infrastructure.PmImportLogRepository;
import com.crm.crm_backend.projects.infrastructure.PmProjectRepository;
import com.crm.crm_backend.projects.infrastructure.PmTaskRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** CSV import of tasks into a project. */
@Service
public class ImportService {

	private static final int MAX_ROWS = 500;

	private final PmImportJobRepository jobs;
	private final PmImportLogRepository logs;
	private final PmProjectRepository projects;
	private final PmTaskRepository tasks;
	private final PmSupport support;
	private final PmAccess access;
	private final PmSla sla;

	public ImportService(PmImportJobRepository jobs, PmImportLogRepository logs, PmProjectRepository projects,
			PmTaskRepository tasks, PmSupport support, PmAccess access, PmSla sla) {
		this.jobs = jobs;
		this.logs = logs;
		this.projects = projects;
		this.tasks = tasks;
		this.support = support;
		this.access = access;
		this.sla = sla;
	}

	@Transactional(readOnly = true)
	public List<ImportJobView> list(UserPrincipal p) {
		support.requireAdmin(p);
		return jobs.findByOrganizationIdOrderByCreatedAtDesc(p.organizationId()).stream().limit(30)
				.map(j -> view(j, false)).toList();
	}

	@Transactional(readOnly = true)
	public ImportJobView get(UserPrincipal p, UUID id) {
		support.requireAdmin(p);
		PmImportJob job = jobs.findByIdAndOrganizationId(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Import not found."));
		return view(job, true);
	}

	/**
	 * CSV columns: title, notes, priority, dueDate (yyyy-MM-dd), clinical (true/false).
	 * First row may be a header.
	 */
	@Transactional
	public ImportJobView importTasks(UserPrincipal p, UUID projectId, MultipartFile file) {
		support.requireAdmin(p);
		UUID org = p.organizationId();
		PmProject project = projects.findByIdAndOrganizationId(projectId, org)
				.orElseThrow(() -> ApiException.notFound("Project not found."));
		access.require(p, project, PmAccess.EDITOR, "Editors and leads can import tasks.");
		if (project.isArchived()) {
			throw ApiException.badRequest("This project is archived.");
		}
		if (file == null || file.isEmpty()) {
			throw ApiException.badRequest("Choose a CSV file.");
		}
		String name = file.getOriginalFilename() == null ? "tasks.csv" : file.getOriginalFilename();
		PmImportJob job = new PmImportJob();
		job.setOrganizationId(org);
		job.setKind("TASKS");
		job.setStatus("RUNNING");
		job.setFilename(PmSupport.clean(name, 255));
		job.setProjectId(projectId);
		job.setCreatedByUserId(p.userId());
		job.setStartedAt(Instant.now());
		jobs.save(job);

		List<String[]> rows = parse(file);
		job.setRowCount(rows.size());
		PmStatus open = support.firstOpen(org, projectId);
		int ok = 0;
		int err = 0;
		int pos = tasks.maxPosition(projectId, open.getId());
		for (int i = 0; i < rows.size(); i++) {
			String[] cols = rows.get(i);
			int rowNum = i + 1;
			try {
				String title = col(cols, 0);
				if (title == null || title.isBlank()) {
					throw new IllegalArgumentException("Missing title");
				}
				if ("title".equalsIgnoreCase(title.trim())) {
					log(job, rowNum, "INFO", "Skipped header row");
					continue;
				}
				PmTask t = new PmTask();
				t.setOrganizationId(org);
				t.setProjectId(projectId);
				t.setTitle(PmSupport.clean(title, 300));
				t.setNotes(PmSupport.clean(col(cols, 1), 10000));
				String pri = col(cols, 2);
				t.setPriority(pri == null || pri.isBlank() ? "NORMAL" : pri.trim().toUpperCase(Locale.ROOT));
				if (!PmSupport.PRIORITIES.contains(t.getPriority())) {
					t.setPriority("NORMAL");
				}
				String due = col(cols, 3);
				if (due != null && !due.isBlank()) {
					t.setDueDate(LocalDate.parse(due.trim()));
				}
				String clinical = col(cols, 4);
				t.setClinical(clinical != null && ("true".equalsIgnoreCase(clinical.trim()) || "1".equals(clinical.trim())
						|| "yes".equalsIgnoreCase(clinical.trim())));
				t.setStatusId(open.getId());
				t.setCreatedByUserId(p.userId());
				t.setPosition(++pos);
				sla.apply(t);
				tasks.save(t);
				ok++;
				log(job, rowNum, "INFO", "Imported \"" + t.getTitle() + "\"");
			} catch (RuntimeException ex) {
				err++;
				log(job, rowNum, "ERROR", PmSupport.clean(ex.getMessage(), 1000));
			}
		}
		job.setSuccessCount(ok);
		job.setErrorCount(err);
		job.setStatus(err > 0 && ok == 0 ? "FAILED" : "DONE");
		job.setFinishedAt(Instant.now());
		jobs.save(job);
		return view(job, true);
	}

	private List<String[]> parse(MultipartFile file) {
		try (BufferedReader br = new BufferedReader(new InputStreamReader(file.getInputStream(), StandardCharsets.UTF_8))) {
			List<String[]> rows = new ArrayList<>();
			String line;
			while ((line = br.readLine()) != null) {
				if (line.isBlank()) {
					continue;
				}
				rows.add(splitCsv(line));
				if (rows.size() > MAX_ROWS) {
					throw ApiException.badRequest("CSV can have at most " + MAX_ROWS + " data rows.");
				}
			}
			return rows;
		} catch (ApiException e) {
			throw e;
		} catch (Exception e) {
			throw ApiException.badRequest("Could not read that CSV file.");
		}
	}

	private static String[] splitCsv(String line) {
		List<String> out = new ArrayList<>();
		StringBuilder cur = new StringBuilder();
		boolean q = false;
		for (int i = 0; i < line.length(); i++) {
			char c = line.charAt(i);
			if (c == '"') {
				q = !q;
			} else if (c == ',' && !q) {
				out.add(cur.toString());
				cur.setLength(0);
			} else {
				cur.append(c);
			}
		}
		out.add(cur.toString());
		return out.toArray(String[]::new);
	}

	private static String col(String[] cols, int i) {
		return i < cols.length ? cols[i].trim() : null;
	}

	private void log(PmImportJob job, int row, String level, String message) {
		PmImportLog l = new PmImportLog();
		l.setOrganizationId(job.getOrganizationId());
		l.setJobId(job.getId());
		l.setRowNumber(row);
		l.setLevel(level);
		l.setMessage(message);
		logs.save(l);
	}

	private ImportJobView view(PmImportJob j, boolean withLogs) {
		String projectName = j.getProjectId() == null ? null
				: projects.findById(j.getProjectId()).map(PmProject::getName).orElse(null);
		List<ImportLogView> logViews = withLogs
				? logs.findByJobIdOrderByRowNumberAscCreatedAtAsc(j.getId()).stream()
						.map(l -> new ImportLogView(l.getRowNumber(), l.getLevel(), l.getMessage())).toList()
				: List.of();
		return new ImportJobView(j.getId(), j.getKind(), j.getStatus(), j.getFilename(), j.getProjectId(), projectName,
				j.getRowCount(), j.getSuccessCount(), j.getErrorCount(), j.getCreatedAt(), j.getFinishedAt(), logViews);
	}
}
