package dev.agenthold;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.authority.mapping.GrantedAuthoritiesMapper;
import org.springframework.security.oauth2.client.oidc.web.logout.OidcClientInitiatedLogoutSuccessHandler;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.oidc.user.OidcUserAuthority;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

@Configuration
class SecurityConfig {

	/** Health and metrics are only on the management port, which must not be reachable from outside. */
	@Bean
	@Order(0)
	SecurityFilterChain management(HttpSecurity http) throws Exception {
		return http.securityMatcher(EndpointRequest.toAnyEndpoint())
			.authorizeHttpRequests(rules -> rules.anyRequest().permitAll())
			.build();
	}

	/** The provider's messages carry a signature instead of a login, which StripeWebhook checks. */
	@Bean
	@Order(1)
	SecurityFilterChain webhooks(HttpSecurity http) throws Exception {
		return http.securityMatcher("/webhooks/**")
			.authorizeHttpRequests(rules -> rules.anyRequest().permitAll())
			.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
			.csrf(csrf -> csrf.disable())
			.build();
	}

	/** Agents: a bearer token on every request, no session or cookie, so no CSRF risk. */
	@Bean
	@Order(2)
	SecurityFilterChain tokens(HttpSecurity http) throws Exception {
		RequestMatcher mcp = PathPatternRequestMatcher.withDefaults().matcher("/mcp");
		RequestMatcher metadata = PathPatternRequestMatcher.withDefaults()
			.matcher("/.well-known/oauth-protected-resource/**");
		return http
			.securityMatcher(request -> mcp.matches(request) || metadata.matches(request)
					|| request.getHeader(HttpHeaders.AUTHORIZATION) != null)
			.authorizeHttpRequests(SecurityConfig::rules)
			.oauth2ResourceServer(server -> server.jwt(jwt -> {
			}))
			.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
			.csrf(csrf -> csrf.disable())
			.build();
	}

	/** People: sign in through the identity provider. Tokens stay on the server, the browser gets a cookie. */
	@Bean
	@Order(3)
	SecurityFilterChain browser(HttpSecurity http, ClientRegistrationRepository clients) throws Exception {
		var logout = new OidcClientInitiatedLogoutSuccessHandler(clients);
		logout.setPostLogoutRedirectUri("{baseUrl}");
		// The page calls this with fetch, which cannot follow a redirect to another site, so send the URL back.
		logout.setRedirectStrategy((request, response, url) -> {
			response.setContentType("text/plain");
			response.getWriter().write(url);
		});
		return http.authorizeHttpRequests(SecurityConfig::rules)
			.oauth2Login(login -> login.userInfoEndpoint(user -> user.userAuthoritiesMapper(rolesFromIdToken())))
			.exceptionHandling(errors -> errors.defaultAuthenticationEntryPointFor(
					new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED),
					PathPatternRequestMatcher.withDefaults().matcher("/api/**")))
			.logout(out -> out.logoutSuccessHandler(logout))
			.csrf(csrf -> csrf.spa())
			.headers(headers -> headers.contentSecurityPolicy(
					csp -> csp.policyDirectives("default-src 'self'; frame-ancestors 'none'; base-uri 'none'")))
			.build();
	}

	private static void rules(
			AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry rules) {
		rules.requestMatchers("/.well-known/oauth-protected-resource/**")
			.permitAll()
			.requestMatchers("/mcp")
			.hasRole("agent")
			.requestMatchers(HttpMethod.GET, "/api/budgets/*/rules", "/api/agents", "/api/history/**")
			.hasAnyRole("admin", "approver")
			.requestMatchers(HttpMethod.GET, "/api/budgets", "/api/budgets/*")
			.authenticated()
			.requestMatchers("/api/budgets/**")
			.hasRole("admin")
			.requestMatchers("/api/holds/*/approve", "/api/holds/*/deny", "/api/holds/*/context",
					"/api/mismatches")
			.hasRole("approver")
			.requestMatchers("/api/holds/*/undo", "/api/tasks/*/undo")
			.hasAnyRole("agent", "approver")
			.requestMatchers(HttpMethod.POST, "/api/**")
			.hasRole("agent")
			.anyRequest()
			.authenticated();
	}

	private static GrantedAuthoritiesMapper rolesFromIdToken() {
		return authorities -> {
			Set<GrantedAuthority> mapped = new HashSet<>(authorities);
			for (GrantedAuthority authority : authorities) {
				if (authority instanceof OidcUserAuthority user) {
					Collection<String> roles = user.getIdToken().getClaimAsStringList("roles");
					(roles == null ? List.<String>of() : roles)
						.forEach(role -> mapped.add(new SimpleGrantedAuthority("ROLE_" + role)));
				}
			}
			return mapped;
		};
	}

}
