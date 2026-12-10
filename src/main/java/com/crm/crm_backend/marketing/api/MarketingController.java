package com.crm.crm_backend.marketing.api;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.marketing.api.dto.MktDtos.AudienceBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.AudienceFilters;
import com.crm.crm_backend.marketing.api.dto.MktDtos.AudiencePreview;
import com.crm.crm_backend.marketing.api.dto.MktDtos.AudienceView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.AuditView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.AutomationBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.AutomationPreview;
import com.crm.crm_backend.marketing.api.dto.MktDtos.AutomationRunView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.AutomationView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.CampaignBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.CampaignDetail;
import com.crm.crm_backend.marketing.api.dto.MktDtos.CampaignView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ConsentChange;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ConsentRow;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ContentBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ContentResult;
import com.crm.crm_backend.marketing.api.dto.MktDtos.FilterOptions;
import com.crm.crm_backend.marketing.api.dto.MktDtos.FollowUpBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.IssuesResult;
import com.crm.crm_backend.marketing.api.dto.MktDtos.Member;
import com.crm.crm_backend.marketing.api.dto.MktDtos.NpiResult;
import com.crm.crm_backend.marketing.api.dto.MktDtos.Overview;
import com.crm.crm_backend.marketing.api.dto.MktDtos.PatientConsent;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ProviderLeadBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ProviderLeadDetail;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ProviderLeadView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ReasonBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.RequestResult;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ReviewRequestBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ReviewRow;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ReviewSummary;
import com.crm.crm_backend.marketing.api.dto.MktDtos.RunResult;
import com.crm.crm_backend.marketing.api.dto.MktDtos.SendBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.SendCheck;
import com.crm.crm_backend.marketing.api.dto.MktDtos.SettingsBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.SettingsView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.SocialBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.SocialView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.SuppressionBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.SuppressionView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.TemplateBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.TemplateView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.TextBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.TouchBody;
import com.crm.crm_backend.marketing.application.AudienceService;
import com.crm.crm_backend.marketing.application.AutomationService;
import com.crm.crm_backend.marketing.application.CampaignService;
import com.crm.crm_backend.marketing.application.ConsentService;
import com.crm.crm_backend.marketing.application.MarketingAdminService;
import com.crm.crm_backend.marketing.application.MktSupport;
import com.crm.crm_backend.marketing.application.NpiRegistryClient;
import com.crm.crm_backend.marketing.application.ProviderOutreachService;
import com.crm.crm_backend.marketing.application.ReviewService;
import com.crm.crm_backend.marketing.application.SocialService;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** Marketing module API. Gated to the "mkt" module by ModuleAccessInterceptor; each call checks the role's permissions. */
@RestController
@RequestMapping("/api/v1/marketing")
public class MarketingController {

	private final MarketingAdminService admin;
	private final ConsentService consent;
	private final AudienceService audiences;
	private final CampaignService campaigns;
	private final ReviewService reviews;
	private final ProviderOutreachService providers;
	private final AutomationService automations;
	private final SocialService social;

	public MarketingController(MarketingAdminService admin, ConsentService consent, AudienceService audiences,
			CampaignService campaigns, ReviewService reviews, ProviderOutreachService providers, AutomationService automations,
			SocialService social) {
		this.admin = admin;
		this.consent = consent;
		this.audiences = audiences;
		this.campaigns = campaigns;
		this.reviews = reviews;
		this.providers = providers;
		this.automations = automations;
		this.social = social;
	}

	/* ── Overview, settings, audit ──────────────────────────────────── */

	@GetMapping("/overview")
	public Overview overview(@AuthenticationPrincipal UserPrincipal p) {
		return admin.overview(p);
	}

	@GetMapping("/settings")
	public SettingsView settings(@AuthenticationPrincipal UserPrincipal p) {
		return admin.settings(p);
	}

	@PutMapping("/settings")
	public SettingsView saveSettings(@AuthenticationPrincipal UserPrincipal p, @RequestBody SettingsBody body) {
		return admin.save(p, body);
	}

	@GetMapping("/audit")
	public List<AuditView> audit(@AuthenticationPrincipal UserPrincipal p, @RequestParam(required = false) UUID patientId) {
		return admin.audit(p, patientId);
	}

	/* ── Consent and opt-outs ───────────────────────────────────────── */

	@GetMapping("/consent")
	public List<ConsentRow> consent(@AuthenticationPrincipal UserPrincipal p, @RequestParam(required = false) String q) {
		return consent.list(p, q);
	}

	@GetMapping("/consent/patients/{id}")
	public PatientConsent patientConsent(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return consent.forPatient(p, id);
	}

