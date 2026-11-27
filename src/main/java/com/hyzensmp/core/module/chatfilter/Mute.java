package com.hyzensmp.core.module.chatfilter;

import java.time.Instant;
import java.util.UUID;

/** One row of {@code hyzen_mutes}. A null {@code staff} is the console or the chat filter. */
record Mute(long id, UUID muted, String mutedName, String reason, UUID staff, String staffName, boolean automatic,
            Instant issuedAt, Instant expiresAt, Instant liftedAt, String liftedByName, String liftKind) {

    boolean active(Instant now) {
        return liftedAt == null && expiresAt.isAfter(now);
    }
}
