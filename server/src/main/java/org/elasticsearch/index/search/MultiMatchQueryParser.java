/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.index.search;

import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.index.Term;
import org.apache.lucene.index.TermStates;
import org.apache.lucene.search.BayesianScoreEstimator;
import org.apache.lucene.search.BayesianScoreQuery;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.BoostQuery;
import org.apache.lucene.search.CollectionStatistics;
import org.apache.lucene.search.DisjunctionMaxQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.LogOddsFusionQuery;
import org.apache.lucene.search.MatchNoDocsQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.search.SynonymQuery;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TermStatistics;
import org.apache.lucene.search.similarities.PerFieldSimilarityWrapper;
import org.apache.lucene.search.similarities.Similarity;
import org.apache.lucene.util.BytesRef;
import org.elasticsearch.common.lucene.search.Queries;
import org.elasticsearch.index.IndexSettings;
import org.elasticsearch.index.mapper.MappedFieldType;
import org.elasticsearch.index.mapper.TextFamilyFieldType;
import org.elasticsearch.index.query.AbstractQueryBuilder;
import org.elasticsearch.index.query.MultiMatchQueryBuilder;
import org.elasticsearch.index.query.QueryShardException;
import org.elasticsearch.index.query.SearchExecutionContext;
import org.elasticsearch.index.shard.BayesianBM25ShardParameters;
import org.elasticsearch.index.similarity.SimilarityService;
import org.elasticsearch.lucene.queries.BlendedTermQuery;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.elasticsearch.common.lucene.search.Queries.newLenientFieldQuery;

public class MultiMatchQueryParser extends MatchQueryParser {

    /** Confidence scaling exponent for the log-odds fusion of the [bayesian] type: the sqrt(n) law. */
    private static final float FUSION_ALPHA = 0.5f;

    private Float groupTieBreaker = null;

    public MultiMatchQueryParser(SearchExecutionContext context, QueryVisitor queryVisitor) {
        super(context, queryVisitor);
    }

    public void setTieBreaker(float tieBreaker) {
        this.groupTieBreaker = tieBreaker;
    }

    public Query parse(MultiMatchQueryBuilder.Type type, Map<String, Float> fieldNames, Object value, String minimumShouldMatch)
        throws IOException {
        return parse(type, fieldNames, value, minimumShouldMatch, Map.of());
    }

    /**
     * Parses the query, additionally fusing already-built clauses when {@code type} is [bayesian] or [linear].
     *
     * @param additionalClauses queries mapped to their field boost, used as extra fusion clauses. Only valid for the [bayesian] and
     *                          [linear] types. For [bayesian] each must score in (0, 1), as {@link LogOddsFusionQuery} requires; for
     *                          [linear] each must score non-negatively, already normalized like the text fields (see
     *                          {@link #buildLinearQuery}).
     */
    public Query parse(
        MultiMatchQueryBuilder.Type type,
        Map<String, Float> fieldNames,
        Object value,
        String minimumShouldMatch,
        Map<Query, Float> additionalClauses
    ) throws IOException {
        if (additionalClauses.isEmpty() == false
            && type != MultiMatchQueryBuilder.Type.BAYESIAN
            && type != MultiMatchQueryBuilder.Type.LINEAR) {
            throw new IllegalArgumentException(
                "additional clauses are only supported by the [bayesian] and [linear] types, got [" + type + "]"
            );
        }

        boolean hasMappedField = fieldNames.keySet().stream().anyMatch(k -> context.getFieldType(k) != null);
        if (hasMappedField == false && additionalClauses.isEmpty()) {
            // all query fields are unmapped
            Query query = Queries.newUnmappedFieldsQuery(fieldNames.keySet());
            query.visit(queryVisitor);
            return query;
        }

        if (type == MultiMatchQueryBuilder.Type.BAYESIAN) {
            return buildBayesianQuery(fieldNames, value, minimumShouldMatch, additionalClauses);
        }
        if (type == MultiMatchQueryBuilder.Type.LINEAR) {
            return buildLinearQuery(fieldNames, value, minimumShouldMatch, additionalClauses);
        }

        final float tieBreaker = groupTieBreaker == null ? type.tieBreaker() : groupTieBreaker;
        final List<Query> queries = switch (type) {
            case PHRASE, PHRASE_PREFIX, BEST_FIELDS, MOST_FIELDS, BOOL_PREFIX -> buildFieldQueries(
                type,
                fieldNames,
                value,
                minimumShouldMatch
            );
            case CROSS_FIELDS -> buildCrossFieldQuery(fieldNames, value, minimumShouldMatch, tieBreaker);
            case BAYESIAN -> throw new IllegalStateException("[bayesian] is built by buildBayesianQuery");
            case LINEAR -> throw new IllegalStateException("[linear] is built by buildLinearQuery");
        };
        return combineGrouped(queries, tieBreaker);
    }

