package com.crm.crm_backend.projects.application;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.projects.api.PmDtos.ProjectRow;
import com.crm.crm_backend.projects.api.PmDtos.ReportRow;
import com.crm.crm_backend.projects.api.PmDtos.TaskView;
import com.crm.crm_backend.projects.domain.PmTimeEntry;
import com.crm.crm_backend.projects.infrastructure.PmTimeEntryRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.lowagie.text.Document;
import com.lowagie.text.Font;
import com.lowagie.text.FontFactory;
import com.lowagie.text.Paragraph;
import com.lowagie.text.Phrase;
import com.lowagie.text.pdf.PdfPCell;
import com.lowagie.text.pdf.PdfPTable;
import com.lowagie.text.pdf.PdfWriter;

/** CSV, Excel and PDF exports for Projects reports. */
@Service
public class ExportService {

	private final PmSupport support;
	private final ProjectService projects;
	private final TaskService tasks;
	private final ViewsReportsService views;
	private final PmTimeEntryRepository timeEntries;

	public ExportService(PmSupport support, ProjectService projects, TaskService tasks, ViewsReportsService views,
			PmTimeEntryRepository timeEntries) {
		this.support = support;
		this.projects = projects;
		this.tasks = tasks;
		this.views = views;
		this.timeEntries = timeEntries;
	}

	public record ExportFile(byte[] bytes, String contentType, String filename) {
	}

