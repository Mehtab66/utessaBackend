package com.crm.crm_backend.crm.api;

import java.time.LocalDate;
import java.util.List;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.crm.api.dto.ReferralReportDtos.Outreach;
import com.crm.crm_backend.crm.api.dto.ReferralReportDtos.Report;
import com.crm.crm_backend.crm.application.ReferralReports;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** Referral reports. Not under /referrals, because free accounts don't have them. */
@RestController
@RequestMapping("/api/v1/crm/referral-reports")
public class ReferralReportController {

	private final ReferralReports reports;

	public ReferralReportController(ReferralReports reports) {
		this.reports = reports;
	}

	@GetMapping
	public Report report(@AuthenticationPrincipal UserPrincipal principal, @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
		return reports.report(principal, from, to);
	}

	@GetMapping("/outreach")
	public List<Outreach> outreach(@AuthenticationPrincipal UserPrincipal principal, @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
		return reports.outreach(principal, from, to);
	}
}
