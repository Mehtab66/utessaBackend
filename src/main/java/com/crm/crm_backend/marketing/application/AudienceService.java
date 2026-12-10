package com.crm.crm_backend.marketing.application;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.marketing.api.dto.MktDtos.AudienceBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.AudienceFilters;
import com.crm.crm_backend.marketing.api.dto.MktDtos.AudiencePreview;
import com.crm.crm_backend.marketing.api.dto.MktDtos.AudienceView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.FilterOptions;
import com.crm.crm_backend.marketing.api.dto.MktDtos.TemplateBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.TemplateView;
import com.crm.crm_backend.marketing.domain.MktAudience;
import com.crm.crm_backend.marketing.domain.MktTemplate;
import com.crm.crm_backend.marketing.infrastructure.MktAudienceRepository;
import com.crm.crm_backend.marketing.infrastructure.MktCampaignRepository;
import com.crm.crm_backend.marketing.infrastructure.MktTemplateRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Saved audiences (filters over CRM leads and patients) and message templates. */
@Service
public class AudienceService {

	private static final Set<String> LIFECYCLES = Set.of("LEAD", "PATIENT", "INACTIVE");
	private static final Set<String> LEAD_STATUSES = Set.of("NEW", "ATTEMPTING_CONTACT", "CONTACTED", "QUALIFIED",
			"APPOINTMENT_SCHEDULED", "SHOWED", "CONVERTED", "NOT_QUALIFIED", "LOST");

	private final MktAudienceRepository audiences;
	private final MktTemplateRepository templates;
	private final MktCampaignRepository campaigns;
	private final NamedParameterJdbcTemplate jdbc;
	private final ObjectMapper json;
	private final MktSupport support;

	public AudienceService(MktAudienceRepository audiences, MktTemplateRepository templates, MktCampaignRepository campaigns,
			NamedParameterJdbcTemplate jdbc, ObjectMapper json, MktSupport support) {
		this.audiences = audiences;
		this.templates = templates;
		this.campaigns = campaigns;
		this.jdbc = jdbc;
		this.json = json;
		this.support = support;
	}

	/* ── Matching ───────────────────────────────────────────────────── */

	/** Patient ids matching the filters (never more than 20,000). */
	public List<UUID> match(UUID org, AudienceFilters f) {
		MapSqlParameterSource args = new MapSqlParameterSource("org", org);
		String sql = "SELECT p.id FROM crm_patients p WHERE " + where(f, args) + " ORDER BY p.full_name LIMIT 20000";
		return jdbc.queryForList(sql, args, UUID.class);
	}

	private String where(AudienceFilters f, MapSqlParameterSource args) {
		List<String> w = new ArrayList<>();
		w.add("p.organization_id = :org");
		if (f == null) {
			return String.join(" AND ", w);
		}
		List<String> lc = upper(f.lifecycle(), LIFECYCLES);
		if (!lc.isEmpty()) {
			w.add("p.lifecycle_stage::text IN (:lc)");
			args.addValue("lc", lc);
		}
		List<String> ls = upper(f.leadStatus(), LEAD_STATUSES);
		if (!ls.isEmpty()) {
			w.add("p.lead_status::text IN (:ls)");
			args.addValue("ls", ls);
		}
		if (f.sources() != null && !f.sources().isEmpty()) {
			w.add("lower(p.source) IN (:src)");
			args.addValue("src", f.sources().stream().map(s -> s.toLowerCase(Locale.ROOT)).toList());
		}
		if (f.services() != null && !f.services().isEmpty()) {
			w.add("lower(p.interested_service) IN (:svc)");
			args.addValue("svc", f.services().stream().map(s -> s.toLowerCase(Locale.ROOT)).toList());
		}
		if (f.states() != null && !f.states().isEmpty()) {
			w.add("upper(p.state) IN (:st)");
			args.addValue("st", f.states().stream().map(s -> s.toUpperCase(Locale.ROOT)).toList());
		}
		if (MktSupport.clean(f.tag()) != null) {
			w.add("lower(coalesce(p.tags, '')) LIKE :tag");
			args.addValue("tag", "%" + f.tag().trim().toLowerCase(Locale.ROOT) + "%");
		}
		if (f.noVisitDays() != null && f.noVisitDays() > 0) {
			// No completed visit in the last N days and nothing booked ahead.
			w.add("""
					NOT EXISTS (SELECT 1 FROM crm_appointments a WHERE a.patient_id = p.id AND a.organization_id = p.organization_id
					  AND ((a.status::text = 'COMPLETED' AND a.starts_at > now() - make_interval(days => :nv))
					    OR (a.status::text IN ('SCHEDULED','CONFIRMED') AND a.starts_at > now())))""");
			args.addValue("nv", f.noVisitDays());
		}
		if (f.visitedWithinDays() != null && f.visitedWithinDays() > 0) {
			w.add("""
					EXISTS (SELECT 1 FROM crm_appointments a WHERE a.patient_id = p.id AND a.organization_id = p.organization_id
					  AND a.status::text = 'COMPLETED' AND a.starts_at > now() - make_interval(days => :vw) AND a.starts_at <= now())""");
			args.addValue("vw", f.visitedWithinDays());
		}
		if (f.createdWithinDays() != null && f.createdWithinDays() > 0) {
			w.add("p.created_at > now() - make_interval(days => :cw)");
			args.addValue("cw", f.createdWithinDays());
		}
		return String.join(" AND ", w);
	}

