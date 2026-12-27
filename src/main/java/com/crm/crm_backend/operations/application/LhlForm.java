package com.crm.crm_backend.operations.application;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.crm.crm_backend.operations.application.ApplicationFile.Facts;
import com.crm.crm_backend.operations.application.PayerForms.Choices;
import com.crm.crm_backend.operations.application.PayerForms.Filled;
import com.crm.crm_backend.operations.application.PracticeGroups.GroupResponse;
import com.crm.crm_backend.operations.application.PracticeGroups.LocationResponse;
import com.crm.crm_backend.operations.domain.StaffMember;

/**
 * Which answer goes in which box of the Texas Standardized Credentialing Application, LHL234 Rev. 01/07. The names are the
 * PDF's own, and some mislead ("Yes_22" is a No box), so each was matched with its place on the page. The Social Security
 * number, citizenship, the disclosure questions and the signature are never filled in.
 */
final class LhlForm {

	static final String EDITION = "01/07";
	static final String RESOURCE = "forms/lhl234-0107.pdf";

	record Hospital(String name, String category, boolean temporary, LocalDate since) {
	}

	/** Type of service at the location, page 6. */
	static final List<String> SERVICES = List.of("Solo Primary Care", "Solo Specialty Care", "Group Primary Care", "Group Single Specialty", "Group Multi-Specialty");
	private static final List<String> SERVICE_BOXES = List.of("Solo Primary Care_1", "Solo Specialty Care_3", "Group Primary Care_4", "Group Single Specialty_5", "Group MultiSpecialty_6");
	private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MM/yyyy");
	private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
	private static final LocalTime EVENING = LocalTime.of(17, 0);
	private static final List<String> DAYS = List.of("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday");

	private LhlForm() {
	}

	static Filled fill(Facts f, GroupResponse g, List<Hospital> hospitals, String payer, Choices c) {
		FormSheet s = new FormSheet();
		person(s, f, g, c);
		education(s, f);
		licenses(s, f);
		specialty(s, f);
		work(s, f);
		hospitals(s, f, hospitals);
		references(s, f);
		insurance(s, f);
		location(s, f, g, c);
		StaffMember m = f.member();
		s.byHand.add("Pages 8 to 10: the disclosure questions. The provider answers them");
		// Page 11 and 12
		s.put("(PLEASE INDICATE MANAGED CARE COMPANY(S) OR HOSPITAL(S) TO WHICH YOU ARE APPLYING) (HEREINAFTER, INDIVIDUALLY REFERRED TO AS THE “ENTITY”)", payer);
		s.put("NAME PLEASE PRINT OR TYPE", OpsSupport.displayName(m));
		s.put("Last 4 digits of SSN or NPI (PLEASE PRINT OR TYPE)", m.getNpi());
		s.byHand.add("Page 11: initials and date. Page 12: signature, date, and the list of papers you attach");
		return new Filled(s.boxes, s.missing, s.byHand);
	}

	private static void person(FormSheet s, Facts f, GroupResponse g, Choices c) {
		StaffMember m = f.member();
		Map<String, Object> d = f.details();
		s.need("TYPE OF PROFESSIONAL", FormSheet.blank(m.getDesignation()) ? m.getJobTitle() : m.getDesignation(), "Type of professional");
		s.need("LAST NAME_1", m.getLastName(), "Last name");
		s.need("FIRST NAME_1", m.getFirstName(), "First name");
		s.put("MIDDLE NAME_1", m.getMiddleName());
		s.put("JR, SR, ETC_1", d.get("suffix"));
		if (d.get("otherNames") != null) {
			s.byHand.add("Page 1: the other name, “" + d.get("otherNames") + "”, and the years it was used");
		}
		s.need("HOME MAILING ADDRESS_1", street(m.getStreet(), m.getApt()), "Home address");
		s.need("CITY_1", m.getCity(), "City of the home address");
		s.need("STATE/COUNTRY_1", m.getState(), "State of the home address");
		s.need("POSTAL CODE_1", m.getZip(), "ZIP of the home address");
		s.need("HOME PHONE NUMBER_1", FormSheet.blank(m.getHomePhone()) ? m.getMobilePhone() : m.getHomePhone(), "Home or mobile phone");
		s.byHand.add("Page 1: Social Security number. Utessa never stores it");
		if ("Female".equals(d.get("gender")) || "Male".equals(d.get("gender"))) {
			s.put(d.get("gender") + "_1", "On");
		} else if (d.get("gender") != null) {
			s.byHand.add("Page 1: gender");
		} else {
			s.missing.add("Gender");
		}
		Map<String, Object> mail = FormSheet.mail(f, g, c);
		s.need("CORRESPONDENCE ADDRESS_1", street(mail.get("street"), mail.get("suite")), "Mailing address");
		s.need("CITY_2", mail.get("city"), "City of the mailing address");
		s.need("STATE/COUNTRY_2", mail.get("state"), "State of the mailing address");
		s.need("POSTAL CODE_2", mail.get("zip"), "ZIP of the mailing address");
		s.put("PHONE NUMBER_2", mail.get("phone"));
		s.put("FAX NUMBER_2", mail.get("fax"));
		s.need("EMAIL__2", m.getEmail(), "Email");
		s.need("DATE OF BIRTH MMDDYYYY_2", m.getDateOfBirth(), "Date of birth");
		s.need("PLACE OF BIRTH_2", join(", ", d.get("birthCity"), d.get("birthState"), "United States".equals(d.get("birthCountry")) ? null : d.get("birthCountry")), "Place of birth");
		s.byHand.add("Page 1: citizenship, right to work and military service");
	}

