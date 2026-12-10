package com.crm.crm_backend.marketing.api;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.marketing.api.dto.MktDtos.PrefsBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.PrefsView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.PublicRatingBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.PublicReview;
import com.crm.crm_backend.marketing.application.PublicService;

/**
 * Pages patients open from a message link, without signing in. Allowed by SecurityConfig and not
 * module-gated, so an unsubscribe link always works (CAN-SPAM).
 */
@RestController
@RequestMapping("/api/v1/public/mkt")
public class PublicMarketingController {

	private final PublicService service;

	public PublicMarketingController(PublicService service) {
		this.service = service;
	}

	@GetMapping("/prefs/{token}")
	public PrefsView prefs(@PathVariable String token) {
		return service.prefs(token);
	}

	@PostMapping("/prefs/{token}")
	public PrefsView choose(@PathVariable String token, @RequestBody PrefsBody body) {
		return service.choose(token, body);
	}

	/** One-click unsubscribe from the email program's button (List-Unsubscribe-Post). */
	@PostMapping("/unsubscribe/{token}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void oneClick(@PathVariable String token) {
		service.oneClick(token);
	}

	@GetMapping("/review/{token}")
	public PublicReview review(@PathVariable String token) {
		return service.review(token);
	}

	@PostMapping("/review/{token}")
	public PublicReview rate(@PathVariable String token, @RequestBody PublicRatingBody body) {
		return service.rate(token, body);
	}

	@PostMapping("/review/{token}/clicked")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void clicked(@PathVariable String token) {
		service.reviewClicked(token);
	}
}
