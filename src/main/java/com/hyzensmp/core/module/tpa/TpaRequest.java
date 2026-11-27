package com.hyzensmp.core.module.tpa;

import java.util.UUID;

/**
 * A pending teleport request.
 *
 * <ul>
 *   <li>{@link Type#TO} — the requester teleports to the target ({@code /tpa}).</li>
 *   <li>{@link Type#HERE} — the target teleports to the requester ({@code /tpahere}).</li>
 * </ul>
 */
public record TpaRequest(UUID requester, UUID target, Type type, long expiresAt) {

    public enum Type {
        TO,
        HERE
    }

    public boolean isExpired(long nowMillis) {
        return nowMillis >= expiresAt;
    }
}
