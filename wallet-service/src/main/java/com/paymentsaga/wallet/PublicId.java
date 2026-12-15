package com.paymentsaga.wallet;

import java.util.UUID;
import java.util.regex.Pattern;

/** The database stores plain UUIDs; the API shows them with a type prefix, such as {@code acc_}. */
public enum PublicId {
    ACCOUNT("acc_"),
    AUTHORIZATION("auth_");

    // UUID.fromString alone accepts short forms such as "1-1-1-1-1".
    private static final Pattern CANONICAL_UUID =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final String prefix;

    PublicId(String prefix) {
        this.prefix = prefix;
    }

    public String format(UUID id) {
        return prefix + id;
    }

    public UUID parse(String publicId) {
        if (publicId == null || !publicId.startsWith(prefix)
                || !CANONICAL_UUID.matcher(publicId.substring(prefix.length())).matches()) {
            throw new InvalidRequestException("expected an id of the form " + prefix + "<uuid>");
        }
        return UUID.fromString(publicId.substring(prefix.length()));
    }
}
