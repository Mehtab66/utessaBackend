package com.crm.crm_backend.marketing.application;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.marketing.api.dto.MktDtos.AuditView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.CampaignView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.Overview;
import com.crm.crm_backend.marketing.api.dto.MktDtos.SettingsBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.SettingsView;
import com.crm.crm_backend.marketing.domain.MktSettings;
import com.crm.crm_backend.marketing.infrastructure.MktAuditRepository;
import com.crm.crm_backend.marketing.infrastructure.MktCampaignRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** Marketing settings, the overview numbers and the audit trail. */
@Service
public class MarketingAdminService {

	public static final String DEFAULT_SMS_CONSENT = "I agree to receive marketing text messages from {{practiceName}} at the number I gave. "
			+ "Consent is not a condition of care. Message frequency varies. Msg & data rates may apply. Reply STOP to opt out, HELP for help.";
	public static final String DEFAULT_EMAIL_CONSENT = "I agree to receive news and offers from {{practiceName}} by email. "
			+ "I can unsubscribe at any time with the link in each email. Consent is not a condition of care.";

	private final MktSupport support;
	private final Dispatcher dispatcher;
	private final MktAuditRepository audit;
	private final MktCampaignRepository campaigns;
	private final CampaignService campaignService;
	private final NamedParameterJdbcTemplate jdbc;

	public MarketingAdminService(MktSupport support, Dispatcher dispatcher, MktAuditRepository audit, MktCampaignRepository campaigns,
			CampaignService campaignService, NamedParameterJdbcTemplate jdbc) {
		this.support = support;
		this.dispatcher = dispatcher;
		this.audit = audit;
		this.campaigns = campaigns;
		this.campaignService = campaignService;
		this.jdbc = jdbc;
	}

	@Transactional(readOnly = true)
	public SettingsView settings(UserPrincipal p) {
		support.requireAny(p, MktSupport.ANY);
		UUID org = support.orgId();
		return view(org, support.settings(org), support.has(p, MktSupport.ADMIN));
	}

	@Transactional
	public SettingsView save(UserPrincipal p, SettingsBody b) {
		support.require(p, MktSupport.ADMIN);
		UUID org = support.orgId();
		MktSettings s = support.settings(org);
		s.setSenderName(MktSupport.truncate(MktSupport.clean(b.senderName()), 150));
		String reply = MktSupport.clean(b.replyToEmail());
		if (reply != null && MktSupport.normalizeEmail(reply) == null) {
			throw ApiException.badRequest("Reply-to must be an email address.");
		}
		s.setReplyToEmail(reply);
		s.setStreet(MktSupport.truncate(MktSupport.clean(b.street()), 255));
		s.setCity(MktSupport.truncate(MktSupport.clean(b.city()), 100));
		s.setState(MktSupport.truncate(MktSupport.clean(b.state()), 50));
		s.setZip(MktSupport.truncate(MktSupport.clean(b.zip()), 20));
		if (b.timezone() != null) {
			try {
				ZoneId.of(b.timezone());
			} catch (Exception e) {
				throw ApiException.badRequest("Unknown time zone.");
			}
			s.setTimezone(b.timezone());
		}
		int start = b.quietStartHour() == null ? s.getQuietStartHour() : b.quietStartHour();
		int end = b.quietEndHour() == null ? s.getQuietEndHour() : b.quietEndHour();
		if (start < 8 || end > 21 || start >= end) {
			throw ApiException.badRequest("Texts may only go out between 8 AM and 9 PM (federal rule). Pick a window inside that.");
		}
		s.setQuietStartHour(start);
		s.setQuietEndHour(end);
		String url = MktSupport.clean(b.reviewUrl());
		if (url != null && !url.startsWith("https://")) {
			throw ApiException.badRequest("The review link must start with https://");
		}
		s.setReviewUrl(MktSupport.truncate(url, 500));
		s.setSmsHelpText(MktSupport.truncate(MktSupport.clean(b.smsHelpText()), 320));
		s.setConsentTextSms(MktSupport.clean(b.consentTextSms()));
		s.setConsentTextEmail(MktSupport.clean(b.consentTextEmail()));
		support.saveSettings(s);
		support.audit(org, p, "SETTINGS_UPDATED", "SETTINGS", null, null, "Marketing settings saved");
		return view(org, s, true);
	}

	private SettingsView view(UUID org, MktSettings s, boolean canEdit) {
		return new SettingsView(s.getSenderName(), s.getReplyToEmail(), s.getStreet(), s.getCity(), s.getState(), s.getZip(),
				s.getTimezone(), s.getQuietStartHour(), s.getQuietEndHour(), s.getReviewUrl(), s.getSmsHelpText(),
				s.getConsentTextSms() == null ? DEFAULT_SMS_CONSENT : s.getConsentTextSms(),
				s.getConsentTextEmail() == null ? DEFAULT_EMAIL_CONSENT : s.getConsentTextEmail(),
				dispatcher.practiceName(org, s), missing(s), canEdit);
	}

