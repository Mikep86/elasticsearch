/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.rank.linear;

import org.elasticsearch.action.ActionRequestValidationException;
import org.elasticsearch.action.ResolvedIndices;
import org.elasticsearch.index.query.MultiMatchQueryBuilder;
import org.elasticsearch.index.query.QueryBuilder;
import org.elasticsearch.index.query.QueryRewriteContext;
import org.elasticsearch.index.search.QueryParserHelper;
import org.elasticsearch.search.builder.SearchSourceBuilder;
import org.elasticsearch.search.builder.SubSearchSourceBuilder;
import org.elasticsearch.search.retriever.RetrieverBuilder;
import org.elasticsearch.search.sort.ScoreSortBuilder;
import org.elasticsearch.search.sort.SortBuilder;
import org.elasticsearch.search.vectors.FusedLinearQueryBuilder;
import org.elasticsearch.xcontent.ToXContent;
import org.elasticsearch.xcontent.XContentBuilder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.elasticsearch.action.ValidateActions.addValidationError;

/**
 * The linear retriever's multi-field query format with the [fused] normalizer. Instead of searching the lexical and semantic fields
 * separately and combining the result lists, it runs one search with a [linear] multi_match query over the fields. Each shard gives
 * every document in its window, its lexical top documents plus each semantic field's kNN hits, both a lexical and a vector score, and
 * the vector scores are normalized across shards in a DFS phase.
 */
public final class FusedLinearRetrieverBuilder extends RetrieverBuilder {

    private final List<String> fields;
    private final String query;

    static FusedLinearRetrieverBuilder from(List<String> fields, String query, LinearRetrieverBuilder parsed) {
        if (query == null) {
            throw new IllegalArgumentException(
                "["
                    + LinearRetrieverBuilder.NAME
                    + "] the ["
                    + FusedScoreNormalizer.NAME
                    + "] normalizer requires ["
                    + LinearRetrieverBuilder.QUERY_FIELD.getPreferredName()
                    + "]"
            );
        }
        FusedLinearRetrieverBuilder fused = new FusedLinearRetrieverBuilder(fields, query);
        fused.preFilterQueryBuilders = new ArrayList<>(parsed.getPreFilterQueryBuilders());
        fused.minScore = parsed.minScore();
        fused.retrieverName = parsed.retrieverName();
        return fused;
    }

    FusedLinearRetrieverBuilder(List<String> fields, String query) {
        this.fields = fields == null ? null : List.copyOf(fields);
        this.query = Objects.requireNonNull(query);
    }

    private FusedLinearRetrieverBuilder copy(List<QueryBuilder> preFilters) {
        FusedLinearRetrieverBuilder copy = new FusedLinearRetrieverBuilder(fields, query);
        copy.preFilterQueryBuilders = preFilters;
        copy.minScore = minScore;
        copy.retrieverName = retrieverName;
        return copy;
    }

    @Override
    public RetrieverBuilder rewrite(QueryRewriteContext ctx) throws IOException {
        ResolvedIndices resolvedIndices = ctx.getResolvedIndices();
        if (resolvedIndices != null && resolvedIndices.getRemoteClusterIndices().isEmpty() == false) {
            throw new IllegalArgumentException(
                "["
                    + LinearRetrieverBuilder.NAME
                    + "] cannot specify ["
                    + LinearRetrieverBuilder.QUERY_FIELD.getPreferredName()
                    + "] when querying remote indices"
            );
        }
        if (ctx.getMinTransportVersion() != null && ctx.getMinTransportVersion().supports(FusedLinearQueryBuilder.FUSED_LINEAR) == false) {
            throw new IllegalArgumentException(
                "["
                    + LinearRetrieverBuilder.NAME
                    + "] the ["
                    + FusedScoreNormalizer.NAME
                    + "] normalizer is not supported until all nodes in the cluster are upgraded"
            );
        }
        List<QueryBuilder> rewrittenFilters = rewritePreFilters(ctx);
        return rewrittenFilters == preFilterQueryBuilders ? this : copy(rewrittenFilters);
    }

    /** The search's top-level query: the [linear] multi_match query over the fields, wrapped so that it fuses each shard's window. */
    @Override
    public QueryBuilder topDocsQuery() {
        MultiMatchQueryBuilder multiMatch = new MultiMatchQueryBuilder(query).type(MultiMatchQueryBuilder.Type.LINEAR);
        if (fields != null) {
            Map<String, Float> fieldsAndWeights = QueryParserHelper.parseFieldsAndWeights(fields);
            for (Map.Entry<String, Float> entry : fieldsAndWeights.entrySet()) {
                if (entry.getValue() < 0) {
                    throw new IllegalArgumentException("[" + LinearRetrieverBuilder.NAME + "] per-field weights must be non-negative");
                }
            }
            multiMatch.fields(fieldsAndWeights);
        }
        return new FusedLinearQueryBuilder(multiMatch, preFilterQueryBuilders).queryName(retrieverName);
    }

    @Override
    public void extractToSearchSourceBuilder(SearchSourceBuilder searchSourceBuilder, boolean compoundUsed) {
        searchSourceBuilder.subSearches().add(new SubSearchSourceBuilder(topDocsQuery()));
        if (minScore != null) {
            searchSourceBuilder.minScore(minScore);
        }
    }

    @Override
    public ActionRequestValidationException validate(
        SearchSourceBuilder source,
        ActionRequestValidationException validationException,
        boolean isScroll,
        boolean allowPartialSearchResults
    ) {
        String prefix = "[" + LinearRetrieverBuilder.NAME + "] the [" + FusedScoreNormalizer.NAME + "] normalizer does not support ";
        if (isScroll) {
            validationException = addValidationError(prefix + "[scroll]", validationException);
        }
        if (source.searchAfter() != null) {
            validationException = addValidationError(prefix + "[search_after]", validationException);
        }
        if (source.collapse() != null) {
            validationException = addValidationError(prefix + "[collapse]", validationException);
        }
        if (source.sorts() != null) {
            for (SortBuilder<?> sort : source.sorts()) {
                if (sort instanceof ScoreSortBuilder == false) {
                    validationException = addValidationError(prefix + "sorting by anything but [_score]", validationException);
                    break;
                }
            }
        }
        return validationException;
    }

    @Override
    public String getName() {
        return LinearRetrieverBuilder.NAME;
    }

    @Override
    protected void doToXContent(XContentBuilder builder, ToXContent.Params params) throws IOException {
        if (fields != null) {
            builder.field(LinearRetrieverBuilder.FIELDS_FIELD.getPreferredName(), fields);
        }
        builder.field(LinearRetrieverBuilder.QUERY_FIELD.getPreferredName(), query);
        builder.field(LinearRetrieverBuilder.NORMALIZER_FIELD.getPreferredName(), FusedScoreNormalizer.NAME);
    }

    @Override
    protected boolean doEquals(Object o) {
        FusedLinearRetrieverBuilder that = (FusedLinearRetrieverBuilder) o;
        return Objects.equals(fields, that.fields) && query.equals(that.query) && Objects.equals(retrieverName, that.retrieverName);
    }

    @Override
    protected int doHashCode() {
        return Objects.hash(fields, query, retrieverName);
    }
}
