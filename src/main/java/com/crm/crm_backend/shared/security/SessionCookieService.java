package com.crm.crm_backend.shared.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import jakarta.servlet.http.HttpServletRequest;

@Component
public class SessionCookieService {

	public static final String COOKIE_NAME = "UTESSA_SESSION";

	private final AppProperties appProperties;

	/** Forces the Secure flag. Without it the flag follows the request: on for https, off for http://localhost. */
	@Value("${app.cookie-secure:false}")
	private boolean alwaysSecure;

	public SessionCookieService(AppProperties appProperties) {
		this.appProperties = appProperties;
	}

	public ResponseCookie create(String token) {
		return create(token, true);
	}

	/** Remember-me keeps the cookie after the browser closes; otherwise it is a session cookie. */
	public ResponseCookie create(String token, boolean rememberMe) {
		long maxAge = rememberMe ? appProperties.jwt().expirationMs() / 1000 : -1;
		return base(token, maxAge).build();
	}

	public ResponseCookie clear() {
		return base("", 0).build();
	}

	private ResponseCookie.ResponseCookieBuilder base(String value, long maxAgeSeconds) {
		return ResponseCookie.from(COOKIE_NAME, value)
				.httpOnly(true)
				.secure(alwaysSecure || https())
				.path("/")
				.sameSite("Lax")
				.maxAge(maxAgeSeconds);
	}

	private static boolean https() {
		if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a)) {
			return false;
		}
		HttpServletRequest req = a.getRequest();
		String forwarded = req.getHeader("X-Forwarded-Proto"); // set by the proxy that ends https in production
		return req.isSecure() || (forwarded != null && "https".equalsIgnoreCase(forwarded.split(",")[0].trim()));
	}
}
