package com.hyzensmp.core.storage;

import java.sql.SQLException;

/** A {@link java.util.function.Function} that may throw {@link SQLException}. */
@FunctionalInterface
public interface SqlFunction<I, O> {

    O apply(I input) throws SQLException;
}
