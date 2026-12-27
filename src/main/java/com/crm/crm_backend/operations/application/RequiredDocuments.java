package com.crm.crm_backend.operations.application;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import com.crm.crm_backend.operations.domain.StaffMember;

/** The documents every person should have on file, by role. The pages, the score and My profile all use this list. */
public final class RequiredDocuments {

	private static final Pattern CLINICAL = Pattern.compile("clinical|nurs|medical assist|\\brn\\b|lpn|lvn|tech|provider|physician|therap",
			Pattern.CASE_INSENSITIVE);

	private RequiredDocuments() {
	}

	/** Names as in the document vault's list of document types. */
	public static List<String> of(StaffMember m) {
		List<String> r = new ArrayList<>(List.of("Government photo ID (driver license or passport)", "I-9 employment eligibility verification",
				"W-4 tax withholding", "Employment contract", "Confidentiality agreement", "Background check result", "HIPAA training certificate"));
		if (m.isProvider() || CLINICAL.matcher(text(m.getCategory()) + " " + text(m.getDesignation()) + " " + text(m.getJobTitle())).find()) {
			r.addAll(List.of("Immunization record", "TB screening", "Hepatitis B vaccine or declination", "Life support card (BLS / ACLS / PALS)"));
		}
		if (m.isProvider() || !text(m.getLicenseNumber()).isBlank()) {
			r.add("License copy");
		}
		if (m.isProvider()) {
			r.addAll(List.of("Curriculum vitae (CV)", "Professional school diploma (MD, DO, NP, PA)",
					"NPDB query result", "Malpractice certificate of insurance (COI)", "Credentialing attestation and release", "CAQH attestation"));
		}
		if (!text(m.getDeaNumber()).isBlank()) {
			r.add("DEA certificate");
		}
		return r;
	}

	private static String text(String s) {
		return s == null ? "" : s;
	}
}
