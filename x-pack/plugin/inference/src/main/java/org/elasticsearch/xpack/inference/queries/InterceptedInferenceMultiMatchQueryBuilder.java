/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.queries;

import org.apache.lucene.search.BayesianScoreEstimator;
import org.apache.lucene.search.BayesianScoreQuery;
import org.apache.lucene.search.BoostQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.join.ScoreMode;
import org.elasticsearch.TransportVersion;
import org.elasticsearch.action.support.PlainActionFuture;
import org.elasticsearch.common.io.stream.StreamInput;
import org.elasticsearch.common.io.stream.StreamOutput;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.index.mapper.vectors.DenseVectorFieldMapper.DenseVectorFieldType;
import org.elasticsearch.index.query.BoolQueryBuilder;
import org.elasticsearch.index.query.DisMaxQueryBuilder;
import org.elasticsearch.index.query.MultiMatchQueryBuilder;
import org.elasticsearch.index.query.NestedQueryBuilder;
import org.elasticsearch.index.query.QueryBuilder;
import org.elasticsearch.index.query.QueryRewriteContext;
import org.elasticsearch.index.query.QueryShardException;
import org.elasticsearch.index.query.SearchExecutionContext;
import org.elasticsearch.index.shard.BayesianBM25ShardParameters;
import org.elasticsearch.inference.InferenceResults;
import org.elasticsearch.inference.InferenceStringGroup;
import org.elasticsearch.search.internal.MaxClauseCountQueryVisitor;
import org.elasticsearch.search.vectors.ExactKnnQueryBuilder;
import org.elasticsearch.search.vectors.FusedLinearWindows;
import org.elasticsearch.search.vectors.FusedSemanticClause;
import org.elasticsearch.search.vectors.KnnVectorQueryBuilder;
import org.elasticsearch.xpack.inference.mapper.SemanticTextField;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Intercepts {@code multi_match} queries so that {@code semantic_text} fields are queried with a {@link SemanticQueryBuilder}.
 * Only the {@code best_fields}, {@code most_fields}, {@code bayesian} and {@code linear} types can be combined with semantic queries.
 */
public class InterceptedInferenceMultiMatchQueryBuilder extends InterceptedInferenceQueryBuilder<MultiMatchQueryBuilder> {
    public static final String NAME = "intercepted_inference_multi_match";

    // Intentionally shares the transport version added for the bayesian multi_match type: only one new transport version is supported per
    // branch, and both changes ship together.
    private static final TransportVersion MULTI_MATCH_QUERY_INTERCEPTION = TransportVersion.fromName("multi_match_bayesian_type");

    /**
     * The semantic clauses of a [bayesian] or [linear] query by field, which are fused with the lexical fields in {@link #doToQuery}.
     * Only set while rewriting on a data node, so it is never serialized.
     */
    @Nullable
    private final Map<String, QueryBuilder> semanticQueries;

    public InterceptedInferenceMultiMatchQueryBuilder(MultiMatchQueryBuilder originalQuery) {
        super(originalQuery);
        this.semanticQueries = null;
    }

    public InterceptedInferenceMultiMatchQueryBuilder(
        MultiMatchQueryBuilder originalQuery,
        Map<FullyQualifiedInferenceId, InferenceResults> inferenceResultsMap
    ) {
        super(originalQuery, inferenceResultsMap);
        this.semanticQueries = null;
    }

    public InterceptedInferenceMultiMatchQueryBuilder(StreamInput in) throws IOException {
        super(in);
        this.semanticQueries = null;
    }

    private InterceptedInferenceMultiMatchQueryBuilder(
        InterceptedInferenceMultiMatchQueryBuilder other,
        Map<FullyQualifiedInferenceId, InferenceResults> inferenceResultsMap,
        PlainActionFuture<InferenceQueryUtils.InferenceInfo> inferenceInfoFuture,
        boolean interceptedCcsRequest
    ) {
        super(other, inferenceResultsMap, inferenceInfoFuture, interceptedCcsRequest);
        this.semanticQueries = null;
    }

    private InterceptedInferenceMultiMatchQueryBuilder(
        InterceptedInferenceMultiMatchQueryBuilder other,
        Map<String, QueryBuilder> semanticQueries
    ) {
        super(other, other.inferenceResultsMap, other.inferenceInfoFuture, other.interceptedCcsRequest);
        this.semanticQueries = semanticQueries;
    }

    @Override
    protected Map<String, Float> getFields() {
        return originalQuery.fields();
    }

    @Override
    protected InferenceStringGroup getInput() {
        return new InferenceStringGroup(originalQuery.value().toString());
    }

