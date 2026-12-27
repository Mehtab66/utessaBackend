package com.crm.crm_backend.operations.application;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.crm.crm_backend.operations.application.ApplicationFile.Facts;
import com.crm.crm_backend.operations.application.PayerForms.Choices;
import com.crm.crm_backend.operations.application.PayerForms.Filled;
import com.crm.crm_backend.operations.application.PracticeGroups.GroupResponse;
import com.crm.crm_backend.operations.application.PracticeGroups.LocationResponse;
import com.crm.crm_backend.operations.domain.StaffMember;

/**
 * Which answer goes in which box of the CMS-855I, edition 05/23. The names of the boxes come from the PDF itself, so a new
 * edition needs a new class like this one. What only the provider may state (the Social Security number, legal actions,
 * the signature) is never filled in.
 */
final class Cms855i {

	static final String EDITION = "05/23";
	static final String RESOURCE = "forms/cms-855i-0523.pdf";

	/** Reason for the application, and its box in section 1A. */
	static final Map<String, String> REASONS = new LinkedHashMap<>();
	/** How the provider will bill, and its box in section 4. */
	static final Map<String, String> PRACTICES = new LinkedHashMap<>();
	/** Section 2G: the number of the box. */
	private static final Map<String, String> PHYSICIAN = new LinkedHashMap<>();
	/** Section 2H. */
	private static final Map<String, String> OTHER = new LinkedHashMap<>();
	private static final String OTHER_PHYSICIAN = "Other physician specialty";
	private static final String OTHER_PRACTITIONER = "Other non-physician specialty";

	static {
		REASONS.put("NEW", "CheckBox1");
		REASONS.put("ORDER_CERTIFY", "CheckBox2");
		REASONS.put("OTHER_MAC", "CheckBox3");
		REASONS.put("REVALIDATE", "CheckBox4");
		REASONS.put("REACTIVATE", "CheckBox5");
		REASONS.put("JOIN_GROUP", "CheckBox6");
		PRACTICES.put("GROUP_ONLY", "CheckBox11-1");
		PRACTICES.put("BOTH", "CheckBox11-2");
		PRACTICES.put("OWN_ONLY", "CheckBox11-3");
		int n = 1;
		for (String s : List.of("Addiction Medicine", "Adult Congenital Heart Disease", "Advanced Heart Failure and Transplant Cardiology", "Allergy/Immunology", "Anesthesiology",
				"Cardiac Electrophysiology", "Cardiac Surgery", "Cardiovascular Disease (Cardiology)", "Chiropractic", "Colorectal Surgery (Proctology)", "Critical Care (Intensivists)",
				"Dentist", "Dermatology", "Diagnostic Radiology", "Emergency Medicine", "Endocrinology", "Family Medicine", "Gastroenterology", "General Practice", "General Surgery",
				"Geriatric Medicine", "Geriatric Psychiatry", "Gynecological Oncology", "Hand Surgery", "Hematology", "Hematology/Oncology",
				"Hematopoietic Cell Transplantation and Cellular Therapy", "Hospice/Palliative Care", "Hospitalist", "Infectious Disease", "Internal Medicine", "Interventional Cardiology",
				"Interventional Pain Management", "Interventional Radiology", "Maxillofacial Surgery", "Medical Genetics and Genomics", "Medical Oncology", "Medical Toxicology",
				"Micrographic Dermatologic Surgery", "Nephrology", "Neurology", "Neuropsychiatry", "Neurosurgery", "Nuclear Medicine", "Obstetrics/Gynecology", "Ophthalmology", "Optometry",
				"Oral Surgery", "Orthopedic Surgery", "Osteopathic Manipulative Medicine", "Otolaryngology", "Pain Management", "Pathology", "Pediatric Medicine",
				"Peripheral Vascular Disease", "Physical Medicine and Rehabilitation", "Plastic and Reconstructive Surgery", "Podiatry", "Preventive Medicine", "Psychiatry",
				"Pulmonary Disease", "Radiation Oncology", "Rheumatology", "Sleep Medicine", "Sports Medicine", "Surgical Oncology", "", "Thoracic Surgery",
				"Undersea and Hyperbaric Medicine", "Urology", "Vascular Surgery", OTHER_PHYSICIAN)) {
			// The PDF has no box 7-67
			if (!s.isEmpty()) {
				PHYSICIAN.put(s, "7-" + n);
			}
			n++;
		}
		n = 28;
		for (String s : List.of("Anesthesiology Assistant", "Certified Nurse Midwife (CNM)", "Certified Registered Nurse Anesthetist (CRNA)", "Clinical Nurse Specialist (CNS)",
				"Clinical Social Worker", "Mass Immunization Roster Biller", "Nurse Practitioner", "Occupational Therapist in Private Practice", "Physical Therapist in Private Practice",
				"Physician Assistant", "Psychologist, Clinical", "Psychologist Billing Independently", "Qualified Audiologist", "Qualified Speech Language Pathologist",
				"Registered Dietitian or Nutrition Professional", OTHER_PRACTITIONER)) {
			OTHER.put(s, "CheckBox" + n++);
		}
	}

