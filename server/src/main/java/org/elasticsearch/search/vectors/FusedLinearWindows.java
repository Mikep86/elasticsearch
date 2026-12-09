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
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.elasticsearch.core.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Per shard request state of a fused [linear] query: its semantic clauses, in the order its {@link FusedLinearQueryBuilder} built them,
 * the normalized kNN hit scores the coordinator sent for them, if any, and the shard's lexical window. Query builders are shared by every
 * shard of a request, so the state lives in the shard's search execution context.
 * <p>
 * The window is picked on first use, when the query is rewritten, so that it ranks text with the same term statistics as the search.
 */
public final class FusedLinearWindows {

    @Nullable
    private final List<ScoreDoc[]> hitScores;
    @Nullable
    private final float[] maxima;
    private final List<FusedSemanticClause> clauses = new ArrayList<>();
    private boolean building;

    @Nullable
    private Query root;
    private int windowSize = 1;
    private boolean completing;
    @Nullable
    private List<ScoreDoc[]> scores;

    /**
     * @param hitScores the normalized kNN hit scores of each semantic clause, or {@code null} before the coordinator sent any, as in the
     *                  DFS phase
     * @param maxima    each semantic clause's highest offset score over all shards, which normalizes the window's other documents
     */
    public FusedLinearWindows(@Nullable List<ScoreDoc[]> hitScores, @Nullable float[] maxima) {
        this.hitScores = hitScores;
        this.maxima = maxima;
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

    /** Sets the search's final query, whose top {@code windowSize} documents without vector scores form the lexical window. */
    public void window(Query root, int windowSize) {
        this.root = root;
        this.windowSize = Math.max(windowSize, 1);
    }

    public int windowSize() {
        return windowSize;
    }

    /**
     * The normalized scores of the semantic clause with the given index, for its kNN hits and the lexical window, or {@code null} if there
     * are none. Picks the window on the first call.
     */
    @Nullable
    ScoreDoc[] scores(int index, IndexSearcher searcher) throws IOException {
        if (hitScores == null || completing) {
            return null;
        }
        if (scores == null) {
            completing = true;
            try {
                scores = complete(searcher);
            } finally {
                completing = false;
            }
        }
        return index >= scores.size() ? null : scores.get(index);
    }

    private List<ScoreDoc[]> complete(IndexSearcher searcher) throws IOException {
        if (root == null) {
            return hitScores;
        }
        // While completing, the semantic clauses match nothing, so this is the whole query's lexical top
        ScoreDoc[] window = searcher.search(root, windowSize).scoreDocs;
        List<ScoreDoc[]> completed = new ArrayList<>(hitScores.size());
        for (int i = 0; i < hitScores.size(); i++) {
            ScoreDoc[] hits = hitScores.get(i);
            if (i >= clauses.size()) {
                completed.add(hits);
                continue;
            }
            int[] hitDocs = Arrays.stream(hits).mapToInt(doc -> doc.doc).toArray();
            int[] missing = Arrays.stream(window)
                .mapToInt(doc -> doc.doc)
                .filter(doc -> Arrays.binarySearch(hitDocs, doc) < 0)
                .sorted()
                .distinct()
                .toArray();
            if (missing.length == 0) {
                completed.add(hits);
                continue;
            }
            float max = maxima == null || i >= maxima.length ? 0f : maxima[i];
            ScoreDoc[] filled = exactScores(searcher, clauses.get(i), missing);
            for (ScoreDoc doc : filled) {
                doc.score = max > 0 ? Math.min(doc.score / max, 1f) : 0f;
            }
            ScoreDoc[] merged = Arrays.copyOf(hits, hits.length + filled.length);
            System.arraycopy(filled, 0, merged, hits.length, filled.length);
            Arrays.sort(merged, Comparator.comparingInt(doc -> doc.doc));
            completed.add(merged);
        }
        return completed;
    }

    /**
     * The exact vector scores of the given documents, sorted by doc id, minus the query's typical score and floored at 0, in doc id
     * order. Documents without a vector are left out.
     */
    private static ScoreDoc[] exactScores(IndexSearcher searcher, FusedSemanticClause clause, int[] sortedDocs) throws IOException {
        if (sortedDocs.length == 0) {
            return new ScoreDoc[0];
        }
        ScoreDoc[] docs = Arrays.stream(sortedDocs).mapToObj(doc -> new ScoreDoc(doc, 0f)).toArray(ScoreDoc[]::new);
        Query exact = new BooleanQuery.Builder().add(clause.exactQuery(), BooleanClause.Occur.MUST)
            .add(new KnnScoreDocQuery(docs, searcher.getIndexReader()), BooleanClause.Occur.FILTER)
            .build();
        ScoreDoc[] scored = searcher.search(exact, sortedDocs.length).scoreDocs;
        for (ScoreDoc doc : scored) {
            doc.score = Math.max(doc.score - clause.typicalScore(), 0f);
        }
        Arrays.sort(scored, Comparator.comparingInt(doc -> doc.doc));
        return scored;
    }
}
