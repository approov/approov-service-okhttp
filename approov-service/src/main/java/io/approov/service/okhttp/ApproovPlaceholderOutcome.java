//
// MIT License
//
// Copyright (c) 2016-present, Approov Ltd.
//
// Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files
// (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge,
// publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so,
// subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
// MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR
// ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH
// THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

package io.approov.service.okhttp;

import io.approov.sdk.Approov;

/**
 * The outcome of one secure string that the package looked up for a network attempt: where the placeholder is, its
 * name, and the status of the secure string fetch. It is immutable and never holds the placeholder value or the
 * secure string.
 */
public final class ApproovPlaceholderOutcome {
    /**
     * Where a placeholder is in the request.
     */
    public enum Kind {
        /**
         * A header that addSubstitutionHeader names.
         */
        HEADER,

        /**
         * A query parameter that addSubstitutionQueryParam names.
         */
        QUERY_PARAMETER
    }

    // where the placeholder is
    private final Kind kind;

    // the header name or the query parameter name
    private final String name;

    // the status of the secure string fetch
    private final Approov.TokenFetchStatus status;

    /**
     * Constructs a placeholder outcome. Only the package constructs one.
     *
     * @param kind is where the placeholder is
     * @param name is the header name or the query parameter name
     * @param status is the status of the secure string fetch
     */
    ApproovPlaceholderOutcome(Kind kind, String name, Approov.TokenFetchStatus status) {
        this.kind = kind;
        this.name = name;
        this.status = status;
    }

    /**
     * Gets where the placeholder is.
     *
     * @return HEADER or QUERY_PARAMETER
     */
    public Kind getKind() {
        return kind;
    }

    /**
     * Gets the name of the header or the query parameter, as the app configured it for substitution.
     *
     * @return the name
     */
    public String getName() {
        return name;
    }

    /**
     * Gets the status of the secure string fetch. UNKNOWN_KEY is common, because a substitution header often carries
     * an ordinary value that is not a secure string key. REJECTED means that the app failed attestation.
     *
     * @return the secure string fetch status
     */
    public Approov.TokenFetchStatus getStatus() {
        return status;
    }

    @Override
    public String toString() {
        return kind + " " + name + ": " + status;
    }
}