    @Override
    protected QueryBuilder doRewriteBwC(QueryRewriteContext queryRewriteContext) {
        // Nodes that don't know this query type can't deserialize it, so fall back to the original query
        if (queryRewriteContext.getMinTransportVersion().supports(MULTI_MATCH_QUERY_INTERCEPTION) == false) {
            return originalQuery;
        }
        return this;
    }

    @Override
    protected void postInferenceCoordinatorNodeValidate(InferenceQueryUtils.InferenceInfo inferenceInfo) {
        if (inferenceInfo.inferenceFieldCount() > 0) {
            validateTypeSupportsInferenceFields();
        }
    }

    @Override
    protected InterceptedInferenceQueryBuilder<MultiMatchQueryBuilder> copy(
        Map<FullyQualifiedInferenceId, InferenceResults> inferenceResultsMap,
        PlainActionFuture<InferenceQueryUtils.InferenceInfo> inferenceInfoFuture,
        boolean interceptedCcsRequest
    ) {
        return new InterceptedInferenceMultiMatchQueryBuilder(this, inferenceResultsMap, inferenceInfoFuture, interceptedCcsRequest);
    }

    @Override
    protected QueryBuilder queryFields(
        Map<String, Float> inferenceFields,
        Map<String, Float> nonInferenceFields,
        QueryRewriteContext indexMetadataContext
    ) {
        if (inferenceFields.isEmpty()) {
            return originalQuery;
        }
        // Data node safety net: a wildcard can resolve to inference fields only in some indices
        validateTypeSupportsInferenceFields();

        if (isFused(originalQuery.type())) {
            // The semantic clauses are fused with the lexical fields in doToQuery, once doRewriteIntercepted has rewritten them
            return this;
        }

        List<QueryBuilder> clauses = new ArrayList<>();
        String queryText = originalQuery.value().toString();
        for (Map.Entry<String, Float> entry : inferenceFields.entrySet()) {
            clauses.add(new SemanticQueryBuilder(entry.getKey(), queryText, null, inferenceResultsMap).boost(entry.getValue()));
        }
        if (nonInferenceFields.isEmpty() == false) {
            clauses.add(lexicalQuery(nonInferenceFields));
        }

        QueryBuilder rewritten;
        if (clauses.size() == 1) {
            rewritten = clauses.getFirst();
        } else {
            rewritten = combine(clauses);
        }
        return rewritten.boost(originalQuery.boost()).queryName(originalQuery.queryName());
    }

    @Override
    protected QueryBuilder doRewriteIntercepted(QueryRewriteContext queryRewriteContext) throws IOException {
        if (isFused(originalQuery.type()) == false || queryRewriteContext.convertToSearchExecutionContext() == null) {
            return this;
        }

        // Rewrite the semantic clauses down to nested kNN queries, one rewrite round per call, until they stop changing
        String queryText = originalQuery.value().toString();
        Map<String, QueryBuilder> rewrittenQueries = new LinkedHashMap<>();
        boolean changed = semanticQueries == null;
        for (String field : getQueryFields(queryRewriteContext).inferenceFields().keySet()) {
            QueryBuilder clause = semanticQueries == null
                ? new SemanticQueryBuilder(field, queryText, null, inferenceResultsMap)
                : semanticQueries.get(field);
            QueryBuilder rewrittenClause = clause.rewrite(queryRewriteContext);
            changed |= rewrittenClause != clause;
            rewrittenQueries.put(field, rewrittenClause);
        }
        if (changed == false) {
            return this;
        }
        return new InterceptedInferenceMultiMatchQueryBuilder(this, rewrittenQueries).boost(originalQuery.boost())
            .queryName(originalQuery.queryName());
    }

    @Override
    public Query doToQuery(SearchExecutionContext context, MaxClauseCountQueryVisitor queryVisitor) throws IOException {
        if (semanticQueries == null) {
            // TODO: Should semanticQueries ever be null here?
            return super.doToQuery(context, queryVisitor);
        }

        Map<String, Float> inferenceFields = getQueryFields(context).inferenceFields();
        BayesianBM25ShardParameters shardParameters = context.getBayesianBM25Parameters();
        FusedLinearWindows fusedLinearWindows = context.fusedLinearWindows();
        boolean fusedWindow = originalQuery.type() == MultiMatchQueryBuilder.Type.LINEAR
            && fusedLinearWindows != null
            && fusedLinearWindows.building();
        Map<Query, Float> semanticClauses = new LinkedHashMap<>();
        for (Map.Entry<String, QueryBuilder> entry : semanticQueries.entrySet()) {
            String field = entry.getKey();
            Query query = entry.getValue().toQuery(context, queryVisitor);
            Query clause = fusedWindow
                ? fusedSemanticClause(context, field, entry.getValue(), query, shardParameters, fusedLinearWindows)
                : semanticClause(context, field, query, shardParameters);
            semanticClauses.put(clause, inferenceFields.get(field));
        }
        return originalQuery.toFusedQuery(context, queryVisitor, semanticQueries.keySet(), semanticClauses);
    }

