package com.hyzensmp.core.module.social;

import com.hyzensmp.core.storage.Database;
import com.hyzensmp.core.storage.SqlFunction;

import java.sql.Connection;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/** One transaction at a time, each with its memory update before the next starts, so memory follows commit order. */
final class SerialWrites {

    private final Database database;
    private CompletableFuture<?> tail = CompletableFuture.completedFuture(null);

    SerialWrites(Database database) {
        this.database = database;
    }

    synchronized <T, R> CompletableFuture<R> submit(SqlFunction<Connection, T> work, Function<T, R> apply) {
        CompletableFuture<R> next = tail.handle((ignored, error) -> null)
                .thenCompose(ignored -> database.transaction(work))
                .thenApply(apply);
        tail = next;
        return next;
    }

    <T> CompletableFuture<T> submit(SqlFunction<Connection, T> work) {
        return submit(work, Function.identity());
    }
}