	private static List<String> upper(List<String> in, Set<String> allowed) {
		if (in == null) {
			return List.of();
		}
		List<String> out = new ArrayList<>();
		for (String s : in) {
			String u = s == null ? "" : s.trim().toUpperCase(Locale.ROOT);
			if (!allowed.contains(u)) {
				throw ApiException.badRequest("Unknown filter value: " + s);
			}
			out.add(u);
		}
		return out;
	}

	@Transactional(readOnly = true)
	public AudiencePreview preview(UserPrincipal p, AudienceFilters f) {
		support.requireAny(p, MktSupport.CAMPAIGNS, MktSupport.REVIEWS);
		UUID org = support.orgId();
		MapSqlParameterSource args = new MapSqlParameterSource("org", org);
		String where = where(f, args);
		Long count = jdbc.queryForObject("SELECT count(*) FROM crm_patients p WHERE " + where, args, Long.class);
		Long mobile = jdbc.queryForObject("SELECT count(*) FROM crm_patients p WHERE " + where + " AND p.phone_normalized IS NOT NULL", args, Long.class);
		Long email = jdbc.queryForObject("SELECT count(*) FROM crm_patients p WHERE " + where + " AND coalesce(p.email, '') LIKE '%@%'", args, Long.class);
		// Minimum necessary: names only, no contact or health details.
		List<String> sample = jdbc.queryForList("SELECT p.full_name FROM crm_patients p WHERE " + where + " ORDER BY p.full_name LIMIT 8", args, String.class);
		return new AudiencePreview(count == null ? 0 : count, mobile == null ? 0 : mobile, email == null ? 0 : email, sample);
	}

	@Transactional(readOnly = true)
	public FilterOptions options(UserPrincipal p) {
		support.requireAny(p, MktSupport.CAMPAIGNS, MktSupport.REVIEWS);
		MapSqlParameterSource args = new MapSqlParameterSource("org", support.orgId());
		return new FilterOptions(
				jdbc.queryForList("SELECT DISTINCT source FROM crm_patients WHERE organization_id = :org AND source IS NOT NULL AND source <> '' ORDER BY 1", args, String.class),
				jdbc.queryForList("SELECT DISTINCT interested_service FROM crm_patients WHERE organization_id = :org AND interested_service IS NOT NULL AND interested_service <> '' ORDER BY 1", args, String.class),
				jdbc.queryForList("SELECT DISTINCT upper(state) FROM crm_patients WHERE organization_id = :org AND state IS NOT NULL AND state <> '' ORDER BY 1", args, String.class));
	}

