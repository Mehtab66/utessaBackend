package com.crm.crm_backend.shared.security;

import java.io.IOException;
import java.util.Set;

import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.crm.crm_backend.identity.application.LastSeenTracker;
import com.crm.crm_backend.organization.application.MembershipAccess;
import com.crm.crm_backend.organization.application.RolePermissions;
import com.crm.crm_backend.shared.tenant.TenantContext;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@Component
public class JwtAuthFilter extends OncePerRequestFilter {

	private static final Set<String> PUBLIC_AUTH_PATHS = Set.of(
			"/api/v1/auth/signup",
			"/api/v1/auth/login",
			"/api/v1/auth/verify-email",
			"/api/v1/auth/resend-code",
			"/api/v1/auth/logout",
			"/api/v1/auth/forgot-password",
			"/api/v1/auth/reset-password/check",
			"/api/v1/auth/reset-password"
	);

	static final String PUBLIC_INVITE_PREFIX = "/api/v1/invites/";

	private final JwtService jwtService;
	private final MembershipAccess membershipAccess;
	private final RolePermissions rolePermissions;
	private final LastSeenTracker lastSeen;
	private final com.crm.crm_backend.identity.application.PasswordChangeTracker passwordChanges;

	public JwtAuthFilter(JwtService jwtService, MembershipAccess membershipAccess, RolePermissions rolePermissions,
			LastSeenTracker lastSeen, com.crm.crm_backend.identity.application.PasswordChangeTracker passwordChanges) {
		this.passwordChanges = passwordChanges;
		this.jwtService = jwtService;
		this.membershipAccess = membershipAccess;
		this.rolePermissions = rolePermissions;
		this.lastSeen = lastSeen;
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		String method = request.getMethod();
		if ("OPTIONS".equalsIgnoreCase(method)) {
			return true;
		}
		String path = request.getRequestURI();
		if ("/actuator/health".equals(path)) {
			return true;
		}
		if ("GET".equalsIgnoreCase(method) && "/api/v1/crm/ringcentral/oauth/callback".equals(path)) {
			return true;
		}
		if ("GET".equalsIgnoreCase(method) && "/api/v1/calendar/google/oauth/callback".equals(path)) {
			return true;
		}
		if ("POST".equalsIgnoreCase(method) && "/api/v1/stripe/webhook".equals(path)) {
			return true;
		}
		// Google Calendar change notices: checked by channel id and secret channel token
		if ("POST".equalsIgnoreCase(method) && "/api/v1/calendar/google/push".equals(path)) {
			return true;
		}
		if ("POST".equalsIgnoreCase(method) && PUBLIC_AUTH_PATHS.contains(path)) {
			return true;
		}
		// Invite links: opened before the person has an account
		if (path.startsWith(PUBLIC_INVITE_PREFIX) && ("GET".equalsIgnoreCase(method) || "POST".equalsIgnoreCase(method))) {
			return true;
		}
		return false;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
			throws ServletException, IOException {
		try {
			String token = resolveToken(request);
			if (token != null && !token.isBlank()) {
				UserPrincipal principal;
				java.util.UUID customRoleId = null;
				try {
					principal = jwtService.parse(token);
				} catch (Exception ex) {
					reject(response, "Invalid or expired session");
					return;
				}
				// A password reset signs out every session started before it
				if (passwordChanges.isStale(principal.userId(), jwtService.issuedAt(token))) {
					reject(response, "Your password was changed. Sign in again.");
					return;
				}
				// Strict role-based access: the role always comes from the live membership, never
				// from the token alone, so role changes and removals apply on the next request.
				if (!principal.superAdmin() && principal.organizationId() != null) {
					var access = membershipAccess.current(principal.userId(), principal.organizationId());
					if (access.isEmpty()) {
						reject(response, "Your access to this practice was removed.");
						return;
					}
					customRoleId = access.get().customRoleId();
					if (!access.get().role().equals(principal.role())) {
						principal = new UserPrincipal(principal.userId(), principal.organizationId(), principal.email(),
								access.get().role(), principal.emailVerified(), false);
					}
				}
				UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
						principal, null, principal.getAuthorities());
				SecurityContextHolder.getContext().setAuthentication(auth);
				TenantContext.set(principal.organizationId(), principal.userId(), principal.role());
				if (!principal.superAdmin() && principal.organizationId() != null) {
					// The practice's own page access for this role (or the defaults)
					TenantContext.setPermissions(rolePermissions.effective(principal.organizationId(), principal.role(), customRoleId));
					lastSeen.touch(principal.userId());
				}
			}
			filterChain.doFilter(request, response);
		} finally {
			TenantContext.clear();
		}
	}

	private void reject(HttpServletResponse response, String message) throws IOException {
		SecurityContextHolder.clearContext();
		response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
		response.setContentType("application/json");
		response.getWriter().write("{\"message\":\"" + message + "\"}");
	}

	private String resolveToken(HttpServletRequest request) {
		String header = request.getHeader(HttpHeaders.AUTHORIZATION);
		if (header != null && header.startsWith("Bearer ")) {
			return header.substring(7);
		}
		Cookie[] cookies = request.getCookies();
		if (cookies == null) {
			return null;
		}
		for (Cookie cookie : cookies) {
			if (SessionCookieService.COOKIE_NAME.equals(cookie.getName())) {
				return cookie.getValue();
			}
		}
		return null;
	}
}
