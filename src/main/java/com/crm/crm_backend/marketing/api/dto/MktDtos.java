package com.crm.crm_backend.marketing.api.dto;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.crm.crm_backend.marketing.application.ContentCheck.Issue;

/** Request and response shapes for the Marketing module. */
public final class MktDtos {

	private MktDtos() {
	}

	/* ── Settings ───────────────────────────────────────────────────── */

	public record SettingsBody(String senderName, String replyToEmail, String street, String city, String state, String zip,
			String timezone, Integer quietStartHour, Integer quietEndHour, String reviewUrl, String smsHelpText,
			String consentTextSms, String consentTextEmail) {
	}

	public record SettingsView(String senderName, String replyToEmail, String street, String city, String state, String zip,
			String timezone, int quietStartHour, int quietEndHour, String reviewUrl, String smsHelpText,
			String consentTextSms, String consentTextEmail, String practiceName, List<String> missing, boolean canEdit) {
	}

	/* ── Consent ────────────────────────────────────────────────────── */

	public record ConsentRow(UUID patientId, String name, String lifecycle, String phone, String email, boolean doNotContact,
			String smsCare, String smsMarketing, String emailCare, String emailMarketing) {
	}

	public record ConsentView(UUID id, String channel, String purpose, String status, String source, String contact,
			String wording, String evidence, String recordedByName, Instant createdAt) {
	}

	public record PatientConsent(ConsentRow current, List<ConsentView> history, String smsCareBlock, String smsMarketingBlock,
			String emailCareBlock, String emailMarketingBlock) {
	}

	public record ConsentChange(String channel, String purpose, String status, String source, String wording, String evidence) {
	}

	public record SuppressionBody(String channel, String contact, String reason) {
	}

	public record SuppressionView(UUID id, String channel, String contact, String scope, String reason, String source,
			UUID patientId, String createdByName, Instant createdAt) {
	}

	public record ReasonBody(String reason) {
	}

	/* ── Audiences and templates ────────────────────────────────────── */

	public record AudienceFilters(List<String> lifecycle, List<String> leadStatus, List<String> sources, List<String> services,
			String tag, List<String> states, Integer noVisitDays, Integer visitedWithinDays, Integer createdWithinDays) {
	}

	public record AudienceBody(String name, String description, AudienceFilters filters) {
	}

	public record AudienceView(UUID id, String name, String description, AudienceFilters filters, long count,
			String createdByName, Instant updatedAt) {
	}

	public record AudiencePreview(long count, long withMobile, long withEmail, List<String> sample) {
	}

	public record FilterOptions(List<String> sources, List<String> services, List<String> states) {
	}

	public record TemplateBody(String name, String channel, String purpose, String subject, String body) {
	}

	public record TemplateView(UUID id, String name, String channel, String purpose, String subject, String body, Instant updatedAt) {
	}

	public record ContentBody(String channel, String purpose, String subject, String body, Boolean review) {
	}

	public record ContentResult(List<Issue> issues, String preview) {
	}

	/* ── Campaigns ──────────────────────────────────────────────────── */

	public record CampaignBody(String name, String channel, String purpose, UUID audienceId, String subject, String body,
			Integer attributionDays) {
	}

	public record CampaignStats(long total, long sent, long queued, long waiting, long skipped, long failed, long optOuts,
			long booked, long converted) {
	}

	public record CampaignView(UUID id, String name, String channel, String purpose, UUID audienceId, String audienceName,
			String subject, String body, String status, Instant scheduledAt, Instant sentAt, int attributionDays,
			String createdByName, Instant createdAt, CampaignStats stats) {
	}

	public record ReasonCount(String reason, long count) {
	}

	public record CheckRow(UUID patientId, String name, String status, String reason) {
	}

	public record SendCheck(long total, long willSend, long willWait, long skipped, List<ReasonCount> reasons,
			List<CheckRow> rows, List<Issue> contentIssues, List<String> blockers, String preview) {
	}

	public record SendBody(Instant scheduledAt) {
	}

	public record SendRow(UUID id, UUID patientId, String name, String contact, String status, String skipReason, String error,
			Instant sentAt, boolean booked, boolean converted) {
	}

	public record CampaignDetail(CampaignView campaign, List<SendRow> sends) {
	}

	/* ── Reviews ────────────────────────────────────────────────────── */

	public record ReviewRequestBody(List<UUID> patientIds, String channel) {
	}

	public record ReviewRow(UUID id, UUID patientId, String name, String channel, String status, String skipReason,
			Integer rating, String feedback, Instant ratedAt, Instant clickedReviewAt, String followUp, String followUpNote,
			String createdByName, Instant createdAt) {
	}

	public record ReviewSummary(long requested, long sent, long rated, Double average, long clickedReview, long openFollowUps,
			List<ReviewRow> rows) {
	}

	public record FollowUpBody(String status, String note) {
	}

	public record TextBody(String text) {
	}

	public record IssuesResult(List<Issue> issues) {
	}

	public record RequestResult(long sent, long skipped, List<CheckRow> rows) {
	}

	/* ── Public pages (no sign-in) ──────────────────────────────────── */

	public record PrefsView(String practiceName, String channel, String contact, String address, boolean marketingOn,
			boolean allOn) {
	}

	public record PrefsBody(String choice) {
	}

