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
							t("Write the summary for the owner", 30, 35, "NORMAL"))),
			new TemplateView(PREFIX + "hipaa-breach-response", "HIPAA breach response",
					"Contain, investigate and report a suspected privacy incident — without patient names in alerts.", true, List.of(
							t("Contain and secure the source", 0, 0, "STAT", "Stop further disclosure", "Preserve evidence"),
							t("Notify privacy officer / owner", 0, 0, "STAT"),
							t("Document what happened (no PHI in task titles)", 0, 1, "HIGH"),
							t("Assess risk of harm", 0, 2, "HIGH"),
							t("Decide if notice is required", 1, 3, "HIGH"),
							t("Notify affected parties if required", 2, 14, "HIGH"),
							t("File required reports", 3, 21, "NORMAL"),
							t("Corrective action and staff huddle", 7, 21, "NORMAL"))),
			new TemplateView(PREFIX + "crash-cart-restock", "Crash cart restock",
					"Monthly restock and seal check for emergency carts.", true, List.of(
							t("Check seal and log sheet", 0, 1, "HIGH"),
							t("Restock medications and check expirations", 0, 2, "HIGH"),
							t("Restock airway and IV supplies", 0, 2, "NORMAL"),
							t("Replace defibrillator pads / battery check", 0, 2, "HIGH"),
							t("Reseal cart and sign log", 1, 2, "NORMAL"))),
			new TemplateView(PREFIX + "vaccine-fridge", "Vaccine fridge check",
					"Daily temperature log and out-of-range response for vaccine storage.", true, List.of(
							t("Record morning temperature", 0, 0, "HIGH"),
							t("Record afternoon temperature", 0, 0, "HIGH"),
							t("If out of range: quarantine vaccines", 0, 0, "STAT"),
							t("Call manufacturer / public health if needed", 0, 1, "STAT"),
							t("Document corrective action", 0, 1, "HIGH"))),
			new TemplateView(PREFIX + "referral-intake", "Referral intake",
					"Bring a new referral from fax/portal to a scheduled visit.", true, List.of(
							t("Log referral and source", 0, 1, "HIGH"),
							t("Verify insurance and authorization", 0, 3, "HIGH"),
							t("Request missing records", 1, 5, "NORMAL"),
							t("Schedule first visit", 2, 7, "HIGH"),
							t("Confirm with referring office", 3, 7, "NORMAL"),
							t("Send prep instructions to patient", 5, 8, "LOW"))));

	static Optional<TemplateView> find(String id) {
		return ALL.stream().filter(t -> t.id().equals(id)).findFirst();
	}
}
