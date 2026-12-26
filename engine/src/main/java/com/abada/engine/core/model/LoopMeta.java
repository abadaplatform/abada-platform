package com.abada.engine.core.model;

import java.io.Serializable;
import java.util.List;

/**
 * Bound of a loop whose back-edges enter {@code headerId}: the header may be
 * entered at most {@code maxIterations} times per pass of the loop. When a
 * back-edge would exceed it, the token goes to {@code onExhausted}, or an
 * incident is opened when no route is declared. Each back-edge that enters it
 * first removes the {@code clear} variables, so the pass starts without them.
 */
public record LoopMeta(String headerId, int maxIterations, String onExhausted, List<String> clear)
        implements Serializable {
    public static final int MIN_ITERATIONS = 1;
    public static final int MAX_ITERATIONS = 1000;

    public LoopMeta {
        clear = List.copyOf(clear);
    }
}