	private Cms855i() {
	}

	static List<String> specialties() {
		List<String> out = new ArrayList<>(PHYSICIAN.keySet());
		out.addAll(OTHER.keySet());
		return out;
	}

	/** The form's own word for what is on the profile, or null when a person has to choose. */
	static String guess(StaffMember m) {
		String role = lower(m.getDesignation()) + " " + lower(m.getJobTitle()) + " " + lower(m.getLicenseType());
		// The kind of clinician decides first: a nurse practitioner in cardiology is a nurse practitioner for Medicare
		if (role.contains("nurse practitioner")) {
			return "Nurse Practitioner";
		}
		if (role.contains("physician assistant") || role.contains("physician associate")) {
			return "Physician Assistant";
		}
		if (role.contains("anesthetist")) {
			return "Certified Registered Nurse Anesthetist (CRNA)";
		}
		if (role.contains("midwife")) {
			return "Certified Nurse Midwife (CNM)";
		}
		if (role.contains("clinical nurse specialist")) {
			return "Clinical Nurse Specialist (CNS)";
		}
		// Midwives, nurse anesthetists and clinical nurse specialists have an APRN license too, so this comes after them
		if (role.contains("aprn")) {
			return "Nurse Practitioner";
		}
		if (role.contains("social worker")) {
			return "Clinical Social Worker";
		}
		String s = lower(m.getSpecialty()).trim();
		return switch (s) {
			case "" -> null;
			case "cardiology", "cardiovascular disease" -> "Cardiovascular Disease (Cardiology)";
			case "family practice", "family medicine" -> "Family Medicine";
			case "pediatrics" -> "Pediatric Medicine";
			case "ob/gyn", "obgyn", "obstetrics and gynecology", "obstetrics & gynecology" -> "Obstetrics/Gynecology";
			case "pulmonology" -> "Pulmonary Disease";
			case "orthopedics", "orthopaedic surgery" -> "Orthopedic Surgery";
			case "ent" -> "Otolaryngology";
			case "electrophysiology" -> "Cardiac Electrophysiology";
			case "critical care" -> "Critical Care (Intensivists)";
			default -> specialties().stream().filter(x -> x.toLowerCase(Locale.ROOT).equals(s)).findFirst().orElse(null);
		};
	}

	private static String lower(String v) {
		return v == null ? "" : v.toLowerCase(Locale.ROOT);
	}

