package com.crm.crm_backend.marketing.application;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.crm.domain.ReferralPartner;
import com.crm.crm_backend.crm.infrastructure.ReferralPartnerRepository;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.marketing.api.dto.MktDtos.Member;
import com.crm.crm_backend.marketing.api.dto.MktDtos.NpiResult;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ProviderLeadBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ProviderLeadDetail;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ProviderLeadView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.TouchBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.TouchView;
import com.crm.crm_backend.marketing.domain.MktProviderLead;
import com.crm.crm_backend.marketing.domain.MktProviderTouch;
import com.crm.crm_backend.marketing.infrastructure.MktProviderLeadRepository;
import com.crm.crm_backend.marketing.infrastructure.MktProviderTouchRepository;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Outreach to referring providers (doctors and clinics who could send patients): find them in the
 * public NPI Registry, work them through a simple pipeline, and turn them into CRM referral partners.
 */
@Service
public class ProviderOutreachService {

	static final String[] STAGES = { "NEW", "CONTACTED", "MEETING", "REFERRING", "NOT_INTERESTED" };
	static final String[] KINDS = { "CALL", "EMAIL", "VISIT", "FAX", "NOTE" };

	private final MktProviderLeadRepository leads;
	private final MktProviderTouchRepository touches;
	private final ReferralPartnerRepository partners;
	private final NpiRegistryClient npi;
	private final MembershipRepository memberships;
	private final UserRepository users;
	private final MktSupport support;

	public ProviderOutreachService(MktProviderLeadRepository leads, MktProviderTouchRepository touches,
			ReferralPartnerRepository partners, NpiRegistryClient npi, MembershipRepository memberships, UserRepository users,
			MktSupport support) {
		this.leads = leads;
		this.touches = touches;
		this.partners = partners;
		this.npi = npi;
		this.memberships = memberships;
		this.users = users;
		this.support = support;
	}

	/* ── NPI search ─────────────────────────────────────────────────── */

	public List<NpiResult> search(UserPrincipal p, NpiRegistryClient.Query q) {
		support.requireAny(p, MktSupport.CMS, MktSupport.LEADS);
		boolean any = q.npi() != null && !q.npi().isBlank() || q.lastName() != null && !q.lastName().isBlank()
				|| q.organizationName() != null && !q.organizationName().isBlank()
				|| q.taxonomy() != null && !q.taxonomy().isBlank();
		if (!any) {
			throw ApiException.badRequest("Choose a provider type, or enter a name or NPI number.");
		}
		boolean where = q.city() != null && !q.city().isBlank() || q.state() != null && !q.state().isBlank()
				|| q.postalCode() != null && !q.postalCode().isBlank() || q.npi() != null && !q.npi().isBlank();
		if (!where && (q.lastName() == null || q.lastName().isBlank()) && (q.organizationName() == null || q.organizationName().isBlank())) {
			throw ApiException.badRequest("Add a city, state or ZIP code to search by provider type.");
		}
		List<NpiResult> found = npi.search(q);
		UUID org = support.orgId();
		Set<String> have = leads.findByOrganizationIdAndNpiIn(org, found.stream().map(NpiResult::npi).toList()).stream()
				.map(MktProviderLead::getNpi).collect(Collectors.toSet());
		return found.stream().map(r -> r.withAdded(have.contains(r.npi()))).toList();
	}