    private Query combineGrouped(List<Query> groupQuery, float tieBreaker) {
        if (groupQuery.isEmpty()) {
            return zeroTermsQuery.asQuery();
        }
        if (groupQuery.size() == 1) {
            return groupQuery.get(0);
        }
        return new DisjunctionMaxQuery(groupQuery, tieBreaker);
    }

    private List<Query> buildFieldQueries(
        MultiMatchQueryBuilder.Type type,
        Map<String, Float> fieldNames,
        Object value,
        String minimumShouldMatch
    ) throws IOException {
        List<Query> queries = new ArrayList<>();
        for (String fieldName : fieldNames.keySet()) {
            if (context.getFieldType(fieldName) == null) {
                // ignore unmapped fields
                continue;
            }
            float boostValue = fieldNames.getOrDefault(fieldName, 1.0f);
            Query query = parse(type.matchQueryType(), fieldName, value);
            query = Queries.maybeApplyMinimumShouldMatch(query, minimumShouldMatch);
            if (query != null && boostValue != AbstractQueryBuilder.DEFAULT_BOOST && query instanceof MatchNoDocsQuery == false) {
                query = new BoostQuery(query, boostValue);
            }
            if (query != null) {
                queries.add(query);
            }
        }
        return queries;
    }

    private Query buildBayesianQuery(
        Map<String, Float> fieldNames,
        Object value,
        String minimumShouldMatch,
        Map<Query, Float> additionalClauses
    ) throws IOException {
        final BayesianBM25ShardParameters shardParameters = context.getBayesianBM25Parameters();
        final List<Query> clauses = new ArrayList<>();
        final List<Float> boosts = new ArrayList<>();

        for (Map.Entry<String, Float> entry : fieldNames.entrySet()) {
            String fieldName = entry.getKey();
            if (context.getFieldType(fieldName) == null) {
                // ignore unmapped fields
                continue;
            }

            Query query = parse(MatchQueryParser.Type.BOOLEAN, fieldName, value);
            query = Queries.maybeApplyMinimumShouldMatch(query, minimumShouldMatch);
            if (query == null || query instanceof MatchNoDocsQuery) {
                continue;
            }

            BayesianScoreEstimator.Parameters parameters = textParameters(shardParameters, fieldName, "bayesian");
            clauses.add(new BayesianScoreQuery(query, parameters.alpha(), parameters.beta(), parameters.baseRate()));
            boosts.add(entry.getValue() == null ? AbstractQueryBuilder.DEFAULT_BOOST : entry.getValue());
        }

        for (Map.Entry<Query, Float> entry : additionalClauses.entrySet()) {
            clauses.add(entry.getKey());
            boosts.add(entry.getValue() == null ? AbstractQueryBuilder.DEFAULT_BOOST : entry.getValue());
        }

        if (clauses.isEmpty()) {
            return zeroTermsQuery.asQuery();
        }
        if (clauses.size() == 1) {
            return clauses.get(0);
        }
        return new LogOddsFusionQuery(clauses, FUSION_ALPHA, fusionWeights(boosts));
    }

