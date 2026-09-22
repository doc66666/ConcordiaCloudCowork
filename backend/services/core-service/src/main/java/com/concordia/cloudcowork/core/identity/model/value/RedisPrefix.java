package com.concordia.cloudcowork.core.identity.model.value;

public final class RedisPrefix {

    public static final String LOGIN_PREFIX = "ccw:login:email:";
    public static final String ACCESS_TOKEN_BLACKLIST_PREFIX =
            "ccw:auth:access-token:blacklist:";

    private RedisPrefix() {
    }
}