	private static void education(FormSheet s, Facts f) {
		s.need("PROFESSIONAL DEGREE MEDICAL DENTAL CHIROPRACTIC ETC Issuing Institution:", f.school(), "Professional school");
		s.need("DEGREE__3", f.degree().get("degree"), "Degree");
		s.byHand.add("Page 1: address of the school and the dates of attendance" + (f.graduated() == null ? "" : " (graduated " + MONTH.format(f.graduated()) + ")"));
		List<Map<String, Object>> t = f.training().stream().sorted(Comparator.comparing(v -> String.valueOf(v.getOrDefault("from", "9")))).toList();
		String[][] kinds = { { "Internship_5", "Residency_6", "Fellowship_7" }, { "Internship_10", "Residency_11", "Fellowship_12" } };
		String[] spec = { "POSTGRADUATE EDUCATION SPECIALTY Internship Residency Fellowship Teaching Appointment", "POSTGRADUATE EDUCATION SPECIALTY Internship Residency Fellowship Teaching Appointment_2" };
		String[] inst = { "INSTITUTION", "INSTITUTION_2" };
		String[] when = { "ATTENDANCE DATES (MMYYYY TO MMYYYY)_4", "ATTENDANCE DATES MMYYYY TO MMYYYY_2" };
		String[] done = { "Program successfully completed_9", "program successfully completed" };
		for (int i = 0; i < Math.min(2, t.size()); i++) {
			Map<String, Object> v = t.get(i);
			int kind = List.of("Internship", "Residency", "Fellowship").indexOf(String.valueOf(v.get("kind")));
			if (kind >= 0) {
				s.put(kinds[i][kind], "On");
			}
			s.put(spec[i], v.get("spec"));
			s.put(inst[i], v.get("inst"));
			s.put(when[i], period(v));
			LocalDate to = ComplianceService.date(v.get("to"));
			if (to != null && !to.isAfter(LocalDate.now())) {
				s.put(done[i], "On");
			}
		}
		if (!t.isEmpty()) {
			s.byHand.add("Pages 1 and 2: address and director of each training program");
		}
		if (t.size() > 2) {
			s.byHand.add("Attachment B: " + (t.size() - 2) + " more training program" + (t.size() == 3 ? "" : "s"));
		}
	}

