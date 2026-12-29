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
 * A function of the app that decides if a network attempt that the package protects goes ahead. Set it with
 * ApproovService.setRequestDecision. The package calls it once for each network attempt to an Approov API domain
 * over https, after the token fetch and the secure string fetches, and before the message signatures. It is never
 * called for NO_APPROOV_SERVICE, BAD_URL or UNKNOWN_URL, for a failure status for a host that is not an Approov API
 * domain, for a request that is not https, for an excluded request, before initialize, or in bypass mode.
 * <p>
 * The function runs on the thread of the attempt, and can run on several threads at the same time. It must be fast
 * and safe for threads. It must not send a request or call a method of ApproovService that fetches.
 * <p>
 * The package needs a type for the function that the app gives it, and with one method an app can write it as a
 * lambda in Java or Kotlin. java.util.function.Function would do the same job, but it needs Android API 24, and the
 * package supports API 23. A named type also states in the API what the function gets and returns, and gives its
 * rules one place in the documentation.
 */
public interface ApproovRequestDecider {
    /**
     * Decides if a network attempt goes ahead.
     *
     * @param outcome is what the package learned for the attempt, which never holds the request, the token or a
     * secure string
     * @return PROCEED to send the attempt, or FAIL to stop it; null, or an exception, stops it too
     */
    ApproovDecision decide(ApproovRequestOutcome outcome);
}