    /**
     * Sums the fields' normalized scores as a {@link BooleanQuery} of boosted {@code SHOULD} clauses, with half of the weight shared equally
     * by the text fields and half by the {@code additionalClauses} (the semantic fields), or all of it on one side if the other is empty.
     * A text field's BM25 score is normalized so that no match scores 0 and a full match of the query's tokens about 1: with {@code S}
     * the query's idf mass in the field, {@code n} the number of its tokens that occur in the field, {@code mu} the field's typical token
     * mass and {@code ref} the idf mass the field's calibration is defined at, it is divided by {@code sqrt(S * n * mu)} under
     * {@link IndexSettings.BayesianTextNormalization#QUERY_RARITY} (the default), or by {@code S^gamma * ref^(1 - gamma)} under
     * {@link IndexSettings.BayesianTextNormalization#IDF_MASS_EXPONENT}, with {@code gamma} the index's
     * {@link IndexSettings#BAYESIAN_BM25_IDF_MASS_EXPONENT}. The additional clauses must already be normalized the same way and score
     * non-negatively; each is weighted by its share times its field boost.
     */
    private Query buildLinearQuery(
        Map<String, Float> fieldNames,
        Object value,
        String minimumShouldMatch,
        Map<Query, Float> additionalClauses
    ) throws IOException {
        final BayesianBM25ShardParameters shardParameters = context.getBayesianBM25Parameters();
        final IndexSettings.BayesianTextNormalization normalization = context.getIndexSettings()
            .getValue(IndexSettings.BAYESIAN_BM25_TEXT_NORMALIZATION);
        final double gamma = context.getIndexSettings().getValue(IndexSettings.BAYESIAN_BM25_IDF_MASS_EXPONENT);
        final List<Query> textQueries = new ArrayList<>();
        final List<Double> textWeights = new ArrayList<>();
        int textFields = 0;

        for (Map.Entry<String, Float> entry : fieldNames.entrySet()) {
            String fieldName = entry.getKey();
            if (context.getFieldType(fieldName) == null) {
                // ignore unmapped fields
                continue;
            }

            Query query = parse(MatchQueryParser.Type.BOOLEAN, fieldName, value);
            query = Queries.maybeApplyMinimumShouldMatch(query, minimumShouldMatch);
            if (query == null || query instanceof MatchNoDocsQuery) {
                continue;
            }

            BayesianScoreEstimator.Parameters parameters = textParameters(shardParameters, fieldName, "linear");
            textFields++;
            QueryMass queryMass = queryIdfMass(fieldName, query);
            if (queryMass.mass() <= 0) {
                // no query term occurs in the field on this shard, so the field matches nothing; it still takes its share
                continue;
            }
            double reference = BayesianBM25ShardParameters.textReferenceMass(parameters.alpha());
            double normalizer = switch (normalization) {
                case QUERY_RARITY -> Math.sqrt(
                    queryMass.mass() * queryMass.tokens() * BayesianBM25ShardParameters.textTokenMass(parameters.alpha())
                );
                case IDF_MASS_EXPONENT -> Math.pow(queryMass.mass(), gamma) * Math.pow(reference, 1 - gamma);
            };
            float boost = entry.getValue() == null ? AbstractQueryBuilder.DEFAULT_BOOST : entry.getValue();
            textQueries.add(query);
            textWeights.add(boost / normalizer);
        }

        final int semanticFields = additionalClauses.size();
        final double textShare = textFields == 0 ? 0 : (semanticFields == 0 ? 1.0 : 0.5) / textFields;
        final double semanticShare = semanticFields == 0 ? 0 : (textFields == 0 ? 1.0 : 0.5) / semanticFields;
        final List<Query> clauses = new ArrayList<>();
        for (int i = 0; i < textQueries.size(); i++) {
            clauses.add(new BoostQuery(textQueries.get(i), (float) (textShare * textWeights.get(i))));
        }
        for (Map.Entry<Query, Float> entry : additionalClauses.entrySet()) {
            float boost = entry.getValue() == null ? AbstractQueryBuilder.DEFAULT_BOOST : entry.getValue();
            clauses.add(new BoostQuery(entry.getKey(), (float) (semanticShare * boost)));
        }

        if (clauses.isEmpty()) {
            return zeroTermsQuery.asQuery();
        }
        if (clauses.size() == 1) {
            return clauses.get(0);
        }
        BooleanQuery.Builder builder = new BooleanQuery.Builder();
        for (Query clause : clauses) {
            builder.add(clause, BooleanClause.Occur.SHOULD);
        }
        return builder.build();
    }

    /** The shard's estimated parameters of a text field, failing the query when there are none. */
    private BayesianScoreEstimator.Parameters textParameters(BayesianBM25ShardParameters shardParameters, String fieldName, String type) {
        BayesianScoreEstimator.Parameters parameters = shardParameters == null ? null : shardParameters.get(fieldName);
        if (parameters == null) {
            throw new QueryShardException(
                context,
                "[multi_match] type ["
                    + type
                    + "] has no Bayesian BM25 parameters for field ["
                    + fieldName
                    + "] on this shard; only full-text fields are estimated, after their first merge"
            );
        }
        return parameters;
    }