	public record PublicReview(String practiceName, boolean rated, Integer rating, String reviewUrl) {
	}

	public record PublicRatingBody(Integer rating, String feedback) {
	}

	/* ── Referring-provider outreach ────────────────────────────────── */

	public record ProviderLeadBody(String npi, String name, String credential, String specialty, String organizationName,
			String phone, String fax, String email, String street, String city, String state, String zip, String stage,
			UUID ownerUserId, String nextStep, LocalDate nextStepDate, String notes) {
	}

	public record ProviderLeadView(UUID id, String npi, String name, String credential, String specialty, String organizationName,
			String phone, String fax, String email, String street, String city, String state, String zip, String stage,
			UUID ownerUserId, String ownerName, String nextStep, LocalDate nextStepDate, Instant lastTouchAt,
			UUID referralPartnerId, String notes, Instant createdAt, Instant updatedAt) {
	}

	public record TouchBody(String kind, String note) {
	}

	public record TouchView(UUID id, String kind, String note, String actorName, Instant createdAt) {
	}

	public record ProviderLeadDetail(ProviderLeadView lead, List<TouchView> touches) {
	}

	/**
	 * One provider from the NPI Registry. The first fields are what outreach needs; the rest is the full public record
	 * shown in the detail panel.
	 */
	/** What a form about a company needs: the legal name exactly as registered, and the mailing address in parts (US only). */
	public record NpiCompany(String legalName, String taxonomyCode, String street, String suite, String city, String state, String zip, String phone) {
	}

	/** The parts of a person's name. Null for a company. */
	public record NpiPerson(String firstName, String middleName, String lastName) {
	}

	public record NpiResult(String npi, String name, String credential, String specialty, String organizationName, String phone,
			String fax, String street, String city, String state, String zip, String type, boolean alreadyAdded,
			String street2, List<NpiSpecialty> specialties, String mailingAddress, String contactName, String contactTitle,
			String contactPhone, List<String> otherNames, String enumerationDate, String lastUpdated, String status, NpiCompany company, NpiPerson person) {

		public NpiResult(String npi, String name, String credential, String specialty, String organizationName, String phone,
				String fax, String street, String city, String state, String zip, String type, boolean alreadyAdded,
				String street2, List<NpiSpecialty> specialties, String mailingAddress, String contactName, String contactTitle,
				String contactPhone, List<String> otherNames, String enumerationDate, String lastUpdated, String status) {
			this(npi, name, credential, specialty, organizationName, phone, fax, street, city, state, zip, type, alreadyAdded,
					street2, specialties, mailingAddress, contactName, contactTitle, contactPhone, otherNames, enumerationDate, lastUpdated, status, null, null);
		}

		public NpiResult(String npi, String name, String credential, String specialty, String organizationName, String phone,
				String fax, String street, String city, String state, String zip, String type, boolean alreadyAdded) {
			this(npi, name, credential, specialty, organizationName, phone, fax, street, city, state, zip, type, alreadyAdded,
					null, List.of(), null, null, null, null, List.of(), null, null, null);
		}

		public NpiResult withAdded(boolean added) {
			return new NpiResult(npi, name, credential, specialty, organizationName, phone, fax, street, city, state, zip, type,
					added, street2, specialties, mailingAddress, contactName, contactTitle, contactPhone, otherNames,
					enumerationDate, lastUpdated, status, company, person);
		}
	}

	public record NpiSpecialty(String description, boolean primary, String license, String state, String code) {
	}

	public record Member(UUID userId, String name) {
	}

	/* ── Automations ────────────────────────────────────────────────── */

	public record AutomationBody(String name, String triggerType, Integer triggerDays, String action, String channel,
			String purpose, String subject, String body, Boolean active) {
	}

	public record AutomationView(UUID id, String name, String triggerType, int triggerDays, String action, String channel,
			String purpose, String subject, String body, boolean active, Instant lastRunAt, long sent, long skipped,
			String createdByName, Instant createdAt) {
	}

	public record AutomationRunView(UUID id, UUID patientId, String name, String status, String skipReason, Instant createdAt) {
	}

	public record AutomationPreview(long matches, long eligible, List<CheckRow> rows) {
	}

	public record RunResult(long matched, long sent, long skipped) {
	}

	/* ── Social ─────────────────────────────────────────────────────── */

	public record SocialBody(String body, List<String> networks, String status, Instant scheduledFor, String postedUrl,
			Boolean patientPhotoRelease) {
	}

	public record SocialView(UUID id, String body, List<String> networks, String status, Instant scheduledFor, Instant postedAt,
			String postedUrl, boolean patientPhotoRelease, String createdByName, Instant createdAt, List<Issue> issues) {
	}

	/* ── Overview and audit ─────────────────────────────────────────── */

	public record Overview(long sent30, long skipped30, long optOuts30, long campaigns30, long reviewsRequested30,
			Double reviewAverage, long openFollowUps, long booked30, long converted30, long providerLeadsActive,
			long providerLeadsDue, long consentMarketingSms, long consentMarketingEmail, List<String> setupMissing,
			List<CampaignView> recentCampaigns) {
	}

	public record AuditView(UUID id, String action, String entityType, UUID entityId, UUID patientId, String detail,
			String actorName, Instant createdAt) {
	}
}
