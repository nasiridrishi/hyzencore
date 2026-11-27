package com.hyzensmp.core.module.social;

import java.util.Map;
import java.util.UUID;

/** Immutable, replaced whole on every change, so the async chat renderer never sees one half-updated. */
record Clan(long id, String name, String tag, UUID owner, Map<UUID, String> members) {

    Clan {
        members = Map.copyOf(members);
    }
}