	/* ── Saved audiences ────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<AudienceView> list(UserPrincipal p) {
		support.requireAny(p, MktSupport.CAMPAIGNS, MktSupport.REVIEWS);
		UUID org = support.orgId();
		return audiences.findByOrganizationIdOrderByNameAsc(org).stream().map(a -> view(org, a)).toList();
	}

	@Transactional
	public AudienceView save(UserPrincipal p, UUID id, AudienceBody body) {
		support.require(p, MktSupport.CAMPAIGNS);
		UUID org = support.orgId();
		String name = MktSupport.clean(body.name());
		if (name == null) {
			throw ApiException.badRequest("Give the audience a name.");
		}
		match(org, body.filters()); // validates the filters
		MktAudience a = id == null ? new MktAudience() : get(org, id);
		if (id == null) {
			a.setOrganizationId(org);
			a.setCreatedBy(p.userId());
			a.setCreatedByName(support.actorName(p));
		}
		a.setName(MktSupport.truncate(name, 150));
		a.setDescription(MktSupport.truncate(MktSupport.clean(body.description()), 500));
		a.setFilters(write(body.filters()));
		a = audiences.save(a);
		support.audit(org, p, id == null ? "AUDIENCE_CREATED" : "AUDIENCE_UPDATED", "AUDIENCE", a.getId(), null, a.getName());
		return view(org, a);
	}

	@Transactional
	public void delete(UserPrincipal p, UUID id) {
		support.require(p, MktSupport.CAMPAIGNS);
		UUID org = support.orgId();
		MktAudience a = get(org, id);
		audiences.delete(a);
		support.audit(org, p, "AUDIENCE_DELETED", "AUDIENCE", id, null, a.getName());
	}

	public MktAudience get(UUID org, UUID id) {
		return audiences.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Audience not found."));
	}

	public AudienceFilters filters(MktAudience a) {
		try {
			return json.readValue(a.getFilters() == null ? "{}" : a.getFilters(), AudienceFilters.class);
		} catch (Exception e) {
			return new AudienceFilters(null, null, null, null, null, null, null, null, null);
		}
	}

	private String write(AudienceFilters f) {
		try {
			return json.writeValueAsString(f == null ? new AudienceFilters(null, null, null, null, null, null, null, null, null) : f);
		} catch (Exception e) {
			throw ApiException.badRequest("Filters could not be read.");
		}
	}

	private AudienceView view(UUID org, MktAudience a) {
		AudienceFilters f = filters(a);
		MapSqlParameterSource args = new MapSqlParameterSource("org", org);
		Long count = jdbc.queryForObject("SELECT count(*) FROM crm_patients p WHERE " + where(f, args), args, Long.class);
		return new AudienceView(a.getId(), a.getName(), a.getDescription(), f, count == null ? 0 : count, a.getCreatedByName(), a.getUpdatedAt());
	}

	/* ── Templates ──────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<TemplateView> templates(UserPrincipal p) {
		support.requireAny(p, MktSupport.CAMPAIGNS, MktSupport.REVIEWS);
		return templates.findByOrganizationIdOrderByNameAsc(support.orgId()).stream().map(AudienceService::view).toList();
	}

	@Transactional
	public TemplateView saveTemplate(UserPrincipal p, UUID id, TemplateBody body) {
		support.require(p, MktSupport.CAMPAIGNS);
		UUID org = support.orgId();
		if (MktSupport.clean(body.name()) == null) {
			throw ApiException.badRequest("Give the template a name.");
		}
		if (MktSupport.clean(body.body()) == null) {
			throw ApiException.badRequest("Write the message first.");
		}
		MktTemplate t = id == null ? new MktTemplate()
				: templates.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Template not found."));
		t.setOrganizationId(org);
		t.setName(MktSupport.truncate(body.name().trim(), 150));
		t.setChannel(MktSupport.oneOf(body.channel(), "Channel", "SMS", "EMAIL"));
		t.setPurpose(MktSupport.oneOf(body.purpose(), "Purpose", "CARE", "MARKETING"));
		t.setSubject(MktSupport.truncate(MktSupport.clean(body.subject()), 255));
		t.setBody(body.body().trim());
		return view(templates.save(t));
	}

	@Transactional
	public void deleteTemplate(UserPrincipal p, UUID id) {
		support.require(p, MktSupport.CAMPAIGNS);
		UUID org = support.orgId();
		templates.delete(templates.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Template not found.")));
	}

	static TemplateView view(MktTemplate t) {
		return new TemplateView(t.getId(), t.getName(), t.getChannel(), t.getPurpose(), t.getSubject(), t.getBody(), t.getUpdatedAt());
	}

	long campaignsUsing(UUID org, UUID audienceId) {
		return campaigns.countByOrganizationIdAndAudienceId(org, audienceId);
	}
}
