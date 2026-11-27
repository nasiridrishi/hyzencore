package com.hyzensmp.core.module.chatfilter;

import java.time.Instant;

/** One row of {@code hyzen_chat_warnings}. A non-null {@code muteId} is the mute it was used up by. */
record Warning(long id, String source, String word, String content, Instant issuedAt, Long muteId) {
}
