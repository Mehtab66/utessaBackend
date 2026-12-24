package com.crm.crm_backend.crm.application;

import java.io.IOException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import com.crm.crm_backend.crm.api.dto.PhoneDtos.AttachFaxRequest;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.CloseFaxRequest;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.FaxMatch;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.FaxReading;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.FaxReceiving;
import com.crm.crm_backend.crm.api.dto.PhoneDtos.FaxResponse;
import com.crm.crm_backend.crm.api.dto.ReferralDtos.ReferralResponse;
import com.crm.crm_backend.crm.domain.Fax;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.domain.Referral;
import com.crm.crm_backend.crm.domain.ReferralPartner;
import com.crm.crm_backend.crm.domain.ReferralStatus;
import com.crm.crm_backend.crm.infrastructure.FaxRepository;
import com.crm.crm_backend.crm.infrastructure.ReferralPartnerRepository;
import com.crm.crm_backend.crm.infrastructure.ReferralRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Sorting received faxes: upload scans, split, find the referral a fax belongs to, attach it, or put it
 * aside. Utessa only suggests matches; a person always confirms. A received fax is never deleted.
 */
@Service
public class FaxInboxService {

	private static final Set<String> CLOSE_REASONS = Set.of("WRONG_NUMBER", "JUNK", "DUPLICATE", "OTHER");
	private static final int MAX_MATCHES = 25;

	private final FaxRepository faxes;
	private final ReferralRepository referrals;
	private final ReferralPartnerRepository partners;
	private final ReferralFlowService flow;
	private final PhoneService phone;
	private final ReferralPdf pdf;
	private final PracticeLetterhead letterheads;
	private final FaxOutbox outbox;
	private final FaxReader reader;
	private final FaxAiRetry retry;
	private final CrmSupport support;
	private final JdbcTemplate jdbc;
	private final FileGuard guard;

	public FaxInboxService(FaxRepository faxes, ReferralRepository referrals, ReferralPartnerRepository partners, ReferralFlowService flow,
			PhoneService phone, ReferralPdf pdf, PracticeLetterhead letterheads, FaxOutbox outbox, FaxReader reader, FaxAiRetry retry, CrmSupport support,
			JdbcTemplate jdbc, FileGuard guard) {
		this.guard = guard;
		this.retry = retry;
		this.faxes = faxes;
		this.referrals = referrals;
		this.partners = partners;
		this.flow = flow;
		this.phone = phone;
		this.pdf = pdf;
		this.letterheads = letterheads;
		this.outbox = outbox;
		this.reader = reader;
		this.support = support;
		this.jdbc = jdbc;
	}

	/** Faxes are opened by people who work the phone or the referrals. */
	static void requireFaxes(UserPrincipal principal) {
		RoleGuard.requireAny(principal, "calls", "referrals");
	}

	@Transactional(readOnly = true)
	public long waiting(UserPrincipal principal) {
		requireFaxes(principal);
		return faxes.countByOrganizationIdAndDirectionAndStatus(support.orgId(), "IN", "RECEIVED");
	}

	@Transactional(readOnly = true)
	public FaxReceiving receiving(UserPrincipal principal) {
		requireFaxes(principal);
		UUID org = support.orgId();
		boolean ai = reader.ready(org);
		if (!outbox.canSend(org)) {
			return new FaxReceiving(false, null, null, ai);
		}
		// Every connected person has their own fax line, so a problem on any of them is shown
		return jdbc.queryForObject("SELECT MAX(fax_checked_at), MAX(fax_sync_error) FROM crm_rc_connections "
				+ "WHERE organization_id = ? AND status = 'CONNECTED'",
				(rs, i) -> new FaxReceiving(true, rs.getTimestamp(1) == null ? null : rs.getTimestamp(1).toInstant(), rs.getString(2), ai), org);
	}

	// ── getting faxes in ────────────────────────────────────────────────