	private static void licenses(FormSheet s, Facts f) {
		StaffMember m = f.member();
		Map<String, Object> d = f.details();
		s.put("LICENSE TYPE", m.getLicenseType());
		s.need("LICENSE NUMBER", m.getLicenseNumber(), "License number");
		s.need("STATE OF REGISTRATION", m.getLicenseState(), "State that gave the license");
		s.need("ORIGINAL DATE OF ISSUE (MM/DD/YYYY)", Cms855i.date(d, "licenseIssued"), "Date the license started");
		s.need("Expiration Date_100", m.getLicenseExpiresOn(), "Date the license expires");
		here(s, f, m.getLicenseState(), "100");
		List<Map<String, Object>> more = f.member().getCredentialsJson() == null ? List.of()
				: f.member().getCredentialsJson().stream().filter(x -> "State license".equals(x.get("group"))).toList();
		String[][] boxes = { { "LICENSE TYPE_2", "LICENSE NUMBER_2", "STATE OF REGISTRATION_2", "ORIGINAL DATE OF ISSUE MMDDYYYY_2", "99" },
				{ "LICENSE TYPE_3", "LICENSE NUMBER_3", "STATE OF REGISTRATION_3", "ORIGINAL DATE OF ISSUE MMDDYYYY_3", "98" } };
		for (int i = 0; i < Math.min(2, more.size()); i++) {
			Map<String, Object> x = more.get(i);
			s.put(boxes[i][0], x.get("type"));
			s.put(boxes[i][1], x.get("number"));
			s.put(boxes[i][2], x.get("state"));
			s.put(boxes[i][3], ComplianceService.date(x.get("issuedOn")));
			s.put("Expiration Date_" + boxes[i][4], ComplianceService.date(x.get("expiresOn")));
			here(s, f, x.get("state"), boxes[i][4]);
		}
		if (more.size() > 2) {
			s.byHand.add("Page 2: " + (more.size() - 2) + " more license" + (more.size() == 3 ? "" : "s") + ", on an extra page");
		}
		if (m.getDeaNumber() != null || !Boolean.TRUE.equals(d.get("noDea"))) {
			s.need("DEA Number:", m.getDeaNumber(), "DEA number");
			s.need("ORIGINAL DATE OF ISSUE MMDDYYYY_4", Cms855i.date(d, "deaIssued"), "Date the DEA registration started");
			s.need("EXPIRATION DATE MMDDYYYY", m.getDeaExpiresOn(), "Date the DEA registration expires");
			if (m.getDeaNumber() != null) {
				s.put("DEA Number_18", "On");
			}
		}
		s.need("NATIONAL PROVIDER IDENTIFIER WHEN AVAILABLE_6", m.getNpi(), "NPI");
		if (d.get("medicareNumber") != null) {
			s.put("ARE YOU A PARTICIPATING MEDICARE PROVIDER? Yes_21", "On");
			s.put("ARE YOU A PARTICIPATING MEDICARE PROVIDER Yes No Medicare Provider Number:", d.get("medicareNumber"));
		}
		if (d.get("medicaidNumber") != null) {
			s.put("Yes", "On");
			s.put("ARE YOU A PARTICIPATING MEDICAID PROVIDER Yes No Medicaid Provider Number:", d.get("medicaidNumber"));
		}
		s.byHand.add("Page 2: licenses that ended, " + (d.get("medicareNumber") == null || d.get("medicaidNumber") == null ? "Medicare and Medicaid participation, " : "") + "and ECFMG for schools outside the US");
	}

	/** "Do you currently practice in this state?" Only a yes is certain: an office can be missing in Utessa. */
	private static void here(FormSheet s, Facts f, Object state, String box) {
		if (state != null && f.places().stream().anyMatch(l -> state.equals(l.vals().get("state")))) {
			s.put("Do you currently practice in this state?_" + box, "Yes");
		}
	}

	private static void specialty(FormSheet s, Facts f) {
		StaffMember m = f.member();
		s.need("PRIMARY SPECIALTY", m.getSpecialty(), "Specialty");
		s.put("SECONDARY SPECIALTY", m.getSubspecialty());
		if ("Board certified".equals(m.getBoardStatus())) {
			s.put("BOARD CERTIFIED? Yes", "On");
			s.need("BOARD CERTIFIED Yes No Name of Certifying Board:", m.getBoardName(), "Certifying board");
			s.need("INITIAL CERTIFICATION DATE (MM/YYYY)", month(Cms855i.date(f.details(), "boardIssued")), "Date the board certificate started");
			s.put("EXPIRATION DATE, IF APPLICABLE (MM/YYYY)", month(m.getBoardExpiresOn()));
		} else if (FormSheet.blank(m.getBoardStatus())) {
			s.missing.add("Board status");
		} else {
			s.put("BOARD CERTIFIED No_29", "On");
			s.byHand.add("Page 2: which board exam is planned");
		}
		s.byHand.add("Pages 2 and 3: listing in the HMO, PPO and POS directories" + (FormSheet.blank(m.getSubspecialty()) ? "" : ", and the board for the second specialty"));
	}

