package com.crm.crm_backend.marketing.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Public links in marketing messages: preferences page, review page, one-click unsubscribe. */
@Component
public class MktLinks {

	private final String frontendUrl;
	private final String apiUrl;

	public MktLinks(@Value("${app.frontend-url:${billing.frontend-url:http://localhost:5173}}") String frontendUrl,
			@Value("${marketing.public-api-url:http://localhost:8080}") String apiUrl) {
		this.frontendUrl = frontendUrl.replaceAll("/+$", "");
		this.apiUrl = apiUrl.replaceAll("/+$", "");
	}

	public String prefs(String token) {
		return frontendUrl + "/u/" + token;
	}

	public String review(String token) {
		return frontendUrl + "/r/" + token;
	}

	public String oneClick(String token) {
		return apiUrl + "/api/v1/public/mkt/unsubscribe/" + token;
	}
}
