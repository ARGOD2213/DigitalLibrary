package com.digitallibrary.audit;

import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.AuditLog;
import com.digitallibrary.repository.AppUserRepository;
import com.digitallibrary.repository.AuditLogRepository;
import com.digitallibrary.web.ClientIpResolver;
import com.digitallibrary.dto.LoginRequest;
import com.digitallibrary.dto.RegisterRequest;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.web.bind.annotation.PathVariable;

import java.lang.annotation.Annotation;
import org.aspectj.lang.annotation.AfterReturning;
import org.aspectj.lang.annotation.AfterThrowing;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Optional;

@Aspect
@Component
public class AuditAspect {

    private static final Logger log = LoggerFactory.getLogger(AuditAspect.class);

    private final AuditLogRepository auditLogRepository;
    private final AppUserRepository appUserRepository;

    public AuditAspect(AuditLogRepository auditLogRepository, AppUserRepository appUserRepository) {
        this.auditLogRepository = auditLogRepository;
        this.appUserRepository = appUserRepository;
    }

    /*
     * The aspect wraps controller methods, i.e. outside the service transaction: the
     * business change has already committed (or rolled back) when the audit row is
     * written, so an audit failure can never undo a business change, and a failed
     * business call is still recorded as FAILURE.
     */
    @AfterReturning(pointcut = "@annotation(audited)", returning = "result")
    public void logSuccess(JoinPoint joinPoint, Audited audited, Object result) {
        saveAuditLog(joinPoint, audited.action(), audited.entity(), "SUCCESS", null);
    }

    @AfterThrowing(pointcut = "@annotation(audited)", throwing = "ex")
    public void logFailure(JoinPoint joinPoint, Audited audited, Exception ex) {
        saveAuditLog(joinPoint, audited.action(), audited.entity(), "FAILURE",
                ex.getClass().getSimpleName() + ": " + ex.getMessage());
    }

    /** First {@code @PathVariable} argument (e.g. the book id) identifies the entity acted on. */
    static String extractEntityId(JoinPoint joinPoint) {
        if (!(joinPoint.getSignature() instanceof MethodSignature signature)) {
            return null;
        }
        Annotation[][] annotations = signature.getMethod().getParameterAnnotations();
        Object[] args = joinPoint.getArgs();
        for (int i = 0; i < annotations.length && i < args.length; i++) {
            for (Annotation a : annotations[i]) {
                if (a instanceof PathVariable && args[i] != null) {
                    return String.valueOf(args[i]);
                }
            }
        }
        return null;
    }

    /** For unauthenticated calls (login/register) record the identity the caller claimed. */
    private static String claimedIdentity(JoinPoint joinPoint) {
        for (Object arg : joinPoint.getArgs()) {
            if (arg instanceof LoginRequest login) {
                return login.getEmail();
            }
            if (arg instanceof RegisterRequest register) {
                return register.getEmail();
            }
        }
        return null;
    }

    private void saveAuditLog(JoinPoint joinPoint, String action, String entity, String status, String errorMessage) {
        try {
            String username = null;
            AppUser user = null;
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getPrincipal())) {
                username = auth.getName();
                Optional<AppUser> userOpt = appUserRepository.findByEmail(username);
                if (userOpt.isPresent()) {
                    user = userOpt.get();
                }
            }

            if (username == null) {
                username = claimedIdentity(joinPoint);
            }

            String ipAddress = getClientIp();
            String details = errorMessage != null ? truncate("Error: " + errorMessage, 1000) : null;

            AuditLog auditLog = new AuditLog(user, username, action, entity, extractEntityId(joinPoint),
                    ipAddress, status, details);
            auditLogRepository.save(auditLog);
        } catch (Exception e) {
            log.warn("Failed to record audit log for action {}: {}", action, e.getMessage());
        }
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private String getClientIp() {
        ServletRequestAttributes attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        return attrs != null ? ClientIpResolver.resolve(attrs.getRequest()) : "unknown";
    }
}
