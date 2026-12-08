package com.concordia.cloudcowork.core.shared.cache;

import java.lang.annotation.*;

/** 仅标在单实体只读加载器上，禁止缓存控制器响应、凭据或授权结论。 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface CachedLookup {
    Kind value();
    Class<?> type();
    enum Kind {
        USER, USER_EMAIL, WORKSPACE, MEMBER, DOCUMENT;
        String key(Object[] args) {
            return switch (this) {
                case USER -> LookupCacheKeys.user(((Number)args[0]).longValue());
                case USER_EMAIL -> LookupCacheKeys.userEmail((String)args[0]);
                case WORKSPACE -> LookupCacheKeys.workspace(((Number)args[0]).longValue());
                case MEMBER -> LookupCacheKeys.member(((Number)args[0]).longValue(), ((Number)args[1]).longValue());
                case DOCUMENT -> LookupCacheKeys.document(((Number)args[0]).longValue());
            };
        }
    }
}