	/* ── Leads ──────────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public List<ProviderLeadView> list(UserPrincipal p) {
		support.require(p, MktSupport.LEADS);
		return leads.findByOrganizationIdOrderByUpdatedAtDesc(support.orgId()).stream().map(ProviderOutreachService::view).toList();
	}

	@Transactional(readOnly = true)
	public ProviderLeadDetail detail(UserPrincipal p, UUID id) {
		support.require(p, MktSupport.LEADS);
		UUID org = support.orgId();
		MktProviderLead l = get(org, id);
		return new ProviderLeadDetail(view(l), touches.findByOrganizationIdAndLeadIdOrderByCreatedAtDesc(org, id).stream()
				.map(t -> new TouchView(t.getId(), t.getKind(), t.getNote(), t.getActorName(), t.getCreatedAt())).toList());
	}

	@Transactional
	public ProviderLeadView save(UserPrincipal p, UUID id, ProviderLeadBody b) {
		support.requireAny(p, MktSupport.LEADS, MktSupport.CMS);
		if (id != null) {
			support.require(p, MktSupport.LEADS);
		}
		UUID org = support.orgId();
		String name = MktSupport.clean(b.name());
		if (name == null) {
			throw ApiException.badRequest("Enter the provider's name.");
		}
		String npiNo = MktSupport.clean(b.npi());
		if (npiNo != null && !npiNo.matches("\\d{10}")) {
			throw ApiException.badRequest("An NPI number has 10 digits.");
		}
		MktProviderLead l = id == null ? new MktProviderLead() : get(org, id);
		if (npiNo != null) {
			leads.findByOrganizationIdAndNpi(org, npiNo).filter(o -> !o.getId().equals(l.getId())).ifPresent(o -> {
				throw ApiException.conflict(o.getName() + " (NPI " + npiNo + ") is already on your list.");
			});
		}
		l.setOrganizationId(org);
		l.setNpi(npiNo);
		l.setName(MktSupport.truncate(name, 255));
		l.setCredential(MktSupport.truncate(MktSupport.clean(b.credential()), 50));
		l.setSpecialty(MktSupport.truncate(MktSupport.clean(b.specialty()), 200));
		l.setOrganizationName(MktSupport.truncate(MktSupport.clean(b.organizationName()), 255));
		l.setPhone(MktSupport.truncate(MktSupport.clean(b.phone()), 50));
		l.setFax(MktSupport.truncate(MktSupport.clean(b.fax()), 50));
		l.setEmail(MktSupport.truncate(MktSupport.clean(b.email()), 255));
		l.setStreet(MktSupport.truncate(MktSupport.clean(b.street()), 255));
		l.setCity(MktSupport.truncate(MktSupport.clean(b.city()), 100));
		l.setState(MktSupport.truncate(MktSupport.clean(b.state()), 50));
		l.setZip(MktSupport.truncate(MktSupport.clean(b.zip()), 20));
		l.setStage(b.stage() == null ? (id == null ? "NEW" : l.getStage()) : MktSupport.oneOf(b.stage(), "Stage", STAGES));
		if (b.ownerUserId() != null) {
			l.setOwnerUserId(b.ownerUserId());
			l.setOwnerName(memberName(org, b.ownerUserId()));
		} else if (id == null) {
			l.setOwnerUserId(p.userId());
			l.setOwnerName(support.actorName(p));
		}
		l.setNextStep(MktSupport.truncate(MktSupport.clean(b.nextStep()), 255));
		l.setNextStepDate(b.nextStepDate());
		l.setNotes(MktSupport.clean(b.notes()));
		MktProviderLead saved = leads.save(l);
		support.audit(org, p, id == null ? "PROVIDER_LEAD_ADDED" : "PROVIDER_LEAD_UPDATED", "PROVIDER_LEAD", saved.getId(), null, saved.getName());
		return view(saved);
	}

	@Transactional
	public void delete(UserPrincipal p, UUID id) {
		support.require(p, MktSupport.LEADS);
		UUID org = support.orgId();
		MktProviderLead l = get(org, id);
		leads.delete(l);
		support.audit(org, p, "PROVIDER_LEAD_DELETED", "PROVIDER_LEAD", id, null, l.getName());
	}

	@Transactional
	public ProviderLeadDetail touch(UserPrincipal p, UUID id, TouchBody b) {
		support.require(p, MktSupport.LEADS);
		UUID org = support.orgId();
		MktProviderLead l = get(org, id);
		String kind = MktSupport.oneOf(b.kind(), "Type", KINDS);
		if (MktSupport.clean(b.note()) == null && "NOTE".equals(kind)) {
			throw ApiException.badRequest("Write the note first.");
		}
		MktProviderTouch t = new MktProviderTouch();
		t.setOrganizationId(org);
		t.setLeadId(id);
		t.setKind(kind);
		t.setNote(MktSupport.clean(b.note()));
		t.setActorUserId(p.userId());
		t.setActorName(support.actorName(p));
		touches.save(t);
		if (!"NOTE".equals(kind)) {
			l.setLastTouchAt(Instant.now());
			if ("NEW".equals(l.getStage())) {
				l.setStage("CONTACTED");
			}
			leads.save(l);
		}
		return detail(p, id);
	}

	/** Makes the provider a CRM referral partner (or links the one with the same NPI) so referrals can be tracked. */
	@Transactional
	public ProviderLeadView convert(UserPrincipal p, UUID id) {
		support.require(p, MktSupport.LEADS);
		UUID org = support.orgId();
		MktProviderLead l = get(org, id);
		if (l.getReferralPartnerId() != null && partners.findByIdAndOrganizationId(l.getReferralPartnerId(), org).isPresent()) {
			throw ApiException.conflict("Already a referral partner.");
		}
		ReferralPartner rp = l.getNpi() == null ? null : partners.findByOrganizationIdOrderByNameAsc(org).stream()
				.filter(x -> l.getNpi().equals(x.getNpi())).findFirst().orElse(null);
		if (rp == null) {
			rp = new ReferralPartner();
			rp.setOrganizationId(org);
			rp.setName(l.getOrganizationName() != null ? l.getName() + " (" + l.getOrganizationName() + ")" : l.getName());
			rp.setPartnerType(l.getCredential() == null && l.getOrganizationName() == null ? "PRACTICE" : "PHYSICIAN");
			rp.setNpi(l.getNpi());
			rp.setSpecialty(l.getSpecialty());
			rp.setContactName(l.getName());
			rp.setPhone(l.getPhone());
			rp.setFax(l.getFax());
			rp.setEmail(l.getEmail());
			rp.setStreet(l.getStreet());
			rp.setCity(l.getCity());
			rp.setState(l.getState());
			rp.setZip(l.getZip());
			rp.setOwnerUserId(l.getOwnerUserId());
			rp.setOwnerName(l.getOwnerName());
			rp.setLastTouchAt(l.getLastTouchAt());
			rp.setNotes("Added from Marketing provider outreach.");
			rp = partners.save(rp);
		}
		l.setReferralPartnerId(rp.getId());
		l.setStage("REFERRING");
		leads.save(l);
		support.audit(org, p, "PROVIDER_LEAD_CONVERTED", "PROVIDER_LEAD", l.getId(), null, l.getName() + " is now a referral partner");
		return view(l);
	}

