package dev.agenthold;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.ClaimAccessor;

/**
 * Who is asking, taken only from the verified token. Agents see their own holds. Approvers and admins see
 * their whole tenant.
 */
public record Caller(String tenantId, String name, boolean seesWholeTenant) {

	static Caller current() {
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		if (authentication == null || !(authentication.getPrincipal() instanceof ClaimAccessor claims)) {
			throw new AccessDeniedException("Not signed in");
		}
		String tenantId = claims.getClaimAsString("tenant");
		if (tenantId == null || tenantId.isBlank()) {
			throw new AccessDeniedException("Token has no tenant");
		}
		boolean seesWholeTenant = authentication.getAuthorities()
			.stream()
			.anyMatch(a -> "ROLE_approver".equals(a.getAuthority()) || "ROLE_admin".equals(a.getAuthority()));
		return new Caller(tenantId, authentication.getName(), seesWholeTenant);
	}

	boolean canSee(Hold hold) {
		return hold.tenantId().equals(tenantId) && (seesWholeTenant || hold.agentId().equals(name));
	}

}