    /**
     * A semantic field's fusion clause: a calibrated probability for [bayesian], and for [linear] the vector score normalized by the
     * field's anchors, so that one step from a random document's score to a typical nearest neighbor's is worth 1. The anchors' offset
     * is left out: it only shifts the score of every document the vector clause matches.
     */
    private Query semanticClause(
        SearchExecutionContext context,
        String field,
        Query query,
        @Nullable BayesianBM25ShardParameters shardParameters
    ) {
        String embeddingsField = SemanticTextField.getEmbeddingsFieldName(field);
        String type = originalQuery.type().parseField().getPreferredName();
        return switch (originalQuery.type()) {
            case BAYESIAN -> {
                BayesianScoreEstimator.Parameters parameters = shardParameters == null ? null : shardParameters.get(embeddingsField);
                if (parameters == null) {
                    throw new QueryShardException(
                        context,
                        "[multi_match] type ["
                            + type
                            + "] has no vector calibration parameters for field ["
                            + field
                            + "] on this shard; they are estimated for float dense and sparse embeddings, after the first merge"
                    );
                }
                yield new BayesianScoreQuery(query, parameters.alpha(), parameters.beta());
            }
            case LINEAR -> {
                BayesianBM25ShardParameters.VectorAnchors anchors = shardParameters == null
                    ? null
                    : shardParameters.anchors(embeddingsField);
                if (anchors == null) {
                    throw new QueryShardException(
                        context,
                        "[multi_match] type ["
                            + type
                            + "] has no vector anchors for field ["
                            + field
                            + "] on this shard; they are estimated for float dense embeddings only, after the first merge, "
                            + "so sparse semantic_text fields are not supported"
                    );
                }
                yield new BoostQuery(query, (float) (1 / (anchors.positive() - anchors.random())));
            }
            case BEST_FIELDS, MOST_FIELDS, CROSS_FIELDS, PHRASE, PHRASE_PREFIX, BOOL_PREFIX -> throw new IllegalStateException(
                "[" + type + "] queries are not fused"
            );
        };
    }

    /**
     * A semantic field's clause in a fused [linear] window: its kNN query, an exact query that scores any document with the same
     * fidelity, and the query's typical score against the shard's documents, from the field's vector moments.
     */
    private Query fusedSemanticClause(
        SearchExecutionContext context,
        String field,
        QueryBuilder semanticQuery,
        Query knnQuery,
        @Nullable BayesianBM25ShardParameters shardParameters,
        FusedLinearWindows windows
    ) throws IOException {
        if (semanticQuery instanceof NestedQueryBuilder nested && nested.query() instanceof KnnVectorQueryBuilder knn) {
            String embeddingsField = SemanticTextField.getEmbeddingsFieldName(field);
            BayesianBM25ShardParameters.VectorMoments moments = shardParameters == null ? null : shardParameters.moments(embeddingsField);
            if (moments == null || context.getFieldType(embeddingsField) instanceof DenseVectorFieldType == false) {
                throw new QueryShardException(
                    context,
                    "the [fused] normalizer has no vector moments for field ["
                        + field
                        + "] on this shard; they are estimated for float dense embeddings only, after the first merge"
                );
            }
            DenseVectorFieldType fieldType = (DenseVectorFieldType) context.getFieldType(embeddingsField);
            float typicalScore = FusedSemanticClause.typicalScore(fieldType.getSimilarity(), knn.queryVector().asFloatVector(), moments);
            QueryBuilder exact = new NestedQueryBuilder(
                nested.path(),
                new ExactKnnQueryBuilder(
                    knn.queryVector(),
                    knn.getFieldName(),
                    knn.getVectorSimilarity(),
                    knn.rescoreVectorBuilder() == null ? null : knn.rescoreVectorBuilder().oversample()
                ),
                ScoreMode.Max
            );
            // A scratch visitor: the exact query only scores documents the kNN query or the text already account for
            Query exactQuery = exact.toQuery(context, new MaxClauseCountQueryVisitor(Integer.MAX_VALUE));
            return FusedSemanticClause.register(knnQuery, exactQuery, typicalScore, windows);
        }
        // No embeddings indexed yet, so the clause matches nothing
        return knnQuery;
    }

