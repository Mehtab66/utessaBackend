package com.crm.crm_backend.shared.security;

import java.util.List;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

@Configuration
@EnableWebSecurity
@EnableConfigurationProperties(AppProperties.class)
public class SecurityConfig {

	private final JwtAuthFilter jwtAuthFilter;
	private final AppProperties appProperties;

	public SecurityConfig(JwtAuthFilter jwtAuthFilter, AppProperties appProperties) {
		this.jwtAuthFilter = jwtAuthFilter;
		this.appProperties = appProperties;
	}

	@Bean
	SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
		http
				.csrf(csrf -> csrf.disable())
				.cors(Customizer.withDefaults())
				.sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.authorizeHttpRequests(auth -> auth
						.requestMatchers("/actuator/health").permitAll()
						// RingCentral sign-in popup lands here; identity comes from the signed OAuth state.
						.requestMatchers(HttpMethod.GET, "/api/v1/crm/ringcentral/oauth/callback").permitAll()
						// Google Calendar sign-in popup lands here; identity comes from the signed OAuth state.
						.requestMatchers(HttpMethod.GET, "/api/v1/calendar/google/oauth/callback").permitAll()
						// Microsoft 365 calendar sign-in popup: same, with its own signed state.
						.requestMatchers(HttpMethod.GET, "/api/v1/calendar/microsoft/oauth/callback").permitAll()
						.requestMatchers(HttpMethod.GET, "/api/v1/calendar/zoom/oauth/callback").permitAll()
						// Stripe webhooks: no session; authenticity comes from Stripe's signature.
						.requestMatchers(HttpMethod.POST, "/api/v1/stripe/webhook").permitAll()
						// Google Calendar change notices: no session; checked by channel id + secret channel token.
						.requestMatchers(HttpMethod.POST, "/api/v1/calendar/google/push").permitAll()
						.requestMatchers(HttpMethod.POST, "/api/v1/calendar/zoom/webhook").permitAll()
						.requestMatchers(HttpMethod.GET, "/api/v1/auth/me").permitAll()
						.requestMatchers(HttpMethod.POST,
								"/api/v1/auth/signup",
								"/api/v1/auth/login",
								"/api/v1/auth/login/two-step",
								"/api/v1/auth/verify-email",
								"/api/v1/auth/resend-code",
								"/api/v1/auth/logout",
								"/api/v1/auth/forgot-password",
								"/api/v1/auth/reset-password/check",
								"/api/v1/auth/reset-password"
						).permitAll()
						// Invite links: preview and accept happen before the person has an account
						.requestMatchers(HttpMethod.GET, "/api/v1/invites/*").permitAll()
						.requestMatchers(HttpMethod.POST, "/api/v1/invites/*/accept").permitAll()
						// Marketing unsubscribe / preferences and review pages: the secret link token is the key
						.requestMatchers("/api/v1/public/mkt/**", "/api/v1/public/suggestions/**").permitAll()
						// Offices without Utessa: secure referral links (link + emailed code) and the practice's referral form
						.requestMatchers("/api/v1/public/referrals/**").permitAll()
						.requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
						.anyRequest().authenticated()
				)
				.exceptionHandling(ex -> ex.authenticationEntryPoint((request, response, authException) -> {
					response.setStatus(401);
					response.setContentType("application/json");
					response.getWriter().write("{\"message\":\"Sign in to continue.\"}");
				}))
				.addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class);

		return http.build();
	}

	@Bean
	PasswordEncoder passwordEncoder() {
		return new BCryptPasswordEncoder();
	}

	@Bean
	CorsConfigurationSource corsConfigurationSource() {
		CorsConfiguration config = new CorsConfiguration();
		List<String> origins = appProperties.cors() != null ? appProperties.cors().allowedOrigins() : null;
		if (origins != null && !origins.isEmpty()) {
			config.setAllowedOriginPatterns(origins);
		} else {
			config.setAllowedOriginPatterns(List.of("http://localhost:*", "http://127.0.0.1:*"));
		}
		config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
		config.setAllowedHeaders(List.of("*"));
		config.setAllowCredentials(true);
		UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
		source.registerCorsConfiguration("/**", config);
		return source;
	}
}
