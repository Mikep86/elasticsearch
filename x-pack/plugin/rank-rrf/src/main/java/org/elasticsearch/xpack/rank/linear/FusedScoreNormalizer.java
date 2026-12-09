/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.rank.linear;

import org.apache.lucene.search.ScoreDoc;
import org.elasticsearch.features.NodeFeature;

/**
 * Selects the fused execution of the linear retriever's multi-field query format: one search whose [linear] multi_match query gives every
 * document in each shard's window both a lexical and a vector score, see {@link FusedLinearRetrieverBuilder}. It never normalizes result
 * lists itself.
 */
public final class FusedScoreNormalizer extends ScoreNormalizer {

    public static final NodeFeature LINEAR_RETRIEVER_FUSED_NORMALIZER = new NodeFeature("linear_retriever.fused_normalizer");

    public static final FusedScoreNormalizer INSTANCE = new FusedScoreNormalizer();

    public static final String NAME = "fused";

    private FusedScoreNormalizer() {}

    @Override
    public String getName() {
        return NAME;
    }

    @Override
    public ScoreDoc[] normalizeScores(ScoreDoc[] docs) {
        throw new IllegalStateException("the [" + NAME + "] normalizer does not normalize result lists");
    }
}
