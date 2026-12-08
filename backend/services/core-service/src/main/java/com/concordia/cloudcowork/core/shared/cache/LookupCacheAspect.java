package com.concordia.cloudcowork.core.shared.cache;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.Optional;

@Aspect
@Component
public class LookupCacheAspect {
    private final LookupCache cache;
    public LookupCacheAspect(LookupCache cache) { this.cache = cache; }
    @Around("@annotation(rule)")
    public Object read(ProceedingJoinPoint call, CachedLookup rule) throws Throwable {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) return call.proceed();
        return load(call, rule.value().key(call.getArgs()), rule.type());
    }
    @SuppressWarnings("unchecked")
    private <T> Optional<T> load(ProceedingJoinPoint call, String key, Class<T> type) {
        return cache.get(key, type, () -> {
            try { return (Optional<T>)call.proceed(); }
            catch (RuntimeException | Error e) { throw e; }
            catch (Throwable e) { throw new IllegalStateException("Lookup loader failed", e); }
        });
    }
}
