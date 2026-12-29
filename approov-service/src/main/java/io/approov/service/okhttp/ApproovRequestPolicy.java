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

/**
 * ApproovRequestPolicy decides what happens to a request to an Approov API domain whose token fetch returns a
 * failure status. An Approov API domain is a host that the Approov SDK has pins for. Set it for every host with
 * ApproovService.setRequestPolicy(policy), and for one host with ApproovService.setRequestPolicy(host, policy).
 * <p>
 * Under both values, a request that goes ahead on a failure status carries the status header and the trace header
 * when the SDK gives a trace ID. It has no token header, no message signature and no secure string. A failure for a
 * host that is not an Approov API domain never fails a request, and a secure string outcome never fails a request.
 * <p>
 * A token fetch never returns REJECTED. If an app fails attestation, the fetch returns SUCCESS with a token that the
 * backend rejects, so no request policy stops an app that fails attestation. An app that needs this calls
 * ApproovService.fetchSecureString itself and handles ApproovRejectionException.
 */
public enum ApproovRequestPolicy {
    /**
     * No token fetch status fails a request. This is the default.
     */
    ALWAYS_PROCEED,

    /**
     * A token fetch failure status fails the request, which is not sent. NO_NETWORK, POOR_NETWORK,
     * UNTRUSTED_NETWORK and CAPTIVE_PORTAL fail it with ApproovNetworkException, which an app can retry, and every
     * other failure status with ApproovFetchStatusException, each carrying the status. NO_APPROOV_SERVICE never
     * fails a request: it goes ahead as under ALWAYS_PROCEED.
     */
    CLOSE_FAILURE
}