	private static void work(FormSheet s, Facts f) {
		List<Map<String, Object>> jobs = f.work().stream().sorted(Comparator.comparing((Map<String, Object> w) -> w.get("to") == null ? "9999" : w.get("to").toString())
				.thenComparing(w -> String.valueOf(w.get("from"))).reversed()).toList();
		Map<String, Object> now = jobs.stream().filter(w -> w.get("to") == null).findFirst().orElse(null);
		if (now == null) {
			s.missing.add("Current job, in the work history");
		} else {
			job(s, now, "CURRENT PRACTICE/EMPLOYER NAME", "START DATE/END DATE (MM/YYYY TO MM/YYYY)", "ADDRESS_5", "7", null);
		}
		List<Map<String, Object>> before = jobs.stream().filter(w -> w != now).toList();
		String[][] boxes = { { "PREVIOUS PRACTICE/EMPLOYER NAME", "START DATE/END DATE MMYYYY TO MMYYYY_2", "ADDRESS_6", "8", "REASON FOR DISCONTINUANCE" },
				{ "PREVIOUS PRACTICE/EMPLOYER NAME_2", "START DATE/END DATE MMYYYY TO MMYYYY_3", "ADDRESS_7", "9", "REASON FOR DISCONTINUANCE_2" },
				{ "PREVIOUS PRACTICE/EMPLOYER NAME_3", "START DATE/END DATE MMYYYY TO MMYYYY_4", "ADDRESS_8", "10", "REASON FOR DISCONTINUANCE_3" } };
		for (int i = 0; i < Math.min(3, before.size()); i++) {
			job(s, before.get(i), boxes[i][0], boxes[i][1], boxes[i][2], boxes[i][3], boxes[i][4]);
		}
		if (before.size() > 3) {
			s.byHand.add("Attachment C or the CV: " + (before.size() - 3) + " more job" + (before.size() == 4 ? "" : "s"));
		}
		List<Map<String, Object>> gaps = f.gaps();
		String[] why = { "Gap explanation", "Gap explanation_2", "Gap Dates Explanation", "Gap Dates Explanation_2" };
		for (int i = 0; i < Math.min(4, gaps.size()); i++) {
			Map<String, Object> v = gaps.get(i);
			if (i < 2) {
				String n = i == 0 ? "" : "_2";
				s.put("Gap start date" + n + "_af_date", month(ComplianceService.date(v.get("from"))));
				s.put("Gap end date" + n + "_af_date", month(ComplianceService.date(v.get("to"))));
			} else {
				s.put("Gap dates_" + (i - 1), period(v));
			}
			s.put(why[i], v.get("explanation"));
		}
		if (gaps.size() > 4) {
			s.byHand.add("Page 4: " + (gaps.size() - 4) + " more gap" + (gaps.size() == 5 ? "" : "s") + ", on an extra page");
		}
	}

	private static void job(FormSheet s, Map<String, Object> w, String name, String when, String address, String n, String reason) {
		s.put(name, w.get("employer"));
		s.put(when, period(w));
		s.put(address, w.get("street"));
		s.put("CITY_" + n, w.get("city"));
		s.put("STATE/COUNTRY_" + n, w.get("state"));
		s.put("POSTAL CODE_" + n, w.get("zip"));
		if (reason != null) {
			s.put(reason, w.get("reason"));
		}
	}

	private static void hospitals(FormSheet s, Facts f, List<Hospital> list) {
		s.put("IF YOU DO NOT HAVE ADMITTING PRIVILEGES WHAT ADMITTING ARRANGEMENTS DO YOU HAVE?", f.details().get("admitting"));
		if (list.isEmpty()) {
			s.byHand.add("Page 4: does the provider have hospital privileges? None are on file");
			return;
		}
		s.put("DO YOU HAVE HOSPITAL PRIVILEGES?_100", "Yes");
		String[][] boxes = { { "PRIMARY HOSPITAL WHERE YOU HAVE ADMITTING PRIVILEGES", "START DATE (MM/YYYY)", "TYPES OF PRIVILEGES PROVISIONAL LIMITED CONDITIONAL ETC", "100" },
				{ "OTHER HOSPITAL WHERE YOU HAVE PRIVILEGES", "START DATE MMYYYY_2", "TYPES OF PRIVILEGES (PROVISIONAL, LIMITED, CONDITIONAL, ETC.)_2", "99" } };
		for (int i = 0; i < Math.min(2, list.size()); i++) {
			Hospital h = list.get(i);
			s.put(boxes[i][0], h.name());
			s.put(boxes[i][1], month(h.since()));
			s.put(boxes[i][2], h.category());
			s.put("ARE PRIVILEGES TEMPORARY?_" + boxes[i][3], h.temporary() ? "Yes" : "No");
		}
		s.byHand.add("Page 4: address of each hospital, full privileges Yes or No, share of admissions, and earlier hospitals"
				+ (list.size() > 2 ? ". Attachment D: " + (list.size() - 2) + " more hospital" + (list.size() == 3 ? "" : "s") : ""));
	}