    /**
     * A query's idf mass in a field and the number of its tokens that occur in the field.
     *
     * @param mass the sum over the query's tokens that occur in the field of the largest score each can contribute
     * @param tokens the number of the query's tokens that occur in the field
     */
    private record QueryMass(double mass, int tokens) {}

    /**
     * The query's idf mass in a field, in the field similarity's units, the same units the field's calibration is estimated in, and
     * the number of tokens it sums over. A synonym group counts once, with its largest term; terms under {@code MUST_NOT} are left out.
     */
    private QueryMass queryIdfMass(String field, Query query) throws IOException {
        final IndexSearcher searcher = context.searcher();
        final CollectionStatistics collectionStatistics = searcher.collectionStatistics(field);
        if (collectionStatistics == null) {
            return new QueryMass(0, 0);
        }
        Similarity similarity = searcher.getSimilarity();
        if (similarity instanceof PerFieldSimilarityWrapper perField) {
            // the per-field similarity comes wrapped in a guard against zero norms
            similarity = SimilarityService.unwrap(perField.get(field));
        }

        final List<Term[]> groups = new ArrayList<>();
        final List<Boolean> synonyms = new ArrayList<>();
        query.visit(new QueryVisitor() {
            @Override
            public boolean acceptField(String f) {
                return field.equals(f);
            }

            @Override
            public void consumeTerms(Query q, Term... terms) {
                groups.add(terms);
                synonyms.add(q instanceof SynonymQuery);
            }

            @Override
            public QueryVisitor getSubVisitor(BooleanClause.Occur occur, Query parent) {
                return occur == BooleanClause.Occur.MUST_NOT ? QueryVisitor.EMPTY_VISITOR : this;
            }
        });

        double mass = 0;
        int tokens = 0;
        for (int i = 0; i < groups.size(); i++) {
            double groupMass = 0;
            int groupTokens = 0;
            for (Term term : groups.get(i)) {
                double termMass = largestTermScore(searcher, similarity, collectionStatistics, term);
                if (synonyms.get(i)) {
                    groupMass = Math.max(groupMass, termMass);
                    groupTokens = termMass > 0 ? 1 : groupTokens;
                } else {
                    groupMass += termMass;
                    groupTokens += termMass > 0 ? 1 : 0;
                }
            }
            mass += groupMass;
            tokens += groupTokens;
        }
        return new QueryMass(mass, tokens);
    }

    /** The largest score a term can contribute, at unbounded term frequency, or 0 if it does not occur in the field. */
    private static double largestTermScore(
        IndexSearcher searcher,
        Similarity similarity,
        CollectionStatistics collectionStatistics,
        Term term
    ) throws IOException {
        TermStates states = TermStates.build(searcher, term, true);
        if (states.docFreq() == 0) {
            return 0;
        }
        // the searcher's term statistics, which are the aggregated ones under dfs_query_then_fetch
        TermStatistics termStatistics = searcher.termStatistics(term, states.docFreq(), states.totalTermFreq());
        return similarity.scorer(1f, collectionStatistics, termStatistics).score(Float.MAX_VALUE, 1L);
    }

    /** Normalizes the field boosts into fusion weights that sum to one, or {@code null} if every field is weighted equally. */
    private static float[] fusionWeights(List<Float> boosts) {
        float sum = 0;
        boolean uniform = true;
        for (float boost : boosts) {
            sum += boost;
            uniform &= boost == AbstractQueryBuilder.DEFAULT_BOOST;
        }

        if (uniform || sum <= 0) {
            return null;
        }

        float[] weights = new float[boosts.size()];
        for (int i = 0; i < weights.length; i++) {
            weights[i] = boosts.get(i) / sum;
        }
        return weights;
    }

