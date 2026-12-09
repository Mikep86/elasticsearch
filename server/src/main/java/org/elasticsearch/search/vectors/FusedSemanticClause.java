/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.search.vectors;

import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.MatchNoDocsQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.Weight;
import org.elasticsearch.index.mapper.vectors.DenseVectorFieldMapper;
import org.elasticsearch.index.shard.BayesianBM25ShardParameters;

import java.io.IOException;

/**
 * A semantic field's clause in a fused [linear] query. It rewrites to the normalized window scores the coordinator sent for it, and to
 * no match without them, as in the DFS phase, where the shard collects its window. It carries what the DFS phase needs to score the
 * window: the approximate kNN query that finds the field's hits, the exact query that scores any document with the same fidelity, and
 * the query's typical score against the shard's documents, which is subtracted from every exact score.
 */
public final class FusedSemanticClause extends Query {

    private final Query knnQuery;
    private final Query exactQuery;
    private final float typicalScore;
    private final FusedLinearWindows windows;
    private final int index;

    private FusedSemanticClause(Query knnQuery, Query exactQuery, float typicalScore, FusedLinearWindows windows, int index) {
        this.knnQuery = knnQuery;
        this.exactQuery = exactQuery;
        this.typicalScore = typicalScore;
        this.windows = windows;
        this.index = index;
    }

    /** Builds a semantic clause and registers it with the shard request's fused query state. */
    public static FusedSemanticClause register(Query knnQuery, Query exactQuery, float typicalScore, FusedLinearWindows windows) {
        FusedSemanticClause clause = new FusedSemanticClause(knnQuery, exactQuery, typicalScore, windows, windows.clauses().size());
        windows.register(clause);
        return clause;
    }

    @Override
    public Query rewrite(IndexSearcher searcher) throws IOException {
        ScoreDoc[] scores = windows.scores(index, searcher);
        if (scores == null || scores.length == 0) {
            return new MatchNoDocsQuery("no fused [linear] window scores for this semantic field");
        }
        return new KnnScoreDocQuery(scores, searcher.getIndexReader());
    }

    public Query knnQuery() {
        return knnQuery;
    }

    public Query exactQuery() {
        return exactQuery;
    }

    public float typicalScore() {
        return typicalScore;
    }

    /**
     * The score a document with the shard's mean vector moments gets for the query vector: exactly the mean score over the shard's
     * vectors for [dot_product] and [cosine], whose scores are affine in the document vector, and the score at the mean squared
     * distance for [l2_norm] and at the mean inner product for [max_inner_product].
     */
    public static float typicalScore(
        DenseVectorFieldMapper.VectorSimilarity similarity,
        float[] queryVector,
        BayesianBM25ShardParameters.VectorMoments moments
    ) {
        return switch (similarity) {
            case DOT_PRODUCT -> (float) ((1 + dot(queryVector, moments.mean())) / 2);
            case COSINE -> {
                double norm = Math.sqrt(dot(queryVector, queryVector));
                yield (float) ((1 + (norm > 0 ? dot(queryVector, moments.normalizedMean()) / norm : 0)) / 2);
            }
            case L2_NORM -> {
                double squaredDistance = dot(queryVector, queryVector) - 2 * dot(queryVector, moments.mean()) + moments.meanSquaredNorm();
                yield (float) (1 / (1 + Math.max(squaredDistance, 0)));
            }
            case MAX_INNER_PRODUCT -> {
                double innerProduct = dot(queryVector, moments.mean());
                yield (float) (innerProduct < 0 ? 1 / (1 - innerProduct) : innerProduct + 1);
            }
        };
    }

    private static double dot(float[] a, float[] b) {
        double sum = 0;
        for (int i = 0; i < a.length; i++) {
            sum += (double) a[i] * b[i];
        }
        return sum;
    }

    @Override
    public Weight createWeight(IndexSearcher searcher, ScoreMode scoreMode, float boost) {
        throw new IllegalStateException("a fused semantic clause must be rewritten before it is executed");
    }

    @Override
    public void visit(QueryVisitor visitor) {
        knnQuery.visit(visitor.getSubVisitor(BooleanClause.Occur.MUST, this));
    }

    @Override
    public String toString(String field) {
        return "fused_semantic(" + knnQuery.toString(field) + ", typical=" + typicalScore + ")";
    }

    @Override
    public boolean equals(Object obj) {
        return this == obj;
    }

    @Override
    public int hashCode() {
        return System.identityHashCode(this);
    }
}
