package com.crm.crm_backend.operations.application;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.operations.application.ApplicationFile.Facts;
import com.crm.crm_backend.operations.application.PracticeGroups.GroupResponse;
import com.crm.crm_backend.operations.api.dto.OpsDtos.FileResponse;
import com.crm.crm_backend.operations.domain.OpsFile;
import com.crm.crm_backend.operations.domain.Payer;
import com.crm.crm_backend.operations.domain.PayerEnrollment;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.infrastructure.OpsFileRepository;
import com.crm.crm_backend.operations.infrastructure.PayerEnrollmentRepository;
import com.crm.crm_backend.operations.infrastructure.PayerRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.lowagie.text.DocumentException;
import com.lowagie.text.pdf.AcroFields;
import com.lowagie.text.pdf.BaseFont;
import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.PdfStamper;

/**
 * Fills a payer's own PDF from what is on file, and collects the papers that go with it. Nothing is ever sent from here: a
 * person checks the form, the provider signs it, and the status changes only when someone says that it was sent.
 */
@Service
public class PayerForms {

	private static final String CMS_855I = "CMS-855I";
	/** How long a look at the payer's website counts. */
	private static final int CHECK_DAYS = 90;
	private static final DateTimeFormatter LONG = DateTimeFormatter.ofPattern("MMMM d, yyyy", java.util.Locale.US);
	private static final float SMALLEST = 5f;

	private static final String TEXAS = "LHL234";
	/** Medicare, Medicaid itself and the military have their own forms. */
	private static final Set<String> TEXAS_PAYERS = Set.of("Commercial", "Medicare Advantage", "Medicaid managed care", "Marketplace");

	/** {@code payerType} says which payers use it. {@code note} is something to know about this edition. */
	private record Form(String code, String name, String edition, String resource, String source, String payerType, String note) {
	}

	private static final List<Form> FORMS = List.of(new Form(CMS_855I, "Medicare enrollment application, CMS-855I", Cms855i.EDITION, Cms855i.RESOURCE,
			"https://www.cms.gov/cmsforms/downloads/CMS855I.pdf", "Medicare",
			"The approval date printed on this edition was May 2026. cms.gov still offered it on December 26, 2026, but a new one may come."),
			new Form(TEXAS, "Texas Standardized Credentialing Application, LHL234", LhlForm.EDITION, LhlForm.RESOURCE, "https://www.tdi.texas.gov/forms/finmcqa/lhl234.pdf", "Texas health plans",
					"Many payers take the answers from CAQH instead. Ask the payer first if it wants this form."));

	/** What a person chooses for one application; the rest comes from the file. */
	public record Choices(String reason, String practice, String specialty, String specialtyText, String mailTo, LocalDate startsOn, String official) {
	}

	/** {@code boxes}: box of the PDF to its text. {@code byHand}: what Utessa leaves empty on purpose. */
	record Filled(Map<String, String> boxes, List<String> missing, List<String> byHand) {
	}

	public record FormInfo(String code, String name, String edition, String source, String payerType, String note, Instant checkedAt, String checkedBy, boolean checkDue) {
	}

	public record Paper(String type, UUID fileId, String fileName, String state) {
	}

	public record Preview(FormInfo form, Choices choices, List<String> specialties, List<String> missing, List<String> byHand, List<Paper> papers) {
	}

	public record Letter(String subject, String text) {
	}

	private final OpsSupport ops;
	private final ApplicationFile application;
	private final PracticeGroups groups;
	private final DocumentService documents;
	private final PayerEnrollmentRepository enrollments;
	private final PayerRepository payers;
	private final OpsFileRepository files;
	private final JdbcTemplate jdbc;

	public PayerForms(OpsSupport ops, ApplicationFile application, PracticeGroups groups, DocumentService documents, PayerEnrollmentRepository enrollments, PayerRepository payers,
			OpsFileRepository files, JdbcTemplate jdbc) {
		this.ops = ops;
		this.application = application;
		this.groups = groups;
		this.documents = documents;
		this.enrollments = enrollments;
		this.payers = payers;
		this.files = files;
		this.jdbc = jdbc;
	}

