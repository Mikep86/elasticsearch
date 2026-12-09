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
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.elasticsearch.TransportVersion;
import org.elasticsearch.common.io.stream.StreamInput;
import org.elasticsearch.common.io.stream.StreamOutput;
import org.elasticsearch.common.lucene.Lucene;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.index.query.AbstractQueryBuilder;
import org.elasticsearch.index.query.QueryBuilder;
import org.elasticsearch.index.query.QueryRewriteContext;
import org.elasticsearch.index.query.SearchExecutionContext;
import org.elasticsearch.search.internal.MaxClauseCountQueryVisitor;
import org.elasticsearch.xcontent.XContentBuilder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Wraps a [linear] multi_match query so that its semantic fields score each shard's whole window, the shard's lexical top documents plus
 * each semantic field's kNN hits, instead of only their kNN hits. Built by the linear retriever's [fused] normalizer, never parsed from a
 * request. It is the search's top-level query, which makes the search run a DFS phase: there each shard scores its window, the
 * coordinator normalizes the scores across shards, and sends each shard's normalized scores back in a copy of this builder.
 */
public class FusedLinearQueryBuilder extends AbstractQueryBuilder<FusedLinearQueryBuilder> {
    public static final String NAME = "fused_linear";

    // Shares the transport version added for the bayesian multi_match type: only one new transport version is supported per branch, and
    // both changes ship together.
    public static final TransportVersion FUSED_LINEAR = TransportVersion.fromName("multi_match_bayesian_type");

    private final QueryBuilder query;
    private final List<QueryBuilder> filters;
    @Nullable
    private final List<ScoreDoc[]> scores;
    @Nullable
    private final float[] maxima;

    /**
     * @param query the [linear] multi_match query, or what it rewrote to
     * @param filters queries every document must match, without scoring
     */
    public FusedLinearQueryBuilder(QueryBuilder query, List<QueryBuilder> filters) {
        this(query, filters, null, null);
    }

    private FusedLinearQueryBuilder(
        QueryBuilder query,
        List<QueryBuilder> filters,
        @Nullable List<ScoreDoc[]> scores,
        @Nullable float[] maxima
    ) {
        this.query = Objects.requireNonNull(query);
        this.filters = List.copyOf(filters);
        this.scores = scores == null ? null : List.copyOf(scores);
        this.maxima = maxima;
    }

    public FusedLinearQueryBuilder(StreamInput in) throws IOException {
        super(in);
        this.query = in.readNamedWriteable(QueryBuilder.class);
        this.filters = in.readNamedWriteableCollectionAsList(QueryBuilder.class);
        this.scores = in.readOptionalCollectionAsList(i -> i.readArray(Lucene::readScoreDoc, ScoreDoc[]::new));
        this.maxima = in.readOptionalFloatArray();
    }

    /**
     * A copy carrying one shard's normalized kNN hit scores, one array per semantic clause in the order the shard built them, and each
     * clause's highest offset score over all shards.
     */
    public FusedLinearQueryBuilder withScores(List<ScoreDoc[]> scores, float[] maxima) {
        return new FusedLinearQueryBuilder(query, filters, scores, maxima).boost(boost()).queryName(queryName());
    }

    @Override
    protected void doWriteTo(StreamOutput out) throws IOException {
        out.writeNamedWriteable(query);
        out.writeNamedWriteableCollection(filters);
        out.writeOptionalCollection(scores, (o, docs) -> o.writeArray(Lucene::writeScoreDoc, docs));
        out.writeOptionalFloatArray(maxima);
    }

    @Override
    protected void doXContent(XContentBuilder builder, Params params) throws IOException {
        builder.startObject(NAME);
        builder.field("query", query, params);
        if (filters.isEmpty() == false) {
            builder.startArray("filter");
            for (QueryBuilder filter : filters) {
                filter.toXContent(builder, params);
            }
            builder.endArray();
        }
        boostAndQueryNameToXContent(builder);
        builder.endObject();
    }

    @Override
    protected QueryBuilder doRewrite(QueryRewriteContext queryRewriteContext) throws IOException {
        QueryBuilder rewrittenQuery = query.rewrite(queryRewriteContext);
        boolean changed = rewrittenQuery != query;
        List<QueryBuilder> rewrittenFilters = new ArrayList<>(filters.size());
        for (QueryBuilder filter : filters) {
            QueryBuilder rewrittenFilter = filter.rewrite(queryRewriteContext);
            changed |= rewrittenFilter != filter;
            rewrittenFilters.add(rewrittenFilter);
        }
        if (changed == false) {
            return this;
        }
        return new FusedLinearQueryBuilder(rewrittenQuery, rewrittenFilters, scores, maxima).boost(boost()).queryName(queryName());
    }

    @Override
    protected Query doToQuery(SearchExecutionContext context, MaxClauseCountQueryVisitor visitor) throws IOException {
        if (context.fusedLinearWindows() != null) {
            throw new IllegalArgumentException("a search request supports only one fused [linear] query");
        }
        FusedLinearWindows windows = new FusedLinearWindows(scores, maxima);
        context.setFusedLinearWindows(windows);

        Query inner;
        boolean building = windows.building();
        windows.building(true);
        try {
            inner = query.toQuery(context, visitor);
        } finally {
            windows.building(building);
        }
        if (filters.isEmpty()) {
            return inner;
        }
        BooleanQuery.Builder builder = new BooleanQuery.Builder().add(inner, BooleanClause.Occur.MUST);
        for (QueryBuilder filter : filters) {
            builder.add(filter.toQuery(context, visitor), BooleanClause.Occur.FILTER);
        }
        return builder.build();
    }

    @Override
    protected boolean doEquals(FusedLinearQueryBuilder other) {
        return query.equals(other.query)
            && filters.equals(other.filters)
            && scoresEqual(scores, other.scores)
            && Arrays.equals(maxima, other.maxima);
    }

    private static boolean scoresEqual(@Nullable List<ScoreDoc[]> a, @Nullable List<ScoreDoc[]> b) {
        if (a == null || b == null) {
            return a == b;
        }
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            ScoreDoc[] x = a.get(i);
            ScoreDoc[] y = b.get(i);
            if (x.length != y.length) {
                return false;
            }
            for (int j = 0; j < x.length; j++) {
                if (x[j].doc != y[j].doc || Float.compare(x[j].score, y[j].score) != 0) {
                    return false;
                }
            }
        }
        return true;
    }

    @Override
    protected int doHashCode() {
        int hash = 31 * Objects.hash(query, filters) + Arrays.hashCode(maxima);
        if (scores != null) {
            for (ScoreDoc[] docs : scores) {
                hash = 31 * hash + Arrays.hashCode(Arrays.stream(docs).mapToInt(doc -> doc.doc).toArray());
            }
        }
        return hash;
    }

    @Override
    public String getWriteableName() {
        return NAME;
    }

    @Override
    public TransportVersion getMinimalSupportedVersion() {
        return FUSED_LINEAR;
    }
}
