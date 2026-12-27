package com.crm.crm_backend.automations.application;

import java.util.Arrays;
import java.util.Optional;

import com.crm.crm_backend.billing.domain.BillingModule;

/** The automations a practice can switch on and off. */
public enum Automation {
	CREDENTIALS("credentials", BillingModule.OPERATIONS, "creds", true, "Licenses and credentials expiring",
			"Every morning at 7:00. Reminds 90, 60, 30, 14, 7 and 1 days before, on the day, and then once a week. Providers with a login hear about their own items.",
			"Owner and people who manage compliance"),
	PAYER_FOLLOW_UPS("payer-follow-ups", BillingModule.OPERATIONS, "creds", true, "Payer applications that need action",
			"Every morning at 7:00. Tells once, then once a week, when a payer denied an application or asked for information, a follow-up is late, or an application waits longer than usual. The person it is assigned to hears; the people below hear about the rest.",
			"Owner and people who manage compliance"),
	OFFICIAL_CHECKS("official-checks", BillingModule.OPERATIONS, "creds", true, "Exclusion and NPI checks to review",
			"Every morning at 7:00. Tells once, then once a week, when someone may be on the OIG or SAM.gov exclusion list, or the NPI registry shows a problem. The checks themselves always run.",
			"Owner and people who manage compliance"),
	VENDORS("vendors", BillingModule.OPERATIONS, "vendors", true, "Vendor contracts and unsigned BAAs",
			"Every morning at 7:00. Warns 60, 30 and 7 days before a contract ends, and once a week while a BAA is not signed.",
			"Owner and people who manage vendors"),
	SUPPLIES("supplies", BillingModule.OPERATIONS, "inventory", true, "Low stock and expiring supplies",
			"Every morning at 7:00. Lists items at their reorder level and items that expire within 30 days.",
			"Owner, admins and managers who can open Inventory"),
	CREDENTIAL_TASKS("credential-tasks", BillingModule.OPERATIONS, "projects", true, "Expiring credentials become tasks",
			"Every morning at 7:00. Creates one task in Projects for each credential that is expired or due within 90 days.",
			"The owner of the project"),
	EXPIRED_ON_SCHEDULE("expired-on-schedule", BillingModule.OPERATIONS, "tcadmin", true, "Expired license on the schedule",
			"Every morning at 7:15. Warns when a provider has a shift in the next 7 days without a valid license or DEA. It never changes a shift.",
			"People who manage time and schedules"),
	VISITS_NOT_IN_NETWORK("visits-not-in-network", BillingModule.OPERATIONS, "creds", true, "Booked visits not in network",
			"Checked every 10 minutes. Tells once when a payer denied or ended an approval and patients with that insurance are booked with the provider. The person the application is assigned to hears; the people below hear about the rest. It never changes a visit.",
			"Owner and people who manage compliance"),
	VISITS_TIME_OFF("visits-time-off", BillingModule.TIME_CLOCK, "appointments", true, "Visits booked during time off",
			"Checked every hour. Warns when visits are booked on days a provider has approved time off.",
			"People who manage appointments"),
	RECALLS("recalls", BillingModule.CRM, "recalls", true, "Recall list for the front desk",
			"Weekdays at 8:00. Shows under the bell how many patients to call back. It never contacts patients.",
			"People who work on no-shows and cancellations"),
	VISIT_REMINDERS("visit-reminders", BillingModule.CRM, "appointments", false, "Visit reminders to patients",
			"Texts patients 2 days and 2 hours before a visit. Patients who agreed only to email get one email 2 days before.",
			null),
	MORNING_SUMMARY("morning-summary", null, "dash", true, "Morning summary",
			"Weekdays at 7:00. One short email with what needs attention today. Utessa counts the numbers, AI writes only the “Start with” line. No patient names.",
			"The owner, and managers who turn it on in My profile"),
	WEEKLY_REVIEW("weekly-review", null, "dash", true, "Weekly review",
			"Mondays at 8:00. Compares last week with the 4 weeks before and emails the important changes with one idea from AI. It needs AI and 5 weeks of data.",
			"The owner");

	private final String key;
	private final BillingModule module;
	private final String permission;
	private final boolean onByDefault;
	private final String label;
	private final String about;
	private final String defaultPeople;

	Automation(String key, BillingModule module, String permission, boolean onByDefault, String label, String about, String defaultPeople) {
		this.key = key;
		this.module = module;
		this.permission = permission;
		this.onByDefault = onByDefault;
		this.label = label;
		this.about = about;
		this.defaultPeople = defaultPeople;
	}

	public String key() {
		return key;
	}

	/** Null for the ones that use whatever modules the practice has. */
	public BillingModule module() {
		return module;
	}

	/** The second module of a job that joins two. Null for the others. */
	public BillingModule also() {
		return switch (this) {
			case CREDENTIAL_TASKS -> BillingModule.PROJECTS;
			case EXPIRED_ON_SCHEDULE -> BillingModule.TIME_CLOCK;
			case VISITS_TIME_OFF, VISITS_NOT_IN_NETWORK -> BillingModule.CRM;
			default -> null;
		};
	}

	/** Like "Operations" or "Operations and Projects". */
	public String modules() {
		return module == null ? "All modules" : module.label() + (also() == null ? "" : " and " + also().label());
	}

	/** Nobody can be chosen on the Automations page. Projects tells the owner of the project itself. */
	public boolean fixedPeople() {
		return this == CREDENTIAL_TASKS || module == null;
	}

	/** A person needs it to open the page the message is about. */
	public String permission() {
		return permission;
	}

	/** Staff alerts start on, messages to patients start off. */
	public boolean onByDefault() {
		return onByDefault;
	}

	public String label() {
		return label;
	}

	public String about() {
		return about;
	}

	/** Who hears when the practice chose nobody. Null for messages to patients. */
	public String defaultPeople() {
		return defaultPeople;
	}

	public static Optional<Automation> of(String key) {
		return Arrays.stream(values()).filter(a -> a.key.equals(key)).findFirst();
	}
}