	/* ── The forms ──────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<FormInfo> forms(UserPrincipal p) {
		ops.require(p, OpsSupport.CREDS);
		return FORMS.stream().map(this::info).toList();
	}

	private FormInfo info(Form f) {
		return jdbc.query("SELECT checked_at, checked_by FROM ops_form_checks WHERE organization_id = ? AND form_code = ? AND edition = ?", (rs, i) -> {
			Instant at = rs.getTimestamp("checked_at").toInstant();
			return new FormInfo(f.code(), f.name(), f.edition(), f.source(), f.payerType(), f.note(), at, rs.getString("checked_by"), at.isBefore(Instant.now().minus(CHECK_DAYS, ChronoUnit.DAYS)));
		}, ops.orgId(), f.code(), f.edition()).stream().findFirst().orElse(new FormInfo(f.code(), f.name(), f.edition(), f.source(), f.payerType(), f.note(), null, null, true));
	}

	/** Someone looked at the payer's website: this is still the newest edition. */
	@Transactional
	public FormInfo checked(UserPrincipal p, String code) {
		ops.require(p, OpsSupport.CREDS);
		Form f = form(code);
		jdbc.update("""
				INSERT INTO ops_form_checks (id, organization_id, form_code, edition, checked_by, checked_at) VALUES (?, ?, ?, ?, ?, ?)
				ON CONFLICT (organization_id, form_code, edition) DO UPDATE SET checked_by = EXCLUDED.checked_by, checked_at = EXCLUDED.checked_at
				""", UUID.randomUUID(), ops.orgId(), f.code(), f.edition(), ops.actorName(p), Timestamp.from(Instant.now()));
		return info(f);
	}

	private static Form form(String code) {
		return FORMS.stream().filter(f -> f.code().equals(code)).findFirst().orElseThrow(() -> ApiException.notFound("Utessa can't fill this form."));
	}

	/* ── Filling ────────────────────────────────────────────────────── */

	private record Case(PayerEnrollment enrollment, Payer payer, StaffMember member, GroupResponse group) {
	}

	private Case open(UserPrincipal p, UUID enrollmentId) {
		ops.require(p, OpsSupport.CREDS);
		PayerEnrollment e = enrollments.findByIdAndOrganizationId(enrollmentId, ops.orgId()).orElseThrow(() -> ApiException.notFound("Enrollment not found."));
		Payer payer = payers.findByIdAndOrganizationId(e.getPayerId(), ops.orgId()).orElseThrow(() -> ApiException.notFound("Payer not found."));
		GroupResponse g = e.getGroupId() == null ? null : groups.groups(p).stream().filter(x -> x.id().equals(e.getGroupId())).findFirst().orElse(null);
		return new Case(e, payer, application.provider(p, e.getStaffId()), g);
	}

	private static boolean suits(Form f, Case c) {
		if (CMS_855I.equals(f.code())) {
			return "Medicare".equals(c.payer().getPayerType());
		}
		// The state of the application decides; without one, the license does
		String state = c.enrollment().getState() == null || c.enrollment().getState().isBlank() ? c.member().getLicenseState() : c.enrollment().getState();
		return TEXAS_PAYERS.contains(String.valueOf(c.payer().getPayerType())) && ("TX".equals(state) || "Texas".equalsIgnoreCase(state));
	}

	/** The forms that Utessa can fill for this application: none or one. */
	@Transactional(readOnly = true)
	public List<FormInfo> formsFor(UserPrincipal p, UUID enrollmentId) {
		Case c = open(p, enrollmentId);
		return FORMS.stream().filter(f -> suits(f, c)).map(this::info).toList();
	}

	private Filled answers(Form f, Case c, Choices choices) {
		Facts facts = application.facts(c.member());
		return CMS_855I.equals(f.code()) ? Cms855i.fill(facts, c.group(), choices) : LhlForm.fill(facts, c.group(), hospitals(c.member()), c.payer().getName(), choices);
	}

	private List<LhlForm.Hospital> hospitals(StaffMember m) {
		return jdbc.query("""
				SELECT f.name, p.category, p.status, p.approved_on FROM ops_privileges p JOIN ops_facilities f ON f.id = p.facility_id
				WHERE p.organization_id = ? AND p.staff_id = ? AND p.status IN ('Granted', 'Temporary privileges') ORDER BY p.status, p.approved_on NULLS LAST
				""", (rs, i) -> new LhlForm.Hospital(rs.getString("name"), rs.getString("category"), "Temporary privileges".equals(rs.getString("status")), rs.getObject("approved_on", LocalDate.class)), ops.orgId(), m.getId());
	}

