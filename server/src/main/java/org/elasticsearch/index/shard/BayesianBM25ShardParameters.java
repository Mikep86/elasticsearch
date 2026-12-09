/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.index.shard;

import org.apache.lucene.search.BayesianScoreEstimator;
import org.elasticsearch.core.Nullable;

import java.util.Map;
import java.util.Set;

/**
 * Bayesian BM25 parameters estimated for the full-text fields of a shard, and the merged segments they were computed from. Also holds
 * the sigmoid calibration of semantic fields' vector scores and the anchors of their dense vector scores, both keyed by the name of the
 * dense vector field that holds their embeddings.
 */
public record BayesianBM25ShardParameters(
    Set<String> segmentNames,
    Map<String, BayesianScoreEstimator.Parameters> byField,
    Map<String, VectorAnchors> vectorAnchors,
    Map<String, VectorMoments> vectorMoments
) {

    /**
     * Two reference scores of a dense vector field, which the [linear] multi_match type maps to 0 and 1.
     *
     * @param random the mean score of sampled documents against random documents
     * @param positive the mean score of sampled documents against their nearest neighbors
     */
    public record VectorAnchors(double random, double positive) {}

    /**
     * Moments of all live vectors of a dense vector field on the shard, from which a query's typical score against the shard's
     * documents follows without scoring them.
     *
     * @param mean the mean vector
     * @param normalizedMean the mean of the unit-length vectors
     * @param meanSquaredNorm the mean squared norm of the vectors
     * @param count the number of vectors
     */
    public record VectorMoments(float[] mean, float[] normalizedMean, double meanSquaredNorm, long count) {}

    public BayesianBM25ShardParameters {
        segmentNames = Set.copyOf(segmentNames);
        byField = Map.copyOf(byField);
        vectorAnchors = Map.copyOf(vectorAnchors);
        vectorMoments = Map.copyOf(vectorMoments);
    }

    /** Returns the parameters estimated for the field, or {@code null} if there are none. */
    @Nullable
    public BayesianScoreEstimator.Parameters get(String field) {
        return byField.get(field);
    }

    /** Returns the anchors estimated for the dense vector field, or {@code null} if there are none. */
    @Nullable
    public VectorAnchors anchors(String field) {
        return vectorAnchors.get(field);
    }

    /** Returns the moments of the dense vector field's vectors, or {@code null} if there are none. */
    @Nullable
    public VectorMoments moments(String field) {
        return vectorMoments.get(field);
    }
}