	static Filled fill(Facts f, GroupResponse g, Choices c) {
		StaffMember m = f.member();
		Map<String, Object> d = f.details();
		FormSheet s = new FormSheet();
		List<String> byHand = s.byHand;
		boolean join = "JOIN_GROUP".equals(c.reason());
		boolean own = !"GROUP_ONLY".equals(c.practice());
		boolean group = !"OWN_ONLY".equals(c.practice());

		// 1. Reason
		s.need(REASONS.getOrDefault(c.reason(), "-"), REASONS.containsKey(c.reason()) ? "On" : null, "Reason for the application");
		if (join) {
			s.put("CheckBox12", "On");
		}

		// 2A. The person
		s.need("5-1", m.getFirstName(), "First name");
		s.put("5-2", FormSheet.initial(m.getMiddleName()));
		s.need("5-3", m.getLastName(), "Last name");
		s.put("5-4", d.get("suffix"));
		if (d.get("otherNames") != null) {
			byHand.add("Section 2A: the other name, “" + d.get("otherNames") + "”");
		}
		byHand.add("Section 2A: Social Security number. Utessa never stores it");
		s.need("5-11", m.getDateOfBirth(), "Date of birth");
		if (!"NEW".equals(c.reason())) {
			s.need("5-12", d.get("medicareNumber"), "Medicare number (PTAN)");
		} else {
			s.put("5-12", d.get("medicareNumber"));
		}
		s.need("5-13", m.getNpi(), "NPI");
		s.need("5-14", f.school(), "Professional school");
		s.need("5-15", f.graduated() == null ? null : f.graduated().getYear(), "Year of graduation");

		if (!join) {
			// 2B. License, certification, DEA
			s.put("CheckBox5-4", "Active License");
			s.need("5-16", m.getLicenseNumber(), "License number");
			s.need("5-17", date(d, "licenseIssued"), "Date the license started");
			s.need("5-18", m.getLicenseState(), "State that gave the license");
			yesNo(s, d.get("licenseCompact"), "CheckBox5-9", "CheckBox5-10", "Is it a compact license?");
			if (d.get("boardNumber") != null || "Board certified".equals(m.getBoardStatus())) {
				s.put("CheckBox5-6", "Active Certification");
				s.need("5-19", d.get("boardNumber"), "Board certificate number");
				s.need("5-20", date(d, "boardIssued"), "Date the board certificate started");
				s.need("5-21", m.getBoardName(), "Certifying board");
				// The form asks for the word "all" when a national board gave it
				s.put("5-22", "all");
			} else {
				s.put("CheckBox5-7", "Not Applicable");
			}
			if (m.getDeaNumber() == null && Boolean.TRUE.equals(d.get("noDea"))) {
				s.put("CheckBox5-8-2", "Not Applicable");
			} else {
				s.put("CheckBox5-8-1", "DEA Registration");
				s.need("5-23", m.getDeaNumber(), "DEA number");
				s.need("5-24", date(d, "deaIssued"), "Date the DEA registration started");
				s.need("5-25", d.get("deaState"), "State of the DEA registration");
			}
			if ("Yes".equals(d.get("newPatients"))) {
				s.put("CheckBox5-11", "Yes");
			} else if ("No".equals(d.get("newPatients"))) {
				s.put("CheckBox5-12", "No");
			}

			// 2D. Where Medicare writes to the provider
			Map<String, Object> mail = FormSheet.mail(f, g, c);
			s.need("6-3", mail.get("street"), "Mailing address");
			s.put("6-4", mail.get("suite"));
			s.need("6-5", mail.get("city"), "City of the mailing address");
			s.need("6-6", mail.get("state"), "State of the mailing address");
			s.need("6-7", mail.get("zip"), "ZIP of the mailing address");
			s.put("6-8", mail.get("phone"));
			s.put("6-9", mail.get("fax"));
			s.put("6-10", m.getEmail());
			if (own) {
				s.put("CheckBox6-2", "On");
			}

			// 2G and 2H. Specialty
			String box = PHYSICIAN.get(c.specialty());
			if (box != null) {
				s.put(box, "P");
				if (OTHER_PHYSICIAN.equals(c.specialty())) {
					s.need("7-72-1", c.specialtyText(), "Name of the specialty");
				}
				byHand.add("Section 2G: secondary specialties, and the question about acupuncture");
			} else {
				s.need(OTHER.getOrDefault(c.specialty(), "-"), OTHER.containsKey(c.specialty()) ? "On" : null, "Medicare specialty");
				if (OTHER_PRACTITIONER.equals(c.specialty())) {
					s.need("8-1", c.specialtyText(), "Name of the specialty");
				}
				if (List.of("Nurse Practitioner", "Clinical Nurse Specialist (CNS)").contains(String.valueOf(c.specialty()))) {
					byHand.add("Section 2K: work for a skilled nursing facility");
				} else if (String.valueOf(c.specialty()).startsWith("Psychologist")) {
					byHand.add("Section 2I: questions for psychologists");
				} else if (String.valueOf(c.specialty()).contains("Therapist")) {
					byHand.add("Section 2J: questions for therapists");
				}
				if (List.of("Nurse Practitioner", "Clinical Nurse Specialist (CNS)", "Physician Assistant").contains(String.valueOf(c.specialty()))) {
					byHand.add("Section 2H: the question about acupuncture");
				}
			}
			byHand.add("Section 2F, only for a resident in training");
		}
		// 3. Always asked, also when only the group is new
		byHand.add("Section 3: legal actions. The provider reads the list and answers Yes or No");

		// 4. Business
		s.need(PRACTICES.getOrDefault(c.practice(), "-"), switch (String.valueOf(c.practice())) {
			case "GROUP_ONLY" -> "No Private Practice/Reassign All";
			case "BOTH" -> "Private Practice/Reassign Any";
			case "OWN_ONLY" -> "Private Practice/Only Render Services";
			default -> null;
		}, "How the provider will bill");
		if (own && !join) {
			byHand.add("Sections 4A to 4E, 6 and 8: the provider’s own practice, its manager and its billing company");
		} else if (!join) {
			s.put("CheckBox19-1", "On");
		}
		if (group) {
			boolean adding = !"REVALIDATE".equals(c.reason()) && !"REACTIVATE".equals(c.reason());
			if (g == null) {
				s.missing.add("Group. Choose it on the payer application");
			} else {
				if (adding) {
					s.put("CheckBox16-1-2", "Add");
					s.put("16-1", c.startsOn());
					s.put("CheckBox16-2-2", "Add");
					s.need("16-10", c.startsOn(), "Date the provider starts to bill under the group");
				}
				// 4F1. The provider again, and 4F2 the group
				s.put("16-2", m.getFirstName());
				s.put("16-3", FormSheet.initial(m.getMiddleName()));
				s.put("16-4", m.getLastName());
				s.put("16-5", d.get("suffix"));
				s.put("16-8", d.get("medicareNumber") == null ? "pending" : d.get("medicareNumber"));
				s.put("16-9", m.getNpi());
				byHand.add("Section 4F1: the provider’s Social Security number again");
				if (!adding) {
					byHand.add("Section 4F: copy this page for every other group that the provider bills under");
				}
				s.need("16-11", g.name(), "Legal name of the group");
				s.need("16-12", g.vals().get("taxId"), "Tax ID of the group");
				s.put("16-13", g.vals().get("medicareNumber") == null ? "pending" : g.vals().get("medicareNumber"));
				s.need("16-14", g.vals().get("npi"), "Group NPI");
				// 4F3. Optional: only offices of this group
				List<LocationResponse> places = f.places().stream().filter(l -> g.id().equals(l.groupId())).limit(2).toList();
				for (int i = 0; i < places.size(); i++) {
					LocationResponse l = places.get(i);
					int n = i == 0 ? 3 : 12;
					if (adding) {
						s.put(i == 0 ? "CheckBox17-2" : "CheckBox17-5", "Add");
						s.put(i == 0 ? "17-2" : "17-11", c.startsOn());
					}
					s.put("17-" + n, l.name());
					s.put("17-" + (n + 1), l.vals().get("street"));
					s.put("17-" + (n + 2), l.vals().get("suite"));
					s.put("17-" + (n + 3), l.vals().get("city"));
					s.put("17-" + (n + 4), l.vals().get("state"));
					s.put("17-" + (n + 5), l.vals().get("zip"));
				}
			}
		}

		// 13. Who Medicare may call (optional)
		if (g != null && g.vals().get("contactName") != null) {
			String[] name = split(g.vals().get("contactName").toString());
			s.put("CheckBox21-3", "Add");
			s.put("21-2", name[0]);
			s.put("21-4", name[1]);
			s.put("21-6", g.vals().get("street"));
			s.put("21-7", g.vals().get("suite"));
			s.put("21-8", g.vals().get("city"));
			s.put("21-9", g.vals().get("state"));
			s.put("21-10", g.vals().get("zip"));
			s.put("21-11", g.vals().get("contactPhone") == null ? g.vals().get("phone") : g.vals().get("contactPhone"));
			s.put("21-12", g.vals().get("fax"));
			s.put("21-13", g.vals().get("email"));
			s.put("21-14", "Credentialing contact");
		}

		// 15. Printed names. Signatures and dates are written by the people who sign
		s.put("24-1", m.getFirstName());
		s.put("24-2", FormSheet.initial(m.getMiddleName()));
		s.put("24-3", m.getLastName());
		s.put("24-5", d.get("suffix"));
		byHand.add("Section 15B: the provider signs and dates");
		if (group) {
			if (c.official() == null || c.official().isBlank()) {
				s.missing.add("Name of the person who signs for the group");
			} else {
				String[] name = split(c.official());
				s.put("24-7", name[0]);
				s.put("24-9", name[1]);
			}
			byHand.add("Section 15C: the group’s authorized official signs and dates");
		}
		s.boxes.remove("-");
		return new Filled(s.boxes, s.missing, byHand);
	}

	private static void yesNo(FormSheet s, Object v, String yes, String no, String label) {
		s.need("Yes".equals(v) ? yes : "No".equals(v) ? no : "-", "Yes".equals(v) || "No".equals(v) ? v : null, label);
	}

	static LocalDate date(Map<String, Object> d, String key) {
		return ComplianceService.date(d.get(key));
	}

	/** First name, and everything after it. */
	static String[] split(String name) {
		String[] p = name.trim().split("\\s+", 2);
		return new String[] { p[0], p.length > 1 ? p[1] : null };
	}
}