	private static void references(FormSheet s, Facts f) {
		String[][] boxes = { { "1 NAMETITLE", "PHONE NUMBER_4" }, { "2 NAMETITLE", "PHONE NUMBER__13" }, { "3 NAMETITLE", "Phone number_14" } };
		for (int i = 0; i < 3; i++) {
			if (i >= f.references().size()) {
				s.missing.add("Reference " + (i + 1));
				continue;
			}
			Map<String, Object> r = f.references().get(i);
			s.put(boxes[i][0], join(", ", r.get("name"), r.get("title")));
			s.put(boxes[i][1], r.get("phone"));
		}
		s.byHand.add("Pages 4 and 5: address of each reference");
	}

	private static void insurance(FormSheet s, Facts f) {
		Map<String, Object> v = f.malpractice();
		s.need("NAME OF CURRENT MALPRACTICE INSURANCE CARRIER OR SELF-INSURED ENTITY", v.get("carrier"), "Malpractice insurance");
		s.need("POLICY NUMBER_16", v.get("policy"), "Malpractice policy number");
		s.need("EXPIRATION DATE MMDDYYYY_16", ComplianceService.date(v.get("exp")), "Date the malpractice insurance expires");
		String[] limits = String.valueOf(v.getOrDefault("limits", "")).split("/");
		if (limits.length == 2) {
			s.put("AMOUNT OF COVERAGE PER OCCURRENCE_16", limits[0]);
			s.put("AMOUNT OF COVERAGE AGGREGATE_16", limits[1]);
		} else {
			s.missing.add("Malpractice limits, written as 1,000,000 / 3,000,000");
		}
		s.byHand.add("Page 5: self-insured Yes or No, the insurer’s address and phone, start date, type of coverage, the earlier insurer, and partners");
		String[] names = String.valueOf(f.details().getOrDefault("covering", "")).split("[,;\\n]");
		for (int i = 0, box = 18; i < names.length && box <= 24; i++) {
			if (!names[i].isBlank()) {
				s.put("Colleague name_" + box, names[i]);
				box += 2;
			}
		}
	}