	private static Form formFor(Case c, String code) {
		Form f = form(code);
		if (!suits(f, c)) {
			throw ApiException.badRequest("The " + f.code() + " is only for " + f.payerType() + ".");
		}
		return f;
	}

	/** What the form would still miss. {@code given} is null the first time: then Utessa suggests the choices. */
	@Transactional
	public Preview preview(UserPrincipal p, UUID enrollmentId, String code, Choices given) {
		Case c = open(p, enrollmentId);
		Form f = formFor(c, code);
		Facts facts = application.facts(c.member());
		Choices choices = given != null ? given
				: TEXAS.equals(f.code()) ? new Choices(null, null, null, null, facts.places().isEmpty() ? "HOME" : "OFFICE", null, null)
				: new Choices("Approved".equals(c.enrollment().getStatus()) ? "REVALIDATE" : facts.details().get("medicareNumber") == null ? "NEW" : "JOIN_GROUP", "GROUP_ONLY", Cms855i.guess(c.member()), null, facts.places().isEmpty() ? "HOME" : "OFFICE", null, null);
		Filled filled = answers(f, c, choices);
		return new Preview(info(f), choices, TEXAS.equals(f.code()) ? LhlForm.SERVICES : Cms855i.specialties(), filled.missing(), filled.byHand(), papers(c));
	}

	/** Makes the PDF, keeps it with the provider's documents and writes it in the history. The status does not change. */
	@Transactional
	public FileResponse fill(UserPrincipal p, UUID enrollmentId, String code, Choices choices) {
		Case c = open(p, enrollmentId);
		Form f = formFor(c, code);
		if (choices == null) {
			throw ApiException.badRequest("Choose the answers first.");
		}
		if (CMS_855I.equals(f.code())) {
			checkMedicare(choices);
		}
		Filled filled = answers(f, c, choices);
		byte[] pdf = write(f, filled.boxes());
		String name = f.code() + " " + OpsSupport.displayName(c.member()) + " " + LocalDate.now() + ".pdf";
		FileResponse saved = documents.storeGenerated(p, c.member().getId(), name, "application/pdf", pdf, "Payer enrollment", f.code(), "form:" + c.enrollment().getId(),
				"Edition " + f.edition() + (filled.missing().isEmpty() ? "" : ". Still missing: " + String.join(", ", filled.missing())));
		note(c.enrollment(), "The " + f.code() + " was prepared" + (filled.missing().isEmpty() ? "." : ", with " + filled.missing().size() + " missing answers.") + " Not sent yet.", ops.actorName(p));
		return saved;
	}

	private static void checkMedicare(Choices choices) {
		if (!Cms855i.REASONS.containsKey(String.valueOf(choices.reason())) || !Cms855i.PRACTICES.containsKey(String.valueOf(choices.practice()))) {
			throw ApiException.badRequest("Choose the reason and how the provider will bill.");
		}
		if (choices.official() != null && choices.official().length() > 120 || choices.specialtyText() != null && choices.specialtyText().length() > 60) {
			throw ApiException.badRequest("One of the answers is too long.");
		}
		if ("JOIN_GROUP".equals(choices.reason()) && "OWN_ONLY".equals(choices.practice())) {
			throw ApiException.badRequest("To add a group, the provider has to bill under it.");
		}
	}

	private void note(PayerEnrollment e, String text, String by) {
		List<Map<String, Object>> h = OpsSupport.copy(e.getHistory());
		h.add(OpsSupport.historyEntry(e.getStatus(), text, by));
		e.setHistory(h);
		enrollments.save(e);
	}