    /** Whether the type fuses the semantic clauses with the lexical fields in {@link #doToQuery}. */
    private static boolean isFused(MultiMatchQueryBuilder.Type type) {
        return type == MultiMatchQueryBuilder.Type.BAYESIAN || type == MultiMatchQueryBuilder.Type.LINEAR;
    }

    @Override
    protected void doWriteTo(StreamOutput out) throws IOException {
        if (semanticQueries != null) {
            throw new IllegalStateException("semanticQueries should never be serialized");
        }

        super.doWriteTo(out);
    }

    @Override
    protected boolean doEquals(InterceptedInferenceQueryBuilder<MultiMatchQueryBuilder> other) {
        return super.doEquals(other)
            && Objects.equals(semanticQueries, ((InterceptedInferenceMultiMatchQueryBuilder) other).semanticQueries);
    }

    @Override
    protected int doHashCode() {
        return Objects.hash(super.doHashCode(), semanticQueries);
    }

    @Override
    protected boolean resolveWildcards() {
        return true;
    }

    @Override
    protected boolean useDefaultFields() {
        return true;
    }

    @Override
    public String getWriteableName() {
        return NAME;
    }

    private QueryBuilder combine(List<QueryBuilder> clauses) {
        return switch (originalQuery.type()) {
            case BEST_FIELDS -> {
                DisMaxQueryBuilder disMax = new DisMaxQueryBuilder();
                clauses.forEach(disMax::add);
                if (originalQuery.tieBreaker() != null) {
                    disMax.tieBreaker(originalQuery.tieBreaker());
                } else {
                    disMax.tieBreaker(MultiMatchQueryBuilder.Type.BEST_FIELDS.tieBreaker());
                }
                yield disMax;
            }
            case MOST_FIELDS -> {
                BoolQueryBuilder bool = new BoolQueryBuilder();
                clauses.forEach(bool::should);
                yield bool;
            }
            case CROSS_FIELDS, PHRASE, PHRASE_PREFIX, BOOL_PREFIX -> throw unsupportedTypeException();
            case BAYESIAN, LINEAR -> throw new IllegalStateException(
                "[" + originalQuery.type().parseField().getPreferredName() + "] queries are fused in doToQuery"
            );
        };
    }

    /**
     * Throws if the query's type can't be combined with semantic queries.
     */
    private void validateTypeSupportsInferenceFields() {
        switch (originalQuery.type()) {
            case BEST_FIELDS, MOST_FIELDS, BAYESIAN, LINEAR -> {
            }
            case CROSS_FIELDS, PHRASE, PHRASE_PREFIX, BOOL_PREFIX -> throw unsupportedTypeException();
        }
    }

    private IllegalArgumentException unsupportedTypeException() {
        return new IllegalArgumentException(
            "["
                + MultiMatchQueryBuilder.NAME
                + "] query type ["
                + originalQuery.type().parseField().getPreferredName()
                + "] is not supported when querying semantic_text fields. Supported types: [best_fields, most_fields, bayesian, linear]"
        );
    }

    /**
     * The original query restricted to the given fields, with every option except boost and query name preserved.
     */
    private MultiMatchQueryBuilder lexicalQuery(Map<String, Float> fields) {
        MultiMatchQueryBuilder lexical = new MultiMatchQueryBuilder(originalQuery.value()).fields(fields)
            .type(originalQuery.type())
            .operator(originalQuery.operator())
            .analyzer(originalQuery.analyzer())
            .slop(originalQuery.slop())
            .prefixLength(originalQuery.prefixLength())
            .maxExpansions(originalQuery.maxExpansions())
            .minimumShouldMatch(originalQuery.minimumShouldMatch())
            .fuzzyRewrite(originalQuery.fuzzyRewrite())
            .tieBreaker(originalQuery.tieBreaker())
            .lenient(originalQuery.lenient())
            .zeroTermsQuery(originalQuery.zeroTermsQuery())
            .autoGenerateSynonymsPhraseQuery(originalQuery.autoGenerateSynonymsPhraseQuery())
            .fuzzyTranspositions(originalQuery.fuzzyTranspositions());

        // fuzziness is null unless set explicitly, and its setter rejects null
        if (originalQuery.fuzziness() != null) {
            lexical.fuzziness(originalQuery.fuzziness());
        }
        return lexical;
    }
}
