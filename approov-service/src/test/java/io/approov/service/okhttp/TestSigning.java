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

// TestSigning sets up message signing the way an app does with the 4.0 API. Signing is on by default and has one
// switch, and ALWAYS_PROCEED is the default request policy, so these only state the defaults explicitly.
final class TestSigning {
    private TestSigning() {
    }

    // turns message signing on, as it is by default
    static void install() {
        ApproovService.setMessageSigningEnabled(true);
    }

    // turns message signing on and sets the ALWAYS_PROCEED request policy, so that a request proceeds after any
    // token fetch failure
    static void installAlwaysProceed() {
        install();
        ApproovService.setRequestPolicy(ApproovRequestPolicy.ALWAYS_PROCEED);
    }
}