	@PostMapping("/consent/patients/{id}")
	public PatientConsent recordConsent(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody ConsentChange body) {
		return consent.record(p, id, body);
	}

	@GetMapping("/opt-outs")
	public List<SuppressionView> optOuts(@AuthenticationPrincipal UserPrincipal p) {
		return consent.suppressions(p);
	}

	@PostMapping("/opt-outs")
	@ResponseStatus(HttpStatus.CREATED)
	public SuppressionView addOptOut(@AuthenticationPrincipal UserPrincipal p, @RequestBody SuppressionBody body) {
		return consent.addSuppression(p, body);
	}

	@PostMapping("/opt-outs/{id}/remove")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void removeOptOut(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody ReasonBody body) {
		consent.removeSuppression(p, id, body == null ? null : body.reason());
	}

	/* ── Audiences and templates ────────────────────────────────────── */

	@GetMapping("/audiences")
	public List<AudienceView> audiences(@AuthenticationPrincipal UserPrincipal p) {
		return audiences.list(p);
	}

	@GetMapping("/audiences/options")
	public FilterOptions audienceOptions(@AuthenticationPrincipal UserPrincipal p) {
		return audiences.options(p);
	}

	@PostMapping("/audiences/preview")
	public AudiencePreview previewAudience(@AuthenticationPrincipal UserPrincipal p, @RequestBody AudienceFilters filters) {
		return audiences.preview(p, filters);
	}

	@PostMapping("/audiences")
	@ResponseStatus(HttpStatus.CREATED)
	public AudienceView createAudience(@AuthenticationPrincipal UserPrincipal p, @RequestBody AudienceBody body) {
		return audiences.save(p, null, body);
	}

	@PutMapping("/audiences/{id}")
	public AudienceView updateAudience(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody AudienceBody body) {
		return audiences.save(p, id, body);
	}

	@DeleteMapping("/audiences/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteAudience(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		audiences.delete(p, id);
	}

	@GetMapping("/templates")
	public List<TemplateView> templates(@AuthenticationPrincipal UserPrincipal p) {
		return audiences.templates(p);
	}

	@PostMapping("/templates")
	@ResponseStatus(HttpStatus.CREATED)
	public TemplateView createTemplate(@AuthenticationPrincipal UserPrincipal p, @RequestBody TemplateBody body) {
		return audiences.saveTemplate(p, null, body);
	}

	@PutMapping("/templates/{id}")
	public TemplateView updateTemplate(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody TemplateBody body) {
		return audiences.saveTemplate(p, id, body);
	}

	@DeleteMapping("/templates/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteTemplate(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		audiences.deleteTemplate(p, id);
	}

	@PostMapping("/content-check")
	public ContentResult contentCheck(@AuthenticationPrincipal UserPrincipal p, @RequestBody ContentBody body) {
		return campaigns.checkContent(p, body);
	}

	/* ── Campaigns ──────────────────────────────────────────────────── */

	@GetMapping("/campaigns")
	public List<CampaignView> campaigns(@AuthenticationPrincipal UserPrincipal p) {
		return campaigns.list(p);
	}

	@GetMapping("/campaigns/{id}")
	public CampaignDetail campaign(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return campaigns.detail(p, id);
	}

	@PostMapping("/campaigns")
	@ResponseStatus(HttpStatus.CREATED)
	public CampaignView createCampaign(@AuthenticationPrincipal UserPrincipal p, @RequestBody CampaignBody body) {
		return campaigns.save(p, null, body);
	}

	@PutMapping("/campaigns/{id}")
	public CampaignView updateCampaign(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody CampaignBody body) {
		return campaigns.save(p, id, body);
	}

	@DeleteMapping("/campaigns/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteCampaign(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		campaigns.delete(p, id);
	}

	@PostMapping("/campaigns/{id}/check")
	public SendCheck checkCampaign(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return campaigns.check(p, id);
	}

	@PostMapping("/campaigns/{id}/send")
	public CampaignView sendCampaign(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody(required = false) SendBody body) {
		return campaigns.send(p, id, body);
	}

	@PostMapping("/campaigns/{id}/cancel")
	public CampaignView cancelCampaign(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return campaigns.cancel(p, id);
	}

	/* ── Reviews ────────────────────────────────────────────────────── */

	@GetMapping("/reviews")
	public ReviewSummary reviews(@AuthenticationPrincipal UserPrincipal p) {
		return reviews.summary(p);
	}