	static List<String> missing(MktSettings s) {
		List<String> out = new ArrayList<>();
		if (s.addressLine() == null) {
			out.add("Mailing address (needed for every email)");
		}
		if (MktSupport.clean(s.getReviewUrl()) == null) {
			out.add("Public review link (needed for review requests)");
		}
		return out;
	}

	@Transactional(readOnly = true)
	public Overview overview(UserPrincipal p) {
		support.requireAny(p, MktSupport.ANY);
		UUID org = support.orgId();
		MapSqlParameterSource a = new MapSqlParameterSource("org", org);
		long sent = count("SELECT count(*) FROM mkt_sends WHERE organization_id = :org AND status IN ('SENT','QUEUED') AND sent_at > now() - interval '30 days'", a);
		long skipped = count("SELECT count(*) FROM mkt_sends WHERE organization_id = :org AND status = 'SKIPPED' AND created_at > now() - interval '30 days'", a);
		long optOuts = count("SELECT count(*) FROM mkt_suppressions WHERE organization_id = :org AND created_at > now() - interval '30 days'", a);
		long camps = count("SELECT count(*) FROM mkt_campaigns WHERE organization_id = :org AND sent_at > now() - interval '30 days'", a);
		long reviewsAsked = count("SELECT count(*) FROM mkt_review_requests WHERE organization_id = :org AND status IN ('SENT','QUEUED') AND created_at > now() - interval '30 days'", a);
		Double avg = jdbc.queryForObject("SELECT round(avg(rating)::numeric, 1)::float8 FROM mkt_review_requests WHERE organization_id = :org AND rating IS NOT NULL", a, Double.class);
		long follow = count("SELECT count(*) FROM mkt_review_requests WHERE organization_id = :org AND follow_up = 'OPEN'", a);
		long booked = count("""
				SELECT count(*) FROM mkt_sends s JOIN mkt_campaigns c ON c.id = s.source_id
				WHERE s.organization_id = :org AND s.source_type = 'CAMPAIGN' AND s.status IN ('SENT','QUEUED') AND s.sent_at > now() - interval '30 days'
				  AND EXISTS (SELECT 1 FROM crm_appointments ap WHERE ap.patient_id = s.patient_id AND ap.created_at >= s.sent_at
				    AND ap.created_at < s.sent_at + make_interval(days => c.attribution_days))""", a);
		long converted = count("""
				SELECT count(*) FROM mkt_sends s JOIN mkt_campaigns c ON c.id = s.source_id JOIN crm_patients pp ON pp.id = s.patient_id
				WHERE s.organization_id = :org AND s.source_type = 'CAMPAIGN' AND s.status IN ('SENT','QUEUED') AND s.sent_at > now() - interval '30 days'
				  AND pp.converted_at >= s.sent_at AND pp.converted_at < s.sent_at + make_interval(days => c.attribution_days)""", a);
		long active = count("SELECT count(*) FROM mkt_provider_leads WHERE organization_id = :org AND stage IN ('NEW','CONTACTED','MEETING')", a);
		long due = count("SELECT count(*) FROM mkt_provider_leads WHERE organization_id = :org AND stage IN ('NEW','CONTACTED','MEETING') AND next_step_date <= current_date", a);
		String latest = """
				SELECT count(*) FROM (SELECT DISTINCT ON (patient_id) status FROM mkt_consents
				WHERE organization_id = :org AND channel = :ch AND purpose = 'MARKETING' ORDER BY patient_id, created_at DESC) x WHERE x.status = 'GRANTED'""";
		long mSms = count(latest, new MapSqlParameterSource("org", org).addValue("ch", "SMS"));
		long mEmail = count(latest, new MapSqlParameterSource("org", org).addValue("ch", "EMAIL"));
		List<CampaignView> recent = support.has(p, MktSupport.CAMPAIGNS)
				? campaignService.views(org, campaigns.findByOrganizationIdOrderByCreatedAtDesc(org).stream().limit(5).toList())
				: List.of();
		return new Overview(sent, skipped, optOuts, camps, reviewsAsked, avg, follow, booked, converted, active, due, mSms, mEmail,
				missing(support.settings(org)), recent);
	}

	private long count(String sql, MapSqlParameterSource a) {
		Long n = jdbc.queryForObject(sql, a, Long.class);
		return n == null ? 0 : n;
	}

	@Transactional(readOnly = true)
	public List<AuditView> audit(UserPrincipal p, UUID patientId) {
		support.require(p, MktSupport.ADMIN);
		UUID org = support.orgId();
		var rows = patientId == null ? audit.findTop500ByOrganizationIdOrderByCreatedAtDesc(org)
				: audit.findByOrganizationIdAndPatientIdOrderByCreatedAtDesc(org, patientId);
		return rows.stream().map(x -> new AuditView(x.getId(), x.getAction(), x.getEntityType(), x.getEntityId(), x.getPatientId(),
				x.getDetail(), x.getActorName(), x.getCreatedAt())).toList();
	}
}