	/** The boxes stay editable, so the provider can type what is left. */
	static byte[] write(String resource, Map<String, String> boxes) {
		try (InputStream in = new ClassPathResource(resource).getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
			PdfReader reader = new PdfReader(in);
			PdfStamper stamper = new PdfStamper(reader, out);
			AcroFields fields = stamper.getAcroFields();
			BaseFont font = BaseFont.createFont(BaseFont.HELVETICA, BaseFont.WINANSI, false);
			for (Map.Entry<String, String> b : boxes.entrySet()) {
				if (fields.getFieldType(b.getKey()) == AcroFields.FIELD_TYPE_TEXT) {
					float[] at = fields.getFieldPositions(b.getKey());
					// Long answers get smaller letters instead of being cut off
					float size = Math.min(9f, (at[3] - at[1] - 5) / Math.max(0.1f, font.getWidthPoint(b.getValue(), 1f)));
					fields.setFieldProperty(b.getKey(), "textfont", font, null);
					fields.setFieldProperty(b.getKey(), "textsize", Math.max(SMALLEST, size), null);
					fields.setFieldProperty(b.getKey(), "textcolor", Color.BLACK, null);
				} else if (!List.of(fields.getAppearanceStates(b.getKey())).contains(b.getValue())) {
					// A tick box takes only its own word. Another word is stored, but nothing shows on the page
					throw new IllegalStateException("Box " + b.getKey() + " can't be ticked with " + b.getValue());
				}
				if (!fields.setField(b.getKey(), b.getValue())) {
					throw new IllegalStateException("The form has no box " + b.getKey());
				}
			}
			stamper.close();
			reader.close();
			return out.toByteArray();
		} catch (IOException | DocumentException ex) {
			throw new IllegalStateException("Could not fill the form", ex);
		}
	}

	private static byte[] write(Form f, Map<String, String> boxes) {
		return write(f.resource(), boxes);
	}

	/* ── The papers that go with it ─────────────────────────────────── */

	private List<Paper> papers(Case c) {
		LocalDate today = LocalDate.now();
		List<OpsFile> all = files.findByOrganizationIdAndStaffIdOrderByCreatedAtDesc(ops.orgId(), c.member().getId()).stream().filter(f -> "VAULT".equals(f.getSpace())).toList();
		List<Paper> out = new ArrayList<>();
		if (FORMS.stream().anyMatch(f -> suits(f, c))) {
			out.add(all.stream().filter(f -> ("form:" + c.enrollment().getId()).equals(f.getLinkRef())).findFirst()
					.map(f -> new Paper("Filled form", f.getId(), f.getName(), "OK")).orElse(new Paper("Filled form", null, null, "MISSING")));
		}
		List<String> types = new ArrayList<>(List.of("License copy", "Malpractice certificate of insurance (COI)", "Curriculum vitae (CV)", "Professional school diploma (MD, DO, NP, PA)", "W-9"));
		if (c.member().getDeaNumber() != null) {
			types.add(1, "DEA certificate");
		}
		if ("Board certified".equals(c.member().getBoardStatus())) {
			types.add("Board certificate");
		}
		Facts facts = application.facts(c.member());
		for (String type : types) {
			List<OpsFile> mine = all.stream().filter(f -> type.equals(f.getDocType()) || type.equals(facts.attached().get(f.getId()))).toList();
			// The newest one that is still good, or else the newest
			OpsFile f = mine.stream().filter(x -> x.getExpiresOn() == null || !x.getExpiresOn().isBefore(today)).findFirst().orElse(mine.stream().findFirst().orElse(null));
			out.add(f == null ? new Paper(type, null, null, "MISSING")
					: new Paper(type, f.getId(), f.getName(), f.getExpiresOn() != null && f.getExpiresOn().isBefore(today) ? "EXPIRED" : "OK"));
		}
		return out;
	}

	@Transactional(readOnly = true)
	public List<Paper> papers(UserPrincipal p, UUID enrollmentId) {
		return papers(open(p, enrollmentId));
	}

	/** Everything that is on file, in one ZIP. */
	@Transactional(readOnly = true)
	public DocumentService.Download packet(UserPrincipal p, UUID enrollmentId) {
		Case c = open(p, enrollmentId);
		List<Paper> have = papers(c).stream().filter(x -> x.fileId() != null).toList();
		if (have.isEmpty()) {
			throw ApiException.badRequest("There are no papers on file yet.");
		}
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(out)) {
			int n = 1;
			for (Paper x : have) {
				DocumentService.Download file = documents.downloadFromOwnRecord(c.member().getId(), x.fileId());
				String name = String.format("%02d %s", n++, file.name().replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_"));
				zip.putNextEntry(new ZipEntry(name));
				zip.write(file.data());
				zip.closeEntry();
			}
		} catch (IOException ex) {
			throw new IllegalStateException(ex);
		}
		return new DocumentService.Download(OpsSupport.displayName(c.member()) + " - " + c.payer().getShortName() + ".zip", "application/zip", out.toByteArray());
	}