	@PostMapping("/reviews/request")
	public RequestResult requestReviews(@AuthenticationPrincipal UserPrincipal p, @RequestBody ReviewRequestBody body) {
		return reviews.request(p, body);
	}

	@PostMapping("/reviews/{id}/follow-up")
	public ReviewRow followUp(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody FollowUpBody body) {
		return reviews.followUp(p, id, body);
	}

	@PostMapping("/reviews/reply-check")
	public IssuesResult replyCheck(@AuthenticationPrincipal UserPrincipal p, @RequestBody TextBody body) {
		return reviews.replyCheck(p, body == null ? null : body.text());
	}

	/* ── Referring-provider outreach ────────────────────────────────── */

	@GetMapping("/npi/search")
	public List<NpiResult> npiSearch(@AuthenticationPrincipal UserPrincipal p,
			@RequestParam(required = false) String firstName, @RequestParam(required = false) String lastName,
			@RequestParam(required = false) String organizationName, @RequestParam(required = false) String specialty,
			@RequestParam(required = false) String city, @RequestParam(required = false) String state,
			@RequestParam(required = false) String zip, @RequestParam(required = false) String npi,
			@RequestParam(required = false) String kind) {
		return providers.search(p, new NpiRegistryClient.Query(firstName, lastName, organizationName, specialty, city, state, zip, npi,
				kind == null || kind.isBlank() ? null : MktSupport.oneOf(kind, "Provider type", "INDIVIDUAL", "ORGANIZATION")));
	}

	@GetMapping("/provider-leads")
	public List<ProviderLeadView> providerLeads(@AuthenticationPrincipal UserPrincipal p) {
		return providers.list(p);
	}

	@GetMapping("/provider-leads/members")
	public List<Member> members(@AuthenticationPrincipal UserPrincipal p) {
		return providers.members(p);
	}

	@GetMapping("/provider-leads/{id}")
	public ProviderLeadDetail providerLead(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return providers.detail(p, id);
	}

	@PostMapping("/provider-leads")
	@ResponseStatus(HttpStatus.CREATED)
	public ProviderLeadView addProviderLead(@AuthenticationPrincipal UserPrincipal p, @RequestBody ProviderLeadBody body) {
		return providers.save(p, null, body);
	}

	@PutMapping("/provider-leads/{id}")
	public ProviderLeadView updateProviderLead(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody ProviderLeadBody body) {
		return providers.save(p, id, body);
	}

	@DeleteMapping("/provider-leads/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteProviderLead(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		providers.delete(p, id);
	}

	@PostMapping("/provider-leads/{id}/touches")
	public ProviderLeadDetail touch(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody TouchBody body) {
		return providers.touch(p, id, body);
	}

	@PostMapping("/provider-leads/{id}/convert")
	public ProviderLeadView convert(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return providers.convert(p, id);
	}

	/* ── Automations ────────────────────────────────────────────────── */

	@GetMapping("/automations")
	public List<AutomationView> automations(@AuthenticationPrincipal UserPrincipal p) {
		return automations.list(p);
	}

	@PostMapping("/automations")
	@ResponseStatus(HttpStatus.CREATED)
	public AutomationView createAutomation(@AuthenticationPrincipal UserPrincipal p, @RequestBody AutomationBody body) {
		return automations.save(p, null, body);
	}

	@PutMapping("/automations/{id}")
	public AutomationView updateAutomation(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody AutomationBody body) {
		return automations.save(p, id, body);
	}

	@DeleteMapping("/automations/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteAutomation(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		automations.delete(p, id);
	}

	@GetMapping("/automations/{id}/preview")
	public AutomationPreview previewAutomation(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return automations.preview(p, id);
	}

	@GetMapping("/automations/{id}/runs")
	public List<AutomationRunView> automationRuns(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return automations.runs(p, id);
	}

	@PostMapping("/automations/{id}/run")
	public RunResult runAutomation(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return automations.runNow(p, id);
	}

	/* ── Social ─────────────────────────────────────────────────────── */

	@GetMapping("/social-posts")
	public List<SocialView> socialPosts(@AuthenticationPrincipal UserPrincipal p) {
		return social.list(p);
	}

	@PostMapping("/social-posts")
	@ResponseStatus(HttpStatus.CREATED)
	public SocialView createSocialPost(@AuthenticationPrincipal UserPrincipal p, @RequestBody SocialBody body) {
		return social.save(p, null, body);
	}

	@PutMapping("/social-posts/{id}")
	public SocialView updateSocialPost(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody SocialBody body) {
		return social.save(p, id, body);
	}

	@DeleteMapping("/social-posts/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteSocialPost(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		social.delete(p, id);
	}
}
