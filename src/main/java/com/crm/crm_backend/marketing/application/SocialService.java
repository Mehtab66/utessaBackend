package com.crm.crm_backend.marketing.application;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.marketing.api.dto.MktDtos.SocialBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.SocialView;
import com.crm.crm_backend.marketing.application.ContentCheck.Issue;
import com.crm.crm_backend.marketing.domain.MktSocialPost;
import com.crm.crm_backend.marketing.infrastructure.MktSocialPostRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Social post planner: drafts, a calendar and "mark as posted". Posting itself happens in each
 * network for now. Every post is checked for patient details; a photo of a patient needs a
 * signed release on file.
 */
@Service
public class SocialService {

	static final Set<String> NETWORKS = Set.of("FACEBOOK", "INSTAGRAM", "GOOGLE", "LINKEDIN", "X");

	private static final List<String> PATIENT_WORDS = List.of("our patient", "a patient", "patient of", "my patient",
			"before and after", "before & after", "testimonial", "case study", "success story");

	private final MktSocialPostRepository posts;
	private final MktSupport support;

	public SocialService(MktSocialPostRepository posts, MktSupport support) {
		this.posts = posts;
		this.support = support;
	}

	@Transactional(readOnly = true)
	public List<SocialView> list(UserPrincipal p) {
		support.require(p, MktSupport.SOCIAL);
		return posts.findByOrganizationIdOrderByScheduledForAscCreatedAtDesc(support.orgId()).stream().map(SocialService::view).toList();
	}

	@Transactional
	public SocialView save(UserPrincipal p, UUID id, SocialBody b) {
		support.require(p, MktSupport.SOCIAL);
		UUID org = support.orgId();
		MktSocialPost post = id == null ? new MktSocialPost()
				: posts.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Post not found."));
		if (id == null) {
			post.setOrganizationId(org);
			post.setCreatedBy(p.userId());
			post.setCreatedByName(support.actorName(p));
		}
		String body = MktSupport.clean(b.body());
		if (body == null) {
			throw ApiException.badRequest("Write the post first.");
		}
		List<String> nets = new ArrayList<>();
		for (String n : b.networks() == null ? List.<String>of() : b.networks()) {
			String u = n == null ? "" : n.trim().toUpperCase(Locale.ROOT);
			if (!NETWORKS.contains(u)) {
				throw ApiException.badRequest("Unknown network: " + n);
			}
			if (!nets.contains(u)) {
				nets.add(u);
			}
		}
		String status = MktSupport.oneOf(b.status() == null ? "DRAFT" : b.status(), "Status", "DRAFT", "SCHEDULED", "POSTED");
		if ("SCHEDULED".equals(status) && b.scheduledFor() == null) {
			throw ApiException.badRequest("Pick a date to schedule the post.");
		}
		if (!"DRAFT".equals(status) && nets.isEmpty()) {
			throw ApiException.badRequest("Pick at least one network.");
		}
		boolean release = Boolean.TRUE.equals(b.patientPhotoRelease());
		List<Issue> issues = check(body, release);
		if (!"DRAFT".equals(status) && issues.stream().anyMatch(i -> "ERROR".equals(i.level()))) {
			throw ApiException.badRequest(issues.stream().filter(i -> "ERROR".equals(i.level())).findFirst().get().message());
		}
		post.setBody(body);
		post.setNetworks(String.join(",", nets));
		post.setScheduledFor(b.scheduledFor());
		post.setPatientPhotoRelease(release);
		if ("POSTED".equals(status) && !"POSTED".equals(post.getStatus())) {
			post.setPostedAt(Instant.now());
		}
		if (!"POSTED".equals(status)) {
			post.setPostedAt(null);
		}
		post.setStatus(status);
		post.setPostedUrl(MktSupport.truncate(MktSupport.clean(b.postedUrl()), 500));
		post = posts.save(post);
		support.audit(org, p, "SOCIAL_" + status, "SOCIAL_POST", post.getId(), null, MktSupport.truncate(body, 120));
		return view(post);
	}

	@Transactional
	public void delete(UserPrincipal p, UUID id) {
		support.require(p, MktSupport.SOCIAL);
		UUID org = support.orgId();
		MktSocialPost post = posts.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Post not found."));
		posts.delete(post);
		support.audit(org, p, "SOCIAL_DELETED", "SOCIAL_POST", id, null, MktSupport.truncate(post.getBody(), 120));
	}

	static List<Issue> check(String body, boolean release) {
		List<Issue> out = new ArrayList<>();
		String lower = body.toLowerCase(Locale.ROOT);
		List<String> hits = PATIENT_WORDS.stream().filter(lower::contains).toList();
		if (!hits.isEmpty() && !release) {
			out.add(new Issue("ERROR", "This post talks about a patient (" + String.join(", ", hits)
					+ "). Tick \"Signed release on file\" only if the patient signed a HIPAA authorization for this post."));
		}
		ContentCheck.check("EMAIL", "MARKETING", "x", body, false).stream()
				.filter(i -> i.message().startsWith("This may reveal")).forEach(out::add);
		return out;
	}

	static SocialView view(MktSocialPost post) {
		List<String> nets = post.getNetworks() == null || post.getNetworks().isBlank() ? List.of()
				: Arrays.asList(post.getNetworks().split(","));
		return new SocialView(post.getId(), post.getBody(), nets, post.getStatus(), post.getScheduledFor(), post.getPostedAt(),
				post.getPostedUrl(), post.isPatientPhotoRelease(), post.getCreatedByName(), post.getCreatedAt(),
				check(post.getBody(), post.isPatientPhotoRelease()));
	}
}