	@Transactional(readOnly = true)
	public List<Member> members(UserPrincipal p) {
		support.requireAny(p, MktSupport.LEADS, MktSupport.CMS);
		UUID org = support.orgId();
		List<UUID> ids = memberships.findByOrganizationId(org).stream().map(Membership::getUserId).toList();
		return users.findAllById(ids).stream().map(u -> new Member(u.getId(), u.getFullName()))
				.sorted((a, b) -> String.CASE_INSENSITIVE_ORDER.compare(a.name() == null ? "" : a.name(), b.name() == null ? "" : b.name()))
				.toList();
	}

	private String memberName(UUID org, UUID userId) {
		if (memberships.findByUserIdAndOrganizationId(userId, org).isEmpty()) {
			throw ApiException.badRequest("That person is not on your team.");
		}
		return users.findById(userId).map(User::getFullName).orElse(null);
	}

	private MktProviderLead get(UUID org, UUID id) {
		return leads.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Provider not found."));
	}

	static ProviderLeadView view(MktProviderLead l) {
		return new ProviderLeadView(l.getId(), l.getNpi(), l.getName(), l.getCredential(), l.getSpecialty(), l.getOrganizationName(),
				l.getPhone(), l.getFax(), l.getEmail(), l.getStreet(), l.getCity(), l.getState(), l.getZip(), l.getStage(),
				l.getOwnerUserId(), l.getOwnerName(), l.getNextStep(), l.getNextStepDate(), l.getLastTouchAt(),
				l.getReferralPartnerId(), l.getNotes(), l.getCreatedAt(), l.getUpdatedAt());
	}
}
