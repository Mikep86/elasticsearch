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
    Map<String, VectorAnchors> vectorAnchors
) {

    /**
     * Two reference scores of a dense vector field, which the [linear] multi_match type maps to 0 and 1.
     *
     * @param random the mean score of sampled documents against random documents
     * @param positive the mean score of sampled documents against their nearest neighbors
     */
    public record VectorAnchors(double random, double positive) {}

    public BayesianBM25ShardParameters {
        segmentNames = Set.copyOf(segmentNames);
        byField = Map.copyOf(byField);
        vectorAnchors = Map.copyOf(vectorAnchors);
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

    /**
     * The idf mass of the reference query that a text field's calibration is defined by, recovered from the field's estimated
     * {@code alpha}, in the field similarity's score units.
     */
    public static double textReferenceMass(double alpha) {
        return BayesianBM25ShardEstimator.textReferenceMass(alpha);
    }

    /**
     * The largest score a typical token of a text field contributes, recovered from the field's estimated {@code alpha}, in the field
     * similarity's score units.
     */
    public static double textTokenMass(double alpha) {
        return BayesianBM25ShardEstimator.textTokenMass(alpha);
    }
}