    private List<Query> buildCrossFieldQuery(Map<String, Float> fieldNames, Object value, String minimumShouldMatch, float tieBreaker) {

        Map<Analyzer, List<FieldAndBoost>> groups = new HashMap<>();
        List<Query> queries = new ArrayList<>();
        for (Map.Entry<String, Float> entry : fieldNames.entrySet()) {
            String name = entry.getKey();
            MappedFieldType fieldType = context.getFieldType(name);
            if (fieldType != null) {
                Analyzer actualAnalyzer = getAnalyzer(fieldType, false);
                if (groups.containsKey(actualAnalyzer) == false) {
                    groups.put(actualAnalyzer, new ArrayList<>());
                }
                float boost = entry.getValue() == null ? 1.0f : entry.getValue();
                groups.get(actualAnalyzer).add(new FieldAndBoost(fieldType, boost));
            }
        }
        for (Map.Entry<Analyzer, List<FieldAndBoost>> group : groups.entrySet()) {
            final MatchQueryBuilder builder;
            if (group.getValue().size() == 1) {
                builder = new MatchQueryBuilder(
                    group.getKey(),
                    group.getValue().get(0).fieldType,
                    enablePositionIncrements,
                    autoGenerateSynonymsPhraseQuery,
                    queryVisitor
                );
            } else {
                // The type blends the term statistics several fields keep in an index, which is what it is for. A
                // field answering from its values keeps none, and a blend over it would quietly leave its matches
                // out, so it is refused rather than answered in part.
                for (FieldAndBoost field : group.getValue()) {
                    if (answersFromValues(field.fieldType)) {
                        throw new IllegalArgumentException(
                            "Cannot run [cross_fields] over field ["
                                + field.fieldType.name()
                                + "] since it is answered from its values, which hold none of the term statistics the"
                                + " type blends"
                        );
                    }
                }
                builder = new CrossFieldsQueryBuilder(
                    group.getKey(),
                    group.getValue(),
                    tieBreaker,
                    enablePositionIncrements,
                    autoGenerateSynonymsPhraseQuery,
                    queryVisitor
                );
            }

            /*
             * We have to pick some field to pass through the superclass so
             * we just pick the first field. It shouldn't matter because
             * fields are already grouped by their analyzers/types.
             */
            String representativeField = group.getValue().get(0).fieldType.name();
            Query query = builder.createBooleanQuery(representativeField, value.toString(), occur);
            // Only what the clauses came to is read from the values; the query standing in for none of them below
            // names no field to read.
            final boolean readsValues = query != null
                && group.getValue().size() == 1
                && answersFromValues(group.getValue().get(0).fieldType);
            if (query == null) {
                query = zeroTermsQuery.asQuery();
                if (query != null) {
                    query.visit(queryVisitor);
                }
            }

            query = Queries.maybeApplyMinimumShouldMatch(query, minimumShouldMatch);
            if (query != null) {
                if (group.getValue().size() == 1) {
                    if (readsValues) {
                        // The clauses name what they look for; nothing has read the field's values to find it yet,
                        // as the query built for one field on its own is read elsewhere.
                        query = ((TextFamilyFieldType) group.getValue().get(0).fieldType).toReanalyzingQuery(query, context);
                    }
                    // apply the field boost to groups that contain a single field
                    float boost = group.getValue().get(0).boost;
                    if (boost != AbstractQueryBuilder.DEFAULT_BOOST) {
                        query = new BoostQuery(query, boost);
                    }
                }
                queries.add(query);
            }
        }

        return queries;
    }

    private class CrossFieldsQueryBuilder extends MatchQueryBuilder {
        private final List<FieldAndBoost> blendedFields;
        private final float tieBreaker;
        private final QueryVisitor queryVisitor;

        CrossFieldsQueryBuilder(
            Analyzer analyzer,
            List<FieldAndBoost> blendedFields,
            float tieBreaker,
            boolean enablePositionIncrements,
            boolean autoGenerateSynonymsPhraseQuery,
            QueryVisitor queryVisitor
        ) {
            super(analyzer, blendedFields.get(0).fieldType, enablePositionIncrements, autoGenerateSynonymsPhraseQuery, queryVisitor);
            this.blendedFields = blendedFields;
            this.tieBreaker = tieBreaker;
            this.queryVisitor = queryVisitor;
        }

        @Override
        public Query createPhraseQuery(String field, String queryText, int phraseSlop) {
            throw new IllegalArgumentException("[multi_match] queries in [cross_fields] mode don't support phrases");
        }

        @Override
        protected Query createPhrasePrefixQuery(String field, String queryText, int slop) {
            throw new IllegalArgumentException("[multi_match] queries in [cross_fields] mode don't support phrase prefix");
        }

        @Override
        protected Query createBooleanPrefixQuery(String field, String queryText, BooleanClause.Occur occur) {
            throw new IllegalArgumentException("[multi_match] queries in [cross_fields] mode don't support boolean prefix");
        }