	/** One scan, or a fax saved from another service. The page sends up to 15 of them, one request each. */
	@Transactional
	public FaxResponse upload(UserPrincipal principal, MultipartFile file, String faxNumber) {
		requireFaxes(principal);
		if (file == null || file.isEmpty()) {
			throw ApiException.badRequest("Choose a file.");
		}
		if (file.getSize() > ReferralPdf.MAX_FILE_BYTES) {
			throw ApiException.badRequest("Files can be up to 10 MB.");
		}
		byte[] data;
		try {
			data = file.getBytes();
		} catch (IOException ex) {
			throw ApiException.badRequest("The file could not be read.");
		}
		String type = ReferralPdf.typeOf(data);
		if (type == null) {
			throw ApiException.badRequest("Files must be PDF, TIFF, JPG or PNG.");
		}
		String number = CrmSupport.clean(faxNumber);
		if (number != null && (number.length() > 50 || !isFullNumber(CrmSupport.normalizePhone(number)))) {
			throw ApiException.badRequest("Enter a 10-digit fax number, or leave it empty.");
		}
		guard.scan(data);
		String hash = hash(data);
		if (faxes.existsByOrganizationIdAndDirectionAndFileHashAndStatusNot(support.orgId(), "IN", hash, "NOT_NEEDED")) {
			throw ApiException.conflict("This file was already uploaded.");
		}
		Fax f = new Fax();
		f.setDirection("IN");
		f.setStatus("RECEIVED");
		f.setFaxNumber(number);
		f.setReceivedAt(Instant.now());
		f.setPages(pdf.pages(pdf.toPdf(data, type)));
		String name = CrmSupport.clean(file.getOriginalFilename());
		setFile(f, CrmSupport.truncate(name == null ? "scan" : name, 255), type, data);
		f.setFileHash(hash);
		f.setCreatedByName(support.actorName(principal));
		return phone.faxResponse(faxes.save(f));
	}

	/** One file with several patients becomes one fax per patient. The original stays, marked as split. */
	@Transactional
	public List<FaxResponse> split(UserPrincipal principal, UUID id, List<Integer> starts) {
		requireFaxes(principal);
		Fax f = fresh(id);
		if (f.getFileData() == null) {
			throw ApiException.badRequest("This fax has no document.");
		}
		if (f.isWebForm()) {
			throw ApiException.badRequest("A web form has one patient, so it can't be split.");
		}
		byte[] whole = pdf.toPdf(f.getFileData(), f.getContentType());
		int pages = pdf.pages(whole);
		int last = 0;
		for (Integer start : starts) {
			if (start == null || start <= last || start > pages || last == 0 && start != 1) {
				throw ApiException.badRequest("Choose the first page of each part, starting with page 1.");
			}
			last = start;
		}
		String base = CrmSupport.truncate((f.getFileName() == null ? "fax" : f.getFileName()).replaceAll("\\.[A-Za-z]{3,4}$", ""), 200);
		List<Fax> parts = new ArrayList<>();
		for (int i = 0; i < starts.size(); i++) {
			int from = starts.get(i);
			int to = i + 1 < starts.size() ? starts.get(i + 1) - 1 : pages;
			Fax p = new Fax();
			p.setDirection("IN");
			p.setStatus("RECEIVED");
			p.setFaxNumber(f.getFaxNumber());
			p.setPartyName(f.getPartyName());
			p.setReceivedAt(f.getReceivedAt());
			p.setSplitFromId(f.getId());
			p.setPages(to - from + 1);
			setFile(p, base + (from == to ? " page " + from : " pages " + from + "-" + to) + ".pdf", "application/pdf", pdf.pick(whole, from, to));
			p.setCreatedByName(support.actorName(principal));
			parts.add(faxes.save(p));
		}
		done(principal, f, "SPLIT");
		return parts.stream().map(phone::faxResponse).toList();
	}

	// ── putting aside ───────────────────────────────────────────────────

