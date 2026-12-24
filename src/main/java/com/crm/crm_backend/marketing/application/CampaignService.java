package com.crm.crm_backend.marketing.application;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.marketing.api.dto.MktDtos.CampaignBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.CampaignDetail;
import com.crm.crm_backend.marketing.api.dto.MktDtos.CampaignStats;
import com.crm.crm_backend.marketing.api.dto.MktDtos.CampaignView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.CheckRow;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ContentBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ContentResult;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ReasonCount;
import com.crm.crm_backend.marketing.api.dto.MktDtos.SendBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.SendCheck;
import com.crm.crm_backend.marketing.api.dto.MktDtos.SendRow;
import com.crm.crm_backend.marketing.domain.MktAudience;
import com.crm.crm_backend.marketing.domain.MktCampaign;
import com.crm.crm_backend.marketing.domain.MktSend;
import com.crm.crm_backend.marketing.domain.MktSettings;
import com.crm.crm_backend.marketing.infrastructure.MktAudienceRepository;
import com.crm.crm_backend.marketing.infrastructure.MktCampaignRepository;
import com.crm.crm_backend.marketing.infrastructure.MktSendRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** Email and text campaigns: draft, pre-send check, send or schedule, cancel, results tied to the CRM. */
@Service
public class CampaignService {

	private final MktCampaignRepository campaigns;
	private final MktAudienceRepository audienceRepo;
	private final MktSendRepository sends;
	private final PatientRepository patients;
	private final AudienceService audiences;
	private final ConsentService consent;
	private final Dispatcher dispatcher;
	private final NamedParameterJdbcTemplate jdbc;
	private final MktSupport support;

	public CampaignService(MktCampaignRepository campaigns, MktAudienceRepository audienceRepo, MktSendRepository sends,
			PatientRepository patients, AudienceService audiences, ConsentService consent, Dispatcher dispatcher,
			NamedParameterJdbcTemplate jdbc, MktSupport support) {
		this.campaigns = campaigns;
		this.audienceRepo = audienceRepo;
		this.sends = sends;
		this.patients = patients;
		this.audiences = audiences;
		this.consent = consent;
		this.dispatcher = dispatcher;
		this.jdbc = jdbc;
		this.support = support;
	}

	/* ── Content check (used live by the editors) ───────────────────── */

	public ContentResult checkContent(UserPrincipal p, ContentBody b) {
		support.requireAny(p, MktSupport.ANY);
		String channel = MktSupport.oneOf(b.channel(), "Channel", "SMS", "EMAIL");
		String purpose = MktSupport.oneOf(b.purpose() == null ? "MARKETING" : b.purpose(), "Purpose", "CARE", "MARKETING");
		boolean review = Boolean.TRUE.equals(b.review());
		UUID org = support.orgId();
		MktSettings s = support.settings(org);
		String practice = dispatcher.practiceName(org, s);
		String text = ContentCheck.render(b.body(), "Maria", practice, review ? "https://example.com/r/abc" : null);
		String preview = "SMS".equals(channel) ? ContentCheck.finishSms(text, practice) : text;
		return new ContentResult(ContentCheck.check(channel, purpose, b.subject(), b.body(), review), preview);
	}