        @Override
        protected Query newSynonymQuery(String field, TermAndBoost[] terms) {
            BytesRef[] values = new BytesRef[terms.length];
            for (int i = 0; i < terms.length; i++) {
                values[i] = terms[i].term();
            }
            Query query = blendTerms(context, values, tieBreaker, lenient, blendedFields);
            query.visit(queryVisitor);
            return query;
        }

        @Override
        protected Query newTermQuery(Term term, float boost) {
            Query query = blendTerm(context, term.bytes(), tieBreaker, lenient, blendedFields);
            query.visit(queryVisitor);
            return query;
        }

        @Override
        protected Query newPrefixQuery(Term term) {
            throw new IllegalArgumentException("[multi_match] queries in [cross_fields] mode don't support prefix");
        }

        @Override
        protected Query analyzePhrase(String field, TokenStream stream, int slop) throws IOException {
            List<Query> disjunctions = new ArrayList<>();
            for (FieldAndBoost fieldType : blendedFields) {
                Query query = fieldType.fieldType.phraseQuery(stream, slop, enablePositionIncrements, context);
                if (fieldType.boost != 1f) {
                    query = new BoostQuery(query, fieldType.boost);
                }
                query.visit(queryVisitor);
                disjunctions.add(query);
            }
            return new DisjunctionMaxQuery(disjunctions, tieBreaker);
        }

        @Override
        protected Query analyzeMultiPhrase(String field, TokenStream stream, int slop) throws IOException {
            List<Query> disjunctions = new ArrayList<>();
            for (FieldAndBoost fieldType : blendedFields) {
                Query query = fieldType.fieldType.multiPhraseQuery(stream, slop, enablePositionIncrements, context);
                if (fieldType.boost != 1f) {
                    query = new BoostQuery(query, fieldType.boost);
                }
                query.visit(queryVisitor);
                disjunctions.add(query);
            }
            return new DisjunctionMaxQuery(disjunctions, tieBreaker);
        }
    }

    static Query blendTerm(
        SearchExecutionContext context,
        BytesRef value,
        float tieBreaker,
        boolean lenient,
        List<FieldAndBoost> blendedFields
    ) {

        return blendTerms(context, new BytesRef[] { value }, tieBreaker, lenient, blendedFields);
    }

    static Query blendTerms(
        SearchExecutionContext context,
        BytesRef[] values,
        float tieBreaker,
        boolean lenient,
        List<FieldAndBoost> blendedFields
    ) {

        List<Query> queries = new ArrayList<>();
        Term[] terms = new Term[blendedFields.size() * values.length];
        float[] blendedBoost = new float[blendedFields.size() * values.length];
        int i = 0;
        for (FieldAndBoost ft : blendedFields) {
            for (BytesRef term : values) {
                Query query;
                try {
                    query = ft.fieldType.termQuery(term, context);
                } catch (RuntimeException e) {
                    if (lenient) {
                        query = newLenientFieldQuery(ft.fieldType.name(), e);
                    } else {
                        throw e;
                    }
                }
                float boost = ft.boost;
                while (query instanceof BoostQuery bq) {
                    query = bq.getQuery();
                    boost *= bq.getBoost();
                }
                if (query.getClass() == TermQuery.class) {
                    terms[i] = ((TermQuery) query).getTerm();
                    blendedBoost[i] = boost;
                    i++;
                } else {
                    if (boost != 1f && query instanceof MatchNoDocsQuery == false) {
                        query = new BoostQuery(query, boost);
                    }
                    queries.add(query);
                }
            }
        }
        if (i > 0) {
            terms = Arrays.copyOf(terms, i);
            blendedBoost = Arrays.copyOf(blendedBoost, i);
            queries.add(BlendedTermQuery.dismaxBlendedQuery(terms, blendedBoost, tieBreaker));
        }
        if (queries.size() == 1) {
            return queries.get(0);
        } else {
            // best effort: add clauses that are not term queries so that they have an opportunity to match
            // however their score contribution will be different
            // TODO: can we improve this?
            return new DisjunctionMaxQuery(queries, tieBreaker);
        }
    }

    static final class FieldAndBoost {
        final MappedFieldType fieldType;
        final float boost;

        FieldAndBoost(MappedFieldType fieldType, float boost) {
            this.fieldType = Objects.requireNonNull(fieldType);
            this.boost = boost;
        }
    }
}