	/* ── Sending and following up: a person does both ───────────────── */

	@Transactional
	public void sent(UserPrincipal p, UUID enrollmentId, LocalDate on) {
		Case c = open(p, enrollmentId);
		PayerEnrollment e = c.enrollment();
		if (on == null || on.isAfter(LocalDate.now()) || on.isBefore(LocalDate.now().minusYears(2))) {
			throw ApiException.badRequest("Enter the day it was sent.");
		}
		if (!List.of("Not started", "Additional info requested", "Denied", "Terminated", "Application submitted").contains(e.getStatus())) {
			throw ApiException.conflict("This application is already “" + e.getStatus() + "”. Change it in Update status.");
		}
		e.setStatus("Application submitted");
		e.setSubmittedOn(on);
		note(e, "Sent to " + c.payer().getName() + " on " + LONG.format(on) + ".", ops.actorName(p));
	}

	/** A text to ask the payer how far it is. The person checks it and sends it themself. */
	@Transactional(readOnly = true)
	public Letter followUp(UserPrincipal p, UUID enrollmentId) {
		Case c = open(p, enrollmentId);
		PayerEnrollment e = c.enrollment();
		StaffMember m = c.member();
		if (e.getSubmittedOn() == null) {
			throw ApiException.badRequest("Enter first when the application was sent.");
		}
		String name = OpsSupport.displayName(m);
		StringBuilder t = new StringBuilder("Hello,\n\nPlease tell us the status of this application.\n\n");
		line(t, "Provider", name);
		line(t, "NPI", m.getNpi());
		line(t, "Group", c.group() == null ? e.getGroupInfo() : c.group().name());
		line(t, "Group NPI", c.group() == null ? null : c.group().vals().get("npi"));
		line(t, "Sent on", LONG.format(e.getSubmittedOn()) + " (" + ChronoUnit.DAYS.between(e.getSubmittedOn(), LocalDate.now()) + " days ago)");
		line(t, "Reference number", e.getReference());
		t.append("Additional info requested".equals(e.getStatus()) ? "\nYou asked us for more information. Please confirm that you have received everything.\n" : "\nDo you need anything else from us? When do you expect a decision?\n");
		t.append("\nThank you,\n").append(ops.actorName(p));
		return new Letter("Status of the application of " + name + (e.getReference() == null ? "" : ", reference " + e.getReference()), t.toString());
	}

	private static void line(StringBuilder t, String label, Object v) {
		if (v != null && !v.toString().isBlank()) {
			t.append(label).append(": ").append(v).append('\n');
		}
	}

	@Transactional
	public void followedUp(UserPrincipal p, UUID enrollmentId, LocalDate next) {
		Case c = open(p, enrollmentId);
		if (next != null && next.isBefore(LocalDate.now())) {
			throw ApiException.badRequest("The next follow-up can't be in the past.");
		}
		c.enrollment().setFollowUpOn(next);
		note(c.enrollment(), "Asked " + c.payer().getName() + " for the status.", ops.actorName(p));
	}

	/* ── Copy sheet for payer websites ──────────────────────────────── */

	public record Answer(String label, String value) {
	}

	public record Part(String title, List<Answer> answers) {
	}

