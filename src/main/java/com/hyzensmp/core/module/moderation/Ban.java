package com.hyzensmp.core.module.moderation;

import java.time.Instant;
import java.util.UUID;

/** One row of {@code hyzen_bans}. A null {@code expiresAt} is a blacklist, a null {@code staff} the console. */
record Ban(long id, UUID banned, String bannedName, String reason, UUID staff, String staffName,
           Instant issuedAt, Instant expiresAt, Instant liftedAt, String liftedByName, String liftKind) {

    boolean permanent() {
        return expiresAt == null;
    }

    boolean active(Instant now) {
        return liftedAt == null && (expiresAt == null || expiresAt.isAfter(now));
    }
}
