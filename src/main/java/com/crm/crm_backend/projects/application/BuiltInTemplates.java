package com.crm.crm_backend.projects.application;

import java.util.List;
import java.util.Optional;

import com.crm.crm_backend.projects.api.PmDtos.TemplateView;
import com.crm.crm_backend.projects.domain.PmTemplate.TemplateTask;

/** Ready-made project templates for medical practices. Days count from the project's start date. */
final class BuiltInTemplates {

	static final String PREFIX = "builtin:";

	private BuiltInTemplates() {
	}

	private static TemplateTask t(String title, int start, int due, String priority, String... checklist) {
		return new TemplateTask(title, null, start, due, priority, List.of(checklist));
	}

	static final List<TemplateView> ALL = List.of(
			new TemplateView(PREFIX + "provider-onboarding", "New provider onboarding",
					"Everything to get a new doctor or clinician ready to see patients.", true, List.of(
							t("Collect documents from the provider", 0, 5, "HIGH", "CV", "State license", "DEA certificate",
									"Board certification", "Malpractice insurance", "Photo ID"),
							t("Verify license, DEA and board certification", 3, 10, "HIGH"),
							t("Apply for hospital privileges", 5, 45, "NORMAL"),
							t("Enroll with insurance payers", 5, 90, "HIGH", "Medicare", "Medicaid", "Commercial payers"),
							t("Set up EHR account and e-prescribing", 10, 20, "NORMAL"),
							t("Order badge, keys and business cards", 10, 20, "LOW"),
							t("Add provider to website and online listings", 15, 30, "LOW"),
							t("Plan the first week's schedule", 20, 30, "NORMAL"))),
			new TemplateView(PREFIX + "new-location", "Open a new location",
					"From signing the lease to the first patient at a new office.", true, List.of(
							t("Sign the lease", 0, 14, "HIGH"),
							t("Build-out and permits", 14, 75, "HIGH", "Floor plan approved", "Permits filed", "Inspection passed"),
							t("Update NPI, tax ID and payer addresses", 30, 75, "HIGH"),
							t("Set up phones and internet", 45, 70, "NORMAL"),
							t("Order equipment and supplies", 45, 80, "NORMAL"),
							t("Hire and train staff", 45, 85, "NORMAL"),
							t("Update online business listings", 70, 85, "LOW"),
							t("Opening day", 90, 90, "HIGH"))),
			new TemplateView(PREFIX + "ehr-switch", "Switch EHR system",
					"Move to a new electronic health record without losing data or revenue.", true, List.of(
							t("Choose vendor and sign contract", 0, 21, "HIGH"),
							t("Plan the data move", 14, 35, "HIGH", "Patient records", "Appointments", "Open balances"),
							t("Build note templates and order sets", 30, 60, "NORMAL"),
							t("Train staff", 50, 70, "NORMAL"),
							t("Test claims and e-prescribing", 55, 70, "HIGH"),
							t("Go live", 75, 75, "HIGH"),
							t("Review after 30 days", 105, 110, "NORMAL"))),
			new TemplateView(PREFIX + "compliance-audit", "Yearly compliance audit",
					"The practice's yearly HIPAA, OSHA and policy check.", true, List.of(
							t("HIPAA security risk assessment", 0, 21, "HIGH"),
							t("Review business associate agreements", 0, 14, "NORMAL"),
							t("OSHA and HIPAA training for all staff", 7, 30, "NORMAL"),
							t("Review policies and collect sign-offs", 7, 30, "NORMAL"),
							t("Check licenses and credentials", 7, 21, "HIGH"),
							t("Fire and safety check", 14, 30, "LOW"),
							t("Write the summary for the owner", 30, 35, "NORMAL"))));

	static Optional<TemplateView> find(String id) {
		return ALL.stream().filter(t -> t.id().equals(id)).findFirst();
	}
}
