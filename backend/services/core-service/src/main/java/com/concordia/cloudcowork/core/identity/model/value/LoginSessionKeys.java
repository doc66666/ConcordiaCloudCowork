package com.concordia.cloudcowork.core.identity.model.value;

import java.util.UUID;

public final class LoginSessionKeys {
    private LoginSessionKeys() {}
    public static String state(String sid) { return "concordia:identity:session:" + UUID.fromString(sid); }
}