	@Transactional(readOnly = true)
	public ResponseEntity<byte[]> export(UserPrincipal p, String type, String format) {
		support.require(p);
		String t = type == null ? "tasks" : type.trim().toLowerCase(Locale.ROOT);
		String f = format == null ? "csv" : format.trim().toLowerCase(Locale.ROOT);
		ExportFile file = switch (t) {
			case "tasks" -> exportTasks(p, f);
			case "projects" -> exportProjects(p, f);
			case "time" -> exportTime(p, f);
			case "report" -> exportReport(p, f);
			default -> throw ApiException.badRequest("Export type must be tasks, projects, time or report.");
		};
		return ResponseEntity.ok()
				.header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + file.filename() + "\"")
				.contentType(MediaType.parseMediaType(file.contentType()))
				.body(file.bytes());
	}

	private ExportFile exportTasks(UserPrincipal p, String format) {
		List<TaskView> rows = tasks.list(p, false, false, null, null);
		List<String> headers = List.of("Title", "Project", "Status", "Priority", "Due", "Assignees", "Clinical", "Overdue");
		List<List<String>> data = new ArrayList<>();
		for (TaskView t : rows) {
			data.add(List.of(
					nz(t.title()),
					nz(t.projectName()),
					nz(t.statusName()),
					nz(t.priority()),
					t.dueDate() == null ? "" : t.dueDate().toString(),
					t.assignees() == null ? "" : t.assignees().stream().map(a -> a.name()).reduce((a, b) -> a + "; " + b).orElse(""),
					t.clinical() ? "yes" : "no",
					t.overdue() ? "yes" : "no"));
		}
		return render("projects-tasks", headers, data, format);
	}

	private ExportFile exportProjects(UserPrincipal p, String format) {
		List<ProjectRow> rows = projects.list(p);
		List<String> headers = List.of("Name", "Status", "Priority", "Owner", "Open tasks", "Overdue", "STAT", "Budget cents");
		List<List<String>> data = new ArrayList<>();
		for (ProjectRow r : rows) {
			data.add(List.of(
					nz(r.name()),
					nz(r.status()),
					nz(r.priority()),
					nz(r.ownerName()),
					String.valueOf(r.totalTasks() - r.doneTasks()),
					String.valueOf(r.overdueTasks()),
					String.valueOf(r.statTasks()),
					r.budgetCents() == null ? "" : String.valueOf(r.budgetCents())));
		}
		return render("projects-list", headers, data, format);
	}

	private ExportFile exportTime(UserPrincipal p, String format) {
		LocalDate to = support.today(p.organizationId());
		LocalDate from = to.minusDays(90);
		List<PmTimeEntry> rows = timeEntries.findByOrganizationIdAndWorkDateBetween(p.organizationId(), from, to);
		List<String> headers = List.of("Date", "Minutes", "User", "Task", "Project", "Billable", "Note");
		List<List<String>> data = new ArrayList<>();
		for (PmTimeEntry e : rows) {
			data.add(List.of(
					e.getWorkDate().toString(),
					String.valueOf(e.getMinutes()),
					nz(support.name(e.getUserId())),
					e.getTaskId().toString(),
					e.getProjectId().toString(),
					e.isBillable() ? "yes" : "no",
					nz(e.getNote())));
		}
		return render("projects-time", headers, data, format);
	}

	private ExportFile exportReport(UserPrincipal p, String format) {
		List<ReportRow> rows = views.reportByProject(p);
		List<String> headers = List.of("Project", "Open", "Done", "Overdue", "Logged minutes", "Budget cents");
		List<List<String>> data = new ArrayList<>();
		for (ReportRow r : rows) {
			data.add(List.of(
					nz(r.group()),
					String.valueOf(r.openTasks()),
					String.valueOf(r.doneTasks()),
					String.valueOf(r.overdueTasks()),
					String.valueOf(r.loggedMinutes()),
					r.budgetCents() == null ? "" : String.valueOf(r.budgetCents())));
		}
		return render("projects-report", headers, data, format);
	}

	private ExportFile render(String base, List<String> headers, List<List<String>> rows, String format) {
		return switch (format) {
			case "csv" -> new ExportFile(toCsv(headers, rows), "text/csv; charset=UTF-8", base + ".csv");
			case "xlsx", "excel" -> new ExportFile(toXlsx(base, headers, rows),
					"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", base + ".xlsx");
			case "pdf" -> new ExportFile(toPdf(base, headers, rows), "application/pdf", base + ".pdf");
			default -> throw ApiException.badRequest("Format must be csv, excel or pdf.");
		};
	}

	private static byte[] toCsv(List<String> headers, List<List<String>> rows) {
		StringBuilder sb = new StringBuilder();
		sb.append(headers.stream().map(ExportService::csv).reduce((a, b) -> a + "," + b).orElse("")).append('\n');
		for (List<String> row : rows) {
			sb.append(row.stream().map(ExportService::csv).reduce((a, b) -> a + "," + b).orElse("")).append('\n');
		}
		return sb.toString().getBytes(StandardCharsets.UTF_8);
	}

	private static String csv(String v) {
		String s = v == null ? "" : v;
		if (s.contains(",") || s.contains("\"") || s.contains("\n")) {
			return "\"" + s.replace("\"", "\"\"") + "\"";
		}
		return s;
	}

	private static byte[] toXlsx(String sheetName, List<String> headers, List<List<String>> rows) {
		try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
			Sheet sheet = wb.createSheet(sheetName.length() > 31 ? sheetName.substring(0, 31) : sheetName);
			Row head = sheet.createRow(0);
			for (int i = 0; i < headers.size(); i++) {
				head.createCell(i).setCellValue(headers.get(i));
			}
			for (int r = 0; r < rows.size(); r++) {
				Row row = sheet.createRow(r + 1);
				List<String> vals = rows.get(r);
				for (int c = 0; c < vals.size(); c++) {
					row.createCell(c).setCellValue(vals.get(c));
				}
			}
			wb.write(out);
			return out.toByteArray();
		} catch (Exception e) {
			throw ApiException.badRequest("Could not build the Excel file.");
		}
	}

	private static byte[] toPdf(String title, List<String> headers, List<List<String>> rows) {
		try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
			Document doc = new Document();
			PdfWriter.getInstance(doc, out);
			doc.open();
			Font h = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 14);
			Font cell = FontFactory.getFont(FontFactory.HELVETICA, 9);
			doc.add(new Paragraph(title.replace('-', ' '), h));
			doc.add(new Paragraph(" "));
			PdfPTable table = new PdfPTable(headers.size());
			table.setWidthPercentage(100);
			for (String header : headers) {
				PdfPCell c = new PdfPCell(new Phrase(header, cell));
				table.addCell(c);
			}
			for (List<String> row : rows) {
				for (String v : row) {
					table.addCell(new Phrase(v == null ? "" : v, cell));
				}
			}
			doc.add(table);
			doc.close();
			return out.toByteArray();
		} catch (Exception e) {
			throw ApiException.badRequest("Could not build the PDF.");
		}
	}

	private static String nz(String s) {
		return s == null ? "" : s;
	}
}