	/* ── List, edit ─────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<CampaignView> list(UserPrincipal p) {
		support.require(p, MktSupport.CAMPAIGNS);
		UUID org = support.orgId();
		List<MktCampaign> all = campaigns.findByOrganizationIdOrderByCreatedAtDesc(org);
		return views(org, all);
	}

	List<CampaignView> views(UUID org, List<MktCampaign> all) {
		Map<UUID, String> names = new HashMap<>();
		audienceRepo.findByOrganizationIdOrderByNameAsc(org).forEach(a -> names.put(a.getId(), a.getName()));
		Map<UUID, CampaignStats> stats = stats(org, all.stream().map(MktCampaign::getId).toList());
		return all.stream().map(c -> view(c, names.get(c.getAudienceId()), stats.get(c.getId()))).toList();
	}

	@Transactional
	public CampaignView save(UserPrincipal p, UUID id, CampaignBody b) {
		support.require(p, MktSupport.CAMPAIGNS);
		UUID org = support.orgId();
		MktCampaign c;
		if (id == null) {
			c = new MktCampaign();
			c.setOrganizationId(org);
			c.setCreatedBy(p.userId());
			c.setCreatedByName(support.actorName(p));
		} else {
			c = get(org, id);
			if (!"DRAFT".equals(c.getStatus())) {
				throw ApiException.conflict("Only draft campaigns can be changed. Cancel the schedule first.");
			}
		}
		String name = MktSupport.clean(b.name());
		if (name == null) {
			throw ApiException.badRequest("Give the campaign a name.");
		}
		c.setName(MktSupport.truncate(name, 150));
		c.setChannel(MktSupport.oneOf(b.channel(), "Channel", "SMS", "EMAIL"));
		c.setPurpose(MktSupport.oneOf(b.purpose(), "Purpose", "CARE", "MARKETING"));
		if (b.audienceId() != null) {
			audiences.get(org, b.audienceId());
		}
		c.setAudienceId(b.audienceId());
		c.setSubject(MktSupport.truncate(MktSupport.clean(b.subject()), 255));
		c.setBody(b.body() == null ? "" : b.body().trim());
		int days = b.attributionDays() == null ? 30 : b.attributionDays();
		if (days < 1 || days > 180) {
			throw ApiException.badRequest("Results window must be 1 to 180 days.");
		}
		c.setAttributionDays(days);
		c = campaigns.save(c);
		support.audit(org, p, id == null ? "CAMPAIGN_CREATED" : "CAMPAIGN_UPDATED", "CAMPAIGN", c.getId(), null, c.getName());
		return view(c, audienceName(org, c), null);
	}

	@Transactional
	public void delete(UserPrincipal p, UUID id) {
		support.require(p, MktSupport.CAMPAIGNS);
		UUID org = support.orgId();
		MktCampaign c = get(org, id);
		if (!"DRAFT".equals(c.getStatus()) && !"CANCELLED".equals(c.getStatus())) {
			throw ApiException.conflict("Sent campaigns are kept as a record and cannot be deleted.");
		}
		if ("CANCELLED".equals(c.getStatus()) && !sends.findByOrganizationIdAndSourceTypeAndSourceIdOrderByCreatedAtAsc(org, "CAMPAIGN", id).isEmpty()) {
			throw ApiException.conflict("Some messages already went out, so this campaign is kept as a record.");
		}
		campaigns.delete(c);
		support.audit(org, p, "CAMPAIGN_DELETED", "CAMPAIGN", id, null, c.getName());
	}

	/* ── Pre-send check ─────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public SendCheck check(UserPrincipal p, UUID id) {
		support.require(p, MktSupport.CAMPAIGNS);
		UUID org = support.orgId();
		return check(org, get(org, id));
	}

	private SendCheck check(UUID org, MktCampaign c) {
		MktSettings s = support.settings(org);
		List<String> blockers = new ArrayList<>(dispatcher.blockers(s, c.getChannel()));
		var issues = ContentCheck.check(c.getChannel(), c.getPurpose(), c.getSubject(), c.getBody(), false);
		if (ContentCheck.hasErrors(issues)) {
			blockers.add("Fix the message problems listed below.");
		}
		if (c.getAudienceId() == null) {
			blockers.add("Choose an audience.");
			return new SendCheck(0, 0, 0, 0, List.of(), List.of(), issues, blockers, null);
		}
		List<Patient> people = people(org, c);
		ConsentService.Gate gate = consent.gate(org, people.stream().map(Patient::getId).toList());
		Dispatcher.Message m = message(c);
		Instant now = Instant.now();
		Set<String> seen = new HashSet<>();
		Map<String, Long> reasons = new LinkedHashMap<>();
		List<CheckRow> rows = new ArrayList<>();
		long ok = 0;
		long wait = 0;
		for (Patient x : people) {
			String r = dispatcher.decide(gate, x, m, s, now);
			String contact = gate.contact(x, c.getChannel());
			if (r == null || "WAIT".equals(r)) {
				if (contact != null && !seen.add(contact)) {
					r = "SMS".equals(c.getChannel()) ? "Same mobile number already gets this message" : "Same email already gets this message";
				}
			}
			if (r == null) {
				ok++;
				rows.add(new CheckRow(x.getId(), x.getFullName(), "SEND", null));
			} else if ("WAIT".equals(r)) {
				wait++;
				rows.add(new CheckRow(x.getId(), x.getFullName(), "WAIT", "Quiet hours now; sends when they end"));
			} else {
				reasons.merge(r, 1L, Long::sum);
				rows.add(new CheckRow(x.getId(), x.getFullName(), "SKIP", r));
			}
		}
		if (ok + wait == 0 && !people.isEmpty()) {
			blockers.add("Nobody in this audience can get this message yet.");
		}
		if (people.isEmpty()) {
			blockers.add("This audience has nobody in it.");
		}
		List<ReasonCount> rc = reasons.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
				.map(e -> new ReasonCount(e.getKey(), e.getValue())).toList();
		String practice = dispatcher.practiceName(org, s);
		String text = ContentCheck.render(c.getBody(), "Maria", practice, null);
		String preview = "SMS".equals(c.getChannel()) ? ContentCheck.finishSms(text, practice) : text;
		long skipped = people.size() - ok - wait;
		return new SendCheck(people.size(), ok, wait, skipped, rc, rows.size() > 500 ? rows.subList(0, 500) : rows, issues, blockers, preview);
	}

	/* ── Send / schedule / cancel ───────────────────────────────────── */

