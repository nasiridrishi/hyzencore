package com.hyzensmp.core.storage;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;

/**
 * Relational access for features that need queries or multi-row atomicity, neither of which the
 * document-shaped {@link Storage} can express. Homes, TPA and spawn stay on {@code Storage}; the
 * auction house and the money it moves need this.
 *
 * <p>The auction house's buy path is the reason this exists: one purchase touches the buyer's
 * balance, the seller's balance, the listing and the mailbox, and either all four move or none do.
 *
 * <p>Work runs on the async pool. Callers that touch world state afterwards must hop back onto the
 * correct region or entity scheduler themselves.
 */
public interface Database {

    /** Run a read with autocommit on. Use {@link #transaction} if anything writes. */
    <T> CompletableFuture<T> read(SqlFunction<Connection, T> work);

    /** Run work in one transaction: committed if it returns, rolled back if it throws. */
    <T> CompletableFuture<T> transaction(SqlFunction<Connection, T> work);

    /** As {@link #transaction}, but on the calling thread. Only for short statements: it blocks. */
    <T> T blocking(SqlFunction<Connection, T> work) throws SQLException;

    CompletableFuture<Void> close();
}