	@Transactional
	public FaxResponse close(UserPrincipal principal, UUID id, CloseFaxRequest r) {
		requireFaxes(principal);
		if (!CLOSE_REASONS.contains(r.reason())) {
			throw ApiException.badRequest("Choose the reason.");
		}
		Fax f = fresh(id);
		if (r.tellSender()) {
			if (!"WRONG_NUMBER".equals(r.reason())) {
				throw ApiException.badRequest("The sender is only told about a wrong number.");
			}
			if (f.isWebForm()) {
				throw ApiException.badRequest("This came by web form, not by fax. Please call the office.");
			}
			tellWrongNumber(principal, f);
		}
		f.setClosedReason(r.reason());
		done(principal, f, "NOT_NEEDED");
		return phone.faxResponse(f);
	}

	/** Back to the inbox: a fax put aside by mistake, or a split that was wrong (its parts are put aside). */
	@Transactional
	public FaxResponse reopen(UserPrincipal principal, UUID id) {
		requireFaxes(principal);
		Fax f = received(id);
		if ("SPLIT".equals(f.getStatus())) {
			List<Fax> parts = faxes.findByOrganizationIdAndSplitFromId(support.orgId(), id);
			if (parts.stream().anyMatch(p -> !Set.of("RECEIVED", "NOT_NEEDED").contains(p.getStatus()))) {
				throw ApiException.conflict("Some parts of this fax are already in use, so the split can't be undone.");
			}
			for (Fax p : parts) {
				p.setClosedReason("DUPLICATE");
				done(principal, p, "NOT_NEEDED");
			}
		} else if (!"NOT_NEEDED".equals(f.getStatus())) {
			throw ApiException.conflict("This fax is already in the inbox or filed. Refresh the page.");
		} else if (f.getSplitFromId() != null && faxes.findByIdAndOrganizationId(f.getSplitFromId(), support.orgId())
				.map(o -> !"SPLIT".equals(o.getStatus())).orElse(false)) {
			throw ApiException.conflict("The split was undone. Use the original fax.");
		}
		f.setStatus("RECEIVED");
		f.setClosedReason(null);
		f.setFiledAt(null);
		f.setFiledByName(null);
		return phone.faxResponse(faxes.save(f));
	}