	@Transactional
	public CampaignView send(UserPrincipal p, UUID id, SendBody body) {
		support.require(p, MktSupport.CAMPAIGNS);
		UUID org = support.orgId();
		MktCampaign c = get(org, id);
		if (!"DRAFT".equals(c.getStatus())) {
			throw ApiException.conflict("This campaign was already sent or scheduled.");
		}
		SendCheck chk = check(org, c);
		if (!chk.blockers().isEmpty()) {
			throw ApiException.badRequest(String.join(" ", chk.blockers()));
		}
		Instant at = body == null ? null : body.scheduledAt();
		if (at != null && at.isAfter(Instant.now().plus(1, ChronoUnit.MINUTES))) {
			c.setStatus("SCHEDULED");
			c.setScheduledAt(at);
			campaigns.save(c);
			support.audit(org, p, "CAMPAIGN_SCHEDULED", "CAMPAIGN", c.getId(), null, c.getName() + " for " + at);
			return view(c, audienceName(org, c), null);
		}
		run(org, c, p.userId());
		sends.flush();
		support.audit(org, p, "CAMPAIGN_SENT", "CAMPAIGN", c.getId(), null,
				c.getName() + ": " + chk.willSend() + " sending, " + chk.willWait() + " waiting for quiet hours, " + chk.skipped() + " skipped");
		return view(c, audienceName(org, c), stats(org, List.of(c.getId())).get(c.getId()));
	}

	@Transactional
	public CampaignView cancel(UserPrincipal p, UUID id) {
		support.require(p, MktSupport.CAMPAIGNS);
		UUID org = support.orgId();
		MktCampaign c = get(org, id);
		if ("SCHEDULED".equals(c.getStatus())) {
			c.setStatus("DRAFT");
			c.setScheduledAt(null);
		} else if ("SENT".equals(c.getStatus()) || "SENDING".equals(c.getStatus())) {
			// Stop texts still waiting for quiet hours.
			int stopped = 0;
			for (MktSend s : sends.findByOrganizationIdAndSourceTypeAndSourceIdOrderByCreatedAtAsc(org, "CAMPAIGN", id)) {
				if ("DEFERRED".equals(s.getStatus())) {
					s.setStatus("SKIPPED");
					s.setSkipReason("Campaign was stopped");
					sends.save(s);
					stopped++;
				}
			}
			if (stopped == 0) {
				throw ApiException.conflict("Everything in this campaign has already gone out.");
			}
			c.setStatus("CANCELLED");
		} else {
			throw ApiException.conflict("This campaign is not scheduled.");
		}
		campaigns.saveAndFlush(c);
		sends.flush();
		support.audit(org, p, "CAMPAIGN_CANCELLED", "CAMPAIGN", c.getId(), null, c.getName());
		return view(c, audienceName(org, c), stats(org, List.of(c.getId())).get(c.getId()));
	}

	/** Sends a campaign to everyone in its audience now. */
	void run(UUID org, MktCampaign c, UUID sender) {
		MktSettings s = support.settings(org);
		List<Patient> people = people(org, c);
		ConsentService.Gate gate = consent.gate(org, people.stream().map(Patient::getId).toList());
		Dispatcher.Message m = message(c, sender);
		String practice = dispatcher.practiceName(org, s);
		Instant now = Instant.now();
		Set<String> seen = new HashSet<>();
		c.setStatus("SENDING");
		campaigns.save(c);
		for (Patient x : people) {
			dispatcher.dispatch(org, gate, x, m, s, seen, null, practice, now);
		}
		c.setStatus("SENT");
		c.setSentAt(now);
		campaigns.save(c);
	}

