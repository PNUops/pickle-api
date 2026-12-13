package kr.ac.pusan.pickle.common.web;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Keyset page envelope for append-heavy lists: no total count, only whether more rows
 * follow and the opaque cursor that resumes after the last returned row.
 */
public record CursorPageResponse<T>(
        List<T> content,
        int size,
        boolean hasNext,
        @Nullable String nextCursor) {
}
