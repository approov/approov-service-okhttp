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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * What the package learned for one network attempt, given to the request decision of the app. It is immutable. It
 * never holds the request, the URL, the token, a placeholder value or a secure string.
 */
public final class ApproovRequestOutcome {
    // the host of the attempt, in lowercase and without a trailing dot
    private final String host;

    // the status of the token fetch of the attempt
    private final Approov.TokenFetchStatus tokenFetchStatus;

    // the ARC of the token fetch, or an empty string if there is none
    private final String arc;

    // one entry for each secure string that the package looked up for the attempt
    private final List<ApproovPlaceholderOutcome> placeholders;

    /**
     * Constructs an outcome. Only the package constructs one.
     *
     * @param host is the host of the attempt, normalized
     * @param tokenFetchStatus is the status of the token fetch
     * @param arc is the ARC of the token fetch, or null if there is none
     * @param placeholders is the outcome of each secure string that the package looked up
     */
    ApproovRequestOutcome(String host, Approov.TokenFetchStatus tokenFetchStatus, String arc,
            List<ApproovPlaceholderOutcome> placeholders) {
        this.host = host;
        this.tokenFetchStatus = tokenFetchStatus;
        this.arc = (arc != null) ? arc : "";
        this.placeholders = Collections.unmodifiableList(new ArrayList<>(placeholders));
    }

    /**
     * Gets the host of the attempt.
     *
     * @return the host, in lowercase and without a trailing dot
     */
    public String getHost() {
        return host;
    }

    /**
     * Gets the status of the token fetch of the attempt. A failed attestation gives SUCCESS, with a token that the
     * backend rejects.
     *
     * @return the token fetch status
     */
    public Approov.TokenFetchStatus getTokenFetchStatus() {
        return tokenFetchStatus;
    }

    /**
     * Gets the Attestation Response Code (ARC) of the token fetch, if ARC is enabled for the account.
     *
     * @return the ARC, or an empty string if there is none
     */
    public String getARC() {
        return arc;
    }

    /**
     * Gets the outcome of each secure string that the package looked up for the attempt, in the order of the lookups.
     * A value that the package did not look up, because it cannot be a secure string key, has no entry.
     *
     * @return the list, which cannot be changed
     */
    public List<ApproovPlaceholderOutcome> getPlaceholders() {
        return placeholders;
    }

    @Override
    public String toString() {
        return "ApproovRequestOutcome{host=" + host + ", tokenFetchStatus=" + tokenFetchStatus + ", arc=" + arc
                + ", placeholders=" + placeholders + "}";
    }
}