	/** Scheduled campaigns whose time has come. */
	@Transactional
	public int sendScheduled(Instant now) {
		int n = 0;
		for (MktCampaign c : campaigns.findByStatusAndScheduledAtBefore("SCHEDULED", now)) {
			UUID org = c.getOrganizationId();
			if (!support.moduleOn(org)) {
				c.setStatus("DRAFT");
				campaigns.save(c);
				support.auditSystem(org, "CAMPAIGN_NOT_SENT", "CAMPAIGN", c.getId(), null, c.getName() + ": Marketing is not part of the plan.");
				continue;
			}
			SendCheck chk = check(org, c);
			if (!chk.blockers().isEmpty()) {
				c.setStatus("DRAFT");
				campaigns.save(c);
				support.auditSystem(org, "CAMPAIGN_NOT_SENT", "CAMPAIGN", c.getId(), null,
						c.getName() + ": " + String.join(" ", chk.blockers()));
				continue;
			}
			run(org, c, c.getCreatedBy());
			support.auditSystem(org, "CAMPAIGN_SENT", "CAMPAIGN", c.getId(), null, c.getName() + " (scheduled)");
			n++;
		}
		return n;
	}

	/* ── Detail and results ─────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public CampaignDetail detail(UserPrincipal p, UUID id) {
		support.require(p, MktSupport.CAMPAIGNS);
		UUID org = support.orgId();
		MktCampaign c = get(org, id);
		List<MktSend> list = sends.findByOrganizationIdAndSourceTypeAndSourceIdOrderByCreatedAtAsc(org, "CAMPAIGN", id);
		Map<UUID, Patient> people = ConsentService.byId(patients.findByOrganizationIdAndIdIn(org,
				list.stream().map(MktSend::getPatientId).filter(x -> x != null).toList()));
		Set<UUID> booked = new HashSet<>();
		Set<UUID> converted = new HashSet<>();
		if (!list.isEmpty()) {
			MapSqlParameterSource a = new MapSqlParameterSource("org", org).addValue("src", id).addValue("days", c.getAttributionDays());
			booked.addAll(jdbc.queryForList(BOOKED_IDS, a, UUID.class));
			converted.addAll(jdbc.queryForList(CONVERTED_IDS, a, UUID.class));
		}
		List<SendRow> rows = list.stream().map(s -> {
			Patient x = s.getPatientId() == null ? null : people.get(s.getPatientId());
			return new SendRow(s.getId(), s.getPatientId(), x == null ? "Removed record" : x.getFullName(),
					ConsentService.mask(s.getContact()), s.getStatus(), s.getSkipReason(), s.getError(), s.getSentAt(),
					booked.contains(s.getId()), converted.contains(s.getId()));
		}).toList();
		return new CampaignDetail(view(c, audienceName(org, c), stats(org, List.of(id)).get(id)), rows);
	}

	private static final String DELIVERED = " s.status IN ('SENT','QUEUED') AND s.sent_at IS NOT NULL";

	private static final String BOOKED_IDS = """
			SELECT s.id FROM mkt_sends s JOIN mkt_campaigns c ON c.id = s.source_id
			WHERE s.organization_id = :org AND s.source_type = 'CAMPAIGN' AND s.source_id = :src AND """ + DELIVERED + """
			 AND EXISTS (SELECT 1 FROM crm_appointments a WHERE a.patient_id = s.patient_id AND a.organization_id = s.organization_id
			   AND a.created_at >= s.sent_at AND a.created_at < s.sent_at + make_interval(days => c.attribution_days))
			""";

	private static final String CONVERTED_IDS = """
			SELECT s.id FROM mkt_sends s JOIN mkt_campaigns c ON c.id = s.source_id JOIN crm_patients p ON p.id = s.patient_id
			WHERE s.organization_id = :org AND s.source_type = 'CAMPAIGN' AND s.source_id = :src AND """ + DELIVERED + """
			 AND p.converted_at >= s.sent_at AND p.converted_at < s.sent_at + make_interval(days => c.attribution_days)
			""";

	/** Counts per campaign: delivery, opt-outs after sending, and visits booked / new patients in the results window. */
	Map<UUID, CampaignStats> stats(UUID org, List<UUID> ids) {
		Map<UUID, CampaignStats> out = new HashMap<>();
		if (ids.isEmpty()) {
			return out;
		}
		MapSqlParameterSource a = new MapSqlParameterSource("org", org).addValue("ids", ids);
		jdbc.query("""
				SELECT s.source_id,
				  count(*) AS total,
				  count(*) FILTER (WHERE s.status = 'SENT') AS sent,
				  count(*) FILTER (WHERE s.status = 'QUEUED') AS queued,
				  count(*) FILTER (WHERE s.status = 'DEFERRED') AS waiting,
				  count(*) FILTER (WHERE s.status = 'SKIPPED') AS skipped,
				  count(*) FILTER (WHERE s.status = 'FAILED') AS failed,
				  count(*) FILTER (WHERE s.sent_at IS NOT NULL AND EXISTS (SELECT 1 FROM mkt_suppressions x
				      WHERE x.organization_id = s.organization_id AND x.channel = s.channel AND x.contact = s.contact AND x.created_at >= s.sent_at)) AS opt_outs,
				  count(*) FILTER (WHERE s.status IN ('SENT','QUEUED') AND s.sent_at IS NOT NULL AND EXISTS (SELECT 1 FROM crm_appointments ap
				      WHERE ap.patient_id = s.patient_id AND ap.organization_id = s.organization_id AND ap.created_at >= s.sent_at
				        AND ap.created_at < s.sent_at + make_interval(days => c.attribution_days))) AS booked,
				  count(*) FILTER (WHERE s.status IN ('SENT','QUEUED') AND s.sent_at IS NOT NULL AND EXISTS (SELECT 1 FROM crm_patients pp
				      WHERE pp.id = s.patient_id AND pp.converted_at >= s.sent_at
				        AND pp.converted_at < s.sent_at + make_interval(days => c.attribution_days))) AS converted
				FROM mkt_sends s JOIN mkt_campaigns c ON c.id = s.source_id
				WHERE s.organization_id = :org AND s.source_type = 'CAMPAIGN' AND s.source_id IN (:ids)
				GROUP BY s.source_id
				""", a, rs -> {
			out.put(rs.getObject("source_id", UUID.class), new CampaignStats(rs.getLong("total"), rs.getLong("sent"),
					rs.getLong("queued"), rs.getLong("waiting"), rs.getLong("skipped"), rs.getLong("failed"),
					rs.getLong("opt_outs"), rs.getLong("booked"), rs.getLong("converted")));
		});
		return out;
	}

