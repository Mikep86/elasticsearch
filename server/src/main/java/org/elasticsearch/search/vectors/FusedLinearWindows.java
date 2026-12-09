/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.search.vectors;

import org.apache.lucene.search.ScoreDoc;
import org.elasticsearch.core.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Per shard request state of a fused [linear] query: its semantic clauses, in the order its {@link FusedLinearQueryBuilder} built them,
 * and the normalized window scores the coordinator sent for them, if any. Query builders are shared by every shard of a request, so the
 * state lives in the shard's search execution context.
 */
public final class FusedLinearWindows {

    @Nullable
    private final List<ScoreDoc[]> scores;
    private final List<FusedSemanticClause> clauses = new ArrayList<>();
    private boolean building;

    /**
     * @param scores the normalized window scores of each semantic clause, or {@code null} before the coordinator sent any, as in the DFS
     *               phase
     */
    public FusedLinearWindows(@Nullable List<ScoreDoc[]> scores) {
        this.scores = scores;
    }

    /** Whether a {@link FusedLinearQueryBuilder} is building its inner query, so that its semantic clauses become fused clauses. */
    public boolean building() {
        return building;
    }

    public void building(boolean building) {
        this.building = building;
    }

    /** Registers a semantic clause and returns its index. */
    public int register(FusedSemanticClause clause) {
        clauses.add(clause);
        return clauses.size() - 1;
    }

    /** The registered semantic clauses, in registration order. */
    public List<FusedSemanticClause> clauses() {
        return clauses;
    }

    /** The normalized window scores of the semantic clause with the given index, or {@code null} if there are none. */
    @Nullable
    ScoreDoc[] scores(int index) {
        return scores == null || index >= scores.size() ? null : scores.get(index);
    }
}
