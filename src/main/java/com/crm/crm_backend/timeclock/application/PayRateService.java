package com.crm.crm_backend.timeclock.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.Member;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.PersonRates;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.RateRequest;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.RateView;
import com.crm.crm_backend.timeclock.domain.PayRate;
import com.crm.crm_backend.timeclock.infrastructure.PayRateRepository;

/** Hourly pay rates, dated: a raise from the 15th pays the new rate from the 15th on. Managers only. */
@Service
public class PayRateService {

	private static final BigDecimal MAX_RATE = BigDecimal.valueOf(10_000);

	private final PayRateRepository rates;
	private final TcSupport support;

	public PayRateService(PayRateRepository rates, TcSupport support) {
		this.rates = rates;
		this.support = support;
	}

	@Transactional(readOnly = true)
	public List<PersonRates> list(UserPrincipal p) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		LocalDate today = LocalDate.now(TcSupport.zone(support.settings(org)));
		Map<UUID, List<PayRate>> byUser = rates.findByOrganizationIdOrderByEffectiveFromAsc(org).stream()
				.collect(Collectors.groupingBy(PayRate::getUserId));
		List<PersonRates> out = new ArrayList<>();
		for (Member m : support.members(org).values()) {
			List<PayRate> list = byUser.getOrDefault(m.userId(), List.of());
			PayRate current = list.stream().filter(r -> !r.getEffectiveFrom().isAfter(today)).reduce((a, b) -> b)
					.orElse(list.isEmpty() ? null : list.get(0));
			List<RateView> history = list.stream().sorted(Comparator.comparing(PayRate::getEffectiveFrom).reversed())
					.map(PayRateService::view).toList();
			out.add(new PersonRates(m.userId(), m.name(), m.roleName(), current == null ? null : view(current), history));
		}
		return out;
	}

	/** Sets a rate from a date on (replaces a rate that starts the same day). */
	@Transactional
	public RateView set(UserPrincipal p, RateRequest req) {
		support.requireAdmin(p);
		UUID org = support.org(p);
		if (req.userId() == null) {
			throw ApiException.badRequest("Choose whose pay rate to set.");
		}
		support.member(org, req.userId());
		if (req.hourlyRate() == null || req.hourlyRate().signum() < 0 || req.hourlyRate().compareTo(MAX_RATE) > 0) {
			throw ApiException.badRequest("Enter an hourly rate between 0 and 10,000.");
		}
		LocalDate from = req.effectiveFrom() == null ? LocalDate.now(TcSupport.zone(support.settings(org))) : req.effectiveFrom();
		PayRate r = rates.findByOrganizationIdAndUserIdAndEffectiveFrom(org, req.userId(), from).orElseGet(PayRate::new);
		r.setOrganizationId(org);
		r.setUserId(req.userId());
		r.setEffectiveFrom(from);
		r.setHourlyRate(req.hourlyRate().setScale(2, RoundingMode.HALF_UP));
		r.setOtExempt(Boolean.TRUE.equals(req.otExempt()));
		r.setCreatedBy(p.userId());
		rates.save(r);
		return view(r);
	}

	@Transactional
	public void delete(UserPrincipal p, UUID id) {
		support.requireAdmin(p);
		PayRate r = rates.findByIdAndOrganizationId(id, support.org(p))
				.orElseThrow(() -> ApiException.notFound("Pay rate not found."));
		rates.delete(r);
	}

	/** Every person's rates by start date, for looking up the rate on a given day. */
	public Map<UUID, NavigableMap<LocalDate, PayRate>> timeline(UUID org) {
		Map<UUID, NavigableMap<LocalDate, PayRate>> out = new java.util.HashMap<>();
		for (PayRate r : rates.findByOrganizationIdOrderByEffectiveFromAsc(org)) {
			out.computeIfAbsent(r.getUserId(), k -> new TreeMap<>()).put(r.getEffectiveFrom(), r);
		}
		return out;
	}

	/** The rate in effect on {@code day}, or null when none had started yet. */
	public static PayRate on(NavigableMap<LocalDate, PayRate> timeline, LocalDate day) {
		if (timeline == null) {
			return null;
		}
		Map.Entry<LocalDate, PayRate> e = timeline.floorEntry(day);
		return e == null ? null : e.getValue();
	}

	static RateView view(PayRate r) {
		return new RateView(r.getId(), r.getUserId(), r.getEffectiveFrom(), r.getHourlyRate(), r.isOtExempt(), r.getCreatedAt());
	}
}