	/* ── helpers ────────────────────────────────────────────────────── */

	MktCampaign get(UUID org, UUID id) {
		return campaigns.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Campaign not found."));
	}

	private List<Patient> people(UUID org, MktCampaign c) {
		MktAudience a = audiences.get(org, c.getAudienceId());
		List<UUID> ids = audiences.match(org, audiences.filters(a));
		if (ids.isEmpty()) {
			return List.of();
		}
		return patients.findByOrganizationIdAndIdIn(org, ids);
	}

	private static Dispatcher.Message message(MktCampaign c) {
		return message(c, c.getCreatedBy());
	}

	private static Dispatcher.Message message(MktCampaign c, UUID sender) {
		return new Dispatcher.Message("CAMPAIGN", c.getId(), c.getChannel(), c.getPurpose(), c.getSubject(), c.getBody(), sender);
	}

	private String audienceName(UUID org, MktCampaign c) {
		return c.getAudienceId() == null ? null
				: audienceRepo.findByIdAndOrganizationId(c.getAudienceId(), org).map(MktAudience::getName).orElse(null);
	}

	static CampaignView view(MktCampaign c, String audienceName, CampaignStats stats) {
		return new CampaignView(c.getId(), c.getName(), c.getChannel(), c.getPurpose(), c.getAudienceId(), audienceName,
				c.getSubject(), c.getBody(), c.getStatus(), c.getScheduledAt(), c.getSentAt(), c.getAttributionDays(),
				c.getCreatedByName(), c.getCreatedAt(),
				stats == null ? new CampaignStats(0, 0, 0, 0, 0, 0, 0, 0, 0) : stats);
	}
}
