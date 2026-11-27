package com.hyzensmp.core.module.social;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Guarded by the owning {@link PartyModule}'s lock. Insertion order decides who leads next. */
final class Party {

    final Map<UUID, String> members = new LinkedHashMap<>();
    UUID leader;

    Party(UUID leader, String leaderName) {
        this.leader = leader;
        members.put(leader, leaderName);
    }
}