	private void tellWrongNumber(UserPrincipal principal, Fax f) {
		if (!isFullNumber(CrmSupport.normalizePhone(f.getFaxNumber()))) {
			throw ApiException.badRequest("The sender's fax number is not known.");
		}
		UUID org = support.orgId();
		if (!outbox.canSend(org)) {
			throw ApiException.conflict("Utessa can't send faxes yet. Connect RingCentral on the Phone page first.");
		}
		String when = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US).withZone(ZoneId.of("America/New_York"))
				.format(f.getReceivedAt() == null ? f.getCreatedAt() : f.getReceivedAt());
		String size = f.getPages() == null ? "" : f.getPages() == 1 ? " of 1 page" : " of " + f.getPages() + " pages";
		// Never says who or what the fax was about: it may reach the wrong place again
		byte[] file = pdf.notice(letterheads.of(org), f.getPartyName(), f.getFaxNumber(), "You sent a fax to the wrong number", List.of(
				"On " + when + " our office received a fax" + size + " from your number. It was not meant for us.",
				"Please send it to the right office, and correct the fax number in your records.",
				"We will not use or share what we received. Please call us if you have questions."));
		Fax out = new Fax();
		FaxOutbox.queue(out, principal.userId());
		out.setFaxNumber(f.getFaxNumber());
		out.setPartyName(f.getPartyName());
		out.setSubject("Wrong number notice");
		out.setPages(pdf.pages(file));
		setFile(out, "wrong-number.pdf", "application/pdf", file);
		out.setCreatedByName(support.actorName(principal));
		faxes.save(out);
	}

	// ── matching ────────────────────────────────────────────────────────

	/**
	 * Open referrals this fax may belong to. Without a search: those whose office uses the number the fax
	 * came from. With one: by patient name or by the reference printed on our faxes.
	 */
	@Transactional(readOnly = true)
	public List<FaxMatch> matches(UserPrincipal principal, UUID id, String search) {
		support.require(principal, "referrals");
		UUID org = support.orgId();
		Fax f = faxes.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Fax not found."));
		String q = CrmSupport.clean(search);
		String number = CrmSupport.normalizePhone(f.getFaxNumber());
		Map<UUID, ReferralPartner> offices = partners.findByOrganizationIdOrderByNameAsc(org).stream()
				.collect(Collectors.toMap(ReferralPartner::getId, Function.identity()));
		List<Referral> open = referrals.findByOrganizationIdOrderByReceivedOnDescCreatedAtDesc(org).stream()
				.filter(Referral::isOpen)
				.filter(r -> r.getStatus() != ReferralStatus.DRAFT && r.getStatus() != ReferralStatus.FAX_FAILED).toList();
		Map<UUID, Patient> people = support.patients(open.stream().map(Referral::getPatientId).toList());
		List<FaxMatch> out = new ArrayList<>();
		for (Referral r : open) {
			ReferralPartner office = r.getReferralPartnerId() == null ? null : offices.get(r.getReferralPartnerId());
			Patient p = people.get(r.getPatientId());
			String why = null;
			if (q != null) {
				why = isReference(r, q) ? "Reference" : p != null && hasWords(p.getFullName(), q) ? "Name" : null;
			} else if (f.getPatientId() != null) {
				why = f.getPatientId().equals(r.getPatientId()) ? "Same patient" : null;
			} else if (isFullNumber(number) && (number.equals(CrmSupport.normalizePhone(r.getOfficeFax()))
					|| office != null && number.equals(CrmSupport.normalizePhone(office.getFax())))) {
				why = "Same fax number";
			}
			if (why != null) {
				out.add(new FaxMatch(r.getId(), r.isOutbound() ? "OUTBOUND" : "INBOUND", p == null ? null : p.getFullName(),
						p == null ? null : p.getDateOfBirth(), office != null ? office.getName() : r.getOfficeName(), r.getServiceRequested(),
						r.getStatus().name(), ReferralPdf.reference(r), r.getReceivedOn(), why));
			}
		}
		// Referrals we sent come first: a fax from a specialist is usually the answer to one of them
		out.sort(Comparator.comparing((FaxMatch m) -> !"OUTBOUND".equals(m.direction())));
		return out.stream().limit(MAX_MATCHES).toList();
	}

	/** Puts the fax on a referral the person chose: a report, the office's answer, or extra pages. */
	@Transactional
	public ReferralResponse attach(UserPrincipal principal, UUID id, AttachFaxRequest r) {
		support.require(principal, "referrals");
		Fax f = received(id);
		if (f.getReferralId() != null || !Set.of("RECEIVED", "FILED").contains(f.getStatus())) {
			throw ApiException.conflict("This fax was already sorted. Refresh the page.");
		}
		if (f.getFileData() == null) {
			throw ApiException.badRequest("This fax has no document.");
		}
		Referral target = referrals.findByIdAndOrganizationId(r.referralId(), support.orgId())
				.orElseThrow(() -> ApiException.notFound("Referral not found."));
		if (f.getPatientId() != null && !f.getPatientId().equals(target.getPatientId())) {
			throw ApiException.conflict("This fax is filed to another patient.");
		}
		String type;
		ReferralResponse saved;
		switch (r.as()) {
			case "REPORT" -> {
				type = "Report";
				saved = flow.attachReport(principal, target.getId(), f, r.reviewerId());
			}
			case "ANSWER" -> {
				if (r.answer() == null) {
					throw ApiException.badRequest("Choose the new status.");
				}
				type = "Reply";
				saved = flow.answerFromFax(principal, target.getId(), f, r.answer());
			}
			case "DOCUMENT" -> {
				type = CrmSupport.clean(r.documentType()) == null ? "Document" : r.documentType().trim();
				saved = flow.attachPages(principal, target.getId(), f, type);
			}
			default -> throw ApiException.badRequest("Choose what this fax is.");
		}
		f.setReferralId(target.getId());
		f.setPatientId(target.getPatientId());
		f.setDocumentType(type);
		done(principal, f, "FILED");
		return saved;
	}

	// ── AI reading (optional) ───────────────────────────────────────────

	/**
	 * Not in a transaction: the AI can take a minute. The answer is not saved. When the AI fails, {@link FaxAiRetry}
	 * tries again by itself.
	 */
	public FaxReading read(UserPrincipal principal, UUID id) {
		support.require(principal, "referrals");
		UUID org = support.orgId();
		Fax f = faxes.findByIdAndOrganizationId(id, org).filter(x -> "IN".equals(x.getDirection()))
				.orElseThrow(() -> ApiException.notFound("Fax not found."));
		if (f.getFileData() == null) {
			throw ApiException.badRequest("This fax has no document.");
		}
		byte[] pages = pdf.toPdf(f.getFileData(), f.getContentType());
		int count = pdf.pages(pages);
		FaxReader.checkLength(pages, count);
		boolean ready = reader.ready(org);
		FaxReading read;
		try {
			read = reader.read(org, pages, count);
		} catch (ApiException ex) {
			if (ready && retry.later(org, id)) {
				throw ApiException.badRequest("AI could not read this fax. Utessa tries again by itself in about 10 minutes, or fill in the details yourself.");
			}
			throw ex;
		}
		retry.forget(org, id);
		return linked(principal, id, read);
	}

	/** What the AI read later by itself. Kept, encrypted, until the fax is sorted. */
	public FaxReading reading(UserPrincipal principal, UUID id) {
		support.require(principal, "referrals");
		return linked(principal, id, retry.reading(support.orgId(), id).orElseThrow(() -> ApiException.notFound("There is no AI reading of this fax.")));
	}

	private FaxReading linked(UserPrincipal principal, UUID id, FaxReading read) {
		if (read.reference() == null) {
			return read;
		}
		UUID referral = matches(principal, id, read.reference()).stream().filter(m -> "Reference".equals(m.why()))
				.map(FaxMatch::referralId).findFirst().orElse(null);
		return FaxReader.withReferral(read, referral);
	}

	// ── helpers ─────────────────────────────────────────────────────────

	/** Locked, so two people can't sort the same fax at once. */
	private Fax received(UUID id) {
		Fax f = faxes.lock(id, support.orgId()).orElseThrow(() -> ApiException.notFound("Fax not found."));
		if (!"IN".equals(f.getDirection())) {
			throw ApiException.badRequest("This step is for received faxes.");
		}
		return f;
	}

	/** A fax nobody has sorted yet. */
	private Fax fresh(UUID id) {
		Fax f = received(id);
		if (!"RECEIVED".equals(f.getStatus())) {
			throw ApiException.conflict("This fax was already sorted. Refresh the page.");
		}
		return f;
	}

	private void done(UserPrincipal principal, Fax f, String status) {
		f.setStatus(status);
		f.setFiledAt(Instant.now());
		f.setFiledByName(support.actorName(principal));
		faxes.save(f);
	}

	private static void setFile(Fax f, String name, String type, byte[] data) {
		f.setFileName(name);
		f.setContentType(type);
		f.setFileData(data);
		f.setFileSize(data.length);
	}

	private static boolean isFullNumber(String normalized) {
		return normalized != null && normalized.length() == 10;
	}

	private static boolean isReference(Referral r, String q) {
		String code = q.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
		return code.length() >= 6 && code.matches("[0-9A-F]+") && ReferralPdf.reference(r).startsWith(code);
	}

	private static boolean hasWords(String name, String q) {
		String n = Objects.requireNonNullElse(name, "").toLowerCase(Locale.ROOT);
		for (String word : q.toLowerCase(Locale.ROOT).split("[\\s,]+")) {
			if (!n.contains(word)) {
				return false;
			}
		}
		return true;
	}

	private static String hash(byte[] data) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
		} catch (java.security.NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}
}
