/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.index.search;

import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.util.automaton.ByteRunAutomaton;

import java.util.function.Supplier;

/**
 * Forwards to a delegate visitor except while paused, so that a parser can build queries it may discard without counting their clauses.
 */
final class PausableQueryVisitor extends QueryVisitor {

    private final QueryVisitor delegate;
    private boolean paused;

    PausableQueryVisitor(QueryVisitor delegate) {
        this.delegate = delegate;
    }

    void pause() {
        paused = true;
    }

    void resume() {
        paused = false;
    }

    @Override
    public void consumeTerms(Query query, Term... terms) {
        if (paused == false) {
            delegate.consumeTerms(query, terms);
        }
    }

    @Override
    public void consumeTermsMatching(Query query, String field, Supplier<ByteRunAutomaton> automaton) {
        if (paused == false) {
            delegate.consumeTermsMatching(query, field, automaton);
        }
    }

    @Override
    public void visitLeaf(Query query) {
        if (paused == false) {
            delegate.visitLeaf(query);
        }
    }

    @Override
    public boolean acceptField(String field) {
        return delegate.acceptField(field);
    }

    @Override
    public QueryVisitor getSubVisitor(BooleanClause.Occur occur, Query parent) {
        return paused ? QueryVisitor.EMPTY_VISITOR : delegate.getSubVisitor(occur, parent);
    }
}