	private static void location(FormSheet s, Facts f, GroupResponse g, Choices c) {
		int service = SERVICES.indexOf(String.valueOf(c.practice()));
		s.need(service < 0 ? "-" : SERVICE_BOXES.get(service), service < 0 ? null : "On", "Type of service");
		s.boxes.remove("-");
		if (g == null) {
			s.missing.add("Group. Choose it on the payer application");
		} else {
			s.put("GROUP NAME/PRACTICE NAME TO APPEAR IN THE DIRECTORY", g.vals().get("dba") == null ? g.name() : g.vals().get("dba"));
			s.put("GROUPCORPORATE NAME AS IT APPEARS ON IRS W9", g.name());
			s.need("TAX ID NUMBER_19", g.vals().get("taxId"), "Tax ID of the group");
			s.put("GROUP NAME CORRESPONDING TO TAX ID NUMBER_19", g.name());
			s.need("CREDENTIALING CONTACT_19", g.vals().get("contactName"), "Contact person of the group");
			s.put("ADDRESS__24", street(g.vals().get("street"), g.vals().get("suite")));
			s.put("CITY_20", g.vals().get("city"));
			s.put("STATE/COUNTRY_20", g.vals().get("state"));
			s.put("POSTAL CODE_20", g.vals().get("zip"));
			s.put("PHONE NUMBER_25", g.vals().get("contactPhone") == null ? g.vals().get("phone") : g.vals().get("contactPhone"));
			s.put("FAX NUMBER_20", g.vals().get("fax"));
			s.put("EMAIL_20", g.vals().get("email"));
		}
		s.put("NONENGLISH LANGUAGES SPOKEN BY HEALTH CARE PROVIDERS", f.member().getLanguages());
		if (f.places().isEmpty()) {
			s.missing.add("Practice location");
			return;
		}
		LocationResponse l = f.places().get(0);
		s.put("PRACTICE LOCATION of_6", "1 of " + f.places().size());
		s.put("PRIMARY_6", "On");
		s.put("PRACTICE LOCATION ADDRESS Primary", street(l.vals().get("street"), l.vals().get("suite")));
		s.put("CITY_19", l.vals().get("city"));
		s.put("STATE/COUNTRY_22", l.vals().get("state"));
		s.put("POSTAL CODE_22", l.vals().get("zip"));
		s.need("PHONE NUMBER_23", l.vals().get("phone"), "Phone of the practice location");
		s.put("FAX NUMBER_23", l.vals().get("fax"));
		s.put("EMAIL_23", l.vals().get("email"));
		boolean started = c.startsOn() == null || !c.startsOn().isAfter(LocalDate.now());
		s.put("ARE YOU CURRENTLY PRACTICING AT THIS LOCATION?_100", started ? "Yes" : "No");
		if (!started) {
			s.put("IF NO EXPECTED START DATE? ( MM/DD/YYYY)_19", c.startsOn());
		}
		if (hours(s, l)) {
			s.missing.add("Office hours of the practice location");
		}
		s.put("NON-ENGLISH LANGUAGES SPOKEN BY OFFICE PERSONNEL", l.vals().get("languages"));
		s.byHand.add("Pages 6 and 7: billing company, new patients, phone cover at night, accessibility, certifications and services at the location");
		if (f.places().size() > 1) {
			s.byHand.add("Attachment F: " + (f.places().size() - 1) + " more practice location" + (f.places().size() == 2 ? "" : "s"));
		}
	}

	/** Opening hours are one range a day; the form wants morning, afternoon and evening. Returns true when none are on file. */
	private static boolean hours(FormSheet s, LocationResponse l) {
		Map<String, Object> v = l.vals();
		if (DAYS.stream().allMatch(d -> FormSheet.blank(v.get(d.toLowerCase(Locale.ROOT))))) {
			return true;
		}
		for (int i = 0; i < DAYS.size(); i++) {
			String range = String.valueOf(v.getOrDefault(DAYS.get(i).toLowerCase(Locale.ROOT), ""));
			if (!range.matches("\\d{2}:\\d{2}-\\d{2}:\\d{2}")) {
				s.put(DAYS.get(i) + "_" + (i + 1), "On");
				continue;
			}
			LocalTime from = LocalTime.parse(range.substring(0, 5));
			LocalTime to = LocalTime.parse(range.substring(6));
			s.put("Morning_1." + i + (i == 0 ? "_3" : ""), between(from, to, LocalTime.MIN, LocalTime.NOON));
			s.put("Afternoon_1." + i, between(from, to, LocalTime.NOON, EVENING));
			s.put("Evening_1." + i, between(from, to, EVENING, LocalTime.MAX));
		}
		return false;
	}

	private static String between(LocalTime from, LocalTime to, LocalTime start, LocalTime end) {
		LocalTime a = from.isAfter(start) ? from : start;
		LocalTime b = to.isBefore(end) ? to : end;
		return a.isBefore(b) ? CLOCK.format(a) + " - " + CLOCK.format(b) : null;
	}

	private static String month(LocalDate d) {
		return d == null ? null : MONTH.format(d);
	}

	/** "01/2020 to 05/2023", or "to present". */
	private static String period(Map<String, Object> v) {
		String from = month(ComplianceService.date(v.get("from")));
		String to = month(ComplianceService.date(v.get("to")));
		return from == null ? to : from + " to " + (to == null ? "present" : to);
	}

	private static String street(Object street, Object suite) {
		// A bare "200" after the street reads like a mistake
		return join(", ", street, suite != null && suite.toString().trim().matches("\\w{1,6}") ? "#" + suite.toString().trim() : suite);
	}

	private static String join(String with, Object... parts) {
		String out = Stream.of(parts).filter(x -> !FormSheet.blank(x)).map(x -> x.toString().trim()).collect(Collectors.joining(with));
		return out.isEmpty() ? null : out;
	}
}