	/** Every answer in the order payer websites usually ask. Disclosure answers are never here. */
	@Transactional
	public List<Part> copySheet(UserPrincipal p, UUID staffId) {
		Facts f = application.facts(application.provider(p, staffId));
		StaffMember m = f.member();
		Map<String, Object> d = f.details();
		List<Part> out = new ArrayList<>();
		part(out, "Personal", "First name", m.getFirstName(), "Middle name", m.getMiddleName(), "Last name", m.getLastName(), "Suffix", d.get("suffix"), "Other names", d.get("otherNames"),
				"Date of birth", m.getDateOfBirth(), "Gender", d.get("gender"), "City of birth", d.get("birthCity"), "State of birth", d.get("birthState"), "Country of birth", d.get("birthCountry"),
				"Languages", m.getLanguages(), "Email", m.getEmail(), "Mobile phone", m.getMobilePhone(), "Street address", m.getStreet(), "Apartment", m.getApt(), "City", m.getCity(), "State", m.getState(), "ZIP", m.getZip());
		part(out, "Numbers and licenses", "NPI", m.getNpi(), "CAQH ID", m.getCaqhId(), "Taxonomy code", m.getTaxonomyCode(), "Specialty", m.getSpecialty(), "License number", m.getLicenseNumber(),
				"License state", m.getLicenseState(), "License started", ComplianceService.date(d.get("licenseIssued")), "License expires", m.getLicenseExpiresOn(), "DEA number", m.getDeaNumber(), "DEA state", d.get("deaState"),
				"DEA started", ComplianceService.date(d.get("deaIssued")), "DEA expires", m.getDeaExpiresOn(), "Certifying board", m.getBoardName(), "Board certificate number", d.get("boardNumber"),
				"Board certificate started", ComplianceService.date(d.get("boardIssued")), "Board certificate expires", m.getBoardExpiresOn(), "Medicare number (PTAN)", d.get("medicareNumber"), "Medicaid number", d.get("medicaidNumber"));
		f.records().forEach(r -> out.add(new Part(r.title(), r.answers().stream().map(a -> new Answer(a.label(), us(a.value()))).toList())));
		f.work().forEach(w -> part(out, "Work: " + w.get("employer"), "Employer", w.get("employer"), "Job title", w.get("title"), "From", w.get("from"), "To", w.get("to") == null ? "Now" : w.get("to"), "Street address", w.get("street"),
				"City", w.get("city"), "State", w.get("state"), "ZIP", w.get("zip"), "Phone", w.get("phone"), "Contact", w.get("contact"), "Reason for leaving", w.get("reason")));
		f.references().forEach(r -> part(out, "Reference: " + r.get("name"), "Name", r.get("name"), "Title", r.get("title"), "Organization", r.get("organization"), "Relationship", r.get("relationship"), "Phone", r.get("phone"),
				"Email", r.get("email"), "Known since", r.get("knownSince")));
		Set<UUID> mine = new HashSet<>(f.places().stream().map(PracticeGroups.LocationResponse::groupId).toList());
		enrollments.findByOrganizationIdAndStaffId(ops.orgId(), staffId).forEach(e -> mine.add(e.getGroupId()));
		groups.groups(p).stream().filter(g -> mine.contains(g.id())).sorted(Comparator.comparing(GroupResponse::name)).forEach(g -> part(out, "Group: " + g.name(), "Legal name", g.name(), "DBA", g.vals().get("dba"), "Tax ID", g.vals().get("taxId"),
				"Group NPI", g.vals().get("npi"), "Taxonomy code", g.vals().get("taxonomyCode"), "Medicare group number", g.vals().get("medicareNumber"), "Medicaid group number", g.vals().get("medicaidNumber"), "Street address", g.vals().get("street"),
				"Suite", g.vals().get("suite"), "City", g.vals().get("city"), "State", g.vals().get("state"), "ZIP", g.vals().get("zip"), "Phone", g.vals().get("phone"), "Fax", g.vals().get("fax"), "Email", g.vals().get("email"),
				"Contact", g.vals().get("contactName"), "Contact’s phone", g.vals().get("contactPhone")));
		f.places().forEach(l -> part(out, "Location: " + l.name(), Stream.concat(Stream.of("Street address", l.vals().get("street"), "Suite", l.vals().get("suite"), "City", l.vals().get("city"), "State", l.vals().get("state"), "ZIP", l.vals().get("zip"),
				"Phone", l.vals().get("phone"), "Fax", l.vals().get("fax"), "Email", l.vals().get("email"), "Languages", l.vals().get("languages")),
				Stream.of("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday").flatMap(day -> Stream.of(day, l.vals().get(day.toLowerCase(java.util.Locale.ROOT))))).toArray()));
		return out;
	}

	/** Label, value, label, value. Empty values are left out. */
	private static void part(List<Part> out, String title, Object... v) {
		List<Answer> list = new ArrayList<>();
		for (int i = 0; i < v.length; i += 2) {
			if (v[i + 1] != null && !v[i + 1].toString().isBlank()) {
				list.add(new Answer((String) v[i], us(v[i + 1].toString())));
			}
		}
		if (!list.isEmpty()) {
			out.add(new Part(title, list));
		}
	}

	/** Payer websites want dates as 01/31/2026. */
	private static String us(String v) {
		return v.matches("\\d{4}-\\d{2}-\\d{2}") ? v.substring(5, 7) + "/" + v.substring(8) + "/" + v.substring(0, 4) : v;
	}
}
